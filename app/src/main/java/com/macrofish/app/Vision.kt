package com.macrofish.app

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Looks at screen pixels only. All zones are fractions of the screen size
 * (measured from phone screenshots of Fisch in landscape).
 */
object Vision {

    class Bars(val center: Double, val half: Double, val fishX: Double)
    class Obs(val active: Boolean, val bars: Bars?)

    private fun white(f: Frame, x: Int, y: Int): Boolean =
        minOf(f.r(x, y), f.g(x, y), f.b(x, y)) > 200

    fun observe(f: Frame): Obs {
        if (!miniActive(f)) return Obs(false, null)
        return Obs(true, bars(f))
    }

    /** The reel minigame shows a progress bar under the main bar: two parallel white lines. */
    fun miniActive(f: Frame): Boolean {
        val x0 = (0.42 * f.w).toInt()
        val x1 = (0.58 * f.w).toInt()
        val ys = (0.86 * f.h).toInt()
        val ye = (0.93 * f.h).toInt()
        val rows = BooleanArray(ye - ys)
        for (y in ys until ye) {
            var c = 0
            var n = 0
            var x = x0
            while (x < x1) {
                if (white(f, x, y)) c++
                n++
                x += 6
            }
            rows[y - ys] = c >= 0.8 * n
        }
        val gmin = (0.006 * f.h).toInt().coerceAtLeast(4)
        val gmax = (0.022 * f.h).toInt().coerceAtLeast(gmin + 2)
        for (i in rows.indices) {
            if (!rows[i]) continue
            for (g in gmin..gmax) {
                val j = i + g
                if (j < rows.size && rows[j] && !rows[i + g / 2]) return true
            }
        }
        return false
    }

    /** Finds the rod bar (light or red block) and the fish marker (thin bluish line) on the main bar. */
    fun bars(f: Frame): Bars? {
        val y0 = (0.835 * f.h).toInt()
        val dy = (0.012 * f.h).toInt().coerceAtLeast(2)
        val rows = intArrayOf(y0 - dy, y0, y0 + dy)
        val xs = (0.325 * f.w).toInt()
        val xe = (0.675 * f.w).toInt()
        val step = 3
        val n = (xe - xs) / step
        if (n <= 0) return null
        val rod = BooleanArray(n)
        for (i in 0 until n) {
            val x = xs + i * step
            var c = 0
            for (y in rows) {
                val r = f.r(x, y)
                val g = f.g(x, y)
                val b = f.b(x, y)
                val light = minOf(r, g, b) > 150
                val red = r > 80 && r > 2 * g && r > 2 * b
                if (light || red) c++
            }
            rod[i] = c >= 2
        }
        val gapTol = ((0.010 * f.w) / step).toInt().coerceAtLeast(2)
        var bestS = -1
        var bestE = -1
        var s = -1
        var lastTrue = -1
        for (i in 0 until n) {
            if (rod[i]) {
                if (s < 0) s = i
                lastTrue = i
            } else if (s >= 0 && i - lastTrue > gapTol) {
                if (bestS < 0 || lastTrue - s > bestE - bestS) {
                    bestS = s
                    bestE = lastTrue
                }
                s = -1
            }
        }
        if (s >= 0 && (bestS < 0 || lastTrue - s > bestE - bestS)) {
            bestS = s
            bestE = lastTrue
        }
        if (bestS < 0 || (bestE - bestS) * step < 0.02 * f.w) return null
        val center = xs + (bestS + bestE) / 2.0 * step
        val half = (bestE - bestS) * step / 2.0

        // fish marker: a thin bluish vertical line near the middle (default: screen center)
        var fishX = 0.5 * f.w
        val ya = (0.812 * f.h).toInt()
        val yb = (0.858 * f.h).toInt()
        val ystep = ((yb - ya) / 5).coerceAtLeast(1)
        val cols = ArrayList<Int>()
        var x = (0.38 * f.w).toInt()
        val xEnd = (0.62 * f.w).toInt()
        while (x < xEnd) {
            var c = 0
            var cnt = 0
            var y = ya
            while (y <= yb) {
                val r = f.r(x, y)
                val g = f.g(x, y)
                val b = f.b(x, y)
                if (b > r + 25 && b > g + 8 && b > 70) c++
                cnt++
                y += ystep
            }
            if (c >= cnt - 1) cols.add(x)
            x += 2
        }
        if (cols.isNotEmpty()) fishX = cols[cols.size / 2].toDouble()
        return Bars(center, half, fishX)
    }

    /** Vertical cast power bar next to the character: white fill all the way up means full power. */
    fun powerFull(f: Frame): Boolean {
        val xc = (0.5652 * f.w).toInt()
        val yBot = (0.632 * f.h).toInt()
        val yTop = (0.452 * f.h).toInt()
        var gaps = 0
        var y = yBot
        while (y >= yTop) {
            var any = false
            for (dx in -2..2) {
                if (white(f, xc + dx, y)) any = true
            }
            if (any) {
                gaps = 0
            } else {
                gaps++
                if (gaps > 3) return false
            }
            y--
        }
        return true
    }
}

/** Offline text recognition (ML Kit bundled model, no internet). */
object Ocr {
    private val rec by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private fun hit(s: String): Boolean {
        val t = s.uppercase().filter { it.isLetter() }
        return t.contains("SHAKE") || t.contains("SHAK") || t.contains("HAKE")
    }

    /** Returns the center (x, y) of the SHAKE button text in bitmap coordinates, or null. */
    fun findShake(bmp: Bitmap): FloatArray? {
        val latch = CountDownLatch(1)
        var result: Text? = null
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener {
                result = it
                latch.countDown()
            }
            .addOnFailureListener { latch.countDown() }
        if (!latch.await(3, TimeUnit.SECONDS)) return null
        val t = result ?: return null
        for (b in t.textBlocks) {
            for (l in b.lines) {
                for (e in l.elements) {
                    if (hit(e.text)) {
                        val bb = e.boundingBox ?: continue
                        return floatArrayOf(bb.exactCenterX(), bb.exactCenterY())
                    }
                }
                if (hit(l.text)) {
                    val bb = l.boundingBox ?: continue
                    return floatArrayOf(bb.exactCenterX(), bb.exactCenterY())
                }
            }
        }
        return null
    }
}
