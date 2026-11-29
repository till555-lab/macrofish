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

    class Bars(val center: Double, val half: Double, val fishX: Double, val fishSeen: Boolean)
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

    /**
     * Finds the rod bar and the fish marker on the dark track, whatever colour they are:
     * anything that differs from the track's own colour counts. A wide run = rod bar,
     * a thin run = fish marker.
     */
    fun bars(f: Frame): Bars? {
        val y0 = (0.835 * f.h).toInt()
        val dy = (0.012 * f.h).toInt().coerceAtLeast(2)
        val rows = intArrayOf(y0 - dy, y0, y0 + dy)
        val xs = (0.325 * f.w).toInt()
        val xe = (0.675 * f.w).toInt()
        val step = 3
        val n = (xe - xs) / step
        if (n <= 10) return null
        val m = n * 3
        val rr = IntArray(m)
        val gg = IntArray(m)
        val bb = IntArray(m)
        val lum = IntArray(m)
        for (i in 0 until n) {
            val x = xs + i * step
            for (k in 0 until 3) {
                val y = rows[k]
                val j = i * 3 + k
                rr[j] = f.r(x, y)
                gg[j] = f.g(x, y)
                bb[j] = f.b(x, y)
                lum[j] = rr[j] + gg[j] + bb[j]
            }
        }
        // base colour of the track = average of the darkest quarter of the samples
        val order = (0 until m).sortedBy { lum[it] }
        val q = (m / 4).coerceAtLeast(1)
        var br = 0
        var bg = 0
        var bbl = 0
        for (t in 0 until q) {
            br += rr[order[t]]
            bg += gg[order[t]]
            bbl += bb[order[t]]
        }
        br /= q
        bg /= q
        bbl /= q
        val diff = BooleanArray(n)
        for (i in 0 until n) {
            var c = 0
            for (k in 0 until 3) {
                val j = i * 3 + k
                val d = Math.abs(rr[j] - br) + Math.abs(gg[j] - bg) + Math.abs(bb[j] - bbl)
                if (d > 70) c++
            }
            diff[i] = c >= 2
        }
        // runs of "different" samples (small gaps allowed)
        val gapTol = ((0.004 * f.w) / step).toInt().coerceAtLeast(1)
        val runS = ArrayList<Int>()
        val runE = ArrayList<Int>()
        var s = -1
        var last = -1
        for (i in 0 until n) {
            if (diff[i]) {
                if (s < 0) s = i
                last = i
            } else if (s >= 0 && i - last > gapTol) {
                runS.add(s)
                runE.add(last)
                s = -1
            }
        }
        if (s >= 0) {
            runS.add(s)
            runE.add(last)
        }
        if (runS.isEmpty()) return null
        var bar = -1
        for (r in runS.indices) {
            if (bar < 0 || runE[r] - runS[r] > runE[bar] - runS[bar]) bar = r
        }
        val barPx = (runE[bar] - runS[bar] + 1) * step
        if (barPx < 0.03 * f.w || runE[bar] - runS[bar] + 1 > 0.85 * n) return null
        val center = xs + (runS[bar] + runE[bar]) / 2.0 * step
        val half = barPx / 2.0

        // fish marker: a thin run next to the bar (nearest one to the bar)
        var fishX = -1.0
        var bestD = Double.MAX_VALUE
        for (r in runS.indices) {
            if (r == bar) continue
            val wpx = (runE[r] - runS[r] + 1) * step
            if (wpx > 0.025 * f.w) continue
            val cx = xs + (runS[r] + runE[r]) / 2.0 * step
            val d = Math.abs(cx - center)
            if (d < bestD) {
                bestD = d
                fishX = cx
            }
        }
        var seen = fishX >= 0.0
        if (!seen) {
            val bl = bluishFish(f)
            if (bl != null) {
                fishX = bl
                seen = true
            }
        }
        return Bars(center, half, if (seen) fishX else center, seen)
    }

    /** Fallback: a thin bluish vertical line (the fish marker), if any. */
    private fun bluishFish(f: Frame): Double? {
        val ya = (0.812 * f.h).toInt()
        val yb = (0.858 * f.h).toInt()
        val ystep = ((yb - ya) / 5).coerceAtLeast(1)
        val cols = ArrayList<Int>()
        var x = (0.33 * f.w).toInt()
        val xEnd = (0.67 * f.w).toInt()
        while (x < xEnd) {
            var c = 0
            var cnt = 0
            var y = ya
            while (y <= yb) {
                val r = f.r(x, y)
                val g = f.g(x, y)
                val b = f.b(x, y)
                if (b >= r + 15 && b >= g + 5 && b > 60) c++
                cnt++
                y += ystep
            }
            if (c >= cnt - 1) cols.add(x)
            x += 2
        }
        if (cols.isEmpty() || cols.size > 0.03 * f.w / 2) return null
        return cols[cols.size / 2].toDouble()
    }

    /**
     * The inventory window has a red-bordered square with a red X at the top right
     * (centre ~ 0.796w, 0.301h). Many strong red pixels there = the inventory is open.
     */
    fun inventoryOpen(f: Frame): Boolean {
        val x0 = (0.772 * f.w).toInt()
        val x1 = (0.820 * f.w).toInt()
        val y0 = (0.262 * f.h).toInt()
        val y1 = (0.342 * f.h).toInt()
        var red = 0
        var n = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val r = f.r(x, y)
                val g = f.g(x, y)
                val b = f.b(x, y)
                if (r > 55 && r > g + 50 && r > b + 40) red++
                n++
                x += 3
            }
            y += 3
        }
        return n > 0 && red.toDouble() / n > 0.07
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

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.length]
    }

    /** SHAKE, also when OCR reads it a bit wrong (SHARE, SHAKF, SHAK...). */
    private fun hit(s: String): Boolean {
        val t = s.uppercase().filter { it.isLetter() }
        if (t.length < 4 || t.length > 7) return false
        return t.contains("SHAKE") || t.contains("SHAK") || t.contains("HAKE") || lev(t, "SHAKE") <= 1
    }

    /** Places where a SHAKE word is NOT the button: top bar, chat, hotbar, cast button. */
    private fun allowed(fx: Float, fy: Float): Boolean {
        if (fy < 0.10f) return false
        if (fx < 0.27f && fy < 0.22f) return false
        if (fy > 0.86f) return false
        if (Math.abs(fx - 0.811f) < 0.05f && Math.abs(fy - 0.698f) < 0.10f) return false
        return true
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
        var best: FloatArray? = null
        var bestH = -1
        for (b in t.textBlocks) {
            for (l in b.lines) {
                var found = false
                for (e in l.elements) {
                    if (hit(e.text)) {
                        val bb = e.boundingBox ?: continue
                        if (!allowed(bb.exactCenterX() / bmp.width, bb.exactCenterY() / bmp.height)) continue
                        found = true
                        if (bb.height() > bestH) {
                            bestH = bb.height()
                            best = floatArrayOf(bb.exactCenterX(), bb.exactCenterY())
                        }
                    }
                }
                if (!found && hit(l.text)) {
                    val bb = l.boundingBox ?: continue
                    if (!allowed(bb.exactCenterX() / bmp.width, bb.exactCenterY() / bmp.height)) continue
                    if (bb.height() > bestH) {
                        bestH = bb.height()
                        best = floatArrayOf(bb.exactCenterX(), bb.exactCenterY())
                    }
                }
            }
        }
        return best
    }
}
