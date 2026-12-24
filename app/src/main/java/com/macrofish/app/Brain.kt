package com.macrofish.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Random

/**
 * The AI macro's small neural net: 11 numbers about the minigame in, one number out = chance to HOLD in the next step.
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
        const val NIN = 11
        const val MAXH = 512
        const val MINH = 8
        /** A trial lasts this many real attempts: one attempt is too noisy to judge a neuron. */
        const val TRIAL_LEN = 3
        var lrScale = 2.0f
        var gamma = 0.8

        fun clamp(v: Double, a: Double, b: Double) = if (v < a) a else if (v > b) b else v

        /** Sharper choice: where the net is sure it acts almost without chance, only in doubtful places it tries things. */
        fun sharpen(p: Double): Double {
            val q = clamp(p, 0.001, 0.999)
            val z = Math.log(q / (1.0 - q)) * 2.0
            // never fully sure: at least a 3 % chance of the other choice, so it keeps trying new things
            return clamp(1.0 / (1.0 + Math.exp(-z)), 0.03, 0.97)
        }

        /** Teacher rule used for the first lessons. style 0 = "new" (soft), 1 = "old" (hold / release). */
        fun teacher(x: FloatArray, style: Int): Double {
            val ev = x[0] * 4.0
            val half = Math.max(x[6].toDouble(), 0.1)
            val eff = ev - 0.5 * x[1] / half
            return if (style == 0) 0.5 + 0.5 * clamp(eff, -1.0, 1.0)
            else if (eff > 0.15) 1.0 else if (eff < -0.15) 0.0 else x[7].toDouble()
        }

        /**
         * A new brain. Since 2.2.8 the net is only a CORRECTION on top of the pulse controller (the same smooth control the
         * normal macro uses), so it starts at zero correction and learns from there; no lessons from a teacher rule any more.
         */
        fun pretrained(hid: Int, start: Int, seed: Long = 7L): Brain {
            val b = Brain(hid)
            b.zeroOutputs(seed)
            return b
        }

        fun fromJson(j: JSONObject): Brain? {
            return try {
                val a1 = j.getJSONArray("w1")
                val a2 = j.getJSONArray("b1")
                val a3 = j.getJSONArray("w2")
                val n = a2.length()
                val b = Brain(0)
                // the file may come from an older version with fewer slots / inputs: its own sizes are read from the arrays
                val oldH = Math.max(1, n)
                val oldN = if (a1.length() >= oldH && a1.length() % oldH == 0) a1.length() / oldH else NIN
                for (jn in 0 until Math.min(oldH, MAXH)) {
                    for (i in 0 until NIN) {
                        // inputs that did not exist in the older brain start at 0 (they change nothing until learned)
                        b.w1[jn * NIN + i] = if (i < oldN) a1.getDouble(jn * oldN + i).toFloat() else 0f
                    }
                }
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
                b.avgSecs = j.optDouble("avgSecs", 0.0)
                if (!j.has("resid")) {
                    // a brain of an older version learned to replace the controller (and drifted to "release"): its inputs
                    // and neurons stay, the output weights restart at zero so that it learns as a correction
                    b.zeroOutputs(13L)
                    b.recentR = 0.0
                }
                b.bestRate = j.optDouble("bestRate", 0.0)
                val hs = j.optString("hist", "")
                for (ch in hs) b.hist.add(ch == '1')
                val rb = j.optJSONArray("recentBy")
                val sb2 = j.optJSONArray("seenBy")
                for (q in 0 until 3) {
                    b.recentBy[q] = rb?.optDouble(q, b.recentR) ?: b.recentR
                    b.seenBy[q] = sb2?.optInt(q, 0) ?: 0
                }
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
    /** Fast average of how many seconds a caught fish took (for the "faster than usual" bonus). 0 = not known yet. */
    var avgSecs = 0.0
    /** Fast average of points per rod size (0 = narrow, 1 = medium, 2 = wide): a neuron trial is judged against the SAME rod size. */
    val recentBy = DoubleArray(3)
    /** The last results (true = caught), newest last, at most 20. */
    val hist = ArrayList<Boolean>()
    /** The best share of catches over 20 attempts seen so far (the champion's score). */
    var bestRate = 0.0
    fun pushResult(caught: Boolean) {
        hist.add(caught)
        while (hist.size > 20) hist.removeAt(0)
    }
    fun rate20(): Double = if (hist.size < 20) -1.0 else hist.count { it }.toDouble() / hist.size
    /** Takes all the weights of another brain (the champion) but keeps its own statistics. */
    fun copyFrom(o: Brain) {
        System.arraycopy(o.w1, 0, w1, 0, w1.size)
        System.arraycopy(o.b1, 0, b1, 0, b1.size)
        System.arraycopy(o.w2, 0, w2, 0, w2.size)
        System.arraycopy(o.act, 0, act, 0, act.size)
        b2 = o.b2
        trialKind = 0
        trialIdx = -1
        trialSrc = -1
        trialN = 0
        trialSum = 0.0
        mutIdx.clear()
        hist.clear()
    }
    val seenBy = IntArray(3)
    private val h = FloatArray(MAXH)

    /** What the last neuron trial was and how it ended (for the thoughts file). */
    var lastTrialNote = ""

    private var trialIdx = -1
    private var trialKind = 0 // 0 none, 1 neuron switched off, 2 neuron added
    private var trialBase = 0.0
    private var trialSrc = -1
    private var trialSrcW2 = 0f
    private var trialN = 0
    private var trialSum = 0.0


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
        return c
    }

    /** Neurons that really change the answer (the output weight is not close to zero), plus the bias. */
    val working: Int get() {
        var c = 0
        for (j in 0 until MAXH) if (act[j] && Math.abs(w2[j]) > 0.15f) c++
        return c + 1
    }

    /** Output weights to (almost) zero: the net then changes nothing at first. */
    fun zeroOutputs(seed: Long) {
        val r = Random(seed)
        for (j in 0 until MAXH) w2[j] = ((r.nextDouble() - 0.5) * 0.1).toFloat()
        b2 = 0f
    }

    fun forward(x: FloatArray): Double = 1.0 / (1.0 + Math.exp(-forwardZ(x)))

    /** The net's own push (a logit): positive = hold, negative = release. */
    fun forwardZ(x: FloatArray): Double {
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
        return z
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
    fun update(steps: List<Step>, r: Double, bucket: Int = 1) {
        if (steps.isEmpty()) return
        val bk = bucket.coerceIn(0, 2)
        if (seenBy[bk] == 0) recentBy[bk] = recentR
        recentBy[bk] = 0.7 * recentBy[bk] + 0.3 * r
        seenBy[bk]++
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
            grad(steps[t].x, ((if (steps[t].a) 1.0 else 0.0) - steps[t].p) * k, 0.005f * lrScale)
        }
    }

    private fun activeCount(): Int {
        var c = 0
        for (j in 0 until MAXH) if (act[j]) c++
        return c
    }

    private val inNames = arrayOf(
        "где рыба относительно удочки", "скорость удочки", "скорость рыбы", "место слева", "место справа",
        "видна ли рыба", "ширина удочки", "зажато ли сейчас", "где будет рыба через 0.3 с", "время с последнего переключения",
        "что советует импульсное управление"
    )

    /** A short human description of what a neuron looks at and what it pushes to. */
    fun describe(j: Int): String {
        var a = -1
        var b = -1
        for (i in 0 until NIN) {
            val v = Math.abs(w1[j * NIN + i])
            if (a < 0 || v > Math.abs(w1[j * NIN + a])) {
                b = a
                a = i
            } else if (b < 0 || v > Math.abs(w1[j * NIN + b])) b = i
        }
        val sb = StringBuilder("смотрит на: ")
        if (a >= 0) sb.append(inNames[a])
        if (b >= 0) sb.append(", ").append(inNames[b])
        sb.append("; ").append(if (w2[j] > 0.15f) "толкает зажать" else if (w2[j] < -0.15f) "толкает отпустить" else "почти ничего не меняет")
        sb.append(" (сила ").append(String.format(java.util.Locale.US, "%.2f", w2[j])).append(")")
        return sb.toString()
    }

    private val mutIdx = ArrayList<Int>()
    private var mutW1 = FloatArray(0)
    private var mutB1 = FloatArray(0)
    private var mutW2 = FloatArray(0)
    private var trialNew = ""

    /** The description that goes into the thoughts when a trial starts. */
    fun trialStartNote(): String = trialNew

    /** Before an attempt: sometimes try the game without one neuron, or with a new one (a trial goes on for several attempts). */
    fun beginTrial(rnd: Random) {
        if (trialKind != 0) return // the running trial goes on
        lastTrialNote = ""
        if (attempts < 3) return
        var roll = rnd.nextDouble()
        // a mutation only while it is going well: at least 3 catches in the last 5 attempts
        val last5 = hist.takeLast(5)
        if (roll >= 0.65 && last5.size >= 5 && last5.count { it } < 3) roll = rnd.nextDouble() * 0.65
        val n = activeCount()
        trialNew = ""
        if (roll >= 0.65 && n > 0) {
            // mutation: a few neurons get their weights shaken, the old ones are remembered
            mutIdx.clear()
            val cnt = Math.min(3, n)
            var guard = 0
            while (mutIdx.size < cnt && guard++ < 50) {
                val pick = rnd.nextInt(n)
                var k = 0
                for (j in 0 until MAXH) if (act[j]) {
                    if (k == pick) {
                        if (!mutIdx.contains(j)) mutIdx.add(j)
                        break
                    }
                    k++
                }
            }
            mutW1 = FloatArray(mutIdx.size * NIN)
            mutB1 = FloatArray(mutIdx.size)
            mutW2 = FloatArray(mutIdx.size)
            for ((q, j) in mutIdx.withIndex()) {
                for (i in 0 until NIN) {
                    mutW1[q * NIN + i] = w1[j * NIN + i]
                    w1[j * NIN + i] = (w1[j * NIN + i] + rnd.nextGaussian() * 0.25).toFloat().coerceIn(-6f, 6f)
                }
                mutB1[q] = b1[j]
                mutW2[q] = w2[j]
                b1[j] = (b1[j] + rnd.nextGaussian() * 0.15).toFloat().coerceIn(-6f, 6f)
                w2[j] = (w2[j] + rnd.nextGaussian() * 0.25).toFloat().coerceIn(-6f, 6f)
            }
            trialKind = 3
            trialIdx = mutIdx[0]
            trialBase = recentR
            trialN = 0
            trialSum = 0.0
            trialNew = "мутация нейронов " + mutIdx.joinToString(", ") { "№$it" }
            return
        }
        if (roll < 0.22 && n > MINH) {
            // switch off: a neuron that hardly matters is the likeliest pick, but any can be tried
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
                trialNew = "выключаю нейрон №" + trialIdx + ": " + describe(trialIdx)
                act[trialIdx] = false
                trialKind = 1
                trialBase = recentR
                trialN = 0
                trialSum = 0.0
            }
        } else if (roll < 0.65 && n < MAXH) {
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
                // a new neuron is a COPY of a working one (its output weight is shared half and half), so at the start
                // nothing changes, and a little noise lets the copy slowly turn into something new
                var src = -1
                var best = 0f
                for (q in 0 until MAXH) if (act[q] && q != j && Math.abs(w2[q]) > best) {
                    best = Math.abs(w2[q])
                    src = q
                }
                // sometimes copy a random working neuron instead of the strongest one
                if (best < 0.05f) src = -1 // nothing strong to copy yet: start the new neuron on its own
                if (src >= 0 && rnd.nextDouble() < 0.5) {
                    val pk = rnd.nextInt(n)
                    var kk = 0
                    for (q in 0 until MAXH) if (act[q]) {
                        if (kk == pk) {
                            if (Math.abs(w2[q]) > 0.2f) src = q
                            break
                        }
                        kk++
                    }
                }
                if (src >= 0) {
                    for (i in 0 until NIN) w1[j * NIN + i] = w1[src * NIN + i] + ((rnd.nextDouble() - 0.5) * 0.3).toFloat()
                    b1[j] = b1[src] + ((rnd.nextDouble() - 0.5) * 0.2).toFloat()
                    trialSrc = src
                    trialSrcW2 = w2[src]
                    w2[j] = w2[src] * 0.5f
                    w2[src] = w2[src] * 0.5f
                } else {
                    for (i in 0 until NIN) w1[j * NIN + i] = ((rnd.nextDouble() - 0.5) * 1.6).toFloat()
                    b1[j] = 0f
                    w2[j] = ((rnd.nextDouble() - 0.5) * 1.0).toFloat()
                    trialSrc = -1
                }
                act[j] = true
                trialKind = 2
                trialBase = recentR
                trialN = 0
                trialSum = 0.0
                trialNew = "новый нейрон №" + j + (if (trialSrc >= 0) " (копия №$trialSrc)" else " (с нуля)") + ": " + describe(j)
            }
        }
    }

    private fun undoMut() {
        for ((q, j) in mutIdx.withIndex()) {
            for (i in 0 until NIN) w1[j * NIN + i] = mutW1[q * NIN + i]
            b1[j] = mutB1[q]
            w2[j] = mutW2[q]
        }
        mutIdx.clear()
    }

    private fun undoAdd() {
        val j = trialIdx
        if (j >= 0) act[j] = false
        if (trialSrc >= 0) w2[trialSrc] = trialSrcW2
        trialSrc = -1
    }

    /** The attempt is over with points r: after several attempts keep the change if it was not worse, otherwise bring things back. */
    fun endTrial(r: Double, bucket: Int = 1) {
        if (trialKind == 0 || trialIdx < 0) return
        // judged against the usual points for the SAME rod size
        val bk = bucket.coerceIn(0, 2)
        val usual = if (seenBy[bk] >= 3) recentBy[bk] else recentR
        trialSum += r - usual
        trialBase = usual
        trialN++
        val j = trialIdx
        if (trialN < TRIAL_LEN) {
            lastTrialNote = (if (trialKind == 1) "нейрон №" + j + " выключен" else if (trialKind == 2) "добавлен нейрон №" + j else "мутация") +
                ", попытка " + trialN + " из " + TRIAL_LEN
            return
        }
        val mean = trialSum / trialN
        // taking a neuron away must not make it worse; adding one may cost a little noise
        val notWorse = if (trialKind == 1) mean >= -1.5 else if (trialKind == 2) mean >= -2.0 else mean >= 0.0
        val pts = " (в среднем " + (if (mean >= 0) "+" else "") + String.format(java.util.Locale.US, "%.1f", mean) +
            " к обычным очкам для такой удочки, попыток " + trialN + ")"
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
                undoAdd()
                lastTrialNote = "добавил нейрон №" + j + ", стало хуже, убрал" + pts
            } else lastTrialNote = "добавил нейрон №" + j + " (копия нейрона №" + trialSrc + "), не хуже, оставил" + pts
        } else if (trialKind == 3) {
            val names = mutIdx.joinToString(", ") { "№$it" }
            if (!notWorse) {
                undoMut()
                lastTrialNote = "мутация нейронов $names: стало хуже, вернул старые веса" + pts
            } else lastTrialNote = "мутация нейронов $names: лучше или так же, оставил новые веса" + pts
        }
        trialKind = 0
        trialIdx = -1
        trialSrc = -1
        trialN = 0
        trialSum = 0.0
        mutIdx.clear()
    }

    /** The attempt did not count (not a real minigame): a trial that has not counted anything yet is undone, a running one just waits. */
    fun cancelTrial() {
        if (trialKind == 0) return
        if (trialN > 0) return
        if (trialKind == 1 && trialIdx >= 0) act[trialIdx] = true
        if (trialKind == 2 && trialIdx >= 0) undoAdd()
        if (trialKind == 3) undoMut()
        trialKind = 0
        trialIdx = -1
        trialSrc = -1
    }

    /** Called by the engine when the AI stops for good (the trial is left in its current state, it is saved with the brain). */
    fun finishTrialNow() {
        cancelTrial()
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
        j.put("avgSecs", avgSecs)
        j.put("resid", true)
        j.put("bestRate", bestRate)
        j.put("hist", hist.joinToString("") { if (it) "1" else "0" })
        j.put("recentBy", JSONArray().also { a -> for (v in recentBy) a.put(v) })
        j.put("seenBy", JSONArray().also { a -> for (v in seenBy) a.put(v) })
        return j
    }
}
