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

    /** [sure] = the fish marker sticks out above/below the track (so it is not water texture). */
    class Bars(val center: Double, val half: Double, val fishX: Double, val fishSeen: Boolean, val sure: Boolean = false)
    class Obs(val active: Boolean, val bars: Bars?)

    private fun white(f: Frame, x: Int, y: Int): Boolean =
        minOf(f.r(x, y), f.g(x, y), f.b(x, y)) > 200

    fun observe(f: Frame, hint: Double = -1.0): Obs {
        if (!miniActive(f)) return Obs(false, null)
        return Obs(true, bars(f, hint))
    }

    private fun pdiff(f: Frame, x1: Int, y1: Int, x2: Int, y2: Int): Int =
        Math.abs(f.r(x1, y1) - f.r(x2, y2)) + Math.abs(f.g(x1, y1) - f.g(x2, y2)) + Math.abs(f.b(x1, y1) - f.b(x2, y2))

    /**
     * The fish marker is a thin line that sticks out above and below the track (plus a small fish icon on top).
     * Water texture inside the track does not. True if at least one of those rows differs from its surroundings.
     */
    private fun sticksOut(f: Frame, cx: Double): Boolean {
        val bgOff = (0.03 * f.w).toInt()
        val x = cx.toInt()
        if (x - bgOff < 0 || x + bgOff >= f.w) return false
        for (fy in doubleArrayOf(0.806, 0.862, 0.78)) {
            val y = (fy * f.h).toInt()
            var best = 0
            var dx = -(0.006 * f.w).toInt()
            val end = (0.006 * f.w).toInt()
            val st = (0.002 * f.w).toInt().coerceAtLeast(1)
            while (dx <= end) {
                val d = minOf(pdiff(f, x + dx, y, x - bgOff, y), pdiff(f, x + dx, y, x + bgOff, y))
                if (d > best) best = d
                dx += st
            }
            if (best > 110) return true
        }
        return false
    }

    /**
     * Is there a round button around (cx, cy)? Looks at a ring of radius ~0.084h (the SHAKE button is about 200 px
     * wide on a 1189 px tall screen): at most points of the ring the inside and the outside look different.
     */
    fun ringScore(f: Frame, cx: Float, cy: Float): Double {
        val rad = 0.084 * f.h
        val d = 0.012 * f.h
        var good = 0
        var n = 0
        for (i in 0 until 32) {
            val a = i * Math.PI * 2 / 32
            val xi = (cx + Math.cos(a) * (rad - d)).toInt()
            val yi = (cy + Math.sin(a) * (rad - d)).toInt()
            val xo = (cx + Math.cos(a) * (rad + d)).toInt()
            val yo = (cy + Math.sin(a) * (rad + d)).toInt()
            if (xi < 0 || xo < 0 || yi < 0 || yo < 0 || xi >= f.w || xo >= f.w || yi >= f.h || yo >= f.h) continue
            n++
            if (pdiff(f, xi, yi, xo, yo) > 70) good++
        }
        return if (n < 16) 0.0 else good.toDouble() / n
    }

    /**
     * The reel minigame shows a progress bar under the main bar: a thin dark band (about 8-14 px)
     * with a lighter line right above and right below it. (The frame is grey, not white.)
     */
    fun miniActive(f: Frame): Boolean = progressFrame(f) || trackStrip(f)

    /**
     * The fish marker is a thin line that sticks out above and below the track, so it can be found even when it sits
     * inside the white rod (where it is almost invisible). Looks between xa and xb; near = where the fish should be.
     */
    fun stickFish(f: Frame, xa: Double, xb: Double, near: Double): Double {
        val ya = (0.806 * f.h).toInt()
        val yb = (0.862 * f.h).toInt()
        val bg = (0.007 * f.w).toInt().coerceAtLeast(6)
        var best = -1.0
        var bestD = Double.MAX_VALUE
        var x = Math.max(xa.toInt(), bg + 1)
        val end = Math.min(xb.toInt(), f.w - bg - 2)
        while (x < end) {
            val a = minOf(pdiff(f, x, ya, x - bg, ya), pdiff(f, x, ya, x + bg, ya))
            if (a > 110) {
                val b = minOf(pdiff(f, x, yb, x - bg, yb), pdiff(f, x, yb, x + bg, yb))
                if (b > 110) {
                    val d = if (near >= 0) Math.abs(x - near) else 0.0
                    if (d < bestD) {
                        bestD = d
                        best = x.toDouble()
                    }
                }
            }
            x += 3
        }
        return best
    }

    /** How full the progress bar under the main bar is (0..1), counted from its left end; -1 if it is not readable. */
    fun progressFill(f: Frame): Double {
        val xa = (0.405 * f.w).toInt()
        val xb = (0.595 * f.w).toInt()
        val vals = ArrayList<Double>()
        for (fy in doubleArrayOf(0.889, 0.893, 0.897)) {
            val y = (fy * f.h).toInt()
            var n = 0
            var run = 0
            var broken = false
            var x = xa
            while (x < xb) {
                val m = minOf(f.r(x, y), f.g(x, y), f.b(x, y))
                n++
                if (!broken && m > 170) run++ else broken = true
                x += 6
            }
            vals.add(if (n > 0) run.toDouble() / n else -1.0)
        }
        vals.sort()
        return vals[1]
    }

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
    fun bars(f: Frame, hint: Double = -1.0): Bars? {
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

        // fish marker candidates: thin runs. One that sticks out above/below the track is the fish;
        // several thin runs and none sticking out = water texture (unsure, use the last known place).
        val cxs = ArrayList<Double>()
        val stk = ArrayList<Boolean>()
        for (r in runS.indices) {
            if (r == bar) continue
            val wpx = (runE[r] - runS[r] + 1) * step
            if (wpx > 0.025 * f.w) continue
            val cx = xs + (runS[r] + runE[r]) / 2.0 * step
            cxs.add(cx)
            stk.add(sticksOut(f, cx))
        }
        val ref = if (hint >= 0.0) hint else center
        var pick = -1
        var sure = false
        for (i in cxs.indices) {
            if (stk[i] && (pick < 0 || Math.abs(cxs[i] - ref) < Math.abs(cxs[pick] - ref))) {
                pick = i
                sure = true
            }
        }
        if (pick < 0) {
            if (cxs.size == 1) {
                pick = 0
            } else if (cxs.size > 1 && hint >= 0.0) {
                for (i in cxs.indices) {
                    if (Math.abs(cxs[i] - hint) < 0.06 * f.w && (pick < 0 || Math.abs(cxs[i] - hint) < Math.abs(cxs[pick] - hint))) pick = i
                }
            }
        }
        if (pick < 0) return Bars(center, half, center, false, false)
        return Bars(center, half, cxs[pick], true, sure)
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
        val xm = (x0 + x1) / 2
        val ym = (y0 + y1) / 2
        val q = IntArray(4)
        val qn = IntArray(4)
        var red = 0
        var n = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val r = f.r(x, y)
                val g = f.g(x, y)
                val b = f.b(x, y)
                val k = (if (x >= xm) 1 else 0) + (if (y >= ym) 2 else 0)
                qn[k]++
                if (r > 55 && r > g + 50 && r > b + 40) {
                    red++
                    q[k]++
                }
                n++
                x += 3
            }
            y += 3
        }
        if (n == 0 || red.toDouble() / n <= 0.07) return false
        // the red frame with its X reaches all four corners of the box; a single red thing (a fish, an item) does not
        var corners = 0
        for (k in 0 until 4) if (qn[k] > 0 && q[k].toDouble() / qn[k] > 0.03) corners++
        return corners >= 3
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

    /**
     * 2 = surely SHAKE, 1 = probably SHAKE (misread / a piece of the word: needs a second look), 0 = not SHAKE.
     * SHARK and other look-alike words are always thrown out.
     */
    private fun grade(s: String): Int {
        val t = s.uppercase().filter { it.isLetter() }
        if (t.length < 3 || t.length > 7) return 0
        if (t.contains("SHARK") || t == "SNAKE" || t == "STAKE" || t == "SHAPE" || t == "SHADE" ||
            t == "SHAME" || t == "SHAVE" || t == "SHALE" || t == "SHAKER" || t == "SHAKY"
        ) return 0
        if (t == "SHAKE" || (t.length <= 6 && (t.contains("SHAKE") || t.contains("HAKE")))) return 2
        if (t == "SHARE") return 1
        if (t.length == 5 && (t.substring(0, 4) == "SHAK" || t.substring(1) == "HAKE")) return 1
        if (t == "SHAK" || t == "HAK") return 1
        // only a part of the word is visible (2-3 letters covered, or the bottom half): weak, needs the round button around it
        if (t == "SHA" || t == "AKE" || t == "SHK" || t == "HAKE" || t == "SAKE" || t == "SHAE" || t == "HAE") return 1
        return 0
    }

    /**
     * Press zones (fractions of the screen, from Timofey's drawing): 0 = never (top bar, hotbar and everything below it,
     * "Touch To Open" under the bait text, the macro's own button, the "..." corner), 2 = free (most of the centre),
     * 1 = careful (under the chat, lower left corner, the bait line / strip above the hotbar, next to the cast button):
     * only used when nothing was found in the free zone.
     */
    fun zone(fx: Float, fy: Float): Int {
        if (fy < 0.10f) return 0
        if (fy > 0.848f) return 0
        if (fx < 0.06f) return 0
        if (fx > 0.93f && fy < 0.20f) return 0
        if (fx > 0.40f && fx < 0.60f && fy > 0.765f) return 0
        if (fy < 0.26f) return 1
        if (fx < 0.27f && fy < 0.32f) return 1
        if (fx < 0.30f && fy > 0.68f) return 1
        if (fy > 0.68f) return 1
        if (fx > 0.74f && fy > 0.55f) return 1
        return 2
    }

    /** Returns (x, y, grade) of the SHAKE button text in bitmap coordinates (grade 2 sure, 1 weak), or null. */
    /** Is there the "You just caught a ... at X kg!" message on the picture? */
    fun hasCaught(bmp: Bitmap): Boolean {
        val latch = CountDownLatch(1)
        var result: Text? = null
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener {
                result = it
                latch.countDown()
            }
            .addOnFailureListener { latch.countDown() }
        if (!latch.await(3, TimeUnit.SECONDS)) return false
        val t = result ?: return false
        for (b in t.textBlocks) for (l in b.lines) {
            val txt = l.text.lowercase().replace(Regex("[^a-z ]"), " ")
            // only the player's own message "You just caught ..."; the pet's "Extra! Your Beak Bill caught ..." does not count
            if (txt.contains("extra") || txt.contains("your") || txt.contains("bill")) continue
            var hasCaught = false
            var hasYou = false
            for (w in txt.split(' ')) {
                if (w.length in 5..8 && lev(w, "caught") <= 1) hasCaught = true
                if (w == "you" || w == "just" || w == "yau" || w == "yoy") hasYou = true
            }
            if (hasCaught && hasYou) return true
        }
        return false
    }

    /** What the last SHAKE search read on the screen (for the errors file when SHAKE is not found). */
    @Volatile var lastRead: String = ""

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
        run {
            val parts = ArrayList<String>()
            for (b in t.textBlocks) for (l in b.lines) {
                val bb = l.boundingBox ?: continue
                val txt = l.text.replace('\n', ' ').trim()
                if (txt.isNotEmpty() && parts.size < 14) {
                    parts.add("«" + txt.take(24) + "» (" + Math.round(100f * bb.exactCenterX() / bmp.width) + "%," + Math.round(100f * bb.exactCenterY() / bmp.height) + "%)")
                }
            }
            lastRead = if (parts.isEmpty()) "ничего" else parts.joinToString("; ")
        }
        var best: FloatArray? = null
        var bestZ = 0
        var bestG = 0
        var bestH = -1
        fun consider(g: Int, bb: android.graphics.Rect?) {
            if (g == 0 || bb == null) return
            val z = zone(bb.exactCenterX() / bmp.width, bb.exactCenterY() / bmp.height)
            if (z == 0) return
            // surer reading first; then a free-zone find beats a careful-zone find; then the bigger word
            val better = g > bestG || (g == bestG && (z > bestZ || (z == bestZ && bb.height() > bestH)))
            if (better) {
                bestZ = z
                bestG = g
                bestH = bb.height()
                best = floatArrayOf(bb.exactCenterX(), bb.exactCenterY(), g.toFloat())
            }
        }
        for (b in t.textBlocks) {
            for (l in b.lines) {
                var found = false
                for (e in l.elements) {
                    val g = grade(e.text)
                    if (g > 0) found = true
                    consider(g, e.boundingBox)
                }
                if (!found) consider(grade(l.text), l.boundingBox)
            }
        }
        return best
    }

    /** The harpoon's round PULL! button (about the middle of the screen). Returns its centre in bitmap coordinates. */
    fun findPull(bmp: Bitmap): FloatArray? {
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
        fun ok(s: String): Boolean {
            val l = s.uppercase().filter { it.isLetter() }
            return l == "PULL" || l == "PUL" || l == "PULI"
        }
        fun consider(s: String, bb: android.graphics.Rect?) {
            if (bb == null || !ok(s)) return
            val fx = bb.exactCenterX() / bmp.width
            val fy = bb.exactCenterY() / bmp.height
            if (fx < 0.20f || fx > 0.80f || fy < 0.30f || fy > 0.80f) return
            if (bb.height() > bestH) {
                bestH = bb.height()
                best = floatArrayOf(bb.exactCenterX(), bb.exactCenterY())
            }
        }
        for (b in t.textBlocks) {
            for (l in b.lines) {
                var found = false
                for (e in l.elements) {
                    if (ok(e.text)) found = true
                    consider(e.text, e.boundingBox)
                }
                if (!found) consider(l.text, l.boundingBox)
            }
        }
        return best
    }
}
