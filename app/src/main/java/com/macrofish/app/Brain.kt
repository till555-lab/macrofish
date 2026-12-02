package com.macrofish.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Random

/**
 * The AI macro's small neural net: 8 numbers about the minigame in, one number out = chance to HOLD in the next step.
 * It can start "pre-schooled" (copies a simple rule once, so it is not helpless) or from scratch, and then learns after
 * every attempt from its points (policy gradient). Its neurons are not fixed: before an attempt it may switch one
 * neuron off (or add a new one); if the attempt went not worse, the change stays, otherwise it is undone.
 */
class Brain(initHid: Int) {

    class Step(val x: FloatArray, val a: Boolean, val p: Double) {
        /** How well the following moment went (fish in the rod, no useless clicks, no mistake). */
        var r = 0.0
    }

    companion object {
        const val NIN = 8
        const val MAXH = 64
        const val MINH = 8
        var lrScale = 2.0f
        var gamma = 0.8

        fun clamp(v: Double, a: Double, b: Double) = if (v < a) a else if (v > b) b else v

        /** Sharper choice: where the net is sure it acts almost without chance, only in doubtful places it tries things. */
        fun sharpen(p: Double): Double {
            val q = clamp(p, 0.001, 0.999)
            val z = Math.log(q / (1.0 - q)) * 2.0
            return 1.0 / (1.0 + Math.exp(-z))
        }

        /** Teacher rule used for the first lessons. style 0 = "new" (soft), 1 = "old" (hold / release). */
        fun teacher(x: FloatArray, style: Int): Double {
            val ev = x[0] * 4.0
            val half = Math.max(x[6].toDouble(), 0.1)
            val eff = ev - 0.5 * x[1] / half
            return if (style == 0) 0.5 + 0.5 * clamp(eff, -1.0, 1.0)
            else if (eff > 0.15) 1.0 else if (eff < -0.15) 0.0 else x[7].toDouble()
        }

        /** start: 0 = first lessons from the "new" rule, 1 = from the "old" rule, 2 = from scratch (random). */
        fun pretrained(hid: Int, start: Int, seed: Long = 7L): Brain {
            val b = Brain(hid)
            if (start == 2) return b
            val r = Random(seed + 1)
            val x = FloatArray(NIN)
            for (it in 0 until 24000) {
                x[0] = (r.nextDouble() * 2 - 1).toFloat()
                x[1] = ((r.nextDouble() * 2 - 1) * 0.6).toFloat()
                x[2] = ((r.nextDouble() * 2 - 1) * 0.3).toFloat()
                val half = 0.15 + r.nextDouble() * 0.75
                x[6] = half.toFloat()
                val hf = half * 0.277
                val free = Math.max(0.0, 1.0 - 2 * hf)
                val l = r.nextDouble() * free
                x[3] = l.toFloat()
                x[4] = (free - l).toFloat()
                x[5] = 1f
                x[7] = if (r.nextBoolean()) 1f else 0f
                val t = teacher(x, start)
                val p = b.forward(x)
                b.grad(x, t - p, 0.08f)
            }
            return b
        }

        fun fromJson(j: JSONObject): Brain? {
            return try {
                val a1 = j.getJSONArray("w1")
                val a2 = j.getJSONArray("b1")
                val a3 = j.getJSONArray("w2")
                val n = a2.length()
                val b = Brain(0)
                for (i in 0 until Math.min(a1.length(), b.w1.size)) b.w1[i] = a1.getDouble(i).toFloat()
                for (i in 0 until Math.min(n, MAXH)) b.b1[i] = a2.getDouble(i).toFloat()
                for (i in 0 until Math.min(a3.length(), MAXH)) b.w2[i] = a3.getDouble(i).toFloat()
                b.b2 = j.getDouble("b2").toFloat()
                val act = j.optString("act", "")
                if (act.isNotEmpty()) {
                    for (i in 0 until Math.min(act.length, MAXH)) b.act[i] = act[i] == '1'
                } else {
                    val hid = j.optInt("hidden", n)
                    for (i in 0 until Math.min(hid, MAXH)) b.act[i] = true
                }
                b.baseG = j.optDouble("baseG", 0.0)
                b.recentR = j.optDouble("recentR", j.optDouble("baseR", 0.0))
                b.varG = j.optDouble("varG", 0.04)
                b.baseR = j.optDouble("baseR", 0.0)
                b.varR = j.optDouble("varR", 25.0)
                b.attempts = j.optLong("attempts", 0L)
                b.streak = j.optInt("streak", 0)
                b
            } catch (_: Throwable) {
                null
            }
        }
    }

    val w1 = FloatArray(MAXH * NIN)
    val b1 = FloatArray(MAXH)
    val w2 = FloatArray(MAXH)
    var b2 = 0f
    val act = BooleanArray(MAXH)
    var baseR = 0.0
    var varR = 25.0
    var baseG = 0.0
    /** A fast average of the latest attempts (about the last 3-4): what a neuron trial is compared with. */
    var recentR = 0.0
    var varG = 0.04
    var attempts = 0L
    /** Attempts lost in a row (the penalty grows with it). */
    var streak = 0
    private val h = FloatArray(MAXH)

    /** What the last neuron trial was and how it ended (for the thoughts file). */
    var lastTrialNote = ""

    private var trialIdx = -1
    private var trialKind = 0 // 0 none, 1 neuron switched off, 2 neuron added
    private var trialBase = 0.0

    init {
        val r = Random(11)
        val wide = 0.8f
        for (j in 0 until MAXH) {
            val on = j < initHid
            act[j] = on
            val s = if (on) wide else 0.1f
            for (i in 0 until NIN) w1[j * NIN + i] = ((r.nextDouble() - 0.5) * s).toFloat()
            w2[j] = ((r.nextDouble() - 0.5) * s).toFloat()
        }
    }

    val neurons: Int get() {
        var c = 0
        for (j in 0 until MAXH) if (act[j]) c++
        return c + 1
    }

    fun forward(x: FloatArray): Double {
        var z = b2.toDouble()
        for (j in 0 until MAXH) {
            if (!act[j]) {
                h[j] = 0f
                continue
            }
            var s = b1[j].toDouble()
            val o = j * NIN
            for (i in 0 until NIN) s += w1[o + i] * x[i]
            val t = Math.tanh(s)
            h[j] = t.toFloat()
            z += w2[j] * t
        }
        return 1.0 / (1.0 + Math.exp(-z))
    }

    /** One gradient-ascent step on the logit with the strength g (forward(x) is called here). */
    fun grad(x: FloatArray, g: Double, lr: Float) {
        forward(x)
        val gf = (g * lr).toFloat()
        for (j in 0 until MAXH) {
            if (!act[j]) continue
            val dh = gf * w2[j] * (1f - h[j] * h[j])
            w2[j] = (w2[j] + gf * h[j]).coerceIn(-6f, 6f)
            b1[j] = (b1[j] + dh).coerceIn(-6f, 6f)
            val o = j * NIN
            for (i in 0 until NIN) w1[o + i] = (w1[o + i] + dh * x[i]).coerceIn(-6f, 6f)
        }
        b2 = (b2 + gf).coerceIn(-6f, 6f)
    }

    /** Learn from one attempt: r = its points. Better than usual -> do the same more, worse -> less. */
    fun update(steps: List<Step>, r: Double) {
        if (steps.isEmpty()) return
        if (attempts == 0L) {
            baseR = r
            recentR = r
        }
        recentR = 0.7 * recentR + 0.3 * r
        varR = 0.9 * varR + 0.1 * (r - baseR) * (r - baseR)
        baseR = 0.9 * baseR + 0.1 * r
        attempts++
        // every step is judged by what followed it (about 2 s ahead), so a lost attempt still teaches:
        // the steps where the fish stayed in the rod are kept, the steps that let it escape are not.
        // The result (caught / lost) is only a small extra at the very end.
        val n = steps.size
        val g = DoubleArray(n)
        var run = clamp(r / 10.0, -2.0, 2.0) * 0.3
        for (t in n - 1 downTo 0) {
            run = steps[t].r + gamma * run
            g[t] = run
        }
        var mean = 0.0
        for (v in g) mean += v
        mean /= n
        if (attempts == 1L) baseG = mean
        baseG = 0.95 * baseG + 0.05 * mean
        var sq = 0.0
        for (v in g) sq += (v - baseG) * (v - baseG)
        varG = 0.9 * varG + 0.1 * (sq / n)
        val sd = Math.max(0.3, Math.sqrt(varG))
        for (t in 0 until n) {
            val adv = clamp((g[t] - baseG) / sd, -3.0, 3.0)
            val k = adv * 40.0 / n
            if (Math.abs(k) < 1e-9) continue
            grad(steps[t].x, ((if (steps[t].a) 1.0 else 0.0) - steps[t].p) * k, 0.01f * lrScale)
        }
    }

    private fun activeCount(): Int {
        var c = 0
        for (j in 0 until MAXH) if (act[j]) c++
        return c
    }

    /** Before an attempt: sometimes try the game without one neuron, or with a new one. */
    fun beginTrial(rnd: Random) {
        cancelTrial()
        lastTrialNote = ""
        if (attempts < 3) return
        val roll = rnd.nextDouble()
        val n = activeCount()
        if (roll < 0.40 && n > MINH) {
            val pick = rnd.nextInt(n)
            var k = 0
            for (j in 0 until MAXH) if (act[j]) {
                if (k == pick) {
                    trialIdx = j
                    break
                }
                k++
            }
            if (trialIdx >= 0) {
                act[trialIdx] = false
                trialKind = 1
                trialBase = recentR
            }
        } else if (roll < 0.80 && n < MAXH) {
            val free = MAXH - n
            val pick = rnd.nextInt(free)
            var k = 0
            for (j in 0 until MAXH) if (!act[j]) {
                if (k == pick) {
                    trialIdx = j
                    break
                }
                k++
            }
            if (trialIdx >= 0) {
                val j = trialIdx
                for (i in 0 until NIN) w1[j * NIN + i] = ((rnd.nextDouble() - 0.5) * 0.8).toFloat()
                b1[j] = 0f
                w2[j] = ((rnd.nextDouble() - 0.5) * 0.2).toFloat()
                act[j] = true
                trialKind = 2
                trialBase = recentR
            }
        }
    }

    /** The attempt is over with points r: keep the change if it was not worse, otherwise bring things back. */
    fun endTrial(r: Double) {
        if (trialKind == 0 || trialIdx < 0) return
        // taking a neuron away must not make it worse at all; adding one may cost a little noise
        val notWorse = if (trialKind == 1) r >= trialBase - 1.0 else r >= trialBase - 1.5
        val j = trialIdx
        val pts = " (очки " + Math.round(r) + ", обычно " + Math.round(trialBase) + ")"
        if (trialKind == 1) {
            if (!notWorse) {
                act[j] = true // it was needed: put it back
                lastTrialNote = "выключил нейрон №" + j + ", стало хуже, вернул" + pts
            } else {
                w2[j] = 0f
                lastTrialNote = "выключил нейрон №" + j + ", не хуже, оставил выключенным" + pts
            }
        } else if (trialKind == 2) {
            if (!notWorse) {
                act[j] = false
                lastTrialNote = "добавил нейрон №" + j + ", стало хуже, убрал" + pts
            } else lastTrialNote = "добавил нейрон №" + j + ", не хуже, оставил" + pts
        }
        trialKind = 0
        trialIdx = -1
    }

    /** The attempt did not count (not a real minigame): undo the trial. */
    fun cancelTrial() {
        if (trialKind == 1 && trialIdx >= 0) act[trialIdx] = true
        if (trialKind == 2 && trialIdx >= 0) act[trialIdx] = false
        trialKind = 0
        trialIdx = -1
    }

    fun toJson(): JSONObject {
        val j = JSONObject()
        j.put("hidden", MAXH)
        j.put("w1", JSONArray().also { a -> for (v in w1) a.put(Math.round(v * 10000f) / 10000.0) })
        j.put("b1", JSONArray().also { a -> for (v in b1) a.put(Math.round(v * 10000f) / 10000.0) })
        j.put("w2", JSONArray().also { a -> for (v in w2) a.put(Math.round(v * 10000f) / 10000.0) })
        j.put("b2", Math.round(b2 * 10000f) / 10000.0)
        val sb = StringBuilder()
        for (j2 in 0 until MAXH) sb.append(if (act[j2]) '1' else '0')
        j.put("act", sb.toString())
        j.put("baseG", baseG)
        j.put("recentR", recentR)
        j.put("varG", varG)
        j.put("baseR", baseR)
        j.put("varR", varR)
        j.put("attempts", attempts)
        j.put("streak", streak)
        return j
    }
}
