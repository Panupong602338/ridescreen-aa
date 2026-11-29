// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Reads numbers from photos on the phone itself (Google ML Kit text recognition, bundled model:
 * free, offline, no account): the bike's TFT dash (odometer, trip, range, fuel %, tyre pressures)
 * and fuel receipts (litres, baht, price per litre). The bike sends none of this to the phone
 * (docs/RE-VEHICLE-TELEMETRY.md), so a photo is the no-hardware way to get real numbers in.
 *
 * ML Kit only reads text: a bar-graph fuel gauge can't be read, only a fuel % printed as digits.
 * Parsing lives in [DashOcr] (pure, unit-tested).
 */
object DashReader {
    private const val PREFS = "dash_ai"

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
        /** Text the OCR saw (shown when values are missing; not stored). */
        val raw: List<String> = emptyList(),
    )

    data class Receipt(
        val liters: Double?, val amount: Double?, val pricePerLiter: Double?, val fuel: String?, val station: String?,
        /** Text the OCR saw (shown when values are missing). */
        val raw: List<String> = emptyList(),
    )

    /** Every number the OCR saw, for the rider to pick from when parsing missed one. */
    fun numbersIn(raw: List<String>): List<Double> = raw.flatMap { DashOcr.numbers(it) }.distinct()

    /** What went wrong, mapped to a string resource the UI can show. */
    class ReadError(val messageRes: Int, cause: Throwable? = null) : Exception(cause)

    // ---------------------------------------------------------------- storage

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastReading(ctx: Context, bikeKey: String): Reading? =
        prefs(ctx).getString("last_$bikeKey", null)?.let { runCatching { fromJson(JSONObject(it)) }.getOrNull() }

    fun saveReading(ctx: Context, bikeKey: String, r: Reading) {
        prefs(ctx).edit().putString("last_$bikeKey", toJson(r).toString()).apply()
    }

    // ---------------------------------------------------------------- recognition (blocking: off the main thread)

    /** Text lines in the photo, top to bottom. Throws [ReadError]. */
    fun recognize(ctx: Context, uri: Uri): List<String> {
        val image = try {
            InputImage.fromFilePath(ctx, uri)
        } catch (e: Exception) {
            throw ReadError(R.string.thdash_err_image, e)
        }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val text = Tasks.await(recognizer.process(image), 30, TimeUnit.SECONDS)
            return text.textBlocks
                .sortedWith(compareBy({ it.boundingBox?.top ?: 0 }, { it.boundingBox?.left ?: 0 }))
                .flatMap { b -> b.lines.map { it.text } }
        } catch (e: Exception) {
            throw ReadError(R.string.thdash_err_ocr, e)
        } finally {
            recognizer.close()
        }
    }

    /**
     * ML Kit first (screens photographed at an angle, Latin labels); when that finds no odometer,
     * OpenThai OCR reads the photo too and both are parsed together.
     */
    fun read(ctx: Context, uri: Uri): Reading {
        val latin = runCatching { recognize(ctx, uri) }
            .onFailure { LogBus.log("[DASH-OCR] ML Kit failed: $it") }
            .getOrDefault(emptyList())
        LogBus.log("[DASH-OCR] ML Kit ${latin.size} lines: ${latin.joinToString(" | ").take(400)}")
        val first = DashOcr.parseDash(latin, System.currentTimeMillis())
        if (first.odometerKm != null) return first.copy(raw = latin)
        val thai = runCatching { ThaiOcr.read(ctx, uri) }
            .onFailure { LogBus.log("[DASH-OCR] Thai OCR failed: $it") }
            .getOrDefault(emptyList())
        LogBus.log("[DASH-OCR] OpenThai ${thai.size} rows: ${thai.joinToString(" | ").take(400)}")
        if (latin.isEmpty() && thai.isEmpty()) throw ReadError(R.string.thdash_err_ocr)
        val all = latin + thai
        return DashOcr.parseDash(all, System.currentTimeMillis()).copy(raw = all)
    }

    /**
     * Receipts are Thai: OpenThai OCR ([ThaiOcr]) reads the Thai labels (ลิตร, ราคา, รวมเงิน), and
     * ML Kit's lines are added after them as a second opinion on the numbers (angled photos).
     */
    fun readReceipt(ctx: Context, uri: Uri): Receipt {
        val thai = runCatching { ThaiOcr.read(ctx, uri) }
            .onFailure { LogBus.log("[RECEIPT-OCR] Thai OCR failed: ${it.message}") }
            .getOrDefault(emptyList())
        val latin = runCatching { recognize(ctx, uri) }
            .onFailure { LogBus.log("[RECEIPT-OCR] ML Kit failed: $it") }
            .getOrDefault(emptyList())
        if (thai.isEmpty() && latin.isEmpty()) throw ReadError(R.string.thdash_err_ocr)
        LogBus.log("[RECEIPT-OCR] ${thai.size} Thai rows + ${latin.size} ML Kit lines: ${(thai + latin).joinToString(" | ").take(400)}")
        return DashOcr.parseReceipt(thai + latin).copy(raw = thai + latin)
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

/** Turns recognised text lines into dash / receipt values. Pure: see DashOcrTest. */
object DashOcr {
    private val THOUSANDS = Regex("""\d{1,3}(?:,\d{3})+(?:\.\d+)?""")
    private val NUM = Regex("""\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:[.,]\d+)?""")

    /** Numbers in a line, as written ("12,345" → 12345.0, "2,5" → 2.5). Skips clock times like 10:45. */
    internal fun numbers(line: String): List<Double> {
        val clean = line.replace(Regex("""\d{1,2}:\d{2}"""), " ")
        return NUM.findAll(clean).mapNotNull { m ->
            val t = m.value
            val v = when {
                THOUSANDS.matches(t) -> t.replace(",", "")
                t.count { it == ',' } == 1 && !t.contains('.') -> t.replace(',', '.')
                else -> t
            }
            v.toDoubleOrNull()
        }.toList()
    }

    private fun after(lines: List<String>, i: Int): List<Double> =
        numbers(lines[i]).ifEmpty { lines.getOrNull(i + 1)?.let { numbers(it) }.orEmpty() }

    private fun firstWith(lines: List<String>, vararg keys: String): Int =
        lines.indexOfFirst { l -> val u = l.uppercase(); keys.any { u.contains(it) } }

    fun parseDash(lines: List<String>, now: Long): DashReader.Reading {
        val up = lines.map { it.uppercase() }
        val miles = up.any { Regex("""\bMI(LES)?\b""").containsMatchIn(it) } && up.none { it.contains("KM") }
        fun km(v: Double?) = v?.let { if (miles) it * 1.609344 else it }

        // Odometer: the ODO label, else the biggest whole number shown with km.
        var odo = firstWith(lines, "ODO").takeIf { it >= 0 }?.let { i -> after(lines, i).firstOrNull { it >= 1 } }
        if (odo == null) {
            odo = lines.indices.filter { up[it].contains("KM") && !up[it].contains("/H") && !up[it].contains("TRIP") }
                .flatMap { numbers(lines[it]) }
                .filter { it >= 100 && it == Math.floor(it) }
                .maxOrNull()
        }
        val trip = firstWith(lines, "TRIP").takeIf { it >= 0 }?.let { i -> after(lines, i).firstOrNull() }
        val range = firstWith(lines, "RANGE", "DTE").takeIf { it >= 0 }?.let { i -> after(lines, i).firstOrNull() }
        val fuel = lines.indices.filter { up[it].contains("FUEL") || up[it].contains("%") }
            .firstNotNullOfOrNull { i -> Regex("""(\d{1,3})\s*%""").find(lines[i])?.groupValues?.get(1)?.toDoubleOrNull() }
            ?.takeIf { it in 0.0..100.0 }

        // Tyre pressures: numbers with psi / bar / kPa, in reading order (front first).
        val tyreRx = Regex("""(\d{1,3}(?:[.,]\d)?)\s*(PSI|BAR|KPA)""")
        val tyres = up.flatMap { l -> tyreRx.findAll(l).map { (it.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0) to it.groupValues[2] }.toList() }
        val unit = tyres.firstOrNull()?.second?.let { if (it == "KPA") "kPa" else it.lowercase() }

        return DashReader.Reading(
            at = now,
            odometerKm = km(odo),
            tripKm = km(trip),
            fuelBars = null,
            fuelBarsTotal = null,
            fuelPercent = fuel,
            rangeKm = km(range),
            tyreFront = tyres.getOrNull(0)?.first,
            tyreRear = tyres.getOrNull(1)?.first,
            tyreUnit = unit,
            notes = "",
        )
    }

    /** Text on the receipt → brand shown in the app (English and Thai spellings). */
    private val BRANDS = listOf(
        "PTT" to "PTT", "ปตท" to "PTT", "BANGCHAK" to "BANGCHAK", "BCP" to "BANGCHAK", "บางจาก" to "BANGCHAK",
        "SHELL" to "SHELL", "เชลล์" to "SHELL", "CALTEX" to "CALTEX", "คาลเท็กซ์" to "CALTEX", "ESSO" to "ESSO",
        "เอสโซ่" to "ESSO", "SUSCO" to "SUSCO", "ซัสโก้" to "SUSCO", "PURE" to "PURE", "พีที" to "PT", "PT " to "PT",
    )
    private val FUEL_RX = Regex(
        """GASOHOL|BENZIN|DIESEL|PREMIUM|SUPER POWER|\bE(10|20|85)\b|\bB(7|10|20)\b|\b(91|95|98)\b""" +
            """|โซฮอล|เบนซิน|ดีเซล|พรีเมียม|ซูเปอร์|พาวเวอร์""",
    )
    private val NOT_FUEL = listOf(
        "PRICE", "TOTAL", "AMOUNT", "AMT", "CASH", "THB", "BAHT", "VAT", "TAX", "LITR", "LTR", "VOL",
        "ราคา", "รวม", "บาท", "ลิตร", "ภาษี", "ยอด", "ปริมาณ",
    )

    fun parseReceipt(lines: List<String>): DashReader.Receipt {
        val up = lines.map { it.uppercase() }
        val priceKeys = listOf("PRICE", "UNIT", "/L", "@", "PER L", "ราคา", "/ลิตร", "ต่อลิตร")
        fun keyed(keys: List<String>, except: List<String> = emptyList(), ok: (Double) -> Boolean): Double? =
            lines.indices.filter { i -> keys.any { up[i].contains(it) } && except.none { up[i].contains(it) } }
                .firstNotNullOfOrNull { i -> after(lines, i).firstOrNull(ok) }

        var liters = keyed(listOf("LITRE", "LITER", "LTR", "VOLUME", "QTY", "ลิตร", "ปริมาณ"), except = priceKeys) { it in 0.1..60.0 }
            ?: up.firstNotNullOfOrNull { l -> Regex("""(\d+[.,]\d+)\s*L\b""").find(l)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull() }
        var price = keyed(priceKeys) { it in 15.0..80.0 }
        var amount = keyed(
            listOf("TOTAL", "AMOUNT", "AMT", "NET", "CASH", "THB", "BAHT", "รวม", "จำนวนเงิน", "ยอด", "เงินสด", "ชำระ", "บาท"),
            except = priceKeys,
        ) { it in 1.0..5000.0 }

        // Fill what's missing (or not found by label) from litres × price ≈ amount.
        if (liters == null || price == null || amount == null) {
            val all = lines.flatMap { numbers(it) }.distinct()
            loop@ for (p in all.filter { it in 15.0..80.0 && it != Math.floor(it) }) {
                for (l in all.filter { it in 0.3..30.0 && it != p }) {
                    for (a in all.filter { it >= 5 && it != p && it != l }) {
                        if (kotlin.math.abs(l * p - a) <= a * 0.015) {
                            liters = liters ?: l; price = price ?: p; amount = amount ?: a
                            break@loop
                        }
                    }
                }
            }
        }
        if (liters == null && price != null && amount != null && price > 0) liters = amount / price
        if (amount == null && price != null && liters != null) amount = liters * price
        if (price == null && liters != null && amount != null && liters > 0) price = amount / liters

        val station = BRANDS.firstOrNull { (key, _) -> up.any { it.contains(key) } }?.second
        val fuel = lines.firstOrNull { l ->
            val u = l.uppercase()
            FUEL_RX.containsMatchIn(u) && NOT_FUEL.none { u.contains(it) } && u.any { it.isLetter() }
        }?.trim()
        return DashReader.Receipt(liters, amount, price, fuel, station)
    }
}
