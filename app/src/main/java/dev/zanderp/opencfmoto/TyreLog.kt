// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tyre pressures per bike over time: from dash photos ([DashReader]) or typed in at the pump. A
 * reading that dropped [DROP] or more below the rider's usual pressure (the median of the earlier
 * readings in the same unit) is flagged: a slow puncture shows up before the tyre looks flat.
 */
object TyreLog {
    private const val PREFS = "tyres"
    private const val MAX = 60
    /** 10 % below the usual pressure. */
    const val DROP = 0.10

    data class Entry(val at: Long, val front: Double?, val rear: Double?, val unit: String)

    /** Which tyre is low and by how much (share of the usual pressure). */
    data class Warning(val frontDrop: Double?, val rearDrop: Double?, val frontUsual: Double?, val rearUsual: Double?)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(ctx: Context, bikeKey: String): List<Entry> = runCatching {
        val arr = JSONArray(prefs(ctx).getString("log_$bikeKey", "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Entry(
                o.getLong("at"),
                if (o.isNull("f")) null else o.getDouble("f"),
                if (o.isNull("r")) null else o.getDouble("r"),
                o.optString("u", "psi"),
            )
        }
    }.getOrDefault(emptyList())

    fun add(ctx: Context, bikeKey: String, e: Entry) {
        if (e.front == null && e.rear == null) return
        val all = (list(ctx, bikeKey) + e).sortedBy { it.at }.takeLast(MAX)
        val arr = JSONArray()
        all.forEach { x ->
            arr.put(JSONObject().put("at", x.at).put("f", x.front ?: JSONObject.NULL).put("r", x.rear ?: JSONObject.NULL).put("u", x.unit))
        }
        prefs(ctx).edit().putString("log_$bikeKey", arr.toString()).apply()
    }

    /** The newest entry checked against the up-to-5 entries before it (same unit). Null = fine or not enough data. */
    fun check(entries: List<Entry>): Warning? {
        val sorted = entries.sortedBy { it.at }
        val last = sorted.lastOrNull() ?: return null
        val before = sorted.dropLast(1).filter { it.unit.equals(last.unit, true) }.takeLast(5)
        fun usual(sel: (Entry) -> Double?): Double? = before.mapNotNull(sel).sorted().let { v ->
            if (v.size < 2) null else if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2
        }
        val uf = usual { it.front }
        val ur = usual { it.rear }
        fun drop(cur: Double?, base: Double?) = if (cur != null && base != null && base > 0) ((base - cur) / base).takeIf { it >= DROP } else null
        val df = drop(last.front, uf)
        val dr = drop(last.rear, ur)
        return if (df == null && dr == null) null else Warning(df, dr, uf, ur)
    }

    /** Unit as typed or read ("PSI", "Bar", "kpa") → "psi" / "bar" / "kPa". */
    fun unit(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "bar" -> "bar"
        "kpa" -> "kPa"
        else -> "psi"
    }
}
