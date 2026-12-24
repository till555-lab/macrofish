package com.macrofish.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Random

/** AI-macro files (2.1: only the file / manager side, no learning yet). One .json per macro in filesDir/macros. */
object Macros {

    class Info(
        val id: String,
        val name: String,
        val learnSec: Long,
        val neurons: Long,
        val learning: Boolean,
        val bytes: Long,
        val caught: Long = 0L,
        val lost: Long = 0L,
        val purpose: Long = 0L,
        val workMs: Long = 0L,
        val style: Int = 0,
        val attempts: Long = 0L,
        val bigOk: Boolean = false,
        val tokens: Long = 0L,
        val working: Long = 0L
    )

    fun dir(ctx: Context): File = File(ctx.filesDir, "macros").also { it.mkdirs() }

    fun file(ctx: Context, id: String): File = File(dir(ctx), "$id.json")

    /** Writes through a temporary file and renames it, so nobody can ever read a half-written macro file. */
    @Synchronized
    fun atomicWrite(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun champFile(ctx: Context, id: String): File = File(dir(ctx), "$id.champ")

    /** The best brain so far (by catches in the last 20 attempts). */
    fun saveChampion(ctx: Context, id: String, b: Brain) {
        try {
            atomicWrite(champFile(ctx, id), b.toJson().toString())
        } catch (_: Throwable) {
        }
    }

    fun loadChampion(ctx: Context, id: String): Brain? {
        return try {
            val f = champFile(ctx, id)
            if (!f.exists()) null else Brain.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        } catch (_: Throwable) {
            null
        }
    }

    private fun newId(ctx: Context): String {
        val r = Random()
        while (true) {
            val id = "m" + java.lang.Long.toString(System.currentTimeMillis(), 36) + r.nextInt(1296).toString(36)
            if (!file(ctx, id).exists()) return id
        }
    }

    private fun parse(id: String, f: File): Info? {
        return try {
            val j = JSONObject(f.readText(Charsets.UTF_8))
            val c = j.optJSONObject("counters")
            val wm = j.optLong("workMs", j.optLong("learnSec", 0L) * 1000L)
            Info(
                id, j.optString("name", id), wm / 1000L, j.optLong("neurons", 0L),
                j.optBoolean("learning", true), f.length(),
                c?.optLong("caught", 0L) ?: 0L, c?.optLong("lost", 0L) ?: 0L,
                c?.optLong("lostOnPurpose", 0L) ?: 0L, wm, j.optInt("style", 0),
                j.optJSONObject("brain")?.optLong("attempts", 0L) ?: 0L, j.optBoolean("bigOk", false), j.optLong("tokens", 0L),
                j.optLong("working", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun list(ctx: Context): List<Info> {
        val out = ArrayList<Info>()
        val fs = dir(ctx).listFiles() ?: return out
        for (f in fs.sortedBy { it.lastModified() }) {
            if (!f.name.endsWith(".json")) continue
            parse(f.name.removeSuffix(".json"), f)?.let { out.add(it) }
        }
        return out
    }

    fun get(ctx: Context, id: String): Info? {
        val f = file(ctx, id)
        return if (f.exists()) parse(id, f) else null
    }

    private fun uniqueName(ctx: Context, want: String): String {
        val names = list(ctx).map { it.name.lowercase() }.toSet()
        var n = want.trim().ifEmpty { "Макро" }.take(24)
        if (n.lowercase() !in names) return n
        val base = n
        var i = 2
        while (true) {
            n = "$base ($i)"
            if (n.lowercase() !in names) return n
            i++
        }
    }

    private fun blank(name: String): JSONObject = JSONObject().apply {
        put("v", 1)
        put("name", name)
        put("learnSec", 0)
        put("neurons", 0)
        put("learning", true)
        put("params", JSONObject())
        put("counters", JSONObject().apply {
            put("caught", 0); put("lost", 0); put("lostOnPurpose", 0); put("casts", 0)
        })
        put("created", System.currentTimeMillis())
    }

    /** style: 0 = "new" presses (100 ms steps), 1 = "old" (hold / release). The brain starts pre-schooled for it. */
    fun create(ctx: Context, name: String, style: Int = 0, start: Int = style): Info? {
        val id = newId(ctx)
        val n = uniqueName(ctx, name)
        val j = blank(n)
        j.put("style", style)
        val b = Brain.pretrained(16, start)
        j.put("brain", b.toJson())
        j.put("neurons", b.neurons)
        j.put("working", b.working)
        atomicWrite(file(ctx, id), j.toString())
        return get(ctx, id)
    }

    fun setStyle(ctx: Context, id: String, style: Int) {
        val f = file(ctx, id)
        if (!f.exists()) return
        val j = JSONObject(f.readText(Charsets.UTF_8))
        j.put("style", style)
        atomicWrite(f, j.toString())
    }

    /** The macro's brain; macros made without one (2.1) get a pre-schooled brain now. */
    fun loadBrain(ctx: Context, id: String): Brain? {
        return try {
            val f = file(ctx, id)
            val j = JSONObject(f.readText(Charsets.UTF_8))
            val bj = j.optJSONObject("brain")
            val b = (if (bj != null) Brain.fromJson(bj) else null) ?: Brain.pretrained(16, j.optInt("style", 0)).also {
                j.put("brain", it.toJson())
                j.put("neurons", it.neurons)
                j.put("working", it.working)
                atomicWrite(f, j.toString())
            }
            b
        } catch (_: Throwable) {
            null
        }
    }

    fun saveBrain(ctx: Context, id: String, b: Brain) {
        try {
            val f = file(ctx, id)
            if (!f.exists()) return
            val j = JSONObject(f.readText(Charsets.UTF_8))
            j.put("brain", b.toJson())
            j.put("neurons", b.neurons)
            j.put("working", b.working)
            atomicWrite(f, j.toString())
        } catch (_: Throwable) {
        }
    }

    /** Full duplicate under a new name (all data is kept). */
    fun copy(ctx: Context, srcId: String, name: String): Info? {
        val src = file(ctx, srcId)
        if (!src.exists()) return null
        val j = JSONObject(src.readText(Charsets.UTF_8))
        j.put("name", uniqueName(ctx, name))
        j.put("created", System.currentTimeMillis())
        val id = newId(ctx)
        atomicWrite(file(ctx, id), j.toString())
        return get(ctx, id)
    }

    /** Thoughts: the freshest 40 lines stay in full, older ones are folded into short summaries (10 attempts each). */
    private fun compactInfo(f: File) {
        val lines = f.readLines(Charsets.UTF_8)
        if (lines.size <= 70) return
        val old = lines.dropLast(40)
        val keep = lines.takeLast(40)
        val sums = ArrayList<String>(old.filter { it.startsWith("[сводка") })
        val plain = old.filter { !it.startsWith("[сводка") }
        val tokRe = Regex("токены (-?\\d+)")
        var i = 0
        while (i < plain.size) {
            val chunk = plain.subList(i, Math.min(i + 10, plain.size))
            var c = 0
            var tk = 0L
            for (l in chunk) {
                if (l.contains(": поймал,")) c++
                tokRe.find(l)?.let { tk += it.groupValues[1].toLong() }
            }
            sums.add("[сводка] " + chunk.size + " попыток: поймал " + c + ", средние токены " + (tk / chunk.size))
            i += 10
        }
        val outLines = ArrayList<String>(sums.takeLast(12))
        outLines.addAll(keep)
        f.writeText(outLines.joinToString("\n") + "\n", Charsets.UTF_8)
    }

    /** Compares the latest 5 attempts with the 5 before them (needs 10 lines in the attempts file). */
    fun progressLine(ctx: Context, id: String): String? {
        val f = noteFile(ctx, id, "attempts")
        if (!f.exists()) return null
        val rows = try {
            f.readLines(Charsets.UTF_8).takeLast(10).map { it.split(";") }.filter { it.size >= 5 }
        } catch (_: Throwable) {
            return null
        }
        if (rows.size < 10) return null
        fun avg(list: List<List<String>>, i: Int) = list.mapNotNull { it[i].toDoubleOrNull() }.average()
        val old = rows.take(5)
        val new = rows.takeLast(5)
        fun caught(list: List<List<String>>) = list.count { it[1] == "поймал" }
        return "Прогресс (попытки " + rows[5][0] + "–" + rows[9][0] + " против " + rows[0][0] + "–" + rows[4][0] + "): время " +
            String.format(java.util.Locale.US, "%.1f→%.1f", avg(old, 3), avg(new, 3)) + " с, токены " +
            String.format(java.util.Locale.US, "%.0f→%.0f", avg(old, 2), avg(new, 2)) + ", пойманных " + caught(old) + "→" + caught(new) + " из 5"
    }

    /** A readable text about the brain file. */
    fun brainText(ctx: Context, id: String): String {
        return try {
            val j = JSONObject(file(ctx, id).readText(Charsets.UTF_8))
            val b = Brain.fromJson(j.getJSONObject("brain")) ?: return "(мозг не прочитан)"
            val sb = StringBuilder()
            sb.append("Нейронов включено: ").append(b.neurons).append(" из ").append(Brain.MAXH).append(" слотов (свободно ")
                .append(Brain.MAXH - b.neurons).append(")\nПопыток обучения: ").append(b.attempts)
                .append("\nПроигрышей подряд сейчас: ").append(b.streak)
                .append("\nСредние очки за попытку: ").append(Math.round(b.baseR))
                .append("\nСредние очки по удочкам (узкая / средняя / широкая): ")
                .append(Math.round(b.recentBy[0])).append(" / ").append(Math.round(b.recentBy[1])).append(" / ").append(Math.round(b.recentBy[2]))
                .append("\nСтиль нажатий: ").append(if (j.optInt("style", 0) == 1) "старые" else "новые")
                .append("\nОбучение: ").append(if (j.optBoolean("learning", true)) "включено" else "остановлено")
                .append("\n\nНейроны (№: на что смотрит и куда толкает):")
            for (k in 0 until Brain.MAXH) if (b.act[k]) sb.append("\n№").append(k).append(": ").append(b.describe(k))
            sb.toString()
        } catch (_: Throwable) {
            "(мозг не прочитан)"
        }
    }

    fun tail(ctx: Context, id: String, kind: String, lines: Int): String {
        val f = noteFile(ctx, id, kind)
        if (!f.exists()) return "(пока пусто)"
        return try {
            f.readLines(Charsets.UTF_8).takeLast(lines).joinToString("\n")
        } catch (_: Throwable) {
            "(не удалось прочитать)"
        }
    }

    fun delete(ctx: Context, id: String) {
        for (k in listOf("info", "errors", "attempts")) noteFile(ctx, id, k).delete()
        file(ctx, id).delete()
        champFile(ctx, id).delete()
    }

    /** Adds fish counts and working time (ms) to a macro file. */
    fun addStats(ctx: Context, id: String, c: Int, l: Int, p: Int, ms: Long) {
        val f = file(ctx, id)
        if (!f.exists()) return
        val j = JSONObject(f.readText(Charsets.UTF_8))
        val cn = j.optJSONObject("counters") ?: JSONObject()
        cn.put("caught", cn.optLong("caught", 0L) + c)
        cn.put("lost", cn.optLong("lost", 0L) + l)
        cn.put("lostOnPurpose", cn.optLong("lostOnPurpose", 0L) + p)
        j.put("counters", cn)
        val wm = j.optLong("workMs", j.optLong("learnSec", 0L) * 1000L) + ms
        j.put("workMs", wm)
        j.put("learnSec", wm / 1000L)
        atomicWrite(f, j.toString())
    }

    const val BIG = 100L * 1024L * 1024L

    @Synchronized
    fun addTokens(ctx: Context, id: String, t: Long) {
        val f = file(ctx, id)
        if (!f.exists()) return
        val j = JSONObject(f.readText(Charsets.UTF_8))
        j.put("tokens", j.optLong("tokens", 0L) + t)
        atomicWrite(f, j.toString())
    }

    /** kind: "info" (thoughts), "errors" (mistakes it noticed), "attempts" (one line per attempt). */
    fun noteFile(ctx: Context, id: String, kind: String = "info"): File = File(dir(ctx), kind + "_" + id + ".txt")

    /** The AI's own notes (what it saw, what it thinks); kept under ~200 KB. */
    @Synchronized
    fun note(ctx: Context, id: String, line: String, kind: String = "info") {
        try {
            val f = noteFile(ctx, id, kind)
            f.appendText(line + "\n", Charsets.UTF_8)
            if (kind == "info") compactInfo(f)
            else if (f.length() > (if (kind == "errors") 20_000L else 60_000L)) {
                val t = f.readText(Charsets.UTF_8)
                f.writeText(t.substring(t.length / 2).substringAfter('\n'), Charsets.UTF_8)
            }
        } catch (_: Throwable) {
        }
    }

    fun setLearningOff(ctx: Context, id: String) {
        val f = file(ctx, id)
        if (!f.exists()) return
        val j = JSONObject(f.readText(Charsets.UTF_8))
        j.put("learning", false)
        atomicWrite(f, j.toString())
    }

    fun setLearning(ctx: Context, id: String, on: Boolean) {
        val f = file(ctx, id)
        if (!f.exists()) return
        val j = JSONObject(f.readText(Charsets.UTF_8))
        j.put("learning", on)
        if (on && f.length() >= BIG) j.put("bigOk", true) // he allowed learning past 100 MB
        atomicWrite(f, j.toString())
    }

    /** Takes the text of an imported file (json). Returns the new macro or null if it is not a macro file. */
    fun importText(ctx: Context, text: String): Info? {
        return try {
            val j = JSONObject(text.trim().removePrefix("\uFEFF"))
            val name = j.optString("name", "")
            if (name.isEmpty()) return null
            j.put("name", uniqueName(ctx, name))
            val id = newId(ctx)
            atomicWrite(file(ctx, id), j.toString())
            get(ctx, id)
        } catch (_: Throwable) {
            null
        }
    }

    /** 5д.5ч.5м.5с: only the units that exist (from the biggest non-zero one down). */
    fun fmtTime(sec: Long): String {
        var s = if (sec < 0) 0L else sec
        val d = s / 86400
        s %= 86400
        val h = s / 3600
        s %= 3600
        val m = s / 60
        s %= 60
        return when {
            d > 0 -> "${d}д.${h}ч.${m}м.${s}с"
            h > 0 -> "${h}ч.${m}м.${s}с"
            m > 0 -> "${m}м.${s}с"
            else -> "${s}с"
        }
    }

    fun fmtSize(b: Long): String = when {
        b >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f МБ", b / 1048576.0)
        b >= 1024 -> String.format(java.util.Locale.US, "%.1f КБ", b / 1024.0)
        else -> "$b Б"
    }

    fun summary(i: Info): String = fmtTime(i.learnSec) + " · " + fmtSize(i.bytes) + ", нейронов — " + i.neurons + " · попыток " + i.attempts + " · " + (if (i.style == 1) "старые" else "новые") + " нажатия"
}
