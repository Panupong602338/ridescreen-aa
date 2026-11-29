// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import java.time.LocalDate

/**
 * Dates on Thai documents read by OCR: the round tax disc (ป้ายภาษี), the compulsory insurance
 * (พ.ร.บ.) policy, an insurance card. Thai or Arabic digits, Thai month names or abbreviations
 * (with or without the dots), numeric d/m/y, Buddhist-era years (2569 → 2026; short "69" too).
 * Pure: see ThaiDatesTest.
 */
object ThaiDates {
    private val MONTHS: List<Pair<Regex, Int>> = listOf(
        "มกราคม|ม\\.?\\s?ค\\.?|JAN(UARY)?" to 1,
        "กุมภาพันธ์|ก\\.?\\s?พ\\.?|FEB(RUARY)?" to 2,
        "มีนาคม|มี\\.?\\s?ค\\.?|MAR(CH)?" to 3,
        "เมษายน|เม\\.?\\s?ย\\.?|APR(IL)?" to 4,
        "พฤษภาคม|พ\\.?\\s?ค\\.?|MAY" to 5,
        "มิถุนายน|มิ\\.?\\s?ย\\.?|JUN(E)?" to 6,
        "กรกฎาคม|ก\\.?\\s?ค\\.?|JUL(Y)?" to 7,
        "สิงหาคม|ส\\.?\\s?ค\\.?|AUG(UST)?" to 8,
        "กันยายน|ก\\.?\\s?ย\\.?|SEP(T|TEMBER)?" to 9,
        "ตุลาคม|ต\\.?\\s?ค\\.?|OCT(OBER)?" to 10,
        "พฤศจิกายน|พ\\.?\\s?ย\\.?|NOV(EMBER)?" to 11,
        "ธันวาคม|ธ\\.?\\s?ค\\.?|DEC(EMBER)?" to 12,
    ).map { (rx, m) -> Regex(rx) to m }

    /** Words that mark the expiry date on the document. */
    // Word stems: OCR often drops a below-vowel (สิ้นอายุ → สิ้นอาย).
    private val EXPIRY_KEYS = listOf("สิ้นอาย", "สิ้นสุด", "หมดอาย", "ครบกำหนด", "ถึงวันที่", "ถึง", "EXPIR", "VALID", "UNTIL")

    private val NUMERIC = Regex("""(\d{1,2})\s*[/.\-]\s*(\d{1,2})\s*[/.\-]\s*(\d{2,4})""")

    /** Thai digits → Arabic. */
    fun arabic(s: String) = buildString { for (c in s) append(if (c in '๐'..'๙') '0' + (c - '๐') else c) }

    /** A year as written → Christian era, or null when it can't be a plausible document year. */
    internal fun year(raw: Int, today: LocalDate): Int? {
        val y = when {
            raw >= 2400 -> raw - 543
            raw >= 1900 -> raw
            raw < 100 -> {
                // Short years on Thai documents are Buddhist era ("69" = 2569); fall back to "20yy".
                val be = 2500 + raw - 543
                if (kotlin.math.abs(be - today.year) <= 20) be else 2000 + raw
            }
            else -> return null
        }
        return y.takeIf { kotlin.math.abs(it - today.year) <= 30 }
    }

    /** Every date in one line of text, in order. */
    fun datesIn(line: String, today: LocalDate = LocalDate.now()): List<LocalDate> {
        val s = arabic(line).uppercase()
        val out = ArrayList<Pair<Int, LocalDate>>()
        for (m in NUMERIC.findAll(s)) {
            val d = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val y = year(m.groupValues[3].toInt(), today) ?: continue
            runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let { out += m.range.first to it }
        }
        for ((rx, mo) in MONTHS) {
            val full = Regex("""(\d{1,2})\s*(?:${rx.pattern})\s*(\d{2,4})""")
            for (m in full.findAll(s)) {
                val d = m.groupValues[1].toInt()
                val y = year(m.groupValues.last().toInt(), today) ?: continue
                runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let { out += m.range.first to it }
            }
        }
        return out.sortedBy { it.first }.map { it.second }.distinct()
    }

    /**
     * The expiry date on a tax disc or policy: a date on a line with an expiry word (or the line after
     * it), else the latest date shown. Only dates from 2 years ago to 3 years ahead count.
     */
    fun expiry(lines: List<String>, today: LocalDate = LocalDate.now()): LocalDate? {
        fun ok(d: LocalDate) = d.isAfter(today.minusYears(2)) && d.isBefore(today.plusYears(3))
        val up = lines.map { arabic(it).uppercase() }
        for (i in lines.indices) {
            if (EXPIRY_KEYS.none { up[i].contains(it) }) continue
            val here = datesIn(lines[i], today).filter(::ok)
            if (here.isNotEmpty()) return here.last()
            lines.getOrNull(i + 1)?.let { n -> datesIn(n, today).filter(::ok).firstOrNull()?.let { return it } }
        }
        return lines.flatMap { datesIn(it, today) }.filter(::ok).maxOrNull()
    }
}
