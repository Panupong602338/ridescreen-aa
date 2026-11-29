// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelTankTest {
    private fun book(appKm: Double, vararg fills: Pair<Long, Double>) = Maintenance.Book(
        bikeKey = "b", odoBaseKm = null, kmSinceBase = 0.0, tasks = emptyList(),
        log = fills.map { (at, km) -> Maintenance.Entry(at, km, "fuel", null, 10.0, null) },
        appKm = appKm,
    )

    private fun dash(at: Long, pct: Double?, appKm: Double?) = DashReader.Reading(
        at, null, null, null, null, pct, null, null, null, null, "", appKm,
    )

    @Test fun noAnchor_isNull() {
        assertNull(FuelTank.estimate(15.0, 4.0, book(100.0), null))
    }

    @Test fun fromFullTank() {
        val e = FuelTank.estimate(15.0, 4.0, book(300.0, 1000L to 100.0), null)!!
        assertFalse(e.fromDash)
        assertEquals(200.0, e.kmSince, 0.001)
        assertEquals(7.0, e.liters!!, 0.001)        // 15 - 200 km × 4 L/100
        assertEquals(175.0, e.rangeKm!!, 0.001)
    }

    @Test fun newerDashPhotoWins() {
        val e = FuelTank.estimate(15.0, 4.0, book(300.0, 1000L to 100.0), dash(2000L, 50.0, 250.0))!!
        assertTrue(e.fromDash)
        assertEquals(7.5 - 2.0, e.liters!!, 0.001)  // 50 % of 15, then 50 km × 4 L/100
    }

    @Test fun olderDashPhotoIgnored() {
        val e = FuelTank.estimate(15.0, 4.0, book(300.0, 3000L to 100.0), dash(2000L, 10.0, 90.0))!!
        assertFalse(e.fromDash)
    }

    @Test fun unknownConsumption_onlyKm() {
        val e = FuelTank.estimate(15.0, null, book(160.0, 1000L to 100.0), null)!!
        assertNull(e.liters)
        assertEquals(60.0, e.kmSince, 0.001)
    }

    @Test fun neverNegative() {
        val e = FuelTank.estimate(15.0, 4.0, book(2000.0, 1000L to 0.0), null)!!
        assertEquals(0.0, e.liters!!, 0.001)
    }
}
