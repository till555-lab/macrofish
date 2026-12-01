package com.macrofish.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * A transparent helper screen for what an overlay cannot do: text input and the system file picker.
 * Modes (extra "mode"): "import" (pick a macro file), "create" (new macro / copy), "interval" (extra "key": shakeMs / pullMs).
 */
class DialogActivity : Activity() {

    private var msg: String? = null
    private var done = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        when (intent.getStringExtra("mode")) {
            "import" -> {
                if (b == null) {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    try {
                        startActivityForResult(i, 7)
                    } catch (_: Throwable) {
                        msg = "Не удалось открыть выбор файла."
                        end()
                    }
                }
            }
            "create" -> showCreate()
            "interval" -> showInterval()
            else -> end()
        }
    }

    private fun end() {
        if (done) return
        done = true
        MacroService.instance?.afterDialog(msg)
        finish()
    }

    private fun dlg(): AlertDialog.Builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun pad(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---- import ----
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 7) {
            val uri = data?.data
            if (res == RESULT_OK && uri != null) {
                msg = try {
                    val bytes = contentResolver.openInputStream(uri)?.use { read(it) }
                    val info = if (bytes == null) null else fromBytes(bytes)
                    if (info == null) "Это не файл макро MacroFish."
                    else "Импортирован: " + info.name + ", нейронов — " + info.neurons
                } catch (_: Throwable) {
                    "Не удалось прочитать файл."
                }
            }
            end()
        }
    }

    private fun read(s: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            total += n
            if (total > 30 * 1024 * 1024) throw java.io.IOException("too big")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun fromBytes(b: ByteArray): Macros.Info? {
        if (b.size > 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()) {
            ZipInputStream(b.inputStream()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val inner = read(z)
                    val r = Macros.importText(this, String(inner, Charsets.UTF_8))
                    if (r != null) return r
                }
            }
            return null
        }
        return Macros.importText(this, String(b, Charsets.UTF_8))
    }

    // ---- create / copy ----
    private fun showCreate() {
        val list = Macros.list(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(20), pad(8), pad(20), 0)
        }
        val name = EditText(this).apply {
            hint = "Имя макро (например, Артём)"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        box.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(TextView(this).apply {
            text = "Основа:"
            setPadding(0, pad(12), 0, 0)
        })
        val items = ArrayList<String>()
        items.add("Пустой макро")
        for (m in list) items.add("Копия: " + m.name)
        val sp = Spinner(this)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        box.addView(sp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(TextView(this).apply {
            text = "Нажатия (для пустого макро):"
            setPadding(0, pad(12), 0, 0)
        })
        val sp2 = Spinner(this)
        sp2.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Новые (шаги по 100 мс)", "Старые (зажал / отпустил)"))
        box.addView(sp2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(TextView(this).apply {
            text = "Старт обучения (для пустого макро):"
            setPadding(0, pad(12), 0, 0)
        })
        val sp3 = Spinner(this)
        sp3.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Как «новое» правило (подсказка один раз)", "Как «старое» правило (подсказка один раз)", "С нуля (случайный старт)")
        )
        box.addView(sp3, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg().setTitle("Новый макро").setView(box)
            .setPositiveButton("Создать") { _, _ ->
                val pos = sp.selectedItemPosition
                var n = name.text.toString().trim()
                val r = try {
                    if (pos <= 0) {
                        if (n.isEmpty()) n = "Макро " + (list.size + 1)
                        Macros.create(this, n, sp2.selectedItemPosition, sp3.selectedItemPosition)
                    } else {
                        val src = list[pos - 1]
                        if (n.isEmpty()) n = src.name + " копия"
                        Macros.copy(this, src.id, n)
                    }
                } catch (_: Throwable) {
                    null
                }
                msg = if (r != null) "Создан макро: " + r.name else "Не удалось создать макро."
                end()
            }
            .setNegativeButton("Отмена") { _, _ -> end() }
            .setOnCancelListener { end() }
            .show()
    }

    // ---- tap interval in seconds ----
    private fun showInterval() {
        val key = intent.getStringExtra("key") ?: "shakeMs"
        val title = if (key == "pullMs") "Интервал нажатий PULL!" else "Интервал нажатий SHAKE"
        val prefs = getSharedPreferences("mf", MODE_PRIVATE)
        val cur = prefs.getInt(key, if (key == "pullMs") 50 else 100)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(20), pad(8), pad(20), 0)
        }
        box.addView(TextView(this).apply {
            text = "В секундах: 0.1 = 100 мс, 0.01 = 10 мс. От 0.01 до 10. Запятая и точка подходят."
        })
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(java.util.Locale.US, "%.2f", cur / 1000.0))
            setSelectAllOnFocus(true)
        }
        box.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg().setTitle(title).setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val v = et.text.toString().trim().replace(',', '.').toDoubleOrNull()
                if (v == null) {
                    msg = "Не понял число, оставил как было."
                } else {
                    val ms = Math.round(v * 1000.0).toInt().coerceIn(10, 10000)
                    prefs.edit().putInt(key, ms).apply()
                    msg = if (ms < 100) "Меньше 0.1 с: могут быть баги, лучше поставить 100 мс (0.1)." else null
                }
                end()
            }
            .setNegativeButton("Отмена") { _, _ -> end() }
            .setOnCancelListener { end() }
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!done) {
            done = true
            MacroService.instance?.afterDialog(msg)
        }
    }
}
