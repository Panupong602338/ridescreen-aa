// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA (fork of OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.location.Location
import org.json.JSONObject
import java.net.HttpURLConnection
import kotlin.math.cos
import kotlin.math.floor

/**
 * Petrol stations near the rider with their Gasolina 95 (SP95, E5) price, Spain only.
 *
 * Prices are the Ministerio's open data, cut into 0.25° tiles (~25 km) every hour by the Pages
 * workflow (scripts/fuel_tiles.py) and served from GitHub Pages, so the phone downloads a few KB
 * around it instead of the 10 MB national list.
 */
object FuelStations {
    const val BASE = "https://ridescreen.app/fuel/"
    private const val CACHE_MS = 30 * 60_000L

    data class Station(
        val lat: Double, val lon: Double, val price: Double,
        val brand: String, val address: String, val town: String, val hours: String,
        val distanceM: Float,
    )

    /** [fromOsm]: stations from OpenStreetMap (outside Spain, e.g. Thailand) — no prices, [Station.price] is NaN. */
    class Result(
        val stations: List<Station>, val radiusKm: Int, val sourceTime: String, val outsideSpain: Boolean,
        val fromOsm: Boolean = false,
    )

    /** Rough Thailand bounding box: there the Spanish price tiles are skipped and OSM is used directly. */
    fun inThailand(lat: Double, lon: Double) = lat in 5.5..20.6 && lon in 97.3..105.7

    /**
     * Blocking (network): fuel stations from OpenStreetMap, nearest first. Photon (komoot's OSM
     * search, fast) first; the public Overpass servers are often at capacity, so they're only the
     * fallback (with a mirror, see [OverpassClient]).
     */
    fun nearOsm(here: Location): Result {
        val out = FloatArray(1)
        val fromPhoton = runCatching { photon(here, 10).ifEmpty { photon(here, 40) } }
            .onFailure { LogBus.log("[FUEL] photon failed: ${it.message}") }
            .getOrNull().orEmpty()
        val stations = fromPhoton.ifEmpty {
            OverpassClient.nearbyByTag("amenity=fuel", here.latitude, here.longitude, 5_000, 25).map { p ->
                Station(p.lat, p.lon, Double.NaN, p.name, p.subtitle, "", "", 0f)
            }
        }.map { s ->
            Location.distanceBetween(here.latitude, here.longitude, s.lat, s.lon, out)
            s.copy(distanceM = out[0])
        }.sortedBy { it.distanceM }
        val radiusKm = stations.lastOrNull()?.let { kotlin.math.ceil(it.distanceM / 1000.0).toInt() } ?: 40
        return Result(stations, radiusKm, "", outsideSpain = false, fromOsm = true)
    }

    /** Photon reverse search filtered to amenity=fuel within [radiusKm]. */
    private fun photon(here: Location, radiusKm: Int): List<Station> {
        val url = "https://photon.komoot.io/reverse?lat=${here.latitude}&lon=${here.longitude}" +
            "&radius=$radiusKm&limit=30&osm_tag=amenity:fuel"
        val conn = AppHttp.openUrl(url) as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", AppHttp.USER_AGENT)
        if (conn.responseCode !in 200..299) throw java.io.IOException("HTTP ${conn.responseCode}")
        val features = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("features")
            ?: return emptyList()
        return (0 until features.length()).mapNotNull { i ->
            val f = features.getJSONObject(i)
            val c = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return@mapNotNull null
            val p = f.optJSONObject("properties") ?: JSONObject()
            val street = listOf(p.optString("street"), p.optString("housenumber")).filter { it.isNotBlank() }.joinToString(" ")
            val area = listOf(p.optString("district"), p.optString("city")).filter { it.isNotBlank() }.distinct().joinToString(", ")
            Station(c.getDouble(1), c.getDouble(0), Double.NaN, p.optString("name"), street, area, "", 0f)
        }
    }

    private class Tile(val at: Long, val time: String, val rows: List<DoubleArrayWithText>?)
    private class DoubleArrayWithText(val lat: Double, val lon: Double, val price: Double, val text: Array<String>)

    private val cache = HashMap<String, Tile>()

    /** Tile keys covering a circle of [radiusKm] around ([lat], [lon]). */
    fun tilesAround(lat: Double, lon: Double, radiusKm: Double): List<String> {
        val dLat = radiusKm / 111.0
        val dLon = radiusKm / (111.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.2))
        val keys = ArrayList<String>()
        for (y in floor((lat - dLat) * 4).toInt()..floor((lat + dLat) * 4).toInt()) {
            for (x in floor((lon - dLon) * 4).toInt()..floor((lon + dLon) * 4).toInt()) keys += "${y}_$x"
        }
        return keys
    }

    /**
     * Blocking (network): stations within 5 km, widening to 10 / 20 km when fewer than 3 are found.
     * Sorted cheapest first; the caller re-sorts by distance if the rider wants that.
     */
    fun near(here: Location): Result {
        if (inThailand(here.latitude, here.longitude)) return nearOsm(here)
        var time = ""
        var anyTile = false
        for (radius in intArrayOf(5, 10, 20)) {
            val found = ArrayList<Station>()
            for (key in tilesAround(here.latitude, here.longitude, radius.toDouble())) {
                val tile = tile(key)
                if (tile.rows != null) {
                    anyTile = true
                    if (tile.time.isNotEmpty()) time = tile.time
                }
                for (r in tile.rows.orEmpty()) {
                    val out = FloatArray(1)
                    Location.distanceBetween(here.latitude, here.longitude, r.lat, r.lon, out)
                    if (out[0] <= radius * 1000f) {
                        found += Station(r.lat, r.lon, r.price, r.text[0], r.text[1], r.text[2], r.text[3], out[0])
                    }
                }
            }
            if (found.size >= 3 || radius == 20) {
                if (!anyTile) return runCatching { nearOsm(here) }.getOrElse { Result(found, radius, time, true) }
                return Result(found.sortedWith(compareBy({ it.price }, { it.distanceM })), radius, time, false)
            }
        }
        // Outside Spain: no price tiles there, so list OSM stations instead (no prices).
        if (!anyTile) return runCatching { nearOsm(here) }.getOrElse { Result(emptyList(), 20, time, true) }
        return Result(emptyList(), 20, time, !anyTile)
    }

    private fun tile(key: String): Tile {
        synchronized(cache) {
            cache[key]?.let { if (System.currentTimeMillis() - it.at < CACHE_MS) return it }
        }
        val t = try {
            val conn = AppHttp.openUrl("$BASE$key.json") as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", AppHttp.USER_AGENT)
            val code = conn.responseCode
            if (code == 404) {
                runCatching { conn.errorStream?.close() }
                Tile(System.currentTimeMillis(), "", null) // no stations here (sea, or outside Spain)
            } else if (code !in 200..299) {
                throw java.io.IOException("HTTP $code")
            } else {
                val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val arr = o.getJSONArray("s")
                val rows = ArrayList<DoubleArrayWithText>(arr.length())
                for (i in 0 until arr.length()) {
                    val a = arr.getJSONArray(i)
                    rows += DoubleArrayWithText(
                        a.getDouble(0), a.getDouble(1), a.getDouble(2),
                        arrayOf(a.optString(3), a.optString(4), a.optString(5), a.optString(6)),
                    )
                }
                Tile(System.currentTimeMillis(), o.optString("t"), rows)
            }
        } catch (e: Exception) {
            LogBus.log("[FUEL] tile $key failed: ${e.message}")
            throw e
        }
        synchronized(cache) { cache[key] = t }
        return t
    }
}
