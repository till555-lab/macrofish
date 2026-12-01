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
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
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
            !a11yEnabled() -> showSetup(false)
            MacroService.instance == null -> {
                // switched on in settings but not running (the phone stopped it): wait a moment, then ask to toggle
                showSetup(true)
                handler.postDelayed({
                    if (!isFinishing && !capturing && MacroService.instance != null) route()
                }, 1200)
            }
            else -> {
                autoStarted = true
                showReady()
            }
        }
    }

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
            tv("🎣 MacroFish", 30f, true),
            tv(
                "Здравствуйте! Это MacroFish.\n\n" +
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

    private fun showSetup(reconnect: Boolean) {
        show(
            tv(if (reconnect) "Службу нужно перезапустить" else "Осталось включить одну вещь", 24f, true),
            tv(
                if (reconnect)
                    "Телефон остановил MacroFish после закрытия приложения. Откройте специальные возможности, " +
                        "ВЫКЛЮЧИТЕ MacroFish и снова ВКЛЮЧИТЕ, потом вернитесь сюда."
                else
                    "MacroFish полностью работает на вашем устройстве. Ему даже не нужен интернет, " +
                        "поэтому можете не бояться.",
                16f
            ),
            tv(
                "Специальные возможности: найдите MacroFish и включите его. " +
                    "Так макрос сможет нажимать на экран и узнавать, что открыт Roblox.",
                16f
            ),
            button("Открыть специальные возможности", Color.parseColor("#2E7D32")) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            tv(
                "Если переключатель серый и не нажимается: откройте «О приложении» → три точки сверху → " +
                    "«Разрешить ограниченные настройки», потом снова включите MacroFish.",
                14f, false, Color.parseColor("#B8C7D9")
            ),
            button("Автозапуск (Xiaomi)", Color.parseColor("#33506E")) { openAutostart() },
            button("Батарея: без ограничений", Color.parseColor("#33506E")) { openBattery() },
            button("Открыть «О приложении»", Color.parseColor("#33506E")) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            },
            tv(
                "Когда включите, вернитесь сюда. Приложение попросит запись экрана: " +
                    "выберите «Весь экран» и нажмите «Начать».",
                14f, false, Color.parseColor("#B8C7D9")
            )
        )
    }

    private fun openAutostart() {
        try {
            startActivity(
                Intent().setComponent(
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                )
            )
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun openBattery() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun showReady() {
        show(
            tv("🎣 MacroFish", 30f, true),
            tv(
                "Нажмите «Запустить», разрешите запись экрана (выберите «Весь экран») " +
                    "и откройте Fisch. Меню с рыбкой 🐟 появится поверх игры.",
                16f
            ),
            tv(
                if (MacroService.instance?.isAwake() == true) "Состояние: MacroFish работает" else "Состояние: MacroFish спит (ничего не показывает и не делает)",
                16f, true, Color.parseColor("#B8C7D9")
            ),
            button("Запустить MacroFish", Color.parseColor("#2E7D32")) { startCapture() },
            button("Выключить (сон)", Color.parseColor("#6D2B2B")) {
                MacroService.instance?.sleep()
                showReady()
            },
            tv(
                "Чтобы телефон не останавливал MacroFish: включите автозапуск и поставьте батарею «Без ограничений».",
                14f, false, Color.parseColor("#B8C7D9")
            ),
            button("Автозапуск (Xiaomi)", Color.parseColor("#33506E")) { openAutostart() },
            button("Батарея: без ограничений", Color.parseColor("#33506E")) { openBattery() }
        )
    }

    // ---- screen capture permission ----
    private fun startCapture() {
        if (prefs.getBoolean("noRec", false)) {
            // "no screen recording" mode: nothing to ask for
            MacroService.instance?.showUi()
            finish()
            return
        }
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
                Toast.makeText(this, "Включите MacroFish в специальных возможностях", Toast.LENGTH_LONG).show()
            }
            finish()
        } else {
            showReady()
        }
    }
}
