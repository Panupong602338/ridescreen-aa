// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RideScreen AA TH (fork of RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * Thai receipt OCR on the phone: iApp's OpenThai2.2-OCR-Text models (assets/openthai/, Apache-2.0)
 * run by ONNX Runtime through [ThaiOcrCore]. Offline and free. Blocking: call it off the main thread.
 */
object ThaiOcr {
    private const val DIR = "openthai"
    /** Longest photo side handed to the detector (it works at 1280; more only costs memory). */
    private const val MAX_SIDE = 1600

    @Volatile private var core: ThaiOcrCore? = null

    private fun core(ctx: Context): ThaiOcrCore {
        core?.let { return it }
        synchronized(this) {
            core?.let { return it }
            val app = ctx.applicationContext
            val env = OrtEnvironment.getEnvironment()
            fun net(name: String): ThaiOcrCore.Net {
                val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
                val session = env.createSession(app.assets.open("$DIR/$name").use { it.readBytes() }, opts)
                val input = session.inputNames.first()
                return ThaiOcrCore.Net { x, shape ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(x), shape).use { t ->
                        session.run(mapOf(input to t)).use { r ->
                            val o = r.get(0) as OnnxTensor
                            val fb = o.floatBuffer
                            val arr = FloatArray(fb.remaining())
                            fb.get(arr)
                            ThaiOcrCore.Out(arr, o.info.shape)
                        }
                    }
                }
            }
            val dict = app.assets.open("$DIR/rec_dict.txt").use { it.readBytes().toString(Charsets.UTF_8) }.split("\n")
            return ThaiOcrCore(net("det.onnx"), net("rec.onnx"), net("rec2.onnx"), dict).also { core = it }
        }
    }

    /** Text rows of the photo, top to bottom. */
    fun read(ctx: Context, uri: Uri): List<String> {
        // ImageDecoder applies the camera's EXIF rotation; scale down to MAX_SIDE while decoding.
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { dec, info, _ ->
            val big = max(info.size.width, info.size.height)
            if (big > MAX_SIDE) {
                val f = MAX_SIDE.toFloat() / big
                dec.setTargetSize((info.size.width * f).toInt(), (info.size.height * f).toInt())
            }
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val img = ThaiOcrCore.Image(bmp.width, bmp.height, px)
        if (bmp.config != Bitmap.Config.HARDWARE) bmp.recycle()
        val t0 = System.currentTimeMillis()
        val rows = core(ctx).read(img)
        LogBus.log("[THAI-OCR] ${rows.size} rows in ${System.currentTimeMillis() - t0} ms")
        return rows
    }
}
