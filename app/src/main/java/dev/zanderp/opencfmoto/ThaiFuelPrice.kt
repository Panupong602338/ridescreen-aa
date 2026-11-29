// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection

/**
 * Today's Thai retail fuel prices (Bangkok, baht per litre) from Bangchak's public price feed.
 * Thailand has no per-station price data; brands move almost together, so this is a fair
 * reference to turn litres into baht (or "เติม 100 บาท" into litres) on refuels.
 */
object ThaiFuelPrice {
    const val URL = "https://oil-price.bangchak.co.th/ApiOilPrice2/th"
    private const val PREFS = "fuel_tank"
    private const val CACHE_MS = 6 * 3600_000L
    /** Default product for a Zontes 368G (95 octane). */
    private const val DEFAULT_KIND = "แก๊สโซฮอล์ 95"

    data class Price(val name: String, val today: Double)
    data class Board(val prices: List<Price>, val effective: String, val fetchedAt: Long)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun kind(ctx: Context): String = prefs(ctx).getString("fuel_kind", null) ?: DEFAULT_KIND
    fun setKind(ctx: Context, name: String) = prefs(ctx).edit().putString("fuel_kind", name).apply()

    /** Cached board, refreshed when older than 6 h. Blocking when it needs the network. */
    fun board(ctx: Context, force: Boolean = false): Board? {
        val cached = prefs(ctx).getString("price_board", null)?.let { runCatching { parseCached(JSONObject(it)) }.getOrNull() }
        if (!force && cached != null && System.currentTimeMillis() - cached.fetchedAt < CACHE_MS) return cached
        return try {
            val fresh = fetch()
            prefs(ctx).edit().putString("price_board", toCache(fresh).toString()).apply()
            fresh
        } catch (e: Exception) {
            LogBus.log("[FUEL-TH] price fetch failed: ${e.message}")
            cached
        }
    }

    /** Price of the rider's chosen product (exact name, else the closest by octane/blend). */
    fun priceFor(board: Board, kind: String): Price? = match(board.prices, kind)

    internal fun match(prices: List<Price>, kind: String): Price? {
        prices.firstOrNull { it.name == kind }?.let { return it }
        prices.firstOrNull { it.name.startsWith(kind) || kind.startsWith(it.name) }?.let { return it }
        val tag = listOf("E85", "E20", "91", "95", "98", "B20", "ดีเซล").firstOrNull { kind.contains(it) } ?: return null
        return prices.firstOrNull { it.name.contains(tag) }
    }

    private fun fetch(): Board {
        val conn = AppHttp.openUrl(URL) as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", AppHttp.USER_AGENT)
        if (conn.responseCode !in 200..299) throw java.io.IOException("HTTP ${conn.responseCode}")
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        return parse(body, System.currentTimeMillis())
    }

    /** Parses the feed: a JSON array whose first object holds "OilList", itself a JSON string. */
    internal fun parse(body: String, now: Long): Board {
        val top = JSONArray(body).getJSONObject(0)
        val list = JSONArray(top.getString("OilList"))
        val prices = (0 until list.length()).mapNotNull { i ->
            val o = list.getJSONObject(i)
            val name = o.optString("OilName").trim()
            val p = o.optDouble("PriceToday")
            if (name.isEmpty() || p.isNaN() || p <= 0) null else Price(name, p)
        }
        return Board(prices, top.optString("OilRemark2"), now)
    }

    private fun toCache(b: Board) = JSONObject().put("t", b.fetchedAt).put("e", b.effective).put(
        "p", JSONArray().apply { b.prices.forEach { put(JSONObject().put("n", it.name).put("v", it.today)) } },
    )

    private fun parseCached(o: JSONObject): Board {
        val arr = o.getJSONArray("p")
        return Board(
            (0 until arr.length()).map { arr.getJSONObject(it).let { p -> Price(p.getString("n"), p.getDouble("v")) } },
            o.optString("e"), o.getLong("t"),
        )
    }
}
