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

    /**
     * The reel minigame shows a progress bar under the main bar: a thin dark band (about 8-14 px)
     * with a lighter line right above and right below it. (The frame is grey, not white.)
     */
    fun miniActive(f: Frame): Boolean = progressFrame(f) || trackStrip(f)

    /**
     * The main bar's dark track itself: a long uniform dark strip across the middle of the screen
     * at the bar's height (still there when the progress bar below is filled with white).
     */
    private fun trackStrip(f: Frame): Boolean {
        val xa = (0.34 * f.w).toInt()
        val xb = (0.66 * f.w).toInt()
        for (fy in doubleArrayOf(0.823, 0.835, 0.847)) {
            val y = (fy * f.h).toInt()
            var d = 0
            var n = 0
            var x = xa
            while (x < xb) {
                if (maxOf(f.r(x, y), f.g(x, y), f.b(x, y)) < 80) d++
                n++
                x += 4
            }
            if (d < 0.3 * n) return false
        }
        return true
    }

    private fun progressFrame(f: Frame): Boolean {
        val xa = (0.43 * f.w).toInt()
        val xb = (0.57 * f.w).toInt()
        val step = 6
        val cnt = ((xb - xa) / step).coerceAtLeast(1)
        val ys = (0.86 * f.h).toInt()
        val ye = (0.93 * f.h).toInt()
        val dark = BooleanArray(ye - ys)
        for (y in ys until ye) {
            var c = 0
            var x = xa
            while (x < xb) {
                if (maxOf(f.r(x, y), f.g(x, y), f.b(x, y)) < 80) c++
                x += step
            }
            dark[y - ys] = c >= 0.7 * cnt
        }
        val tMin = (0.006 * f.h).toInt().coerceAtLeast(4)
        val tMax = (0.016 * f.h).toInt().coerceAtLeast(tMin + 2)
        var i = 0
        while (i < dark.size) {
            if (!dark[i]) {
                i++
                continue
            }
            var j = i
            while (j + 1 < dark.size && dark[j + 1]) j++
            val t = j - i + 1
            if (t in tMin..tMax) {
                var up = false
                var down = false
                for (k in 1..4) {
                    if (!up && lightRow(f, xa, xb, step, cnt, ys + i - k)) up = true
                    if (!down && lightRow(f, xa, xb, step, cnt, ys + j + k)) down = true
                }
                if (up && down) return true
            }
            i = j + 1
        }
        return false
    }

    private fun lightRow(f: Frame, xa: Int, xb: Int, step: Int, cnt: Int, y: Int): Boolean {
        if (y < 0 || y >= f.h) return false
        var c = 0
        var x = xa
        while (x < xb) {
            if (maxOf(f.r(x, y), f.g(x, y), f.b(x, y)) > 100) c++
            x += step
        }
        return c >= 0.7 * cnt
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
        val gapTol = ((0.004 * f.w) / step).toInt().coerceAtLeast(1)
        val runS = ArrayList<Int>()
        val runE = ArrayList<Int>()

        // marks samples that differ from the track colour (br, bg, bbl) and builds runs of them
        fun scan(r0: Int, g0: Int, b0: Int): BooleanArray {
            val diff = BooleanArray(n)
            for (i in 0 until n) {
                var c = 0
                for (k in 0 until 3) {
                    val j = i * 3 + k
                    // brightness difference plus a double-weighted colour difference (dark maroon bars!)
                    val d = Math.abs(rr[j] - r0) + Math.abs(gg[j] - g0) + Math.abs(bb[j] - b0) +
                        2 * (Math.abs((rr[j] - gg[j]) - (r0 - g0)) + Math.abs((bb[j] - gg[j]) - (b0 - g0)))
                    if (d > 100) c++
                }
                diff[i] = c >= 2
            }
            runS.clear()
            runE.clear()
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
            return diff
        }

        val first = scan(br, bg, bbl)
        // second pass: the track itself is a bit uneven, so re-measure its colour from everything
        // that was NOT marked (with a margin around the marked parts) and scan again
        var sr = 0L
        var sg = 0L
        var sb = 0L
        var cc = 0L
        for (i in 0 until n) {
            var near = false
            for (d in -3..3) {
                val k = i + d
                if (k in 0 until n && first[k]) {
                    near = true
                    break
                }
            }
            if (near) continue
            for (k in 0 until 3) {
                val j = i * 3 + k
                sr += rr[j]
                sg += gg[j]
                sb += bb[j]
                cc++
            }
        }
        if (cc > 20) scan((sr / cc).toInt(), (sg / cc).toInt(), (sb / cc).toInt())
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
        val seen = fishX >= 0.0
        return Bars(center, half, if (seen) fishX else center, seen)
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

    /** Places where a SHAKE word is NOT the button: top bar, chat, hotbar. */
    private fun allowed(fx: Float, fy: Float): Boolean {
        if (fy < 0.10f) return false
        if (fx < 0.27f && fy < 0.22f) return false
        if (fy > 0.86f) return false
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
