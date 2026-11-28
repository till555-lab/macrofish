package com.macrofish.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Accessibility service: draws the floating menu, taps/holds the screen
 * and tells the engine which app is on screen.
 */
class MacroService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MacroService? = null
        const val ROBLOX = "com.roblox.client"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    val engine = Engine(this)

    @Volatile
    private var lastPkg: String? = null

    private var bubble: TextView? = null
    private var panel: View? = null
    private var stopBar: TextView? = null
    private var catcher: View? = null
    private var editMode = false

    // ---- touch hold chain (main thread only) ----
    private var holdStroke: GestureDescription.StrokeDescription? = null
    private var holdWanted = false
    private var holdBusy = false
    private var hx = 0f
    private var hy = 0f

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("mf", MODE_PRIVATE)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null) return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val p = e.packageName?.toString() ?: return
            if (p != packageName) lastPkg = p
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        engine.stop()
        main.post { removeAll() }
        instance = null
        return super.onUnbind(intent)
    }

    // ---- settings ----
    fun afkOn(): Boolean = prefs.getBoolean("afk", true)
    fun afkMs(): Long = prefs.getInt("afkMin", 10) * 60_000L
    fun pFail(): Double =
        doubleArrayOf(0.40, 0.22, 0.08, 0.018)[prefs.getInt("diff", 0).coerceIn(0, 3)]

    fun jumpPoint(w: Int, h: Int): Pair<Float, Float> =
        if (prefs.getBoolean("jm", false)) {
            Pair(prefs.getFloat("jx", 0.879f) * w, prefs.getFloat("jy", 0.87f) * h)
        } else {
            Pair(0.879f * w, 0.87f * h)
        }

    fun toast(s: String) {
        main.post { Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show() }
    }

    // ---- which app is on screen ----
    fun foregroundPkg(): String? {
        try {
            val p = rootInActiveWindow?.packageName?.toString()
            if (p != null) return p
        } catch (_: Throwable) {
        }
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && (w.isActive || w.isFocused)) {
                    val p = w.root?.packageName?.toString()
                    if (p != null) return p
                }
            }
        } catch (_: Throwable) {
        }
        return lastPkg
    }

    // ---- gestures ----
    private fun clampX(x: Float): Float = x.coerceIn(2f, (screen()[0] - 2).toFloat())
    private fun clampY(y: Float): Float = y.coerceIn(2f, (screen()[1] - 2).toFloat())

    fun tap(x: Float, y: Float, dur: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            val p = Path().apply { moveTo(clampX(x), clampY(y)) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, dur.coerceAtLeast(1)))
                .build()
            val sent = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            }, null)
            if (!sent) latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    fun holdDown(x: Float, y: Float) {
        main.post {
            hx = clampX(x)
            hy = clampY(y)
            holdWanted = true
            if (!holdBusy && holdStroke == null) startHold()
        }
    }

    fun holdUp() {
        main.post { holdWanted = false }
    }

    fun releaseHold() {
        main.post { holdWanted = false }
    }

    private fun startHold() {
        val p = Path().apply { moveTo(hx, hy) }
        val s = GestureDescription.StrokeDescription(p, 0, 70, true)
        holdStroke = s
        dispatchHold(s)
    }

    private fun stepHold() {
        val s = holdStroke ?: return
        val p = Path().apply { moveTo(hx, hy) }
        if (holdWanted) {
            val n = s.continueStroke(p, 0, 70, true)
            holdStroke = n
            dispatchHold(n)
        } else {
            val n = s.continueStroke(p, 0, 5, false)
            holdStroke = null
            dispatchHold(n)
        }
    }

    private fun dispatchHold(s: GestureDescription.StrokeDescription) {
        holdBusy = true
        val g = GestureDescription.Builder().addStroke(s).build()
        val sent = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                holdBusy = false
                if (holdStroke != null) stepHold() else if (holdWanted) startHold()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                holdBusy = false
                holdStroke = null
                if (holdWanted) main.postDelayed({ if (holdWanted && !holdBusy && holdStroke == null) startHold() }, 60)
            }
        }, null)
        if (!sent) {
            holdBusy = false
            holdStroke = null
        }
    }

    // ---- macro on/off ----
    fun startMacro() {
        if (ProjectionService.instance == null) {
            toast("Нет записи экрана. Откройте МакроФиш заново.")
            return
        }
        if (foregroundPkg() != ROBLOX) {
            toast("Сначала откройте Fisch в Roblox, потом включайте макрос.")
            return
        }
        if (engine.running) return
        closePanel()
        showStopBar()
        engine.start()
    }

    fun stopMacro() {
        engine.stop()
    }

    fun onEngineStopped() {
        main.post {
            if (!editMode) hideStopBar()
            if (panel != null) openPanel()
        }
    }

    // ---- UI helpers ----
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun screen(): IntArray {
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        return intArrayOf(dm.widthPixels, dm.heightPixels)
    }

    private fun rounded(color: Int, r: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(r).toFloat()
        }

    private fun lp(w: Int, h: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun attachDrag(
        v: View, p: WindowManager.LayoutParams, kx: String, ky: String,
        canDrag: () -> Boolean, onClick: () -> Unit
    ) {
        var dx = 0f
        var dy = 0f
        var sx = 0
        var sy = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dx = e.rawX
                    dy = e.rawY
                    sx = p.x
                    sy = p.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val mx = (e.rawX - dx).toInt()
                    val my = (e.rawY - dy).toInt()
                    if (canDrag() && (abs(mx) > dp(6) || abs(my) > dp(6))) moved = true
                    if (moved) {
                        p.x = sx + mx
                        p.y = sy + my
                        try {
                            wm.updateViewLayout(v, p)
                        } catch (_: Throwable) {
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) prefs.edit().putInt(kx, p.x).putInt(ky, p.y).apply() else onClick()
                }
            }
            true
        }
    }

    // ---- floating bubble ----
    fun showUi() {
        main.post {
            if (bubble == null) addBubble()
            toast("МакроФиш готов. Откройте Fisch и нажмите на 🐟")
        }
    }

    private fun addBubble() {
        val t = TextView(this).apply {
            text = "🐟"
            textSize = 26f
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#CC0B2A4A"), 26)
        }
        val p = lp(dp(52), dp(52)).apply {
            x = prefs.getInt("bx", dp(8))
            y = prefs.getInt("by", dp(110))
        }
        attachDrag(t, p, "bx", "by", { true }) { if (panel == null) openPanel() else closePanel() }
        wm.addView(t, p)
        bubble = t
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

    private fun btn(text: String, color: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = rounded(color, 10)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

    private fun openPanel() {
        closePanel()
        val b = bubble ?: return
        val bl = b.layoutParams as WindowManager.LayoutParams
        val s = screen()
        val grey = Color.parseColor("#33506E")
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = rounded(Color.parseColor("#F2102238"), 14)
        }
        col.addView(label("МакроФиш 0.1.0-alpha", 16f, Color.WHITE, true))
        col.addView(
            if (engine.running) btn("■ ВЫКЛЮЧИТЬ", Color.parseColor("#C62828")) { stopMacro() }
            else btn("▶ ВКЛЮЧИТЬ", Color.parseColor("#2E7D32")) { startMacro() }
        )
        col.addView(label("Сложность: Новичок", 13f, Color.parseColor("#B8C7D9")))

        val afk = afkOn()
        col.addView(btn("Анти-АФК: " + if (afk) "включён" else "выключен", grey) {
            prefs.edit().putBoolean("afk", !afk).apply()
            openPanel()
        })
        val m = prefs.getInt("afkMin", 10)
        col.addView(btn("Прыжок каждые $m мин (сменить)", grey) {
            val n = when (m) {
                5 -> 10
                10 -> 15
                15 -> 20
                else -> 5
            }
            prefs.edit().putInt("afkMin", n).apply()
            if (n == 20) toast("При 20 минутах макрос может не успеть прыгнуть, и вас кикнет за бездействие.")
            openPanel()
        })
        val jm = prefs.getBoolean("jm", false)
        col.addView(btn(if (jm) "Кнопка прыжка: ваша (задать заново)" else "Кнопка прыжка: стандартная (задать)", grey) {
            pickJump()
        })
        if (jm) {
            col.addView(btn("Сбросить кнопку прыжка", grey) {
                prefs.edit().putBoolean("jm", false).apply()
                openPanel()
            })
        }
        col.addView(
            btn(if (editMode) "✔ Готово, кнопка на месте" else "Переместить кнопку «Выключить»", grey) {
                editMode = !editMode
                if (editMode) showStopBar() else if (!engine.running) hideStopBar()
                updateStopBarText()
                openPanel()
            }
        )
        col.addView(
            label(
                "Макрос не читерский (только смотрит на экран и нажимает), но бан всё равно возможен. Используйте на свой риск.",
                11f, Color.parseColor("#8FA3B8")
            )
        )
        col.addView(btn("Закрыть меню", grey) { closePanel() })
        col.addView(btn("Выйти из МакроФиш", Color.parseColor("#6D2B2B")) { exitAll() })

        val sv = ScrollView(this).apply { addView(col) }
        val pw = dp(270)
        val ph = minOf(dp(400), s[1] - dp(24))
        val p = lp(pw, ph).apply {
            x = if (bl.x + dp(60) + pw < s[0]) bl.x + dp(60) else (bl.x - pw - dp(8)).coerceAtLeast(0)
            y = bl.y.coerceIn(0, (s[1] - ph).coerceAtLeast(0))
        }
        wm.addView(sv, p)
        panel = sv
    }

    private fun closePanel() {
        val v = panel ?: return
        try {
            wm.removeView(v)
        } catch (_: Throwable) {
        }
        panel = null
    }

    // ---- big "stop" button ----
    private fun showStopBar() {
        if (stopBar != null) return
        val s = screen()
        val t = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#E6C62828"), 14)
        }
        val p = lp(dp(260), dp(56)).apply {
            x = prefs.getInt("sx", (s[0] - dp(260)) / 2)
            y = prefs.getInt("sy", (s[1] * 0.16f).toInt())
        }
        attachDrag(t, p, "sx", "sy", { editMode }) { if (!editMode) stopMacro() }
        wm.addView(t, p)
        stopBar = t
        updateStopBarText()
    }

    private fun updateStopBarText() {
        stopBar?.text = if (editMode) "↔ ПЕРЕТАЩИ МЕНЯ" else "■ ВЫКЛЮЧИТЬ"
    }

    private fun hideStopBar() {
        val v = stopBar ?: return
        try {
            wm.removeView(v)
        } catch (_: Throwable) {
        }
        stopBar = null
    }

    // ---- manual jump button ----
    private fun pickJump() {
        closePanel()
        val v = TextView(this).apply {
            text = "Нажмите на экран там, где находится кнопка прыжка"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#99000000"))
        }
        val p = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            x = 0
            y = 0
        }
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val s = screen()
                prefs.edit().putBoolean("jm", true)
                    .putFloat("jx", e.rawX / s[0]).putFloat("jy", e.rawY / s[1]).apply()
                try {
                    wm.removeView(v)
                } catch (_: Throwable) {
                }
                catcher = null
                toast("Кнопка прыжка сохранена")
            }
            true
        }
        wm.addView(v, p)
        catcher = v
    }

    private fun removeAll() {
        closePanel()
        hideStopBar()
        for (v in listOf(bubble, catcher)) {
            if (v != null) {
                try {
                    wm.removeView(v)
                } catch (_: Throwable) {
                }
            }
        }
        bubble = null
        catcher = null
        editMode = false
    }

    private fun exitAll() {
        engine.stop()
        removeAll()
        stopService(Intent(this, ProjectionService::class.java))
        toast("МакроФиш выключен. Чтобы вернуть меню, откройте приложение.")
    }
}
