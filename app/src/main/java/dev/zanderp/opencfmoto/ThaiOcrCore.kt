// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Thai + English printed-text OCR with iApp's OpenThai2.2-OCR-Text models (Apache-2.0, see
 * licenses/NOTICE-OpenThai-OCR.txt): a PP-OCRv6-tiny text detector (DB) and a Thai CTC line
 * recognizer, plus a second recognizer for loopless Thai fonts.
 *
 * A Kotlin port of the parts of iApp's Python runtime (runtime/line_engine.py) that matter for
 * phone photos of receipts: detection with DB post-processing (axis-aligned boxes instead of
 * rotated ones), the "flatten" line clean-up, greedy CTC, the loopless-font second pass, Thai
 * canonical form, and lines grouped into rows. Pure Kotlin with no Android types, so it is tested on
 * the desktop against the real models; [ThaiOcr] runs it on the phone with ONNX Runtime.
 */
class ThaiOcrCore(
    private val det: Net,
    private val rec: Net,
    private val rec2: Net?,
    dict: List<String>,
) {
    /** One network: NCHW float input → first output (data + shape). */
    fun interface Net {
        fun run(input: FloatArray, shape: LongArray): Out
    }

    class Out(val data: FloatArray, val shape: LongArray)

    /** An image as ARGB pixels, row by row. */
    class Image(val w: Int, val h: Int, val argb: IntArray)

    data class Line(val text: String, val conf: Float, val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    /** CTC classes: 0 = blank, then the dictionary, then the space PaddleOCR appends. */
    private val chars: List<String> = listOf("") + dict.filter { it.isNotEmpty() } + listOf(" ")

    // Detector settings: det.yml of the model (thresh 0.2, box_thresh 0.4, unclip 1.4), runtime limit 1280.
    private val limit = 1280.0
    private val thresh = 0.2f
    private val boxThresh = 0.4f
    private val unclip = 1.4
    private val minSize = 3
    private val recH = 48
    private val recMaxW = 3200
    /** Lines read with less confidence than this are dropped (stamps, logos, noise). */
    private val dropBelow = 0.6f

    /** Text rows top to bottom; each row's lines left to right, joined with a space. */
    fun read(img: Image): List<String> = rows(lines(img))

    fun lines(img: Image): List<Line> = detect(img).mapNotNull { b -> readBox(img, b) }

    // ---------------------------------------------------------------- detection

    private class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private fun detect(img: Image): List<Box> {
        val pad = max(8, (0.05 * min(img.w, img.h)).toInt())
        val w = img.w + 2 * pad
        val h = img.h + 2 * pad
        val s = min(limit / max(h, w), 4.0)
        val rh = max(32, (h * s / 32).roundToInt() * 32)
        val rw = max(32, (w * s / 32).roundToInt() * 32)
        // BGR, ImageNet mean/std (PaddleOCR's NormalizeImage on a BGR image), white padding.
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val plane = rh * rw
        val x = FloatArray(3 * plane)
        val fx = w.toDouble() / rw
        val fy = h.toDouble() / rh
        for (yy in 0 until rh) {
            val sy = (yy + 0.5) * fy - 0.5 - pad
            for (xx in 0 until rw) {
                val sx = (xx + 0.5) * fx - 0.5 - pad
                val p = bilinear(img, sx, sy)
                val i = yy * rw + xx
                x[i] = ((p[2] / 255f) - mean[0]) / std[0]              // B
                x[plane + i] = ((p[1] / 255f) - mean[1]) / std[1]      // G
                x[2 * plane + i] = ((p[0] / 255f) - mean[2]) / std[2]  // R
            }
        }
        val out = det.run(x, longArrayOf(1, 3, rh.toLong(), rw.toLong()))
        val ph = out.shape[out.shape.size - 2].toInt()
        val pw = out.shape[out.shape.size - 1].toInt()
        val prob = out.data
        val sxScale = w.toDouble() / pw
        val syScale = h.toDouble() / ph

        val seen = BooleanArray(ph * pw)
        val stack = IntArray(ph * pw)
        val boxes = ArrayList<Box>()
        for (start in 0 until ph * pw) {
            if (seen[start] || prob[start] <= thresh) continue
            // 8-connected component of the thresholded map.
            var top = 0
            stack[top++] = start
            seen[start] = true
            var minX = pw; var maxX = -1; var minY = ph; var maxY = -1
            while (top > 0) {
                val p = stack[--top]
                val py = p / pw
                val px = p % pw
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py
                for (dy in -1..1) for (dx in -1..1) {
                    val ny = py + dy
                    val nx = px + dx
                    if (ny < 0 || nx < 0 || ny >= ph || nx >= pw) continue
                    val q = ny * pw + nx
                    if (!seen[q] && prob[q] > thresh) { seen[q] = true; stack[top++] = q }
                }
            }
            val bw = (maxX - minX).toDouble()
            val bh = (maxY - minY).toDouble()
            if (min(bw, bh) < minSize) continue
            // Box score: mean probability inside the box.
            var sum = 0.0
            for (yy in minY..maxY) for (xx in minX..maxX) sum += prob[yy * pw + xx]
            if (sum / ((maxX - minX + 1) * (maxY - minY + 1)) < boxThresh) continue
            // DB unclip: grow by area * ratio / perimeter on every side.
            val d = bw * bh * unclip / (2 * (bw + bh)).coerceAtLeast(1.0)
            if (min(bw, bh) + 2 * d < minSize + 2) continue
            val x0 = ((minX - d) * sxScale - pad).roundToInt().coerceIn(0, img.w - 1)
            val x1 = ((maxX + d) * sxScale - pad).roundToInt().coerceIn(0, img.w - 1)
            val y0 = ((minY - d) * syScale - pad).roundToInt().coerceIn(0, img.h - 1)
            val y1 = ((maxY + d) * syScale - pad).roundToInt().coerceIn(0, img.h - 1)
            if (x1 - x0 >= 2 && y1 - y0 >= 2) boxes += Box(x0, y0, x1, y1)
        }
        return boxes
    }

    /** RGB (0..255) at a sub-pixel position; outside the image is white padding. */
    private fun bilinear(img: Image, sx: Double, sy: Double): FloatArray {
        val x0 = kotlin.math.floor(sx).toInt()
        val y0 = kotlin.math.floor(sy).toInt()
        val ax = (sx - x0).toFloat()
        val ay = (sy - y0).toFloat()
        val out = FloatArray(3)
        for (k in 0..3) {
            val xx = x0 + (k and 1)
            val yy = y0 + (k shr 1)
            val wgt = (if (k and 1 == 1) ax else 1 - ax) * (if (k shr 1 == 1) ay else 1 - ay)
            if (wgt == 0f) continue
            val c = if (xx < 0 || yy < 0 || xx >= img.w || yy >= img.h) -1 else img.argb[yy * img.w + xx]
            out[0] += wgt * ((c shr 16) and 0xFF)
            out[1] += wgt * ((c shr 8) and 0xFF)
            out[2] += wgt * (c and 0xFF)
        }
        return out
    }

    // ---------------------------------------------------------------- recognition

    private fun readBox(img: Image, b: Box): Line? {
        val cw = b.x1 - b.x0 + 1
        val ch = b.y1 - b.y0 + 1
        if (ch.toDouble() / cw >= 1.5) return null   // vertical text: not on receipts
        val first = recognize(img, b, rec)
        var best = first
        if (rec2 != null && mixed(first.first) > 0) {
            val second = recognize(img, b, rec2)
            if (mixed(second.first) < mixed(first.first)) best = second
        }
        val text = canonical(best.first)
        if (text.isBlank() || best.second < dropBelow) return null
        return Line(text, best.second, b.x0, b.y0, b.x1, b.y1)
    }

    /** One line crop → (text, mean confidence). */
    private fun recognize(img: Image, b: Box, net: Net): Pair<String, Float> {
        val cw = b.x1 - b.x0 + 1
        val ch = b.y1 - b.y0 + 1
        val rw = min(recMaxW, max(1, ceil(recH.toDouble() * cw / ch).toInt()))
        val wIn = min(recMaxW, max(16, rw))
        // Resize to the recognizer's height (bilinear), grey, then "flatten".
        val g = IntArray(recH * rw)
        val fx = cw.toDouble() / rw
        val fy = ch.toDouble() / recH
        for (yy in 0 until recH) for (xx in 0 until rw) {
            val p = bilinear(img, b.x0 + (xx + 0.5) * fx - 0.5, b.y0 + (yy + 0.5) * fy - 0.5)
            g[yy * rw + xx] = (0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2]).roundToInt().coerceIn(0, 255)
        }
        val flat = flatten(g, rw, recH)
        val plane = recH * wIn
        val x = FloatArray(3 * plane)   // 0 = mid-grey padding after normalising
        for (yy in 0 until recH) for (xx in 0 until rw) {
            val v = (flat[yy * rw + xx] / 255f - 0.5f) / 0.5f
            val i = yy * wIn + xx
            x[i] = v; x[plane + i] = v; x[2 * plane + i] = v
        }
        val out = net.run(x, longArrayOf(1, 3, recH.toLong(), wIn.toLong()))
        val t = out.shape[out.shape.size - 2].toInt()
        val c = out.shape[out.shape.size - 1].toInt()
        return ctc(out.data, t, c)
    }

    /**
     * Dark text on white from a grey line crop, any polarity: each column's background is the
     * median of the crop's top and bottom margin rows, smoothed along the line; text is whatever
     * differs from it (iApp's _flatten).
     */
    internal fun flatten(g: IntArray, w: Int, h: Int): IntArray {
        val k = max(2, h / 6)
        val bg = IntArray(w)
        val col = IntArray(2 * k)
        for (x in 0 until w) {
            for (i in 0 until k) { col[i] = g[i * w + x]; col[k + i] = g[(h - k + i) * w + x] }
            col.sort()
            bg[x] = col[col.size / 2]
        }
        val win = max(3, min(h or 1, 255))
        val r = win / 2
        val smooth = FloatArray(w)
        val window = IntArray(win)
        for (x in 0 until w) {
            for (i in 0 until win) window[i] = bg[(x - r + i).coerceIn(0, w - 1)]
            window.sort()
            smooth[x] = window[r].toFloat()
        }
        val d = FloatArray(w * h)
        val hist = IntArray(256)
        for (y in 0 until h) for (x in 0 until w) {
            val v = abs(g[y * w + x] - smooth[x])
            d[y * w + x] = v
            hist[v.toInt().coerceIn(0, 255)]++
        }
        val target = 0.98 * w * h
        var acc = 0
        var hi = 0
        while (hi < 255 && acc + hist[hi] < target) { acc += hist[hi]; hi++ }
        val top = max(hi.toFloat(), 24f)
        return IntArray(w * h) { i -> (255 - (d[i] * (255f / top)).coerceIn(0f, 255f)).toInt() }
    }

    /** Greedy CTC over [t] frames of [c] classes. */
    internal fun ctc(p: FloatArray, t: Int, c: Int): Pair<String, Float> {
        val sb = StringBuilder()
        var sum = 0f
        var n = 0
        var prev = -1
        for (i in 0 until t) {
            var best = 0
            var bv = p[i * c]
            for (j in 1 until c) { val v = p[i * c + j]; if (v > bv) { bv = v; best = j } }
            if (best != prev && best != 0) {
                sb.append(chars.getOrElse(best) { "" })
                sum += bv; n++
            }
            prev = best
        }
        return sb.toString() to (if (n > 0) sum / n else 0f)
    }

    // ---------------------------------------------------------------- text

    /** Latin letters inside words that also hold Thai letters (a loopless Thai face read as Latin look-alikes). */
    internal fun mixed(text: String): Int = text.split(' ').sumOf { tok ->
        if (tok.any { it in 'ก'..'๎' }) tok.count { it in 'a'..'z' || it in 'A'..'Z' } else 0
    }

    /** Lines grouped into rows (centres within half a line height), each row read left to right. */
    internal fun rows(lines: List<Line>): List<String> {
        if (lines.isEmpty()) return emptyList()
        val hs = lines.map { it.y1 - it.y0 }.sorted()
        val half = hs[hs.size / 2] / 2.0
        val sorted = lines.sortedBy { (it.y0 + it.y1) / 2.0 }
        val out = ArrayList<String>()
        var row = ArrayList<Line>()
        var cy = 0.0
        for (l in sorted) {
            val c = (l.y0 + l.y1) / 2.0
            if (row.isNotEmpty() && abs(c - cy) > half) {
                out += row.sortedBy { it.x0 }.joinToString(" ") { it.text }
                row = ArrayList()
            }
            if (row.isEmpty()) cy = c
            row += l
        }
        if (row.isNotEmpty()) out += row.sortedBy { it.x0 }.joinToString(" ") { it.text }
        return out
    }

    companion object {
        private val VOWELS = "ัิีึืฺุู็"
        private val TONES = "่้๊๋์๎"
        private const val NIKHAHIT = 'ํ'
        private val MARK_RUN = Regex("[$VOWELS$TONES$NIKHAHIT]{2,}")
        private val SARA_AM = Regex("([่-๋]?)ํ([่-๋]?)า")

        /** One canonical form for Thai text (iApp's thai_norm.canonical). */
        fun canonical(text: String): String {
            var s = Normalizer.normalize(text.replace(' ', ' '), Normalizer.Form.NFC)
            s = MARK_RUN.replace(s) { m ->
                m.value.toList()
                    .sortedBy { c -> if (c in VOWELS) 0 else if (c in TONES) 1 else 2 }
                    .fold(StringBuilder()) { sb, c -> if (sb.isEmpty() || sb.last() != c) sb.append(c); sb }
                    .toString()
            }
            s = SARA_AM.replace(s) { m -> m.groupValues[1] + m.groupValues[2] + "ำ" }
            s = s.replace("เเ", "แ").replace("ำำ", "ำ")
            return s.replace(Regex("[ \t]+"), " ").trim()
        }
    }
}
