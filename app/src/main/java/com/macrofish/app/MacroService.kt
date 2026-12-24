package com.macrofish.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.content.Intent
import android.net.Uri
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Accessibility service: draws the floating fish button and menu, taps/holds the screen
 * and tells the engine which app is on screen.
 */
class MacroService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MacroService? = null
        const val ROBLOX = "com.roblox.client"
        const val VERSION = "2.2.9-beta"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    val engine = Engine(this)

    @Volatile
    private var lastPkg: String? = null

    /** True only while Roblox is the app on screen (frames of anything else are thrown away). */
    @Volatile
    var robloxFg = false

    /** After "Выйти": no button comes back until the app is opened again. */
    @Volatile
    var exited = true // asleep until he presses "Запустить" in the app

    private var bubble: View? = null
    private var panel: View? = null
    private var stopBar: TextView? = null
    private var catcher: View? = null
    private var holdMark: View? = null
    private val tapMarks = ArrayList<View>()
    private var editMode = false
    private var sayView: TextView? = null
    private var statusView: TextView? = null
    private var statusText = ""
    private var watcher: Thread? = null
    private var wasRoblox = false
    private var shadeHidden = false
    private var panelSv: ScrollView? = null
    private var savedScroll = 0
    private var mgr = false
    private var sumView: TextView? = null
    private var statsOn = false
    private var runC = 0
    private var runL = 0
    private var runP = 0
    private var runStart = 0L
    private var runMs = 0L
    @Volatile
    private var lastPullAt = 0L
    private var lastTick = 0L
    private var pendMs = 0L
    private var statAi: String? = null
    private var baseC = 0L
    private var baseL = 0L
    private var baseP = 0L
    private var baseMs = 0L
    private var reopen = false
    private var confirmView: View? = null

    @Volatile
    private var holdOn = false
    private var holdGen = 0
    private val dbgViews = arrayOfNulls<View>(6)
    private val dbgParams = arrayOfNulls<WindowManager.LayoutParams>(6)
    private val rndJ = Random()

    // ---- touch hold (main thread only): a series of short presses ----
    private var holdWanted = false
    private var hx = 0f
    private var hy = 0f

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("mf", MODE_PRIVATE)
        startWatcher()
        main.postDelayed({ idleSummary() }, 600)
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
        watcher = null
        return super.onUnbind(intent)
    }

    // ---- settings ----
    fun afkOn(): Boolean = prefs.getBoolean("afk", false)
    fun afkMs(): Long = prefs.getInt("afkMin", 10) * 60_000L
    fun pFail(): Double =
        doubleArrayOf(0.40, 0.22, 0.08, 0.018)[prefs.getInt("diff", 0).coerceIn(0, 3)]

    fun jumpPoint(w: Int, h: Int): Pair<Float, Float> =
        if (prefs.getBoolean("jm", false)) {
            Pair(prefs.getFloat("jx", 0.879f) * w, prefs.getFloat("jy", 0.87f) * h)
        } else {
            Pair(0.879f * w, 0.87f * h)
        }

    /** Where the minigame hold is pressed (default: upper right; can be set by hand). */
    fun holdPoint(w: Int, h: Int): Pair<Float, Float> =
        if (prefs.getBoolean("hm", false)) {
            Pair(prefs.getFloat("hxp", 0.70f) * w, prefs.getFloat("hyp", 0.30f) * h)
        } else {
            Pair(0.70f * w, 0.30f * h)
        }

    fun castMs(): Int = prefs.getInt("castMs", 600).coerceIn(200, 3000)
    fun castRnd(): Boolean = prefs.getBoolean("castRnd", true)

    /** Cast press length in ms: the menu value, random around it (+-0.25 s, any millisecond) if enabled. */
    fun castDuration(): Long {
        val base = castMs().toLong()
        return if (castRnd()) (base + rndJ.nextInt(501) - 250).coerceIn(150L, 3250L) else base
    }

    /** Pause after a catch / loss before the next cast: menu value, +-0.3 s. */
    fun gapMs(): Long {
        val b = prefs.getInt("gapMs", 3000).coerceIn(500, 10000)
        return (b + rndJ.nextInt(601) - 300).toLong().coerceAtLeast(500L)
    }

    fun castPoint(w: Int, h: Int): Pair<Float, Float> = Pair(0.811f * w, 0.698f * h)

    /** What the anti-AFK does: one or two jump presses with random pauses. Call from a worker thread. */
    fun afkJump(w: Int, h: Int) {
        val p = jumpPoint(w, h)
        tap(p.first + rndJ.nextInt(13) - 6, p.second + rndJ.nextInt(13) - 6, 60L + rndJ.nextInt(51))
        Thread.sleep(350L + rndJ.nextInt(251))
        if (rndJ.nextBoolean()) {
            tap(p.first + rndJ.nextInt(13) - 6, p.second + rndJ.nextInt(13) - 6, 60L + rndJ.nextInt(51))
            Thread.sleep(300L + rndJ.nextInt(201))
        }
    }

    /** A short message line at the top of the screen (a Toast is hidden by some phones over games). */
    fun say(s: String) {
        main.post {
            removeView(sayView)
            sayView = null
            val sc = screen()
            val t = TextView(this).apply {
                text = s
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                maxWidth = sc[0] - dp(32)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rounded(Color.parseColor("#E6102238"), 12)
            }
            val p = lp(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, false).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(24)
            }
            if (addOverlay(t, p)) {
                sayView = t
                val ms = (2200L + s.length * 55L).coerceIn(3500L, 6500L)
                main.postDelayed({
                    if (sayView === t) {
                        removeView(t)
                        sayView = null
                    }
                }, ms)
            } else {
                Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun toast(s: String) = say(s)

    // ---- watches which app is on screen ----
    // Roblox: UI shown. Notification shade / system UI: UI removed (so it never covers the shade).
    // Screenshot tools: ignored. Any other app (home screen...): the button stays, the menu closes.
    private fun startWatcher() {
        if (watcher != null) return
        val me = this
        watcher = Thread({
            try {
                while (instance === me) {
                    Thread.sleep(400)
                    val p = foregroundPkg()
                    if (p == null || p == packageName) continue
                    val low = p.lowercase()
                    if (low.contains("screenshot") || low.contains("screencap")) continue
                    robloxFg = (p == ROBLOX)
                    if (exited) continue
                    main.post { sumView?.visibility = if (p == ROBLOX) View.VISIBLE else View.GONE }
                    if (p == ROBLOX) {
                        wasRoblox = true
                        if (shadeHidden) main.post { restoreUi() }
                    } else if (p == "com.android.systemui") {
                        if (!shadeHidden) main.post { hideForShade() }
                    } else {
                        if (shadeHidden) main.post { restoreUi() }
                        if (wasRoblox) {
                            wasRoblox = false
                            main.post { dismissPanel() }
                        }
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "mf-watch").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun hideForShade() {
        shadeHidden = true
        clearDebug()
        dismissPanel()
        removeView(bubble)
        bubble = null
        hideStopBar()
    }

    private fun restoreUi() {
        shadeHidden = false
        if (exited) return
        if (bubble == null) addBubble()
        if (engine.running) showStopBar()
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

    fun screenSize(): IntArray = screen()

    /** One accessibility screenshot (Android 11+), as a normal bitmap. Blocks; never call it on the main thread. */
    @android.annotation.TargetApi(30)
    fun grab(): Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY, mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        try {
                            val hb = r.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                            out = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            hb.close()
                        } catch (_: Throwable) {
                        }
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
        } catch (_: Throwable) {
            return null
        }
        latch.await(2, TimeUnit.SECONDS)
        return out
    }

    private fun toggleRecord() {
        if (!noRecord()) {
            if (Build.VERSION.SDK_INT < 30) {
                say("Режим без записи экрана работает на Android 11 и новее.")
                return
            }
            engine.stop()
            prefs.edit().putBoolean("noRec", true).apply()
            stopService(Intent(this, ProjectionService::class.java))
            say("Без записи экрана: заброс, SHAKE и гарпун. Рыбу ловите сами.")
        } else {
            prefs.edit().putBoolean("noRec", false).apply()
            say("Откройте MacroFish: он попросит запись экрана.")
            try {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {
            }
        }
        openPanel()
    }

    // ---- gestures ----
    private fun clampX(x: Float): Float = x.coerceIn(2f, (screen()[0] - 2).toFloat())
    private fun clampY(y: Float): Float = y.coerceIn(2f, (screen()[1] - 2).toFloat())

    private fun removeView(v: View?) {
        if (v == null) return
        try {
            wm.removeView(v)
        } catch (_: Throwable) {
        }
    }

    /** One finger press of [dur] ms at (x, y). Blocks until the press is finished. */
    fun tap(x: Float, y: Float, dur: Long): Boolean {
        // one finger at a time: a hold that is still running is lifted first
        if (holdOn) {
            releaseHold()
            try {
                Thread.sleep(60)
            } catch (_: InterruptedException) {
            }
        }
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            val cx = clampX(x)
            val cy = clampY(y)
            val mark = markAdd(cx, cy)
            if (mark != null) {
                tapMarks.add(mark)
                main.postDelayed({
                    removeView(mark)
                    tapMarks.remove(mark)
                }, maxOf(dur, 500L))
            }
            val p = Path().apply { moveTo(cx, cy) }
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
        latch.await(dur + 2000, TimeUnit.MILLISECONDS)
        return ok
    }

    /** Real hold: ONE long press that stays down until [holdUp]. */
    /** A slow one-finger drag (turns the game camera a little). Blocks until the gesture ends. */
    fun drag(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long): Boolean {
        if (holdOn) {
            releaseHold()
            try {
                Thread.sleep(60)
            } catch (_: InterruptedException) {
            }
        }
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            val p = Path().apply {
                moveTo(clampX(x1), clampY(y1))
                lineTo(clampX(x2), clampY(y2))
            }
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
        latch.await(dur + 2000, TimeUnit.MILLISECONDS)
        return ok
    }

    fun holdDown(x: Float, y: Float) {
        main.post {
            hx = clampX(x)
            hy = clampY(y)
            holdWanted = true
            if (holdMark == null) holdMark = markAdd(hx, hy)
            if (!holdOn) startLongPress()
        }
    }

    fun holdUp() {
        main.post { releaseNow() }
    }

    fun releaseHold() {
        main.post { releaseNow() }
    }

    private fun startLongPress() {
        holdOn = true
        val gen = ++holdGen
        val p = Path().apply { moveTo(hx, hy) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 8000))
            .build()
        val sent = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                main.post {
                    if (gen == holdGen) {
                        if (holdWanted) startLongPress() else holdOn = false
                    }
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                main.post {
                    if (gen == holdGen) {
                        if (holdWanted) startLongPress() else holdOn = false
                    }
                }
            }
        }, null)
        if (!sent) {
            holdOn = false
            main.postDelayed({ if (holdWanted && !holdOn) startLongPress() }, 50)
        }
    }

    /** Lifts the finger: a newer gesture (a 1 ms tap) cancels the long press at once. */
    private fun releaseNow() {
        holdWanted = false
        removeView(holdMark)
        holdMark = null
        if (holdOn) {
            holdGen++
            holdOn = false
            val p = Path().apply { moveTo(hx, hy) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 1))
                .build()
            dispatchGesture(g, null, null)
        }
    }

    // ---- "what the macro sees" dots over the bar ----
    fun autoCast(): Boolean = prefs.getBoolean("autoCast", true)
    fun autoShake(): Boolean = prefs.getBoolean("autoShake", true)
    /** Simple mode: cast, look for SHAKE, recast; the minigame is looked for only after a SHAKE was pressed. */
    fun simpleMode(): Boolean = prefs.getBoolean("simpleMode", false)
    fun noRecord(): Boolean = prefs.getBoolean("noRec", false)
    fun harpoonOn(): Boolean = prefs.getBoolean("harpoon", false)
    fun autoMini(): Boolean = prefs.getBoolean("autoMini", true) && !noRecord()
    fun pulseOn(): Boolean = prefs.getBoolean("pulse", true)
    fun dbgOn(): Boolean = prefs.getBoolean("dbg", false)
    fun aiMode(): Boolean = prefs.getBoolean("ai", false)
    private fun camMode(): Int = prefs.getInt("camMode", 0)
    fun camOn(): Boolean = camMode() == 1
    fun camTurn(): Boolean = camMode() == 2
    /** The AI macro (file id) that plays now, or null for the plain macro. */
    fun aiBrainId(): String? {
        if (!aiMode()) return null
        val id = prefs.getString("aiId", null) ?: return null
        return if (Macros.get(this, id) != null) id else null
    }
    fun camDotsOn(): Boolean = prefs.getBoolean("camDots", true)
    private fun sumAlways(): Boolean = prefs.getBoolean("sumAlways", false)
    fun shakeMs(): Long = prefs.getInt("shakeMs", 100).coerceIn(10, 10000).toLong()
    fun pullMs(): Long = prefs.getInt("pullMs", 50).coerceIn(10, 10000).toLong()
    private fun activeMacro(): Macros.Info? = prefs.getString("aiId", null)?.let { Macros.get(this, it) }

    /** xs: track left, track right, rod left, rod right, rod centre, fish (NaN = not seen). null = clear. */
    fun debug(xs: FloatArray?, h: Int) {
        if (xs != null && !engine.running) return
        main.post {
            val colors = intArrayOf(
                Color.YELLOW, Color.YELLOW, Color.GREEN, Color.GREEN, Color.CYAN, Color.RED
            )
            for (i in 0 until 6) {
                val x = if (xs == null) Float.NaN else xs[i]
                if (x.isNaN()) {
                    removeView(dbgViews[i])
                    dbgViews[i] = null
                    continue
                }
                val r = dp(if (i == 5) 13 else 9)
                val y = h * (if (i == 5) 0.79f else 0.835f)
                val v0 = dbgViews[i]
                if (i == 5 && v0 is TextView) v0.text = if (xs != null && xs.size > 6 && xs[6] > 0f) "?" else ""
                if (v0 == null) {
                    val bg = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(colors[i])
                        setStroke(dp(2), Color.BLACK)
                    }
                    val v: View = if (i == 5) TextView(this).apply {
                        text = if (xs != null && xs.size > 6 && xs[6] > 0f) "?" else ""
                        textSize = 16f
                        setTextColor(Color.WHITE)
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        background = bg
                    } else View(this).apply { background = bg }
                    val p = lp(r * 2, r * 2, false)
                    p.x = (x - r).toInt()
                    p.y = (y - r).toInt()
                    if (addOverlay(v, p)) {
                        dbgViews[i] = v
                        dbgParams[i] = p
                    }
                } else {
                    val p = dbgParams[i] ?: continue
                    p.x = (x - r).toInt()
                    p.y = (y - r).toInt()
                    try {
                        wm.updateViewLayout(v0, p)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    /** A status line under the top edge (only while "what the macro sees" is on). null = hide. */
    fun status(s: String?) {
        // nothing is drawn while the macro is not running (late calls after a stop)
        if (s != null && !engine.running) return
        val text = s ?: ""
        if (text == statusText) return
        statusText = text
        main.post {
            if (s == null || !dbgOn()) {
                removeView(statusView)
                statusView = null
                return@post
            }
            val v0 = statusView
            if (v0 != null) {
                v0.text = s
            } else {
                val t = TextView(this).apply {
                    this.text = s
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = rounded(Color.parseColor("#CC102238"), 10)
                }
                val p = lp(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, false).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    x = dp(10)
                    y = dp(10)
                }
                if (addOverlay(t, p)) statusView = t
            }
        }
    }

    private fun clearDebug() {
        for (i in 0 until 6) {
            removeView(dbgViews[i])
            dbgViews[i] = null
        }
    }

    // ---- macro on/off ----
    // ---- camera dots, reset button ----
    private var dotsView: DotsView? = null
    private var zonesView: ZonesView? = null
    @Volatile
    private var tokLive = 0.0
    @Volatile
    private var tokLast = 0.0

    fun zonesOn(): Boolean = prefs.getBoolean("zones", false)
    fun aiLive(v: Double) {
        tokLive = v
    }

    /** An attempt of the AI is over with r tokens. */
    fun aiLast(v: Double) {
        tokLast = v
        tokLive = 0.0
    }

    /** The point zones the AI is judged by, drawn on the rod (for the player to look at). */
    fun zones(c: Float, half: Float, l: Float, r: Float, y: Float) {
        main.post {
            if (!zonesOn() || !engine.running) {
                removeView(zonesView)
                zonesView = null
                return@post
            }
            val v = zonesView
            if (v != null) {
                v.set(c, half, l, r, y)
                v.invalidate()
            } else {
                val z = ZonesView(this)
                z.set(c, half, l, r, y)
                val lpp = lp(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, false)
                lpp.x = 0
                lpp.y = 0
                if (addOverlay(z, lpp)) zonesView = z
            }
        }
    }
    private var resetBtn: View? = null

    /** The engine pressed PULL! just now (harpoon time counts only then). */
    fun pullSeen() {
        lastPullAt = System.currentTimeMillis()
    }

    fun camDots(p: FloatArray?, ok: BooleanArray?) {
        main.post {
            if (p == null || !camDotsOn() || !engine.running) {
                removeView(dotsView)
                dotsView = null
                return@post
            }
            val v = dotsView
            if (v != null) {
                v.pts = p
                v.ok = ok
                v.invalidate()
            } else {
                val d = DotsView(this)
                d.pts = p
                d.ok = ok
                val lpp = lp(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, false)
                lpp.x = 0
                lpp.y = 0
                if (addOverlay(d, lpp)) dotsView = d
            }
        }
    }

    private fun showResetBtn() {
        removeView(resetBtn)
        resetBtn = null
        val sz = dp(54)
        val t = TextView(this).apply {
            text = "⟳"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#CC8E2B2B"), 27)
            setOnClickListener {
                engine.requestReset()
                say("Сброс: смотрю заново, что на экране")
            }
        }
        val s = screen()
        val p = lp(sz, sz).apply {
            x = (0.93f * s[0] - sz / 2).toInt()
            y = (0.685f * s[1] - sz / 2).toInt()
        }
        if (addOverlay(t, p)) resetBtn = t
    }

    private fun wipeCache() {
        var n = 0
        try {
            cacheDir.walkBottomUp().forEach { f ->
                if (f != cacheDir && f.delete()) n++
            }
        } catch (_: Throwable) {
        }
        engine.clearLearn()
        say("Кэш очищен (файлов: " + n + "). Макро забыл калибровку скорости полосы и точки камеры. ИИ-макро не тронуты.")
    }

    // ---- statistics: this run / all time, summary at the top of the screen ----
    private val sp by lazy { getSharedPreferences("mfstats", MODE_PRIVATE) }
    private fun sumAll(): Boolean = prefs.getBoolean("sumAll", false)
    private val ticker = object : Runnable {
        override fun run() {
            if (!statsOn) return
            val t = System.currentTimeMillis()
            // in harpoon mode time only runs while the macro really presses PULL!
            val active = !harpoonOn() || t - lastPullAt < 2500
            if (active) {
                pendMs += t - lastTick
                runMs += t - lastTick
            }
            lastTick = t
            if (pendMs >= 30000) flushStats(0, 0, 0)
            refreshSummary()
            main.postDelayed(this, 1000)
        }
    }

    private fun beginStats() {
        runC = 0
        runL = 0
        runP = 0
        runStart = System.currentTimeMillis()
        runMs = 0L
        lastTick = runStart
        pendMs = 0L
        loadBase()
        statsOn = true
        showSummary()
        showResetBtn()
        main.postDelayed(ticker, 1000)
    }

    private fun endStats() {
        if (!statsOn) return
        statsOn = false
        if (!harpoonOn() || System.currentTimeMillis() - lastPullAt < 2500) pendMs += System.currentTimeMillis() - lastTick
        flushStats(0, 0, 0)
        removeView(sumView)
        sumView = null
        removeView(resetBtn)
        resetBtn = null
        removeView(dotsView)
        dotsView = null
        removeView(zonesView)
        zonesView = null
        idleSummary()
    }

    private fun flushStats(c: Int, l: Int, p: Int) {
        val ms = pendMs
        pendMs = 0L
        if (c == 0 && l == 0 && p == 0 && ms == 0L) return
        baseC += c
        baseL += l
        baseP += p
        baseMs += ms
        try {
            val id = statAi
            if (id == null) {
                sp.edit().putLong("c", baseC).putLong("l", baseL).putLong("p", baseP).putLong("ms", baseMs).apply()
            } else {
                Macros.addStats(this, id, c, l, p, ms)
            }
        } catch (_: Throwable) {
        }
    }

    /** Called by the engine after every minigame: caught or not. */
    fun fishResult(caught: Boolean) {
        main.post {
            if (!statsOn) return@post
            if (caught) runC++ else runL++
            flushStats(if (caught) 1 else 0, if (caught) 0 else 1, 0)
            refreshSummary()
        }
    }

    private fun loadBase() {
        statAi = if (aiMode()) prefs.getString("aiId", null) else null
        val ai = statAi?.let { Macros.get(this, it) }
        if (ai != null) {
            baseC = ai.caught
            baseL = ai.lost
            baseP = ai.purpose
            baseMs = ai.workMs
        } else {
            statAi = null
            baseC = sp.getLong("c", 0L)
            baseL = sp.getLong("l", 0L)
            baseP = sp.getLong("p", 0L)
            baseMs = sp.getLong("ms", 0L)
        }
    }

    private fun summaryText(): String {
        val all = sumAll() || !statsOn
        val c = if (all) baseC else runC.toLong()
        val l = if (all) baseL else runL.toLong()
        val p = if (all) baseP else runP.toLong()
        val ms = if (all) baseMs + pendMs else runMs
        val ai = statAi?.let { Macros.get(this, it) }
        val sb = StringBuilder()
        sb.append("Сводка макро\n")
        if (ai != null) sb.append("ИИ: ").append(ai.name).append('\n')
        sb.append(if (all) "за всё время" else "этот запуск").append("\n")
        sb.append("Поймано: ").append(c).append('\n')
        sb.append("Не поймано: ").append(l).append('\n')
        sb.append("Специально: ").append(p).append('\n')
        sb.append("Всего: ").append(c + l + p).append('\n')
        sb.append("Время: ").append(Macros.fmtTime(ms / 1000L))
        if (ai != null) {
            sb.append("\nВес: ").append(Macros.fmtSize(ai.bytes))
            sb.append("\nНейронов занято: ").append(ai.neurons)
            sb.append("\nНейронов свободно: ").append(Brain.MAXH - ai.neurons)
            sb.append("\nПопыток: ").append(ai.attempts)
            sb.append("\nТокены всего: ").append(ai.tokens)
            sb.append("\nТокены попытка: ").append(Math.round(tokLive))
            sb.append("\nТокены прошлая: ").append(Math.round(tokLast))
        }
        return sb.toString()
    }

    /** The summary on a quiet screen (macro off), only if the "always" switch is on. */
    private fun idleSummary() {
        if (statsOn) return
        if (exited) {
            removeView(sumView)
            sumView = null
            return
        }
        if (sumAlways()) {
            loadBase()
            showSummary()
        } else {
            removeView(sumView)
            sumView = null
        }
    }

    private fun refreshSummary() {
        sumView?.text = summaryText()
    }

    private fun showSummary() {
        removeView(sumView)
        sumView = null
        val t = TextView(this).apply {
            text = summaryText()
            textSize = 10f
            setTextColor(Color.WHITE)
            gravity = Gravity.START
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = rounded(Color.parseColor("#B0102238"), 10)
            visibility = if (robloxFg) View.VISIBLE else View.GONE
        }
        val sc = screen()
        val p = lp(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, false).apply {
            x = (0.235f * sc[0]).toInt()
            y = (0.045f * sc[1]).toInt()
        }
        if (addOverlay(t, p)) sumView = t
    }

    fun startMacro() {
        if (ProjectionService.instance == null) {
            say("Запись экрана отключилась. Разреши её снова: выбери «Весь экран» и «Начать».")
            try {
                startActivity(
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {
            }
            return
        }
        if (foregroundPkg() != ROBLOX) {
            say("Сначала откройте Fisch в Roblox, потом включайте макрос.")
            return
        }
        if (engine.running) return
        if (aiMode() && activeMacro() == null) {
            say("Выберите ИИ-макро в менеджере (кнопка ▶) или переключитесь на обычный макро.")
            return
        }
        dismissPanel()
        showStopBar()
        engine.start()
        beginStats()
    }

    fun stopMacro() {
        engine.stop()
        // clear at once and once more a moment later (catches anything still in flight)
        onEngineStopped()
        main.postDelayed({ onEngineStopped() }, 500)
    }

    fun onEngineStopped() {
        main.post {
            // nothing of the macro stays on the screen after it stops
            clearDebug()
            endStats()
            removeView(statusView)
            statusView = null
            statusText = ""
            removeView(holdMark)
            holdMark = null
            for (m in tapMarks) removeView(m)
            tapMarks.clear()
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

    /** Accessibility overlay window (needs no extra permission). */
    private fun lp(w: Int, h: Int, touchable: Boolean = true): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val p = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return p
    }

    private fun addOverlay(v: View, p: WindowManager.LayoutParams): Boolean =
        try {
            wm.addView(v, p)
            true
        } catch (_: Throwable) {
            false
        }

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

    // ---- tap marks (circle where the macro presses) ----
    private fun markAdd(x: Float, y: Float): View? {
        if (!prefs.getBoolean("marks", true)) return null
        val r = dp(22)
        val v = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(70, 155, 92, 255))
                setStroke(dp(3), Color.argb(230, 180, 140, 255))
            }
        }
        val p = lp(r * 2, r * 2, false).apply {
            this.x = (x - r).toInt()
            this.y = (y - r).toInt()
        }
        return if (addOverlay(v, p)) v else null
    }

    // ---- floating fish button ----
    fun showUi() {
        exited = false
        main.post {
            idleSummary()
            if (bubble == null) addBubble()
            say("MacroFish готов. Откройте Fisch и нажмите на рыбку.")
        }
    }

    private fun addBubble() {
        val t = ImageView(this).apply {
            setImageResource(R.drawable.ic_bubble)
        }
        val p = lp(dp(52), dp(52)).apply {
            x = prefs.getInt("bx2", 0)
            y = prefs.getInt("by2", dp(110))
        }
        attachDrag(t, p, "bx2", "by2", { true }) { if (panel == null) openPanel() else dismissPanel() }
        if (addOverlay(t, p)) bubble = t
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
        if (mgr) {
            openManager()
            return
        }
        closePanel()
        idleSummary()
        val b = bubble ?: return
        val bl = b.layoutParams as WindowManager.LayoutParams
        val s = screen()
        val grey = Color.parseColor("#33506E")
        val green = Color.parseColor("#2E7D32")
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = rounded(Color.parseColor("#F2102238"), 14)
        }
        val hint = Color.parseColor("#B8C7D9")
        val ai = aiMode()
        val hMode = harpoonOn()
        fun chips(labels: List<String>, sel: Int, onPick: (Int) -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            labels.forEachIndexed { i, tx ->
                r.addView(TextView(this).apply {
                    text = tx
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(9), 0, dp(9))
                    background = rounded(if (i == sel) green else grey, 10)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { marginEnd = dp(4) }
                    setOnClickListener { if (i != sel) onPick(i) }
                })
            }
            col.addView(r)
        }
        col.addView(label("MacroFish $VERSION", 16f, Color.WHITE, true))
        if (ai) {
            val a = activeMacro()
            if (a != null) {
                col.addView(label("🧠 " + a.name, 14f, Color.WHITE, true))
                col.addView(label(Macros.summary(a), 12f, hint))
            } else {
                col.addView(label("ИИ-макро не выбрано", 14f, Color.WHITE, true))
                col.addView(label("Откройте менеджер и выберите макро (▶)", 12f, hint))
            }
        }
        col.addView(
            if (engine.running) btn("■ ВЫКЛЮЧИТЬ", Color.parseColor("#C62828")) { stopMacro() }
            else btn("▶ ВКЛЮЧИТЬ", green) { startMacro() }
        )
        col.addView(label("Макро", 13f, hint))
        chips(listOf("Обычный макро", "ИИ макро"), if (ai) 1 else 0) { i ->
            if (engine.running) stopMacro()
            prefs.edit().putBoolean("ai", i == 1).apply()
            openPanel()
        }
        col.addView(label("Настройки режима", 13f, hint))
        chips(listOf("🎣 Рыбалка", "🔱 Гарпун"), if (hMode) 1 else 0) { i ->
            if (engine.running) stopMacro()
            prefs.edit().putBoolean("harpoon", i == 1).apply()
            openPanel()
        }
        var cur: LinearLayout = col
        val dark = Color.parseColor("#24405F")
        fun section(title: String, key: String) {
            val open = prefs.getBoolean("sec_$key", false)
            col.addView(btn((if (open) "▾ " else "▸ ") + title, dark) {
                prefs.edit().putBoolean("sec_$key", !open).apply()
                openPanel()
            })
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            if (!open) box.visibility = View.GONE
            col.addView(box)
            cur = box
        }

        if (hMode) {
            col.addView(label("Гарпун: макрос ничего не трогает, пока не увидит PULL!, и жмёт по ней. Целитесь и стреляйте сами.", 12f, Color.parseColor("#B8C7D9")))
        } else {
            col.addView(btn("Авто-заброс: " + if (autoCast()) "да" else "нет", grey) {
                prefs.edit().putBoolean("autoCast", !autoCast()).apply()
                openPanel()
            })
            col.addView(btn("Авто-SHAKE: " + if (autoShake()) "да" else "нет", grey) {
                prefs.edit().putBoolean("autoShake", !autoShake()).apply()
                openPanel()
            })
            col.addView(btn("Авто-ловля рыбы: " + if (autoMini()) "да" else "нет", grey) {
                prefs.edit().putBoolean("autoMini", !autoMini()).apply()
                openPanel()
            })
        }
        if (ai) col.addView(btn("🧠 Менеджер ИИ-макро", grey) { openManager() })
        col.addView(btn("🧹 Очистить кэш", grey) { wipeCache() })
        section("⚙ Режимы", "modes")
        cur.addView(btn("Запись экрана: " + if (noRecord()) "нет (скриншоты)" else "да (быстро)", grey) { toggleRecord() })
        cur.addView(btn("Управление: " + if (pulseOn()) "импульсы (2.1)" else "как в 0.1.7", grey) {
            prefs.edit().putBoolean("pulse", !pulseOn()).apply()
            openPanel()
        })
        cur.addView(btn("Проверить Enter (клавиатура)", grey) { testEnter() })
        cur.addView(btn("Показывать, что видит макрос: " + if (dbgOn()) "да" else "нет", grey) {
            prefs.edit().putBoolean("dbg", !dbgOn()).apply()
            if (dbgOn()) say("Жёлтые: края дорожки. Зелёные: края удочки. Голубая: центр удочки. Красная: рыба.") else clearDebug()
            openPanel()
        })

        section("🛡 Анти-АФК", "afk")
        val afk = afkOn()
        cur.addView(btn("Анти-АФК: " + if (afk) "включён" else "выключен", grey) {
            prefs.edit().putBoolean("afk", !afk).apply()
            openPanel()
        })
        val m = prefs.getInt("afkMin", 10)
        cur.addView(label("Прыжок каждые (минут):", 12f, Color.parseColor("#B8C7D9")))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        for (v in intArrayOf(5, 10, 15, 20)) {
            val chip = TextView(this).apply {
                text = "$v"
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                background = rounded(if (v == m) green else grey, 10)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(4) }
                setOnClickListener {
                    prefs.edit().putInt("afkMin", v).apply()
                    if (v == 20) say("При 20 минутах макрос может не успеть прыгнуть, и вас кикнет за бездействие.")
                    openPanel()
                }
            }
            row.addView(chip)
        }
        cur.addView(row)
        cur.addView(btn("Тест анти-АФК", grey) { testAfk() })

        section("🎣 Заброс и пауза", "cast")
        // cast press length
        val cm = castMs()
        cur.addView(label("Заброс: " + String.format(Locale.US, "%.2f", cm / 1000.0) + " с", 13f, Color.parseColor("#B8C7D9")))
        val crow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        fun stepBtn(text: String, key: String, def: Int, delta: Int, lo: Int, hi: Int): TextView = TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            background = rounded(grey, 10)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(4) }
            setOnClickListener {
                prefs.edit().putInt(key, (prefs.getInt(key, def) + delta).coerceIn(lo, hi)).apply()
                openPanel()
            }
        }
        crow.addView(stepBtn("−", "castMs", 600, -50, 200, 3000))
        crow.addView(stepBtn("+", "castMs", 600, 50, 200, 3000))
        cur.addView(crow)
        val cr = castRnd()
        cur.addView(btn("Случайное время заброса: " + if (cr) "да" else "нет", grey) {
            prefs.edit().putBoolean("castRnd", !cr).apply()
            openPanel()
        })
        if (!engine.running) cur.addView(btn("Тест заброса", grey) { testCast() })
        if (!hMode) {
            cur.addView(btn("Простой режим (без проверок мини-игры): " + if (simpleMode()) "да" else "нет", grey) {
                prefs.edit().putBoolean("simpleMode", !simpleMode()).apply()
                openPanel()
            })
            cur.addView(label("Простой режим: только заброс → поиск SHAKE → заброс снова. Мини-игра ищется лишь после нажатого SHAKE.", 12f, Color.parseColor("#B8C7D9")))
        }

        // pause after a fish
        val gm = prefs.getInt("gapMs", 3000)
        cur.addView(label("Пауза после рыбы: " + String.format(Locale.US, "%.1f", gm / 1000.0) + " с", 13f, Color.parseColor("#B8C7D9")))
        val grow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        grow.addView(stepBtn("−", "gapMs", 3000, -500, 500, 10000))
        grow.addView(stepBtn("+", "gapMs", 3000, 500, 500, 10000))
        cur.addView(grow)

        section("📊 Статистика", "stats")
        cur.addView(btn("Сводка: " + (if (sumAll()) "за всё время" else "этот запуск") + " (сменить)", grey) {
            prefs.edit().putBoolean("sumAll", !sumAll()).apply()
            refreshSummary()
            openPanel()
        })
        run {
            val cc = sp.getLong("c", 0L)
            val ll = sp.getLong("l", 0L)
            val pp = sp.getLong("p", 0L)
            cur.addView(label("Обычный макро (всё время): поймано " + cc + ", не поймано " + ll + ", специально " + pp +
                ", всего " + (cc + ll + pp) + ", время " + Macros.fmtTime(sp.getLong("ms", 0L) / 1000L), 12f, hint))
            for (m in Macros.list(this)) {
                cur.addView(label("ИИ «" + m.name + "»: поймано " + m.caught + ", не поймано " + m.lost + ", специально " + m.purpose +
                    ", всего " + (m.caught + m.lost + m.purpose) + ", время " + Macros.fmtTime(m.workMs / 1000L), 12f, hint))
            }
        }
        if (!engine.running) cur.addView(btn("Сбросить статистику обычного макро", Color.parseColor("#8E2B2B")) {
            confirm("Сбросить всю статистику обычного макро (рыбы и время)? Вернуть нельзя.") {
                sp.edit().clear().apply()
                openPanel()
            }
        })
        section("🎥 Камера и вид", "view")
        cur.addView(btn("Камера: " + listOf("выкл", "слежение за деталями", "поворот при неудаче")[camMode().coerceIn(0, 2)] + " (сменить)", grey) {
            prefs.edit().putInt("camMode", (camMode() + 1) % 3).apply()
            openPanel()
        })
        cur.addView(btn("Зоны очков ИИ на удочке: " + (if (zonesOn()) "да" else "нет"), grey) {
            prefs.edit().putBoolean("zones", !zonesOn()).apply()
            openPanel()
        })
        cur.addView(btn("Красные точки слежения: " + (if (camDotsOn()) "да" else "нет"), grey) {
            prefs.edit().putBoolean("camDots", !camDotsOn()).apply()
            openPanel()
        })
        cur.addView(btn("Сводка всегда на экране: " + (if (sumAlways()) "да" else "нет"), grey) {
            prefs.edit().putBoolean("sumAlways", !sumAlways()).apply()
            idleSummary()
            openPanel()
        })
        section("👆 Кнопки и нажатия", "btns")
        cur.addView(btn("Интервал SHAKE: " + String.format(Locale.US, "%.2f", shakeMs() / 1000.0) + " с (изменить)", grey) {
            launchDialog("interval", "shakeMs")
        })
        cur.addView(btn("Интервал PULL!: " + String.format(Locale.US, "%.2f", pullMs() / 1000.0) + " с (изменить)", grey) {
            launchDialog("interval", "pullMs")
        })
        val hm = prefs.getBoolean("hm", false)
        cur.addView(btn(if (hm) "Точка зажатия: ваша (задать заново)" else "Точка зажатия: стандартная (задать)", grey) {
            pickHold()
        })
        if (hm) {
            cur.addView(btn("Сбросить точку зажатия", grey) {
                prefs.edit().putBoolean("hm", false).apply()
                openPanel()
            })
        }
        val jm = prefs.getBoolean("jm", false)
        cur.addView(btn(if (jm) "Кнопка прыжка: ваша (задать заново)" else "Кнопка прыжка: стандартная (задать)", grey) {
            pickJump()
        })
        if (jm) {
            cur.addView(btn("Сбросить кнопку прыжка", grey) {
                prefs.edit().putBoolean("jm", false).apply()
                openPanel()
            })
        }
        cur.addView(
            btn(if (editMode) "✔ Готово, кнопка на месте" else "Переместить кнопку «Выключить»", grey) {
                editMode = !editMode
                if (editMode) showStopBar() else if (!engine.running) hideStopBar()
                updateStopBarText()
                openPanel()
            }
        )
        val marks = prefs.getBoolean("marks", true)
        cur.addView(btn("Показывать нажатия: " + if (marks) "да" else "нет", grey) {
            prefs.edit().putBoolean("marks", !marks).apply()
            openPanel()
        })
        cur = col
        cur.addView(
            label(
                "Макрос не читерский (только смотрит на экран и нажимает), но бан всё равно возможен. Используйте на свой риск.",
                11f, Color.parseColor("#8FA3B8")
            )
        )
        cur.addView(btn("Закрыть меню", grey) { dismissPanel() })
        cur.addView(btn("Выйти из MacroFish", Color.parseColor("#6D2B2B")) { exitAll() })

        val sv = ScrollView(this).apply { addView(col) }
        val pw = dp(232)
        val ph = s[1] - dp(16)
        val p = lp(pw, ph).apply {
            x = if (bl.x + dp(60) + pw < s[0]) bl.x + dp(60) else (bl.x - pw - dp(8)).coerceAtLeast(0)
            y = bl.y.coerceIn(0, (s[1] - ph).coerceAtLeast(0))
        }
        if (addOverlay(sv, p)) {
            panel = sv
            panelSv = sv
            val keep = savedScroll
            sv.post { sv.scrollTo(0, keep) }
        }
    }

    private fun closePanel() {
        panelSv?.let { savedScroll = it.scrollY }
        removeView(panel)
        panel = null
        panelSv = null
    }

    // ---- AI-macro manager (2.1: files and buttons only, no learning yet) ----
    private fun launchDialog(mode: String, key: String? = null) {
        reopen = true
        closePanel()
        try {
            startActivity(
                Intent(this, DialogActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("mode", mode).putExtra("key", key)
            )
        } catch (_: Throwable) {
            reopen = false
            say("Не удалось открыть окно ввода.")
            main.post { if (bubble != null) openPanel() }
        }
    }

    /** Called when the helper screen (file picker / text input) is done. */
    fun afterDialog(msg: String?) {
        main.post {
            if (msg != null) say(msg)
            if (reopen) {
                reopen = false
                if (bubble != null) openPanel()
            }
        }
    }

    private fun confirm(text: String, onYes: () -> Unit) {
        confirmView?.let { removeView(it) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(Color.parseColor("#F5102238"), 14)
        }
        box.addView(TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.WHITE)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        fun b(t: String, color: Int, yes: Boolean) = TextView(this).apply {
            this.text = t
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(11), 0, dp(11))
            background = rounded(color, 10)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                confirmView?.let { removeView(it) }
                confirmView = null
                if (yes) onYes() else if (mgr) openManager()
            }
        }
        row.addView(b("Нет", Color.parseColor("#33506E"), false))
        row.addView(b("Да", Color.parseColor("#C62828"), true))
        box.addView(row)
        val s = screen()
        val w = minOf(dp(320), s[0] - dp(32))
        val p = lp(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
            x = 0
            y = 0
        }
        if (addOverlay(box, p)) confirmView = box
    }

    private fun exportMacro(i: Macros.Info) {
        val uri = Uri.parse("content://" + ShareProvider.AUTH + "/" + i.id + ".json?n=" + Uri.encode(i.name + ".json"))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, i.name)
            clipData = ClipData.newRawUri("macro", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            closePanel()
            startActivity(Intent.createChooser(send, "Поделиться макро «" + i.name + "»").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            say("Не удалось открыть «Поделиться».")
            openManager()
        }
    }

    private fun exportNote(i: Macros.Info, kind: String, title: String) {
        if (!Macros.noteFile(this, i.id, kind).exists()) {
            say("Пока пусто: пусть ИИ сыграет несколько попыток.")
            return
        }
        val uri = Uri.parse("content://" + ShareProvider.AUTH + "/" + kind + "_" + i.id + ".txt?n=" + Uri.encode(title + "_" + i.name + ".txt"))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title + " " + i.name)
            clipData = ClipData.newRawUri("note", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            closePanel()
            startActivity(Intent.createChooser(send, title + " «" + i.name + "»").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            say("Не удалось открыть «Поделиться».")
            openManager()
        }
    }

    private fun openReader(m: Macros.Info, title: String, text: String) {
        mgr = true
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
        col.addView(label(title, 15f, Color.WHITE, true))
        col.addView(btn("← Назад к файлам", grey) { openBrainPage(m) })
        col.addView(TextView(this).apply {
            this.text = text
            textSize = 10f
            setTextColor(Color.WHITE)
            setTextIsSelectable(false)
        })
        val sv = ScrollView(this).apply { addView(col) }
        val pw = dp(320)
        val ph = s[1] - dp(16)
        val p = lp(pw, ph).apply {
            x = if (bl.x + dp(60) + pw < s[0]) bl.x + dp(60) else (bl.x - pw - dp(8)).coerceAtLeast(0)
            y = bl.y.coerceIn(0, (s[1] - ph).coerceAtLeast(0))
        }
        if (addOverlay(sv, p)) {
            panel = sv
            panelSv = sv
        }
    }

    /** Brain + thoughts + mistakes + attempts in one message. */
    private fun exportAll(m: Macros.Info) {
        val uris = ArrayList<Uri>()
        uris.add(Uri.parse("content://" + ShareProvider.AUTH + "/" + m.id + ".json?n=" + Uri.encode("мозг_" + m.name + ".json")))
        for ((k, t) in listOf("info" to "мысли", "errors" to "ошибки", "attempts" to "попытки")) {
            if (Macros.noteFile(this, m.id, k).exists()) {
                uris.add(Uri.parse("content://" + ShareProvider.AUTH + "/" + k + "_" + m.id + ".txt?n=" + Uri.encode(t + "_" + m.name + ".txt")))
            }
        }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            val cd = ClipData.newRawUri("all", uris[0])
            for (u in uris.drop(1)) cd.addItem(ClipData.Item(u))
            clipData = cd
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            closePanel()
            startActivity(Intent.createChooser(send, "Всё про ИИ «" + m.name + "»").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            say("Не удалось открыть «Поделиться».")
            openBrainPage(m)
        }
    }

    /** The "brain" page of one AI macro: its files, a short look at each and a share button. */
    private fun openBrainPage(m: Macros.Info) {
        mgr = true
        closePanel()
        val b = bubble ?: return
        val bl = b.layoutParams as WindowManager.LayoutParams
        val s = screen()
        val grey = Color.parseColor("#33506E")
        val hint = Color.parseColor("#B8C7D9")
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = rounded(Color.parseColor("#F2102238"), 14)
        }
        col.addView(label("🧠 Мозг: " + m.name, 16f, Color.WHITE, true))
        col.addView(btn("← Назад в менеджер", grey) { openManager() })
        col.addView(btn("📤 Поделиться всё сразу", Color.parseColor("#2E7D32")) { exportAll(m) })
        fun fileCard(title: String, preview: String, readText: () -> String, share: () -> Unit) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = rounded(Color.parseColor("#24405F"), 10)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            card.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = preview
                textSize = 10f
                maxLines = 2
                setTextColor(hint)
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            fun half(t: String, click: () -> Unit) = TextView(this).apply {
                text = t
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                background = rounded(grey, 10)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
                setOnClickListener { click() }
            }
            row.addView(half("Читать") { openReader(m, title, readText()) })
            row.addView(half("Поделиться") { share() })
            card.addView(row)
            col.addView(card)
        }
        fileCard(
            "Мозг (правила игры, веса)",
            "нейронов " + m.neurons + " из " + Brain.MAXH + " · попыток " + m.attempts + " · " + Macros.fmtSize(m.bytes) + " · токены всего " + m.tokens,
            { Macros.brainText(this, m.id) }
        ) { exportMacro(m) }
        fileCard("Мысли (как он думает)", Macros.tail(this, m.id, "info", 2), { Macros.tail(this, m.id, "info", 80) }) {
            exportNote(m, "info", "мысли")
        }
        fileCard("Ошибки (где он ошибся)", Macros.tail(this, m.id, "errors", 2), { Macros.tail(this, m.id, "errors", 80) }) {
            exportNote(m, "errors", "ошибки")
        }
        fileCard(
            "Попытки (№;итог;токены;время;прогресс;не видно;переключений;нейронов)",
            Macros.tail(this, m.id, "attempts", 2), { Macros.tail(this, m.id, "attempts", 120) }
        ) { exportNote(m, "attempts", "попытки") }
        val sv = ScrollView(this).apply { addView(col) }
        val pw = dp(300)
        val ph = s[1] - dp(16)
        val p = lp(pw, ph).apply {
            x = if (bl.x + dp(60) + pw < s[0]) bl.x + dp(60) else (bl.x - pw - dp(8)).coerceAtLeast(0)
            y = bl.y.coerceIn(0, (s[1] - ph).coerceAtLeast(0))
        }
        if (addOverlay(sv, p)) {
            panel = sv
            panelSv = sv
        }
    }

    /** Tries to send the Enter key like a keyboard (the system command "input keyevent 66"). Only reports what happened. */
    private fun testEnter() {
        say("Проверяю Enter через системную команду. Открой Roblox, где SHAKE: через 5 секунд будет попытка.")
        Thread {
            try {
                Thread.sleep(5000)
                val p = Runtime.getRuntime().exec(arrayOf("input", "keyevent", "66"))
                val done = p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
                val code = if (done) p.exitValue() else -1
                val err = try {
                    p.errorStream.bufferedReader().readText().trim().take(120)
                } catch (_: Throwable) {
                    ""
                }
                val msg = if (done && code == 0 && err.isEmpty()) "Enter отправлен без ошибки. Если SHAKE нажался, это работает."
                else "Enter не отправился (код " + code + "). " + (if (err.isNotEmpty()) err else "обычному приложению это запрещено; нужен Shizuku или ADB по Wi-Fi.")
                android.os.Handler(android.os.Looper.getMainLooper()).post { say(msg) }
            } catch (e: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    say("Enter не отправился: " + (e.message ?: "ошибка") + ". Нужен Shizuku или ADB по Wi-Fi.")
                }
            }
        }.start()
    }

    private fun openManager() {
        if (confirmView != null) return
        mgr = true
        closePanel()
        idleSummary()
        val b = bubble ?: return
        val bl = b.layoutParams as WindowManager.LayoutParams
        val s = screen()
        val grey = Color.parseColor("#33506E")
        val green = Color.parseColor("#2E7D32")
        val red = Color.parseColor("#8E2B2B")
        val hint = Color.parseColor("#B8C7D9")
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = rounded(Color.parseColor("#F2102238"), 14)
        }
        col.addView(label("Менеджер ИИ-макро", 16f, Color.WHITE, true))
        col.addView(btn("← Назад в меню", grey) {
            mgr = false
            openPanel()
        })
        val list = Macros.list(this)
        val act = prefs.getString("aiId", null)
        if (list.isEmpty()) {
            col.addView(label("Макро пока нет. Создайте новый или импортируйте файл.", 13f, hint))
        }
        for (m in list) {
            val isAct = m.id == act
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#24405F"))
                    cornerRadius = dp(10).toFloat()
                    if (isAct) setStroke(dp(2), Color.parseColor("#4CAF50"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            card.addView(TextView(this).apply {
                text = (if (isAct) "▶ " else "") + m.name
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = Macros.summary(m)
                textSize = 12f
                setTextColor(hint)
            })
            card.addView(btn("🧠 Мозг (файлы, поделиться)", grey) { openBrainPage(m) })
            card.addView(btn("Нажатия: " + (if (m.style == 1) "старые" else "новые") + " (сменить)", grey) {
                Macros.setStyle(this, m.id, if (m.style == 1) 0 else 1)
                openManager()
            })
            card.addView(btn("Остановить обучение: " + if (m.learning) "нет" else "да", if (m.learning) grey else green) {
                if (m.learning) {
                    confirm("Вы точно хотите отключить развитие? ИИ больше не будет улучшаться и лучше ловить рыбу.") {
                        try {
                            Macros.setLearning(this, m.id, false)
                        } catch (_: Throwable) {
                        }
                        openManager()
                    }
                } else {
                    try {
                        Macros.setLearning(this, m.id, true)
                    } catch (_: Throwable) {
                    }
                    openManager()
                }
            })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            fun ib(t: String, color: Int, click: () -> Unit) = TextView(this).apply {
                text = t
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                background = rounded(color, 10)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
                setOnClickListener { click() }
            }
            row.addView(ib("🗑", red) {
                confirm("Вы точно хотите удалить макро " + m.name + "? Удаляются все файлы и всё время, проведённое с макро, ничего не останется, вернуть нельзя.") {
                    Macros.delete(this, m.id)
                    if (prefs.getString("aiId", null) == m.id) prefs.edit().remove("aiId").apply()
                    openManager()
                }
            })
            row.addView(ib("⧉", grey) {
                confirm("Все данные (вес, название и т.д.) сохраняются в новом файле, это будет полностью сдублированный новый ИИ-макро. Вы точно хотите?") {
                    val r = try {
                        Macros.copy(this, m.id, m.name + " копия")
                    } catch (_: Throwable) {
                        null
                    }
                    say(if (r != null) "Создана копия: " + r.name else "Не удалось скопировать.")
                    openManager()
                }
            })
            row.addView(ib("⬆", grey) { exportMacro(m) })
            row.addView(ib("▶", if (isAct) green else grey) {
                prefs.edit().putString("aiId", m.id).putBoolean("ai", true).apply()
                say("Выбран макро: " + m.name)
                openManager()
            })
            card.addView(row)
            col.addView(card)
        }
        col.addView(btn("＋ Создать новый макро", green) { launchDialog("create") })
        col.addView(btn("📥 Импортировать макро", grey) { launchDialog("import") })
        col.addView(btn("Закрыть меню", grey) { dismissPanel() })

        val sv = ScrollView(this).apply { addView(col) }
        val pw = dp(250)
        val ph = s[1] - dp(16)
        val p = lp(pw, ph).apply {
            x = if (bl.x + dp(60) + pw < s[0]) bl.x + dp(60) else (bl.x - pw - dp(8)).coerceAtLeast(0)
            y = bl.y.coerceIn(0, (s[1] - ph).coerceAtLeast(0))
        }
        if (addOverlay(sv, p)) {
            panel = sv
            panelSv = sv
        }
    }

    /** Closes the menu / manager for good (the next tap on the fish opens the plain menu). */
    private fun dismissPanel() {
        mgr = false
        confirmView?.let { removeView(it) }
        confirmView = null
        closePanel()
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
        if (addOverlay(t, p)) {
            stopBar = t
            updateStopBarText()
        }
    }

    private fun updateStopBarText() {
        stopBar?.text = if (editMode) "↔ ПЕРЕТАЩИ МЕНЯ" else "■ ВЫКЛЮЧИТЬ"
    }

    private fun hideStopBar() {
        removeView(stopBar)
        stopBar = null
    }

    // ---- tests (only while Roblox is on screen, so nothing else gets tapped) ----
    private fun testCast() {
        if (engine.running) return
        if (foregroundPkg() != ROBLOX) {
            say("Сначала откройте Fisch, потом жмите тест.")
            return
        }
        val sc = screen()
        val p = castPoint(sc[0], sc[1])
        val d = castMs().toLong()
        Thread { tap(p.first, p.second, d) }.start()
    }

    private fun testAfk() {
        if (foregroundPkg() != ROBLOX) {
            say("Сначала откройте Fisch, потом жмите тест.")
            return
        }
        val sc = screen()
        Thread { afkJump(sc[0], sc[1]) }.start()
    }

    // ---- manual points (jump button, hold point) ----
    private fun pickJump() = pickPoint("jm", "jx", "jy", "Нажмите на экран там, где находится кнопка прыжка", "Кнопка прыжка сохранена")

    private fun pickHold() = pickPoint(
        "hm", "hxp", "hyp",
        "Нажмите там, где зажатие не крутит камеру (например, на кнопку в углу)", "Точка зажатия сохранена"
    )

    private fun pickPoint(flag: String, kx: String, ky: String, text: String, done: String) {
        dismissPanel()
        val v = TextView(this).apply {
            this.text = text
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
                prefs.edit().putBoolean(flag, true)
                    .putFloat(kx, e.rawX / s[0]).putFloat(ky, e.rawY / s[1]).apply()
                removeView(v)
                catcher = null
                say(done)
            }
            true
        }
        if (addOverlay(v, p)) catcher = v
    }

    private fun removeAll() {
        dismissPanel()
        hideStopBar()
        removeView(sumView)
        sumView = null
        removeView(dotsView)
        dotsView = null
        removeView(zonesView)
        zonesView = null
        removeView(resetBtn)
        resetBtn = null
        removeView(bubble)
        removeView(catcher)
        removeView(holdMark)
        removeView(sayView)
        sayView = null
        removeView(statusView)
        statusView = null
        statusText = ""
        clearDebug()
        bubble = null
        catcher = null
        holdMark = null
        editMode = false
    }

    fun isAwake(): Boolean = !exited

    /** Sleep mode: nothing on the screen, the macro does nothing (also in Roblox) until "Запустить" is pressed again. */
    fun sleep() {
        exited = true
        engine.stop()
        main.post { removeAll() }
        stopService(Intent(this, ProjectionService::class.java))
        robloxFg = false
        say("MacroFish спит. Чтобы разбудить, нажмите «Запустить» в приложении.")
    }

    private fun exitAll() {
        exited = true
        engine.stop()
        removeAll()
        stopService(Intent(this, ProjectionService::class.java))
        robloxFg = false
        // closes the app's own screen too (and removes it from recent apps)
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            for (t in am.appTasks) t.finishAndRemoveTask()
        } catch (_: Throwable) {
        }
        say("MacroFish выключен. Чтобы вернуть меню, откройте приложение.")
    }
}

/** Small red dots over the details of the scene the macro follows (to see what it takes for "wall"). */
class DotsView(ctx: Context) : View(ctx) {
    var pts: FloatArray = FloatArray(0)
    var ok: BooleanArray? = null
    private val grey = Paint().apply {
        color = Color.parseColor("#9E9E9E")
        isAntiAlias = true
    }
    private val paint = Paint().apply {
        color = Color.parseColor("#FF1744")
        isAntiAlias = true
    }
    private val rim = Paint().apply {
        color = Color.WHITE
        isAntiAlias = true
    }

    override fun onDraw(c: Canvas) {
        val r = 7f * resources.displayMetrics.density / 2f
        var i = 0
        while (i + 1 < pts.size) {
            val good = ok?.getOrNull(i / 2) ?: true
            c.drawCircle(pts[i], pts[i + 1], r + 1.5f, rim)
            c.drawCircle(pts[i], pts[i + 1], r, if (good) paint else grey)
            i += 2
        }
    }
}

/** Bands over the rod: centre 10 % = 3 tokens, up to half = 2, up to the edge = 1, outside = -1. */
class ZonesView(ctx: Context) : View(ctx) {
    private var c = 0f
    private var half = 0f
    private var l = 0f
    private var r = 0f
    private var y = 0f
    private val p = Paint().apply { isAntiAlias = false }

    fun set(c: Float, half: Float, l: Float, r: Float, y: Float) {
        this.c = c
        this.half = half
        this.l = l
        this.r = r
        this.y = y
    }

    override fun onDraw(cv: Canvas) {
        if (half <= 0f) return
        val top = y + 40f
        val bot = top + 14f
        p.color = Color.parseColor("#88E53935")
        cv.drawRect(l, top, c - half, bot, p)
        cv.drawRect(c + half, top, r, bot, p)
        p.color = Color.parseColor("#88FDD835")
        cv.drawRect(c - half, top, c + half, bot, p)
        p.color = Color.parseColor("#8866BB6A")
        cv.drawRect(c - half * 0.5f, top, c + half * 0.5f, bot, p)
        p.color = Color.parseColor("#CC00C853")
        cv.drawRect(c - half * 0.1f, top, c + half * 0.1f, bot, p)
    }
}
