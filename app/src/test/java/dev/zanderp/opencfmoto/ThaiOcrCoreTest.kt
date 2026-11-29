// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Test

class ThaiOcrCoreTest {
    private val core = ThaiOcrCore({ _, _ -> error("unused") }, { _, _ -> error("unused") }, null, listOf("ก", "า", "1"))

    @Test fun canonical_saraAmAndMarkOrder() {
        assertEquals("น้ำ", ThaiOcrCore.canonical("นํ้า"))
        assertEquals("น้ำ", ThaiOcrCore.canonical("น้ํา"))
        assertEquals("แก", ThaiOcrCore.canonical("เเก"))
        assertEquals("กี่", ThaiOcrCore.canonical("ก่ี"))   // vowel before tone
    }

    @Test fun ctc_collapsesRepeatsAndBlanks() {
        // classes: 0 blank, 1 ก, 2 า, 3 "1", 4 space; frames: ก ก blank า 1 1
        val frames = listOf(1, 1, 0, 2, 3, 3)
        val p = FloatArray(frames.size * 5)
        frames.forEachIndexed { t, c -> p[t * 5 + c] = 0.9f }
        assertEquals("กา1", core.ctc(p, frames.size, 5).first)
    }

    @Test fun rows_groupLinesOnTheSameRow() {
        val lines = listOf(
            ThaiOcrCore.Line("37.44", 1f, 300, 100, 380, 130),
            ThaiOcrCore.Line("ราคา/ลิตร", 1f, 20, 102, 200, 132),
            ThaiOcrCore.Line("รวมเงิน 100.00", 1f, 20, 200, 300, 230),
        )
        assertEquals(listOf("ราคา/ลิตร 37.44", "รวมเงิน 100.00"), core.rows(lines))
    }

    @Test fun mixed_countsLatinInsideThaiWords() {
        assertEquals(0, core.mixed("PTT ปตท"))
        assertEquals(2, core.mixed("ปUตSท"))
    }
}
