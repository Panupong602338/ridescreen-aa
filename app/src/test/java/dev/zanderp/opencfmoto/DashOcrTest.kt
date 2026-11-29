// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DashOcrTest {
    @Test fun numbers() {
        assertEquals(listOf(12345.0), DashOcr.numbers("ODO 12,345 km"))
        assertEquals(listOf(2.5), DashOcr.numbers("2,5 bar"))
        assertEquals(listOf(37.44), DashOcr.numbers("37.44"))
        assertEquals(listOf(95.0, 120.0), DashOcr.numbers("95 120"))
        assertEquals(emptyList<Double>(), DashOcr.numbers("10:45"))
    }

    @Test fun dash_withLabels() {
        val r = DashOcr.parseDash(listOf("10:45", "ODO", "8,421 km", "TRIP A 123.4 km", "RANGE 182 km", "FUEL 64%", "F 33 psi", "R 36 psi"), 1L)
        assertEquals(8421.0, r.odometerKm!!, 0.01)
        assertEquals(123.4, r.tripKm!!, 0.01)
        assertEquals(182.0, r.rangeKm!!, 0.01)
        assertEquals(64.0, r.fuelPercent!!, 0.01)
        assertEquals(33.0, r.tyreFront!!, 0.01)
        assertEquals(36.0, r.tyreRear!!, 0.01)
        assertEquals("psi", r.tyreUnit)
    }

    @Test fun dash_noOdoLabel_takesBiggestKm() {
        val r = DashOcr.parseDash(listOf("56 km/h", "TRIP 12.3 km", "15230 km", "2.3 BAR 2.5 BAR"), 1L)
        assertEquals(15230.0, r.odometerKm!!, 0.01)
        assertEquals(2.3, r.tyreFront!!, 0.01)
        assertEquals(2.5, r.tyreRear!!, 0.01)
        assertEquals("bar", r.tyreUnit)
        assertNull(r.fuelPercent)
    }

    @Test fun receipt_withLabels() {
        val r = DashOcr.parseReceipt(listOf("PTT STATION", "GASOHOL 95", "PRICE 37.44 BAHT/L", "VOLUME 3.21 L", "AMOUNT 120.18 BAHT"))
        assertEquals(3.21, r.liters!!, 0.001)
        assertEquals(37.44, r.pricePerLiter!!, 0.001)
        assertEquals(120.18, r.amount!!, 0.001)
        assertEquals("PTT", r.station)
        assertEquals("GASOHOL 95", r.fuel)
    }

    @Test fun receipt_thaiLabelsUnreadable_usesLitresTimesPrice() {
        // Thai words come out as noise: only the numbers are trustworthy.
        val r = DashOcr.parseReceipt(listOf("xx~ 28/11/69 14:02", "#05", "37.44", "2.671", "100.00"))
        assertEquals(2.671, r.liters!!, 0.001)
        assertEquals(37.44, r.pricePerLiter!!, 0.001)
        assertEquals(100.0, r.amount!!, 0.001)
    }

    @Test fun receipt_amountAndPrice_givesLitres() {
        val r = DashOcr.parseReceipt(listOf("PRICE 40.00", "TOTAL 200.00"))
        assertEquals(5.0, r.liters!!, 0.001)
    }

    @Test fun receipt_thai_fromOpenThaiOcr() {
        // Rows as ThaiOcrCore read a rendered receipt (loopless font: ปริมาณ lost its ิ).
        val r = DashOcr.parseReceipt(listOf("ปตท. สาขาลาดพร้าว", "แก๊สโซฮอล์ 95", "ราคา/ลิตร 37.44", "ปรมาณ 2.671 ลิตร", "รวมเงิน 100.00 บาท"))
        assertEquals(2.671, r.liters!!, 0.001)
        assertEquals(37.44, r.pricePerLiter!!, 0.001)
        assertEquals(100.0, r.amount!!, 0.001)
        assertEquals("PTT", r.station)
        assertEquals("แก๊สโซฮอล์ 95", r.fuel)
    }
}
