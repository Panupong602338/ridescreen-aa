// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context

/**
 * Estimated fuel left in the tank. The bike sends no fuel level to the phone, so this works from
 * what the app knows:
 *  - an anchor: the last refuel (the refuel dialog asks for a full tank → tank capacity), or a newer
 *    dash photo read by [DashReader] (its fuel % × capacity);
 *  - the km the app recorded since that anchor ([Maintenance.Book.appKm]);
 *  - consumption: the rider's own figure if set, else the real one from full-to-full refuels.
 * Rides recorded without the app are missing, so a fresh dash photo re-anchors it.
 */
object FuelTank {
    private const val PREFS = "fuel_tank"

    data class Estimate(
        /** Litres at the anchor. */
        val anchorLiters: Double,
        val fromDash: Boolean,
        val anchorAt: Long,
        val kmSince: Double,
        /** L/100 km used, null when unknown (then only [kmSince] is meaningful). */
        val consumption: Double?,
        val liters: Double?,
        val percent: Double?,
        val rangeKm: Double?,
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun capacity(ctx: Context, bikeKey: String): Double? =
        prefs(ctx).getFloat("cap_$bikeKey", 0f).toDouble().takeIf { it > 0 }

    fun consumptionOverride(ctx: Context, bikeKey: String): Double? =
        prefs(ctx).getFloat("cons_$bikeKey", 0f).toDouble().takeIf { it > 0 }

    fun save(ctx: Context, bikeKey: String, capacityL: Double?, consumptionL100: Double?) {
        prefs(ctx).edit().apply {
            if (capacityL != null && capacityL > 0) putFloat("cap_$bikeKey", capacityL.toFloat()) else remove("cap_$bikeKey")
            if (consumptionL100 != null && consumptionL100 > 0) putFloat("cons_$bikeKey", consumptionL100.toFloat()) else remove("cons_$bikeKey")
        }.apply()
    }

    fun estimate(ctx: Context, book: Maintenance.Book): Estimate? {
        val cap = capacity(ctx, book.bikeKey) ?: return null
        val cons = consumptionOverride(ctx, book.bikeKey) ?: Maintenance.consumption(book)?.first
        return estimate(cap, cons, book, DashReader.lastReading(ctx, book.bikeKey))
    }

    /** Pure part, for tests. */
    internal fun estimate(capacityL: Double, consumption: Double?, book: Maintenance.Book, dash: DashReader.Reading?): Estimate? {
        val fill = book.log.filter { it.kind == "fuel" }.maxByOrNull { it.at }
        val dashPct = dash?.fuelPercent
            ?: dash?.let { d -> if (d.fuelBars != null && d.fuelBarsTotal != null && d.fuelBarsTotal > 0) 100.0 * d.fuelBars / d.fuelBarsTotal else null }
        val useDash = dash != null && dashPct != null && dash.appKm != null && (fill == null || dash.at > fill.at)
        val anchorLiters: Double
        val anchorKm: Double
        val anchorAt: Long
        if (useDash) {
            anchorLiters = capacityL * dashPct!!.coerceIn(0.0, 100.0) / 100.0
            anchorKm = dash!!.appKm!!
            anchorAt = dash.at
        } else {
            if (fill == null) return null
            anchorLiters = capacityL
            anchorKm = fill.km
            anchorAt = fill.at
        }
        val kmSince = (book.appKm - anchorKm).coerceAtLeast(0.0)
        val liters = consumption?.let { (anchorLiters - kmSince * it / 100.0).coerceIn(0.0, capacityL) }
        return Estimate(
            anchorLiters = anchorLiters,
            fromDash = useDash,
            anchorAt = anchorAt,
            kmSince = kmSince,
            consumption = consumption,
            liters = liters,
            percent = liters?.let { it / capacityL * 100.0 },
            rangeKm = if (liters != null && consumption != null && consumption > 0) liters / consumption * 100.0 else null,
        )
    }
}
