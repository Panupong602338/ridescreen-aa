// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TyreLogTest {
    private fun e(at: Long, f: Double?, r: Double?, u: String = "psi") = TyreLog.Entry(at, f, r, u)

    @Test fun steady_noWarning() {
        assertNull(TyreLog.check(listOf(e(1, 33.0, 36.0), e(2, 32.0, 36.0), e(3, 33.0, 35.0), e(4, 32.0, 35.0))))
    }

    @Test fun rearDropsTenPercent_warns() {
        val w = TyreLog.check(listOf(e(1, 33.0, 36.0), e(2, 33.0, 36.0), e(3, 33.0, 36.0), e(4, 33.0, 31.0)))
        assertNotNull(w)
        assertNull(w!!.frontDrop)
        assertEquals(36.0, w.rearUsual!!, 0.01)
        assertEquals((36.0 - 31.0) / 36.0, w.rearDrop!!, 0.001)
    }

    @Test fun needsTwoEarlierReadings() {
        assertNull(TyreLog.check(listOf(e(1, 33.0, 36.0), e(2, 20.0, 20.0))))
    }

    @Test fun otherUnitsIgnored() {
        assertNull(TyreLog.check(listOf(e(1, 2.3, 2.5, "bar"), e(2, 2.3, 2.5, "bar"), e(3, 30.0, 33.0, "psi"))))
    }

    @Test fun unitNames() {
        assertEquals("bar", TyreLog.unit("BAR"))
        assertEquals("kPa", TyreLog.unit("kpa"))
        assertEquals("psi", TyreLog.unit(null))
    }
}
