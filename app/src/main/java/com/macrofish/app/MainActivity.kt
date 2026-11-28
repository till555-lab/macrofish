package com.macrofish.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.autofill.AutofillManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private var capturing = false
    private var autoStarted = false
    private val reqCapture = 41
    private val bg = Color.parseColor("#0B1A2E")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("mf", MODE_PRIVATE)
        window.statusBarColor = bg
        window.navigationBarColor = bg
    }

    override fun onResume() {
        super.onResume()
        if (!capturing && !isFinishing) route()
    }

    private fun route() {
        when {
            !prefs.getBoolean("unlocked", false) -> showKey()
            !overlayOk() || !a11yEnabled() -> showSetup()
            !autoStarted -> {
                autoStarted = true
                startCapture()
            }
            else -> showReady()
        }
    }

    private fun overlayOk(): Boolean = Settings.canDrawOverlays(this)

    private fun a11yEnabled(): Boolean {
        if (MacroService.instance != null) return true
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        val cn = ComponentName(this, MacroService::class.java)
        val full = cn.flattenToString()
        val short = cn.flattenToShortString()
        return s.split(':').any { it.equals(full, true) || it.equals(short, true) }
    }

    // ---- screens ----
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun tv(text: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

    private fun button(text: String, color: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }

    private fun show(vararg views: View) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
        }
        for (v in views) col.addView(v)
        val sv = ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
        }
        setContentView(sv)
    }

    private fun showKey() {
        val et = EditText(this).apply {
            hint = "Введите ключ, чтобы получить макрос"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        val cb = CheckBox(this).apply {
            text = "Показать ключ"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, on ->
                et.transformationMethod = if (on) null else PasswordTransformationMethod.getInstance()
                et.setSelection(et.text.length)
            }
        }
        show(
            tv("🎣 МакроФиш", 30f, true),
            tv(
                "Здравствуйте! Это МакроФиш.\n\n" +
                    "Этот макрос разработан только для ограниченного количества людей, потому что сам Fisch " +
                    "запрещает раздавать макросы другим людям. Поэтому разработчик не хочет, чтобы кто-то другой " +
                    "получил этот макрос. Извините 😢",
                16f
            ),
            et,
            cb,
            button("Войти", Color.parseColor("#2E7D32")) {
                if (Keys.ok(et.text.toString())) {
                    prefs.edit().putBoolean("unlocked", true).apply()
                    try {
                        getSystemService(AutofillManager::class.java)?.commit()
                    } catch (_: Throwable) {
                    }
                    Toast.makeText(this, "Добро пожаловать! Спасибо за ввод ключа 🎉", Toast.LENGTH_LONG).show()
                    route()
                } else {
                    et.error = "Неверный ключ"
                    Toast.makeText(this, "Неверный ключ", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun showSetup() {
        val a11y = a11yEnabled()
        val overlay = Settings.canDrawOverlays(this)
        val ok = "✅ "
        val no = "❌ "
        show(
            tv("Осталось включить две вещи", 24f, true),
            tv(
                "МакроФиш полностью работает на вашем устройстве. Ему даже не нужен интернет, " +
                    "поэтому можете не бояться.",
                16f
            ),
            tv(
                (if (a11y) ok else no) + "1) Специальные возможности: найдите МакроФиш и включите его. " +
                    "Так макрос сможет нажимать на экран и узнавать, что открыт Roblox.",
                16f
            ),
            button("Открыть специальные возможности", Color.parseColor("#2E7D32")) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            tv(
                "Если переключатель серый и не нажимается: откройте «О приложении» → три точки сверху → " +
                    "«Разрешить ограниченные настройки», потом снова включите МакроФиш.",
                14f, false, Color.parseColor("#B8C7D9")
            ),
            button("Открыть «О приложении»", Color.parseColor("#33506E")) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            },
            tv(
                (if (overlay) ok else no) + "2) Поверх других приложений: включите для МакроФиш. " +
                    "Так меню будет видно над игрой.",
                16f
            ),
            button("Открыть «Поверх других приложений»", Color.parseColor("#2E7D32")) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            },
            tv(
                "Когда включите, вернитесь сюда. Приложение попросит запись экрана: " +
                    "выберите «Весь экран» и нажмите «Начать».",
                14f, false, Color.parseColor("#B8C7D9")
            )
        )
    }

    private fun showReady() {
        show(
            tv("🎣 МакроФиш", 30f, true),
            tv(
                "Нажмите «Запустить», разрешите запись экрана (выберите «Весь экран») " +
                    "и откройте Fisch. Меню с рыбкой 🐟 появится поверх игры.",
                16f
            ),
            button("Запустить МакроФиш", Color.parseColor("#2E7D32")) { startCapture() }
        )
    }

    // ---- screen capture permission ----
    private fun startCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturing = true
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        capturing = false
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, ProjectionService::class.java)
                .putExtra(ProjectionService.EXTRA_CODE, resultCode)
                .putExtra(ProjectionService.EXTRA_DATA, data)
            startForegroundService(i)
            val svc = MacroService.instance
            if (svc != null) {
                svc.showUi()
            } else {
                Toast.makeText(this, "Включите МакроФиш в специальных возможностях", Toast.LENGTH_LONG).show()
            }
            finish()
        } else {
            showReady()
        }
    }
}
