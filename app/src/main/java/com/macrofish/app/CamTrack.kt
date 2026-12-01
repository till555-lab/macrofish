package com.macrofish.app

/**
 * Camera drift watch. About 10 tiny, well visible details of the still scene (a rope, a lamp, a stone edge) are
 * remembered as small 8x8 patches. Later each patch is searched again near its old place:
 *  - nothing moved            -> all details stay where they were: camera is fine;
 *  - all details moved the same way -> the camera was turned (shift dx, dy);
 *  - details moved differently (a player ran by, an animation) -> ignored, nobody turned the camera.
 */
class CamTrack {

    class Anchor(val x: Int, val y: Int, val patch: IntArray)

    class Result(val state: Int, val dx: Int, val dy: Int, val good: Int)

    companion object {
        const val UNKNOWN = 0
        const val STILL = 1
        const val MOVED = 2
        private const val N = 8
        private const val STEP = 3
    }

    var anchors: List<Anchor> = emptyList()
        private set

    /** Where each remembered detail is found now (x, y per anchor) and whether it was found at all. */
    var curPos: FloatArray = FloatArray(0)
        private set
    var curOk: BooleanArray = BooleanArray(0)
        private set

    fun clear() {
        anchors = emptyList()
    }

    private fun patchAt(f: Frame, cx: Int, cy: Int): IntArray {
        val p = IntArray(N * N)
        var k = 0
        for (j in 0 until N) for (i in 0 until N) {
            p[k++] = f.g(cx + (i - N / 2) * STEP, cy + (j - N / 2) * STEP)
        }
        return p
    }

    /** Detail score of a patch: how much it changes inside itself (flat water / sky = low). */
    private fun detail(p: IntArray): Int {
        var s = 0
        for (j in 0 until N) for (i in 0 until N - 1) s += Math.abs(p[j * N + i] - p[j * N + i + 1])
        for (j in 0 until N - 1) for (i in 0 until N) s += Math.abs(p[j * N + i] - p[(j + 1) * N + i])
        return s
    }

    /** The scene area without buttons, hotbar, texts and our own windows. */
    private fun x0(f: Frame) = (0.24 * f.w).toInt()
    private fun x1(f: Frame) = (0.76 * f.w).toInt()
    private fun y0(f: Frame) = (0.19 * f.h).toInt()
    private fun y1(f: Frame) = (0.60 * f.h).toInt()

    fun learn(f: Frame) {
        val cols = 14
        val rows = 7
        class Cand(val x: Int, val y: Int, val sc: Int, val p: IntArray)
        val list = ArrayList<Cand>()
        for (r in 0 until rows) for (c in 0 until cols) {
            val cx = x0(f) + (x1(f) - x0(f)) * (2 * c + 1) / (2 * cols)
            val cy = y0(f) + (y1(f) - y0(f)) * (2 * r + 1) / (2 * rows)
            val p = patchAt(f, cx, cy)
            list.add(Cand(cx, cy, detail(p), p))
        }
        list.sortByDescending { it.sc }
        val minSep = (0.07 * f.w).toInt()
        val out = ArrayList<Anchor>()
        for (c in list) {
            if (c.sc < 8 * N * N / 2) break // too flat to follow
            var far = true
            for (a in out) if (Math.abs(a.x - c.x) < minSep && Math.abs(a.y - c.y) < minSep) far = false
            if (far) out.add(Anchor(c.x, c.y, c.p))
            if (out.size >= 10) break
        }
        anchors = out
    }

    private fun sad(f: Frame, a: Anchor, ox: Int, oy: Int, stopAt: Int): Int {
        var s = 0
        var k = 0
        for (j in 0 until N) for (i in 0 until N) {
            val x = a.x + ox + (i - N / 2) * STEP
            val y = a.y + oy + (j - N / 2) * STEP
            if (x < 0 || y < 0 || x >= f.w || y >= f.h) return Int.MAX_VALUE
            s += Math.abs(f.g(x, y) - a.patch[k++])
            if (s >= stopAt) return s
        }
        return s
    }

    fun track(f: Frame): Result {
        if (anchors.isEmpty()) return Result(UNKNOWN, 0, 0, 0)
        val range = ((0.065 * f.w).toInt() / 10) * 10
        val dxs = ArrayList<Int>()
        val dys = ArrayList<Int>()
        val pos = FloatArray(anchors.size * 2)
        val okm = BooleanArray(anchors.size)
        for ((ai, a) in anchors.withIndex()) {
            var best = Int.MAX_VALUE
            var bx = 0
            var by = 0
            var oy = -range
            while (oy <= range) {
                var ox = -range
                while (ox <= range) {
                    val s = sad(f, a, ox, oy, best)
                    if (s < best) {
                        best = s
                        bx = ox
                        by = oy
                    }
                    ox += 10
                }
                oy += 10
            }
            // refine around the best coarse place
            val cx = bx
            val cy = by
            var oy2 = cy - 8
            while (oy2 <= cy + 8) {
                var ox2 = cx - 8
                while (ox2 <= cx + 8) {
                    val s = sad(f, a, ox2, oy2, best)
                    if (s < best) {
                        best = s
                        bx = ox2
                        by = oy2
                    }
                    ox2 += 2
                }
                oy2 += 2
            }
            val matched = best < 14 * N * N // well matched: average difference under 14 of 255
            pos[ai * 2] = (a.x + (if (matched) bx else 0)).toFloat()
            pos[ai * 2 + 1] = (a.y + (if (matched) by else 0)).toFloat()
            okm[ai] = matched
            if (matched) {
                dxs.add(bx)
                dys.add(by)
            }
        }
        curPos = pos
        curOk = okm
        val good = dxs.size
        if (good < 4) return Result(UNKNOWN, 0, 0, good)
        val mx = dxs.sorted()[good / 2]
        val my = dys.sorted()[good / 2]
        var agree = 0
        for (i in 0 until good) if (Math.abs(dxs[i] - mx) <= 10 && Math.abs(dys[i] - my) <= 10) agree++
        if (agree * 10 < good * 6) return Result(UNKNOWN, 0, 0, good) // details move differently: not the camera
        val moved = Math.abs(mx) > 14 || Math.abs(my) > 14
        return Result(if (moved) MOVED else STILL, mx, my, good)
    }
}
