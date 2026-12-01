package com.macrofish.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Random

/**
 * The AI macro's small neural net: 8 numbers about the minigame in, one number out = chance to HOLD in the next step.
 * It starts "pre-schooled" (copies a simple rule so it is not helpless) and then learns after every attempt from
 * its points (policy gradient: steps taken in a good attempt become more likely, in a bad one less likely).
 */
class Brain(val hid: Int) {

    class Step(val x: FloatArray, val a: Boolean, val p: Double)

    companion object {
        const val NIN = 8
        const val NEURONS_HINT = 17

        fun clamp(v: Double, a: Double, b: Double) = if (v < a) a else if (v > b) b else v

        /** Teacher rule used for the first lessons. style 0 = "new" (soft, 100 ms steps), 1 = "old" (hold / release). */
        fun teacher(x: FloatArray, style: Int): Double {
            val ev = x[0] * 4.0
            val half = Math.max(x[6].toDouble(), 0.1)
            val eff = ev - 0.5 * x[1] / half
            return if (style == 0) 0.5 + 0.5 * clamp(eff, -1.0, 1.0)
            else if (eff > 0.15) 1.0 else if (eff < -0.15) 0.0 else x[7].toDouble()
        }

        fun pretrained(hid: Int, style: Int, seed: Long = 7L): Brain {
            val b = Brain(hid)
            val r = Random(seed)
            for (i in b.w1.indices) b.w1[i] = ((r.nextDouble() - 0.5) * 0.8).toFloat()
            for (j in 0 until hid) b.w2[j] = ((r.nextDouble() - 0.5) * 0.8).toFloat()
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
                val t = teacher(x, style)
                val p = b.forward(x)
                b.grad(x, t - p, 0.08f)
            }
            return b
        }

        fun fromJson(j: JSONObject): Brain? {
            return try {
                val hid = j.getInt("hidden")
                val b = Brain(hid)
                val a1 = j.getJSONArray("w1")
                for (i in b.w1.indices) b.w1[i] = a1.getDouble(i).toFloat()
                val a2 = j.getJSONArray("b1")
                for (i in b.b1.indices) b.b1[i] = a2.getDouble(i).toFloat()
                val a3 = j.getJSONArray("w2")
                for (i in b.w2.indices) b.w2[i] = a3.getDouble(i).toFloat()
                b.b2 = j.getDouble("b2").toFloat()
                b.baseR = j.optDouble("baseR", 0.0)
                b.varR = j.optDouble("varR", 25.0)
                b.attempts = j.optLong("attempts", 0L)
                b
            } catch (_: Throwable) {
                null
            }
        }
    }

    var w1 = FloatArray(hid * NIN)
    var b1 = FloatArray(hid)
    var w2 = FloatArray(hid)
    var b2 = 0f
    var baseR = 0.0
    var varR = 25.0
    var attempts = 0L
    private val h = FloatArray(hid)

    val neurons: Int get() = hid + 1

    fun forward(x: FloatArray): Double {
        var z = b2.toDouble()
        for (j in 0 until hid) {
            var s = b1[j].toDouble()
            val o = j * NIN
            for (i in 0 until NIN) s += w1[o + i] * x[i]
            val t = Math.tanh(s)
            h[j] = t.toFloat()
            z += w2[j] * t
        }
        return 1.0 / (1.0 + Math.exp(-z))
    }

    /** One gradient-ascent step on the logit with the strength g (call forward(x) first, done here). */
    fun grad(x: FloatArray, g: Double, lr: Float) {
        forward(x)
        val gf = (g * lr).toFloat()
        for (j in 0 until hid) {
            val dh = gf * w2[j] * (1f - h[j] * h[j])
            w2[j] = (w2[j] + gf * h[j]).coerceIn(-6f, 6f)
            b1[j] = (b1[j] + dh).coerceIn(-6f, 6f)
            val o = j * NIN
            for (i in 0 until NIN) w1[o + i] = (w1[o + i] + dh * x[i]).coerceIn(-6f, 6f)
        }
        b2 = (b2 + gf).coerceIn(-6f, 6f)
    }

    /** Learn from one attempt: R = its points. Better than usual -> do the same more, worse -> less. */
    fun update(steps: List<Step>, r: Double) {
        if (steps.isEmpty()) return
        if (attempts == 0L) {
            baseR = r
        }
        val adv = clamp((r - baseR) / Math.max(4.0, Math.sqrt(varR)), -3.0, 3.0)
        varR = 0.9 * varR + 0.1 * (r - baseR) * (r - baseR)
        baseR = 0.9 * baseR + 0.1 * r
        attempts++
        val k = adv * 40.0 / steps.size
        if (Math.abs(k) < 1e-9) return
        for (s in steps) grad(s.x, ((if (s.a) 1.0 else 0.0) - s.p) * k, 0.01f)
    }

    fun toJson(): JSONObject {
        val j = JSONObject()
        j.put("hidden", hid)
        j.put("w1", JSONArray().also { a -> for (v in w1) a.put(Math.round(v * 10000f) / 10000.0) })
        j.put("b1", JSONArray().also { a -> for (v in b1) a.put(Math.round(v * 10000f) / 10000.0) })
        j.put("w2", JSONArray().also { a -> for (v in w2) a.put(Math.round(v * 10000f) / 10000.0) })
        j.put("b2", Math.round(b2 * 10000f) / 10000.0)
        j.put("baseR", baseR)
        j.put("varR", varR)
        j.put("attempts", attempts)
        return j
    }
}
