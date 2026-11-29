// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class ThaiDatesTest {
    private val today = LocalDate.of(2026, 11, 29)

    @Test fun thaiMonthNamesAndBuddhistYears() {
        assertEquals(listOf(LocalDate.of(2026, 12, 12)), ThaiDates.datesIn("วันสิ้นอายุ 12 ธ.ค. 2569", today))
        assertEquals(listOf(LocalDate.of(2027, 3, 5)), ThaiDates.datesIn("5 มีนาคม 2570", today))
        assertEquals(listOf(LocalDate.of(2027, 1, 1)), ThaiDates.datesIn("๑ มค ๗๐", today))      // Thai digits, no dots, short year
        assertEquals(listOf(LocalDate.of(2026, 7, 31)), ThaiDates.datesIn("31 ก.ค. 69", today))
    }

    @Test fun numericDates() {
        assertEquals(listOf(LocalDate.of(2027, 1, 15)), ThaiDates.datesIn("ถึงวันที่ 15/01/2570", today))
        assertEquals(listOf(LocalDate.of(2027, 1, 15)), ThaiDates.datesIn("15-01-2027", today))
    }

    @Test fun expiry_prefersTheLabelledDate() {
        val lines = listOf("ป้ายแสดงการเสียภาษีรถ", "วันที่ชำระ 10 ธ.ค. 2568", "วันสิ้นอายุ 12 ธ.ค. 2569", "พิมพ์ 01/12/2569")
        assertEquals(LocalDate.of(2026, 12, 12), ThaiDates.expiry(lines, today))
    }

    @Test fun expiry_labelThenDateOnNextLine() {
        val lines = listOf("ระยะเวลาประกันภัย", "ตั้งแต่วันที่ 3 ม.ค. 2569", "ถึงวันที่", "3 ม.ค. 2570")
        assertEquals(LocalDate.of(2027, 1, 3), ThaiDates.expiry(lines, today))
    }

    @Test fun expiry_noLabel_latestDate() {
        assertEquals(LocalDate.of(2027, 2, 1), ThaiDates.expiry(listOf("1/2/2569", "1/2/2570"), today))
    }

    @Test fun expiry_nothing() {
        assertNull(ThaiDates.expiry(listOf("ทะเบียน 1กข 1234 กรุงเทพมหานคร"), today))
    }

    @Test fun expiry_fromOcrRows_withLostVowel() {
        // Rows as ThaiOcrCore read a rendered tax disc (Tahoma): "วันสิ้นอายุ" came out without its ุ.
        val rows = listOf("ป้ายแสดงการเสียภาษีรถ", "ทะเบียน 1กข 1234 กรุงเทพมหานคร", "วันที่ชำระ 10 ธ.ค. 2568", "วันสิ้นอาย 12 ธ.ค. 2569")
        assertEquals(LocalDate.of(2026, 12, 12), ThaiDates.expiry(rows, today))
    }
}
