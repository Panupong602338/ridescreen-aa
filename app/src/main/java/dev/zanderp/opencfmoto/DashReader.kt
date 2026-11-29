// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.JsonOutputFormat
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Duration

/**
 * Reads the bike's TFT dash from a photo with Claude (vision): odometer, trip, fuel, range and
 * tyre pressures. The bike itself sends none of this to the phone (see docs/RE-VEHICLE-TELEMETRY.md),
 * so a photo is the no-hardware way to get real numbers into the maintenance logbook.
 *
 * The rider brings their own Anthropic API key; it stays in this app's private prefs and is excluded
 * from backups (backup_rules.xml / data_extraction_rules.xml).
 */
object DashReader {
    private const val PREFS = "dash_ai"
    private const val KEY_API = "api_key"
    const val MODEL = "claude-opus-5-5"
    /** Longest image edge sent to the API: dash digits stay sharp, the upload stays small. */
    private const val MAX_EDGE = 1568

    data class Reading(
        val at: Long,
        val odometerKm: Double?,
        val tripKm: Double?,
        val fuelBars: Int?,
        val fuelBarsTotal: Int?,
        val fuelPercent: Double?,
        val rangeKm: Double?,
        val tyreFront: Double?,
        val tyreRear: Double?,
        val tyreUnit: String?,
        val notes: String,
        /** [Maintenance.Book.appKm] when the photo was read: lets [FuelTank] count km since. */
        val appKm: Double? = null,
    )

    /** What went wrong, mapped to a string resource the UI can show. */
    class ReadError(val messageRes: Int, cause: Throwable? = null) : Exception(cause)

    // ---------------------------------------------------------------- settings

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun apiKey(ctx: Context): String? = prefs(ctx).getString(KEY_API, null)?.trim()?.ifBlank { null }

    fun setApiKey(ctx: Context, key: String?) {
        prefs(ctx).edit().apply {
            if (key.isNullOrBlank()) remove(KEY_API) else putString(KEY_API, key.trim())
        }.apply()
    }

    fun lastReading(ctx: Context, bikeKey: String): Reading? =
        prefs(ctx).getString("last_$bikeKey", null)?.let { runCatching { fromJson(JSONObject(it)) }.getOrNull() }

    fun saveReading(ctx: Context, bikeKey: String, r: Reading) {
        prefs(ctx).edit().putString("last_$bikeKey", toJson(r).toString()).apply()
    }

    // ---------------------------------------------------------------- image

    /** Loads the photo, scales it down to [MAX_EDGE] and returns base64 JPEG (no line breaks). */
    fun encodeImage(ctx: Context, uri: Uri): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: throw ReadError(R.string.thdash_err_image)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
        val decoded = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw ReadError(R.string.thdash_err_image)
        val edge = maxOf(decoded.width, decoded.height)
        val bmp = if (edge > MAX_EDGE) {
            val f = MAX_EDGE.toFloat() / edge
            Bitmap.createScaledBitmap(decoded, (decoded.width * f).toInt(), (decoded.height * f).toInt(), true)
        } else decoded
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ---------------------------------------------------------------- API

    private val PROMPT = """
        This photo shows the TFT instrument dash of a motorcycle (often a Zontes 368G / 350 / 125 or a
        similar Carbit/EasyConnect dash), taken by the rider with a phone, possibly at an angle, with glare.
        Read the values the dash shows and fill the JSON fields:
        - odometer_km: the total odometer (ODO), in km. Not the trip meter.
        - trip_km: trip meter A or B if shown.
        - fuel_bars / fuel_bars_total: lit fuel-gauge segments and the total segment count, if it is a bar gauge.
        - fuel_percent: fuel level 0-100. If it is a bar gauge, estimate it from the lit segments.
        - range_km: remaining range if shown.
        - tyre_front / tyre_rear / tyre_unit: TPMS tyre pressures and their unit exactly as shown ("psi", "bar" or "kPa").
        - notes: one short sentence in Thai about anything relevant (warning lights, a value that was hard to read).
        Use null for any value that is not visible or that you cannot read with confidence. Never guess digits.
        If the dash shows miles, convert odometer_km, trip_km and range_km to km.
    """.trimIndent()

    private fun nullable(type: String) = mapOf("anyOf" to listOf(mapOf("type" to type), mapOf("type" to "null")))

    private val SCHEMA: JsonOutputFormat.Schema = JsonOutputFormat.Schema.builder()
        .putAdditionalProperty("type", JsonValue.from("object"))
        .putAdditionalProperty(
            "properties",
            JsonValue.from(
                mapOf(
                    "odometer_km" to nullable("number"),
                    "trip_km" to nullable("number"),
                    "fuel_bars" to nullable("integer"),
                    "fuel_bars_total" to nullable("integer"),
                    "fuel_percent" to nullable("number"),
                    "range_km" to nullable("number"),
                    "tyre_front" to nullable("number"),
                    "tyre_rear" to nullable("number"),
                    "tyre_unit" to nullable("string"),
                    "notes" to mapOf("type" to "string"),
                ),
            ),
        )
        .putAdditionalProperty(
            "required",
            JsonValue.from(
                listOf(
                    "odometer_km", "trip_km", "fuel_bars", "fuel_bars_total", "fuel_percent",
                    "range_km", "tyre_front", "tyre_rear", "tyre_unit", "notes",
                ),
            ),
        )
        .putAdditionalProperty("additionalProperties", JsonValue.from(false))
        .build()

    /** Blocking network call: run it off the main thread. Throws [ReadError]. */
    fun read(apiKey: String, jpegBase64: String): Reading {
        val client = AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .timeout(Duration.ofSeconds(120))
            .build()
        try {
            val params = MessageCreateParams.builder()
                .model(MODEL)
                .maxTokens(16000L)
                .outputConfig(
                    OutputConfig.builder()
                        .effort(OutputConfig.Effort.MEDIUM)
                        .format(JsonOutputFormat.builder().schema(SCHEMA).build())
                        .build(),
                )
                // If a safety classifier declines, the server retries on a fallback model by itself.
                .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
                .addUserMessageOfContentBlockParams(
                    listOf(
                        ContentBlockParam.ofImage(
                            Base64ImageSource.builder()
                                .mediaType(Base64ImageSource.MediaType.IMAGE_JPEG)
                                .data(jpegBase64)
                                .build(),
                        ),
                        ContentBlockParam.ofText(TextBlockParam.builder().text(PROMPT).build()),
                    ),
                )
                .build()
            val msg = client.messages().create(params)
            if (msg.stopReason().orElse(null) == StopReason.REFUSAL) throw ReadError(R.string.thdash_err_refused)
            val text = msg.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
            val json = runCatching { JSONObject(text) }.getOrElse { throw ReadError(R.string.thdash_err_parse, it) }
            return fromJson(json.put("at", System.currentTimeMillis()))
        } catch (e: ReadError) {
            throw e
        } catch (e: UnauthorizedException) {
            throw ReadError(R.string.thdash_err_key, e)
        } catch (e: PermissionDeniedException) {
            throw ReadError(R.string.thdash_err_key, e)
        } catch (e: RateLimitException) {
            throw ReadError(R.string.thdash_err_busy, e)
        } catch (e: AnthropicServiceException) {
            throw ReadError(R.string.thdash_err_service, e)
        } catch (e: AnthropicIoException) {
            throw ReadError(R.string.thdash_err_network, e)
        } finally {
            client.close()
        }
    }

    // ---------------------------------------------------------------- json

    private fun JSONObject.dbl(k: String): Double? = if (isNull(k) || !has(k)) null else optDouble(k).takeIf { !it.isNaN() }
    private fun JSONObject.int(k: String): Int? = dbl(k)?.toInt()
    private fun JSONObject.str(k: String): String? = if (isNull(k) || !has(k)) null else optString(k).ifBlank { null }

    private fun fromJson(o: JSONObject) = Reading(
        at = o.optLong("at", System.currentTimeMillis()),
        odometerKm = o.dbl("odometer_km"),
        tripKm = o.dbl("trip_km"),
        fuelBars = o.int("fuel_bars"),
        fuelBarsTotal = o.int("fuel_bars_total"),
        fuelPercent = o.dbl("fuel_percent"),
        rangeKm = o.dbl("range_km"),
        tyreFront = o.dbl("tyre_front"),
        tyreRear = o.dbl("tyre_rear"),
        tyreUnit = o.str("tyre_unit"),
        notes = o.str("notes").orEmpty(),
        appKm = o.dbl("app_km"),
    )

    private fun toJson(r: Reading) = JSONObject().apply {
        put("at", r.at)
        put("odometer_km", r.odometerKm ?: JSONObject.NULL)
        put("trip_km", r.tripKm ?: JSONObject.NULL)
        put("fuel_bars", r.fuelBars ?: JSONObject.NULL)
        put("fuel_bars_total", r.fuelBarsTotal ?: JSONObject.NULL)
        put("fuel_percent", r.fuelPercent ?: JSONObject.NULL)
        put("range_km", r.rangeKm ?: JSONObject.NULL)
        put("tyre_front", r.tyreFront ?: JSONObject.NULL)
        put("tyre_rear", r.tyreRear ?: JSONObject.NULL)
        put("tyre_unit", r.tyreUnit ?: JSONObject.NULL)
        put("notes", r.notes)
        put("app_km", r.appKm ?: JSONObject.NULL)
    }
}
