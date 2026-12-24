package com.macrofish.app

import java.util.Random

/**
 * The macro loop: cast -> tap SHAKE -> hold/release to keep the fish marker
 * inside the rod bar -> repeat. Only looks at the screen and taps, like a person.
 */
class Engine(private val svc: MacroService) {

    @Volatile
    var running = false
    private var thread: Thread? = null
    private val rnd = Random()
    private var fgAt = 0L

    // bar speed (px/s) while held / released, measured by itself in the first seconds and kept afterwards
    private var vUp = 0.0
    private var vDn = 0.0
    private var nUp = 0
    private var nDn = 0
    @Volatile
    private var resetFlag = false
    private var falseMiniUntil = 0L
    private val cam = CamTrack()
    private var camX = 1.0 // scene shift in pixels per pixel of finger drag, learned
    private var camY = 1.0
    private var lastCamAt = 0L
    private var brain: Brain? = null
    private var brainId: String? = null
    private var aiOld = false
    private val aiLog = ArrayList<Brain.Step>()
    private var attemptZone = 0
    private var attemptClicks = 0
    private var attemptMaxProg = 0.0
    private var attemptSecs = 0.0
    private var attemptSteps = 0
    private var stickPx = -1.0
    private var stickPt = 0L
    private val mistakes = ArrayList<String>()
    private var unseenMs = 0L
    private var unseenBouts = 0
    private var halfSum = 0.0
    private var halfN = 0
    private var fvSum = 0.0
    private var fvN = 0
    private var lastFxQShown = false
    private var unkN = 0
    private var betterNote = 0.0
    private var lastOcrNote = 0L
    private var calmNext = false
    private var invIgnoreUntil = 0L
    private var invOkFrames = 0

    fun requestReset() {
        resetFlag = true
    }

    /** Forget everything that was learned about speeds and the camera. */
    fun clearLearn() {
        vUp = 0.0
        vDn = 0.0
        nUp = 0
        nDn = 0
        cam.clear()
        camX = 1.0
        camY = 1.0
        svc.camDots(null, null)
    }

    private fun act(o: Vision.Obs?): Boolean = o != null && o.active && now() >= falseMiniUntil

    private fun calibrated() = nUp >= 2 && nDn >= 2 && vUp > 20.0 && vDn < -20.0

    private fun now() = System.currentTimeMillis()
    private fun rr(a: Int, b: Int) = a + rnd.nextInt(b - a + 1)
    private fun jit(v: Int) = (rnd.nextInt(2 * v + 1) - v).toFloat()
    private fun nap(ms: Long) {
        Thread.sleep(ms)
    }

    fun start() {
        if (running) return
        running = true
        resetFlag = false
        falseMiniUntil = 0L
        cam.clear()
        lastCamAt = 0L
        fgAt = 0L
        vUp = 0.0
        vDn = 0.0
        nUp = 0
        nDn = 0
        thread = Thread({
            try {
                loop()
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                svc.toast("Ошибка: " + e.javaClass.simpleName + " " + (e.message ?: ""))
            } finally {
                running = false
                svc.releaseHold()
                svc.onEngineStopped()
            }
        }, "macrofish").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        svc.releaseHold()
    }

    /** Stops by itself the moment Roblox is not the app on screen. */
    private fun alive(): Boolean {
        if (!running) return false
        val t = now()
        if (t - fgAt > 250) {
            fgAt = t
            val p = svc.foregroundPkg()
            if (p != null && p != MacroService.ROBLOX) {
                svc.toast("Roblox закрыт или свёрнут. Макрос остановлен.")
                running = false
                return false
            }
        }
        return true
    }

    private fun pause(a: Int, b: Int) {
        var left = rr(a, b).toLong()
        while (left > 0 && alive()) {
            val s = minOf(left, 120L)
            nap(s)
            left -= s
        }
    }

    /** The tap interval from the menu (SHAKE / PULL!), random within +-20 %. */
    private fun pauseGap(ms: Long) {
        val j = (ms * 0.2).toLong()
        pauseMs((ms - j + (if (j > 0) rnd.nextInt((2 * j + 1).toInt()) else 0)).coerceAtLeast(1L))
    }

    /** Duty (share of time held) for the bar: f0 keeps it still; the further the fish, the nearer to a full hold / release. */
    private fun duty(err: Double, f0: Double, far: Double): Double {
        val x = (Math.abs(err) / far).coerceIn(0.0, 1.0)
        return if (err >= 0) f0 + (1.0 - f0) * x else f0 - f0 * x
    }

    private fun pauseMs(ms: Long) {
        var left = ms
        while (left > 0 && alive()) {
            val s = minOf(left, 120L)
            nap(s)
            left -= s
        }
    }

    private fun loop() {
        val proj: FrameSource = if (svc.noRecord()) {
            ShotSource(svc)
        } else {
            ProjectionService.instance ?: run {
                svc.toast("Нет записи экрана. Откройте MacroFish заново.")
                return
            }
        }
        brainId = svc.aiBrainId()
        brain = brainId?.let { Macros.loadBrain(svc, it) }
        aiOld = brainId?.let { Macros.get(svc, it)?.style == 1 } ?: false
        var fails = 0
        var nextAfk = now() + svc.afkMs()
        while (alive()) {
            if (!proj.ensureDisplay()) {
                svc.toast(if (svc.noRecord()) "Для режима без записи нужен Android 11 или новее." else "Не удалось начать запись экрана.")
                return
            }
            if (svc.harpoonOn()) {
                harpoon(proj)
                return
            }
            if (resetFlag) {
                resetFlag = false
                doReset(proj)
                continue
            }
            if (svc.camOn() && now() - lastCamAt > 4000) {
                lastCamAt = now()
                camCheck(proj)
            }
            if (svc.afkOn() && now() >= nextAfk) {
                jump(proj)
                nextAfk = now() + svc.afkMs()
            }
            // what is going on right now? minigame already running / SHAKE already on screen -> no cast
            val st = detect(proj)
            if (svc.autoCast() && st == 0) {
                svc.status("заброс")
                cast(proj)
            } else if (st == 1) {
                svc.status("вижу мини-игру")
            } else if (st == 2) {
                svc.status("вижу SHAKE")
            }
            if (!alive()) break
            svc.status("жду SHAKE / мини-игру")
            if (waitShake(proj)) {
                fails = 0
                val played = minigame(proj)
                if (resetFlag) {
                    resetFlag = false
                    doReset(proj)
                    continue
                }
                if (played && alive()) judge(proj)
                svc.status("пауза после рыбы")
                pauseMs(svc.gapMs())
                if (svc.camOn() && alive()) {
                    // the fish card is gone by now: bring the camera back where it was
                    lastCamAt = now()
                    camCheck(proj)
                }
            } else {
                if (!alive()) break
                if (resetFlag) {
                    resetFlag = false
                    doReset(proj)
                    continue
                }
                if (svc.autoCast()) {
                    fails++
                    if (svc.camTurn()) {
                        // no SHAKE / minigame after the cast: maybe the water is not in view, turn the camera a bit to the right
                        val hp = svc.holdPoint(proj.w, proj.h)
                        svc.status("не ловится: чуть поворачиваю камеру вправо")
                        svc.drag(hp.first, hp.second, hp.first + 70f, hp.second, 1000)
                        nap(300)
                    }
                    if (fails >= (if (svc.camTurn()) 8 else 4)) {
                        svc.toast("Не вижу воды: кнопка SHAKE не появляется. Макрос остановлен.")
                        return
                    }
                    reelIn(proj)
                    pauseMs(svc.gapMs())
                } else {
                    fails = 0
                }
            }
        }
    }

    /** Harpoon mode: touches nothing until the round PULL! button shows up, then taps it again and again. */
    private fun harpoon(proj: FrameSource) {
        var lastHit: FloatArray? = null
        var lastHitAt = 0L
        var repeats = 0
        var pulling = false
        var lastPullAt = 0L
        while (alive()) {
            if (pulling && now() - lastPullAt > 2500) {
                // PULL! is gone for good: the fish is out
                pulling = false
                svc.fishResult(true)
            }
            proj.next()
            val bmp = proj.withFrame { it.toBitmap(0.4f) }
            var hit: FloatArray? = null
            if (bmp != null) {
                val k = proj.w.toFloat() / bmp.width
                val p = Ocr.findPull(bmp)
                if (p != null) hit = floatArrayOf(p[0] * k, p[1] * k)
                bmp.recycle()
            }
            if (hit == null && lastHit != null && now() - lastHitAt < 500 && repeats < 2) {
                // the button was there a moment ago and the reading missed once: press where it was
                hit = lastHit
                repeats++
            } else if (hit != null) {
                lastHit = hit
                lastHitAt = now()
                repeats = 0
            }
            if (hit != null) {
                svc.status("гарпун: PULL! жму")
                pulling = true
                lastPullAt = now()
                svc.pullSeen()
                svc.tap(hit[0] + jit(6), hit[1] + jit(6), rr(45, 90).toLong())
                pauseGap(svc.pullMs())
            } else {
                svc.status("гарпун: жду PULL!")
                nap(minOf(30L, svc.pullMs()))
            }
        }
    }

    /** 0 = nothing known (rod in hand: cast), 1 = reel minigame is on, 2 = SHAKE is on screen (rod is cast). */
    private fun detect(proj: FrameSource): Int {
        proj.next()
        // SHAKE first: if it is on the screen, that is what has to be pressed, whatever looks like a minigame
        val bmp = proj.withFrame { it.toBitmap(0.45f) } ?: return 0
        val p = Ocr.findShake(bmp)
        bmp.recycle()
        if (p != null && p[2] >= 2f) return 2
        if (!svc.simpleMode() && now() >= falseMiniUntil && proj.withFrame { Vision.miniActive(it) } == true) return 1
        return 0
    }

    private fun castPoint(proj: FrameSource): FloatArray {
        val p = svc.castPoint(proj.w, proj.h)
        return floatArrayOf(p.first + jit(8), p.second + jit(8))
    }

    /** One long press on the cast button. Length comes from the menu (random around it if enabled). */
    private fun cast(proj: FrameSource) {
        val p = castPoint(proj)
        svc.tap(p[0], p[1], svc.castDuration())
        pause(700, 1000)
    }

    private fun reelIn(proj: FrameSource) {
        val p = castPoint(proj)
        svc.tap(p[0], p[1], rr(50, 90).toLong())
    }

    private fun jump(proj: FrameSource) {
        svc.afkJump(proj.w, proj.h)
    }

    /** Taps SHAKE (found by its text / round button) until the reel minigame shows up. */
    private fun waitShake(proj: FrameSource): Boolean {
        val t0 = now()
        var shakes = 0
        var lastSeen = now()
        var miss = 0
        var lastX = -100f
        var lastY = -100f
        var weakX = -100f
        var weakY = -100f
        var invTaps = 0
        val simple = svc.simpleMode()
        // right after a reset / in the simple mode: wait longer for the bite before tapping along the bait line
        val walkAfter = if (simple || calmNext) 9000L else 0L
        calmNext = false
        var miniStreak = 0
        var step = 0
        var lastStepAt = 0L
        // the allowed strip: the bait line (y ~ 0.72h), small steps along it
        // whole line, past the colon and the number to the end of the text; then a second row a bit higher
        val xs = floatArrayOf(0.30f, 0.335f, 0.37f, 0.405f, 0.44f, 0.475f, 0.51f, 0.545f, 0.58f, 0.615f, 0.65f, 0.685f, 0.72f)
        val pts = ArrayList<FloatArray>()
        for (x in xs) pts.add(floatArrayOf(x, 0.723f))
        for (x in xs.reversed()) pts.add(floatArrayOf(x, 0.695f))
        while (alive()) {
            proj.next()
            val obs = proj.withFrame { Vision.observe(it) }
            if (resetFlag) return false
            dotsTick(proj)
            if (act(obs) && (!simple || shakes > 0)) {
                if (++miniStreak >= 2) return true
            } else {
                miniStreak = 0
            }
            if (!svc.autoShake()) {
                // SHAKE is pressed by the player: just wait for the minigame
                if (now() - t0 > 120_000) return false
                nap(80)
                continue
            }
            // an inventory opened by a stray tap: it dims the whole screen. Close it with the red X; if it does not close,
            // that was a false alarm (a red thing in the corner): ignore the check for a minute and go on
            if (now() >= invIgnoreUntil) {
                val inv = proj.withFrame { Vision.inventoryOpen(it) }
                if (inv == true) {
                    invOkFrames++
                    if (invOkFrames >= 2) {
                        invTaps++
                        if (invTaps > 3) {
                            invIgnoreUntil = now() + 60_000
                            invTaps = 0
                            invOkFrames = 0
                            mistakes.add("  инвентарь не закрылся крестиком: считаю ложной тревогой, минуту не проверяю")
                            continue
                        }
                        svc.tap(proj.w * 0.796f + jit(6), proj.h * 0.301f + jit(6), rr(50, 90).toLong())
                        pause(500, 800)
                        invOkFrames = 0
                        continue
                    }
                    nap(60)
                    continue
                }
            }
            invOkFrames = 0
            invTaps = 0
            // every third miss look closer (bigger picture, slower but sharper)
            val scale = if (miss % 3 == 2) 0.75f else 0.45f
            val bmp = proj.withFrame { it.toBitmap(scale) }
            var px = -1f
            var py = -1f
            if (bmp != null) {
                val k = proj.w.toFloat() / bmp.width
                val p = Ocr.findShake(bmp)
                if (p != null) {
                    px = p[0] * k
                    py = p[1] * k
                    if (p[2] < 2f) {
                        // weak read (misread word / piece of it): needs a round button around it, or the same spot twice
                        val ring = proj.withFrame { Vision.ringScore(it, px, py) } ?: 0.0
                        val again = Math.abs(px - weakX) < 0.03f * proj.w && Math.abs(py - weakY) < 0.03f * proj.w
                        weakX = px
                        weakY = py
                        if (ring < 0.45 && !again) {
                            px = -1f
                            py = -1f
                        }
                    }
                }
                bmp.recycle()
            }
            svc.status(if (px >= 0f) "SHAKE найден, жму" else "SHAKE: не вижу")
            if (px < 0f && miss % 12 == 5 && now() - lastOcrNote > 10_000) {
                lastOcrNote = now()
                brainId?.let { Macros.note(svc, it, "[OCR не нашёл SHAKE] читает: " + Ocr.lastRead, "errors") }
            }
            if (px >= 0f) {
                var ox = jit(5)
                var oy = jit(5)
                // same spot again and the button did not react: try a slightly different point
                if (Math.abs(px - lastX) < 12f && Math.abs(py - lastY) < 12f) {
                    ox += jit(22)
                    oy += jit(22)
                }
                svc.tap(px + ox, py + oy, rr(45, 95).toLong())
                lastX = px
                lastY = py
                shakes++
                miss = 0
                lastSeen = now()
                pauseGap(svc.shakeMs())
                continue
            }
            miss++
            // recast only after the whole strip was walked (or after 50 s at the latest)
            if (shakes == 0 && ((now() - t0 > 18000 && step >= pts.size) || now() - t0 > 50000)) return false
            // SHAKE was there a moment ago and is gone: the minigame may start any second, wait (do not recast)
            if (shakes > 0 && now() - lastSeen > 6500) return false
            // not found: walk along the allowed bait line in small steps, checking after each one
            val quiet = shakes == 0 || now() - lastSeen > 3500
            if (miss >= 10 && quiet && now() - t0 > walkAfter && now() - lastStepAt > 500) {
                svc.status("SHAKE не нашёл: шаг по строке наживки")
                val q = pts[step % pts.size]
                svc.tap(proj.w * q[0] + jit(4), proj.h * q[1] + jit(4), rr(45, 95).toLong())
                step++
                lastStepAt = now()
                pause(250, 350)
                continue
            }
            nap(20)
        }
        return false
    }

    /**
     * Keeps the rod bar under the fish marker with a REAL hold (one long press): hold = the bar goes
     * right, release = it goes left. Near the fish it works with short pulses (like a person tapping),
     * far from it with a long hold / release. Speeds are measured by itself. If the bar cannot be seen,
     * it presses at random for a while.
     */
    private fun seenNowFlag(lastFish: Double, lastFishT: Long, t: Long): Boolean = lastFish >= 0 && t - lastFishT < 200

    private fun doReset(proj: FrameSource) {
        svc.status("сброс: смотрю, что на экране")
        svc.releaseHold()
        vUp = 0.0
        vDn = 0.0
        nUp = 0
        nDn = 0
        cam.clear()
        falseMiniUntil = now() + 5000
        calmNext = true
        nap(500)
        if (svc.camOn()) {
            lastCamAt = now()
            camCheck(proj)
        }
    }

    /** Dots sit where the details are NOW (grey = this detail was not found). */
    private fun dots(proj: FrameSource) {
        val a = cam.anchors
        if (a.isEmpty()) {
            svc.camDots(null, null)
            return
        }
        val pos = cam.curPos
        val ok = cam.curOk
        if (pos.size == a.size * 2 && ok.size == a.size) {
            svc.camDots(pos.copyOf(), ok.copyOf())
        } else {
            val arr = FloatArray(a.size * 2)
            for (i in a.indices) {
                arr[i * 2] = a[i].x.toFloat()
                arr[i * 2 + 1] = a[i].y.toFloat()
            }
            svc.camDots(arr, BooleanArray(a.size) { true })
        }
    }

    private var lastDotsAt = 0L
    private fun dotsTick(proj: FrameSource) {
        if (cam.anchors.isEmpty() || !svc.camDotsOn()) return
        if (now() - lastDotsAt < 1000) return
        lastDotsAt = now()
        proj.withFrame { cam.track(it) }
        dots(proj)
    }

    /**
     * Camera watch: remembers ~10 details of the scene, and if ALL of them moved together (the camera was turned)
     * drags the screen back slowly, one second per step. A big turn (a player looking around) is not fought:
     * the macro just learns the new view.
     */
    private fun camCheck(proj: FrameSource) {
        proj.next()
        if (cam.anchors.isEmpty()) {
            proj.withFrame { cam.learn(it) }
            dots(proj)
            return
        }
        var tries = 0
        var prevDx = 0
        var prevDy = 0
        var fx = 0f
        var fy = 0f
        while (alive() && tries < 5) {
            proj.next()
            val r = proj.withFrame { cam.track(it) } ?: return
            dots(proj)
            if (r.state == CamTrack.UNKNOWN) {
                // a fish card / a banner may cover the details for a moment: only the second unclear check in a row
                // (seconds apart) means the view really changed, then learn it again
                if (r.good < 4 && ++unkN >= 2) {
                    unkN = 0
                    proj.next()
                    proj.withFrame { cam.learn(it) }
                    dots(proj)
                }
                return
            }
            unkN = 0
            if (r.state == CamTrack.STILL) return
            val mag = Math.hypot(r.dx.toDouble(), r.dy.toDouble())
            if (mag > 0.13 * proj.w) {
                // turned a lot: that was the player (or a teleport), do not fight it
                proj.next()
                proj.withFrame { cam.learn(it) }
                dots(proj)
                return
            }
            if (tries > 0) {
                // learn how far the scene moves per pixel of finger drag, with sign
                if (Math.abs(fx) >= 10f) {
                    val k = (r.dx - prevDx) / fx.toDouble()
                    if (Math.abs(k) > 0.1) camX = k.coerceIn(-3.0, 3.0)
                }
                if (Math.abs(fy) >= 10f) {
                    val k = (r.dy - prevDy) / fy.toDouble()
                    if (Math.abs(k) > 0.1) camY = k.coerceIn(-3.0, 3.0)
                }
            }
            prevDx = r.dx
            prevDy = r.dy
            fx = if (Math.abs(r.dx) > 14) (-r.dx / camX).toFloat().coerceIn(-90f, 90f) else 0f
            fy = if (Math.abs(r.dy) > 14) (-r.dy / camY).toFloat().coerceIn(-90f, 90f) else 0f
            val hp = svc.holdPoint(proj.w, proj.h)
            svc.status("камера сдвинулась: тяну назад (" + r.dx + ", " + r.dy + ")")
            svc.drag(hp.first, hp.second, hp.first + fx, hp.second + fy, 1000)
            nap(450)
            tries++
        }
        // still not back after 5 steps: take the current view as the new normal
        proj.next()
        proj.withFrame { cam.learn(it) }
        dots(proj)
    }

    /** After a minigame: the message "You just caught ..." at the bottom = caught, no message = lost. */
    private fun judge(proj: FrameSource) {
        svc.status("смотрю: поймал или нет")
        var tries = 0
        while (alive() && tries < 4) {
            proj.next()
            val bmp = proj.withFrame { it.toBitmap(0.45f) }
            if (bmp != null) {
                val ok = Ocr.hasCaught(bmp)
                bmp.recycle()
                if (ok) {
                    svc.fishResult(true)
                    learnAttempt(true)
                    return
                }
            }
            tries++
            nap(450)
        }
        if (alive()) {
            svc.fishResult(false)
            learnAttempt(false)
        }
    }

    /** The AI learns from this attempt: +10 caught / -10 lost, plus the points for where the fish was in the rod. */
    private fun learnAttempt(caught: Boolean) {
        val b = brain ?: return
        val id = brainId ?: return
        val info = Macros.get(svc, id)
        if (aiLog.isEmpty() || info == null || !info.learning) {
            b.cancelTrial()
            aiLog.clear()
            return
        }
        if (info.bytes >= Macros.BIG && !info.bigOk) {
            // 100 MB is the limit: learning only goes on after he allows it again
            b.cancelTrial()
            aiLog.clear()
            Macros.setLearningOff(svc, id)
            svc.say("ИИ «" + info.name + "» достиг 100 МБ, обучение остановлено. Включите обучение в менеджере, если хотите продолжить.")
            return
        }
        // points: caught = +10 and up to +20 for speed; lost = -10, -20, -30, -40 for losses in a row.
        // Progress of the bar, the fish in the rod and the clicks count a little, but never turn a lost attempt into a good one.
        val prog = attemptMaxProg.coerceIn(0.0, 1.0) * 6.0
        val zone = attemptZone.toDouble().coerceIn(-6.0, 6.0)
        val clicks = Math.min(8.0, attemptClicks * 0.15)
        var r: Double
        betterNote = 0.0
        if (caught) {
            b.streak = 0
            val speed = 20.0 * (1.0 - attemptSecs / 30.0).coerceIn(0.0, 1.0)
            // a bonus for beating its own usual time: it is rewarded for getting better, never punished for a slow one
            var better = 0.0
            if (b.avgSecs > 0.0 && attemptSecs < b.avgSecs) {
                better = 10.0 * ((b.avgSecs - attemptSecs) / b.avgSecs).coerceIn(0.0, 0.5)
            }
            b.avgSecs = if (b.avgSecs <= 0.0) attemptSecs else 0.8 * b.avgSecs + 0.2 * attemptSecs
            betterNote = if (better >= 0.5) better else 0.0
            r = Math.max(5.0, 10.0 + speed + prog + zone - clicks)
        } else {
            b.streak = Math.min(b.streak + 1, 4)
            r = Math.min(-5.0, -10.0 * b.streak + prog + zone - clicks)
        }
        val bucket = if (halfN > 0) {
            val pct = 100.0 * halfSum / halfN * 2
            if (pct < 45) 0 else if (pct < 75) 1 else 2
        } else 1
        b.endTrial(r, bucket)
        val trialNote = b.lastTrialNote
        b.update(ArrayList(aiLog), r, bucket)
        val stepsN = aiLog.size
        aiLog.clear()
        // the champion: the best brain (by catches in the last 20 attempts) is kept; if the brain gets clearly worse, go back to it
        b.pushResult(caught)
        var champNote = ""
        val rate = b.rate20()
        if (rate >= 0.0) {
            val stamp = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            if (rate > b.bestRate + 1e-9) {
                b.bestRate = rate
                Macros.saveChampion(svc, id, b)
                champNote = "новый чемпион: ловит " + Math.round(rate * 100) + "% за последние 20 попыток"
            } else if (rate < b.bestRate - 0.25) {
                val ch = Macros.loadChampion(svc, id)
                if (ch != null) {
                    b.copyFrom(ch)
                    champNote = "стало хуже (" + Math.round(rate * 100) + "% против " + Math.round(b.bestRate * 100) + "% у чемпиона), вернул чемпиона"
                    Macros.note(svc, id, "[чемпион] $stamp $champNote")
                }
            }
        }
        Macros.saveBrain(svc, id, b)
        Macros.addTokens(svc, id, Math.round(r))
        svc.aiLast(r)
        val tot = Math.max(1.0, attemptSecs)
        val unseenPct = 100.0 * (unseenMs / 1000.0) / tot
        val sb = StringBuilder()
        sb.append(java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
        sb.append(" попытка №").append(b.attempts).append(": ").append(if (caught) "поймал" else "не поймал")
        sb.append(", токены ").append(Math.round(r)).append(", время ").append(Math.round(attemptSecs)).append(" с")
        sb.append(", шагов ").append(stepsN).append(", переключений ").append(attemptClicks)
        sb.append(", прогресс ").append(Math.round(attemptMaxProg * 100)).append("%")
        sb.append(", рыбы не видно ").append(Math.round(unseenPct)).append("% времени (").append(unseenBouts).append(" раз)")
        sb.append(", нейронов ").append(b.neurons).append(" из ").append(Brain.MAXH)
        if (halfN > 0) sb.append(", удочка ~").append(Math.round(100 * halfSum / halfN * 2)).append("% дорожки")
        if (fvN > 0) sb.append(", рыба ~").append(String.format(java.util.Locale.US, "%.2f", fvSum / fvN)).append(" дорожки/с")
        if (betterNote > 0.0) sb.append(", молодец: быстрее обычного на ").append(Math.round(betterNote * 10)).append("%")
        if (trialNote.isNotEmpty()) sb.append(". Проба: ").append(trialNote)
        if (champNote.isNotEmpty()) sb.append(". Чемпион: ").append(champNote)
        if (unseenPct > 25) sb.append(". Думаю: рыба часто пропадает (возможно, прячется внутри удочки), играю по догадке")
        if (attemptClicks > attemptSecs * 3.5) sb.append(". Думаю: слишком много переключений, нужно тыкать реже")
        if (!caught && attemptMaxProg < 0.3) sb.append(". Думаю: рыба убегала с самого начала, надо быстрее догонять")
        Macros.note(svc, id, sb.toString())
        Macros.note(
            svc, id, b.attempts.toString() + ";" + (if (caught) "поймал" else "нет") + ";" + Math.round(r) + ";" +
                Math.round(attemptSecs) + ";" + Math.round(attemptMaxProg * 100) + ";" + Math.round(unseenPct) + ";" +
                attemptClicks + ";" + b.neurons, "attempts"
        )
        if (b.attempts >= 10 && b.attempts % 5L == 0L) {
            Macros.progressLine(svc, id)?.let { Macros.note(svc, id, "[прогресс] $it") }
        }
        if (mistakes.isNotEmpty()) {
            Macros.note(svc, id, "Попытка №" + b.attempts + " (" + (if (caught) "поймал" else "не поймал") + "):\n" + mistakes.joinToString("\n"), "errors")
        }
    }

    private fun minigame(proj: FrameSource): Boolean {
        val t0 = now()
        val slipAtInit = if (rnd.nextDouble() < svc.pFail()) t0 + rr(2500, 6500) else Long.MAX_VALUE
        var slipAt = slipAtInit
        var slipUntil = 0L
        val hpt = svc.holdPoint(proj.w, proj.h)
        val hx = hpt.first + jit(6)
        val hy = hpt.second + jit(6)
        var holding = false
        var want = false
        var lastC = -1.0
        var lastT = 0L
        var inactiveSince = 0L
        var noBarsSince = 0L
        var swapAt = 0L
        var lastFish = -1.0
        var lastFishT = 0L
        var pf = -1.0
        var pft = 0L
        var fishV = 0.0
        var lastFx = -1.0
        var pend = -1.0
        var pendT = 0L
        var velS = 0.0
        var lastDbg = 0L
        var segHold = false
        var segT = 0L
        var segRefT = 0L
        var segRefC = 0.0
        val usePulse = svc.pulseOn()
        var acc = 0.5
        var slotEnd = 0L
        var slotHold = false
        var bias = 0.0
        var lastErr = 0.0
        var lastBiasT = 0L
        val trackL = proj.w * 0.319f
        val trackR = proj.w * 0.680f
        var played = false

        var firstC = Double.NaN
        var moved = false
        aiLog.clear()
        attemptZone = 0
        attemptClicks = 0
        attemptSteps = 0
        attemptMaxProg = 0.0
        mistakes.clear()
        unseenMs = 0L
        unseenBouts = 0
        halfSum = 0.0
        halfN = 0
        fvSum = 0.0
        fvN = 0
        var aiD = 1.0
        var lastStep: Brain.Step? = null
        var prevSwitch = false
        var prevInRod = false
        var liveT = t0
        var unseenFlag = false
        var prevT = t0
        var zoneT = t0
        val aiB = brain
        val aiLearning = aiB != null && brainId?.let { Macros.get(svc, it)?.learning } == true
        var aiX: FloatArray? = null
        var aiP = 0.5
        var aiPn = 0.5
        var aiLast = false
        var aiSwitchT = t0
        var lastFxQ = false
        var lastShakeCheck = t0
        var confX = -1.0
        var confT = 0L
        var jumpCand = -1.0
        var jumpN = 0
        if (aiB != null && aiLearning) {
            aiB.beginTrial(rnd)
            val tn = aiB.trialStartNote()
            if (tn.isNotEmpty()) brainId?.let { Macros.note(svc, it, "[нейроны] " + java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + tn) }
        }
        while (alive() && !resetFlag && now() - t0 < 90_000) {
            proj.next()
            val hint = if (lastFish >= 0 && now() - lastFishT < 1500) lastFish else -1.0
            val obs = proj.withFrame { Vision.observe(it, hint) }
            val t = now()
            if (obs == null) {
                nap(40)
                continue
            }
            if (aiB != null && obs.active) {
                val pr = proj.withFrame { Vision.progressFill(it) } ?: -1.0
                if (pr > attemptMaxProg) attemptMaxProg = pr
            }
            if (!obs.active) {
                if (inactiveSince == 0L) inactiveSince = t
                if (t - inactiveSince > 2500) break
                nap(40)
                continue
            }
            inactiveSince = 0L
            played = true
            val bars0 = obs.bars
            var bars = if (bars0 != null && !bars0.fishSeen) {
                val sx = proj.withFrame {
                    Vision.stickFish(it, bars0.center - bars0.half - 0.02 * proj.w, bars0.center + bars0.half + 0.02 * proj.w,
                        if (lastFish >= 0 && t - lastFishT < 1500) lastFish else bars0.center)
                } ?: -1.0
                // trust the marker found by its line only if it is inside the track and stays put for two looks in a row
                val inside = sx >= trackL && sx <= trackR
                val steady = sx >= 0 && stickPx >= 0 && t - stickPt < 400 && Math.abs(sx - stickPx) < 0.012 * proj.w
                if (sx >= 0) {
                    stickPx = sx
                    stickPt = t
                }
                if (sx >= 0 && inside && steady) Vision.Bars(bars0.center, bars0.half, sx, true, false) else bars0
            } else bars0
            // a fish cannot teleport: a "fish" that jumps far away right after the real one was seen (a bird, an icon)
            // is ignored unless it stays at the new place for several looks in a row
            if (bars != null && bars.fishSeen && confX >= 0 && t - confT < 700 && Math.abs(bars.fishX - confX) > 0.15 * (trackR - trackL)) {
                if (jumpCand >= 0 && Math.abs(bars.fishX - jumpCand) < 0.03 * proj.w) jumpN++ else {
                    jumpCand = bars.fishX
                    jumpN = 1
                }
                if (jumpN < 5) {
                    bars = Vision.Bars(bars.center, bars.half, bars.fishX, false, false)
                } else {
                    confX = bars.fishX
                    confT = t
                    jumpN = 0
                    jumpCand = -1.0
                }
            } else if (bars != null && bars.fishSeen) {
                confX = bars.fishX
                confT = t
                jumpN = 0
                jumpCand = -1.0
            }
            if (bars != null) {
                if (firstC.isNaN()) firstC = bars.center
                if (Math.abs(bars.center - firstC) > 0.012 * proj.w) moved = true
            }
            if (t - t0 > 2500 && t - lastShakeCheck > 2500 && (bars == null || !bars.fishSeen || !moved)) {
                // a "minigame" without a fish or movement while SHAKE is on the screen is a false alarm (a texture)
                lastShakeCheck = t
                val sb2 = proj.withFrame { it.toBitmap(0.45f) }
                val sp = if (sb2 != null) Ocr.findShake(sb2) else null
                sb2?.recycle()
                if (sp != null && sp[2] >= 2f) {
                    falseMiniUntil = now() + 8000
                    svc.status("не мини-игра: на экране SHAKE")
                    played = false
                    break
                }
            }
            if (!moved && t - t0 > 6000) {
                // six seconds and the bar never moved, even though it was held: not a real minigame
                falseMiniUntil = now() + 5000
                svc.status("не мини-игра (ложное срабатывание)")
                played = false
                break
            }
            if (svc.dbgOn() && t - lastDbg > 70) {
                lastDbg = t
                if (bars == null) {
                    svc.debug(floatArrayOf(trackL, trackR, Float.NaN, Float.NaN, Float.NaN, Float.NaN), proj.h)
                } else {
                    svc.debug(
                        floatArrayOf(
                            trackL, trackR,
                            (bars.center - bars.half).toFloat(), (bars.center + bars.half).toFloat(),
                            bars.center.toFloat(),
                            if (bars.fishSeen) bars.fishX.toFloat() else if (lastFx >= 0) lastFx.toFloat() else Float.NaN,
                            if (!bars.fishSeen && lastFx >= 0 && lastFxQShown) 1f else 0f
                        ), proj.h
                    )
                }
            }
            if (!svc.autoMini()) {
                // the player plays the minigame: only wait until it ends
                svc.status(if (bars == null) "мини-игра: ВИЖУ, полосу НЕ нашёл" else "мини-игра: смотрю")
                nap(80)
                continue
            }
            var wantNow: Boolean
            var pulseF = -1.0
            var how = "полоса"
            if (bars == null) {
                // lost the bar (boss covers it?): after a short wait press at random to catch on again
                if (noBarsSince == 0L) noBarsSince = t
                if (t - noBarsSince < 350) {
                    nap(40)
                    continue
                }
                if (t >= swapAt) {
                    want = !want
                    swapAt = t + rr(250, 600)
                }
                wantNow = want
                lastC = -1.0
                how = "полосу не нашёл"
            } else {
                noBarsSince = 0L
                val c = bars.center
                val dt = (t - lastT) / 1000.0
                val velRaw = if (lastC >= 0 && dt > 0.0 && dt < 0.4) (c - lastC) / dt else 0.0
                velS = 0.5 * velS + 0.5 * velRaw
                val vel = velS
                lastC = c
                lastT = t

                // measure the bar speed while held / released (auto-calibration)
                if (holding != segHold) {
                    segHold = holding
                    segT = t
                    segRefT = 0L
                }
                if (segRefT == 0L) {
                    if (t - segT >= 90) {
                        segRefT = t
                        segRefC = c
                    }
                } else if (t - segRefT >= 170) {
                    val m = 0.015 * proj.w
                    val ok = c - bars.half > trackL + m && c + bars.half < trackR - m &&
                        segRefC - bars.half > trackL + m && segRefC + bars.half < trackR - m
                    if (ok) {
                        val v = (c - segRefC) / ((t - segRefT) / 1000.0)
                        if (segHold && v > 0) {
                            vUp = if (nUp == 0) v else 0.7 * vUp + 0.3 * v
                            nUp++
                        } else if (!segHold && v < 0) {
                            vDn = if (nDn == 0) v else 0.7 * vDn + 0.3 * v
                            nDn++
                        }
                    }
                    segRefT = t
                    segRefC = c
                }

                // fish marker: a sudden jump of a marker that does not stick out of the track is probably
                // water texture: believe it only when it stays at the new place
                if (bars.fishSeen) {
                    val jump = lastFish >= 0 && t - lastFishT < 400 && Math.abs(bars.fishX - lastFish) > 0.08 * proj.w
                    if (jump && !bars.sure) {
                        if (pend >= 0 && Math.abs(bars.fishX - pend) < 0.02 * proj.w && t - pendT < 700) {
                            lastFish = bars.fishX
                            lastFishT = t
                            pend = -1.0
                        } else {
                            pend = bars.fishX
                            pendT = t
                        }
                    } else {
                        lastFish = bars.fishX
                        lastFishT = t
                        pend = -1.0
                    }
                }
                // fish speed (px/s) from the places where it was seen; when its mark is hidden the macro keeps
                // following the guessed place (shown as a red "?")
                if (lastFishT != pft && lastFishT > 0L) {
                    val dtf = (lastFishT - pft) / 1000.0
                    if (pft > 0L && dtf > 0.02 && dtf < 0.6) {
                        val vf = ((lastFish - pf) / dtf).coerceIn(-0.6 * proj.w, 0.6 * proj.w)
                        fishV = 0.6 * fishV + 0.4 * vf
                    }
                    pf = lastFish
                    pft = lastFishT
                }
                val seenNow = lastFish >= 0 && t - lastFishT < 150
                val predX = if (lastFish >= 0 && t - lastFishT < 2500)
                    (lastFish + fishV * (t - lastFishT) / 1000.0).coerceIn(trackL.toDouble(), trackR.toDouble())
                else -1.0
                // what is shown: the mark itself, or a red "?" at the guessed place when it was hidden for 0.12 s+
                if (seenNow) {
                    lastFx = lastFish
                    lastFxQ = false
                } else if (predX >= 0 && t - lastFishT >= 120) {
                    lastFx = predX
                    lastFxQ = true
                } else if (lastFish >= 0 && t - lastFishT < 120) {
                    lastFx = lastFish
                    lastFxQ = false
                } else {
                    lastFx = -1.0
                    lastFxQ = false
                }
                lastFxQShown = lastFxQ
                // what the control follows: the last seen place (as in 2.1.2)
                val fx = if (lastFish >= 0 && t - lastFishT < 1500) lastFish else -1.0
                val known = fx >= 0
                val wm = 0.012 * proj.w
                val atLeft = c - bars.half <= trackL + wm
                val atRight = c + bars.half >= trackR - wm
                val fishIn = fx >= 0 && Math.abs(fx - c) < bars.half * 0.95
                aiX = null
                run {
                    val dtm = t - prevT
                    prevT = t
                    halfSum += bars.half / (trackR - trackL).toDouble()
                    halfN++
                    if (fx >= 0 && Math.abs(fishV) > 0) {
                        fvSum += Math.abs(fishV) / (trackR - trackL).toDouble()
                        fvN++
                    }
                    if (!seenNowFlag(lastFish, lastFishT, t)) {
                        unseenMs += dtm.coerceIn(0L, 200L)
                        if (!unseenFlag) {
                            unseenFlag = true
                            unseenBouts++
                        }
                    } else unseenFlag = false
                    if (svc.zonesOn() && aiB != null) svc.zones(c.toFloat(), bars.half.toFloat(), trackL, trackR, proj.h * 0.835f)
                    if (aiB != null && t - liveT >= 500) {
                        liveT = t
                        val live = attemptZone.toDouble().coerceIn(-6.0, 6.0) + attemptMaxProg.coerceIn(0.0, 1.0) * 6.0 -
                            Math.min(8.0, attemptClicks * 0.15)
                        svc.aiLive(live)
                    }
                }
                if (known && t - zoneT >= 3000) {
                    zoneT = t
                    val d = Math.abs(fx - c) / bars.half
                    attemptZone += if (d < 0.1) 3 else if (d < 0.5) 2 else if (d < 1.0) 1 else -1
                }
                if (aiB != null && known) {
                    aiD = Math.abs(fx - c) / bars.half
                    // the AI macro: the net decides (hold chance), 10 numbers about the situation
                    val tw = (trackR - trackL).toDouble()
                    val x = FloatArray(Brain.NIN)
                    x[0] = Brain.clamp((fx - c) / bars.half / 4.0, -1.0, 1.0).toFloat()
                    x[1] = Brain.clamp(vel / (0.5 * proj.w), -1.0, 1.0).toFloat()
                    x[2] = Brain.clamp(fishV / (0.5 * proj.w), -1.0, 1.0).toFloat()
                    x[3] = ((c - bars.half - trackL) / tw).coerceIn(0.0, 1.0).toFloat()
                    x[4] = ((trackR - (c + bars.half)) / tw).coerceIn(0.0, 1.0).toFloat()
                    x[5] = if (seenNow) 1f else 0f
                    x[6] = Brain.clamp(bars.half / (0.1 * proj.w), 0.0, 2.0).toFloat()
                    x[7] = if (aiLast) 1f else 0f
                    // where the rod will be vs the fish in about 0.3 s (to brake before the fish instead of flying past it)
                    x[8] = Brain.clamp((fx + fishV * 0.3 - (c + vel * 0.3)) / bars.half / 4.0, -1.0, 1.0).toFloat()
                    // how long ago the last switch hold/release was (0 = just now, 1 = a second or more)
                    x[9] = ((t - aiSwitchT) / 1000.0).coerceIn(0.0, 1.0).toFloat()
                    // the pulse controller (as in the normal macro): short even pulses near the fish, long hold / release far away
                    val aiErr = fx - (c + vel * 0.10)
                    val aiF0 = if (calibrated()) (-vDn / (vUp - vDn)).coerceIn(0.3, 0.7) else 0.5
                    val aiFar = Math.max(bars.half * 1.0, 0.02 * proj.w)
                    val aiDt = (if (lastBiasT == 0L) 0L else (t - lastBiasT).coerceIn(0L, 200L)) / 1000.0
                    lastBiasT = t
                    if (aiErr * lastErr < 0) bias *= 0.5
                    lastErr = aiErr
                    bias = if (Math.abs(aiErr) > aiFar) bias * 0.9 else (bias + (aiErr / aiFar) * aiDt * 0.4).coerceIn(-0.2, 0.2)
                    val pc = Brain.clamp(duty(aiErr, (aiF0 + bias).coerceIn(0.1, 0.9), aiFar), 0.03, 0.97)
                    x[10] = (pc * 2.0 - 1.0).toFloat()
                    aiX = x
                    // the AI is a correction on top of the controller: the push of the net is added to the controller's logit
                    val zc = Math.log(pc / (1.0 - pc))
                    val zAll = zc + aiB.forwardZ(x).coerceIn(-1.5, 1.5) // the correction can bend the controller, not overrule it completely
                    val pAll = 1.0 / (1.0 + Math.exp(-zAll))
                    aiP = if (aiLearning) Brain.clamp(pAll, 0.03, 0.97) else pAll
                    pulseF = aiP
                    wantNow = aiP >= 0.5
                    how = if (aiOld) "ИИ (старые нажатия)" else "ИИ"
                } else if (usePulse && (atLeft || atRight) && fishIn) {
                    // the rod sits against a wall and the fish is inside it: no reason to press, just stay
                    pulseF = if (atRight) 1.0 else 0.0
                    wantNow = atRight
                    how = if (atRight) "у правой стенки, стою" else "у левой стенки, стою"
                } else if (!known && usePulse) {
                    // fish is hidden (most likely inside the bar): small careful pulses around "stand still"
                    val f0 = if (calibrated()) (-vDn / (vUp - vDn)).coerceIn(0.3, 0.7) else 0.5
                    pulseF = (f0 + bias + (rnd.nextDouble() - 0.5) * 0.12).coerceIn(0.0, 1.0)
                    wantNow = pulseF >= 0.5
                    how = "рыбки нет, подруливаю"
                } else if (!known) {
                    // fish is not visible (inside the bar / hidden): hover with alternating holds
                    if (t >= swapAt) {
                        want = !want
                        swapAt = t + rr(120, 260)
                    }
                    wantNow = want
                    how = "рыбки нет"
                } else {
                    val lead = if (usePulse) 0.10 else 0.12
                    val pred = c + vel * lead
                    var err = fx - pred
                    // "beginner" slips: now and then the macro gets distracted and loses the fish
                    if (t >= slipAt) {
                        if (slipUntil == 0L) slipUntil = t + rr(2500, 4000)
                        if (t < slipUntil) err = -err else slipAt = Long.MAX_VALUE
                    }
                    val th = bars.half * 0.15
                    if (usePulse) {
                        // the closer the rod is to the fish, the more often and the shorter the presses (100 ms steps);
                        // only a far fish gets a long hold / release. f0 = share of time that keeps the bar still.
                        val f0 = if (calibrated()) (-vDn / (vUp - vDn)).coerceIn(0.3, 0.7) else 0.5
                        val far = Math.max(bars.half * 1.0, 0.02 * proj.w)
                        val dtI = (if (lastBiasT == 0L) 0L else (t - lastBiasT).coerceIn(0L, 200L)) / 1000.0
                        lastBiasT = t
                        if (err * lastErr < 0) bias *= 0.5
                        lastErr = err
                        bias = if (Math.abs(err) > far) bias * 0.9 else (bias + (err / far) * dtI * 0.4).coerceIn(-0.2, 0.2)
                        pulseF = duty(err, (f0 + bias).coerceIn(0.1, 0.9), far)
                        wantNow = pulseF >= 0.5
                        how = if (Math.abs(err) > far * 0.8) "далеко" else if (calibrated()) "импульсы" else "импульсы, калибровка"
                    } else {
                        wantNow = if (err > th) true else if (err < -th) false else want
                        how = "как в 0.1.7"
                    }
                }
            }
            want = wantNow
            svc.status("мини-игра: " + how + (if (bars != null && bars.fishSeen) ", рыбка есть" else "") +
                ", " + (if (holding) "ЗАЖАТО" else "отпущено"))

            if (pulseF >= 0.0) {
                // 100 ms steps (shorter presses do nothing in the game): the share is spread evenly over the steps
                if (t >= slotEnd) {
                    val ax = aiX
                    if (ax != null) {
                        // AI: sample the step from its hold chance while learning (it has to try things), else the likelier one
                        // even pulses (the chance is spread over the steps, like a person tapping); while learning
                        // now and then (5 %) the opposite is tried, so there is something new to learn from
                        acc += aiP
                        slotHold = acc >= 1.0
                        if (slotHold) acc -= 1.0
                        if (aiLearning && rnd.nextDouble() < 0.05) slotHold = !slotHold
                        // judge the previous step by what came after it: fish near the rod's centre is good, a useless
                        // switch costs a little (only a tenth of the full price at the start), a fish that just
                        // slipped out of the rod is that step's mistake
                        val ls = lastStep
                        if (ls != null) {
                            val z = if (aiD < 0.1) 3 else if (aiD < 0.5) 2 else if (aiD < 1.0) 1 else -1
                            val pen = 0.01 + 0.04 * Math.min(brain?.attempts ?: 0L, 200L) / 200.0
                            ls.r = z / 10.0 - (if (prevSwitch) pen else 0.0) - (if (prevInRod && aiD > 1.1) 0.3 else 0.0)
                            if (prevInRod && aiD > 1.1 && mistakes.size < 12) {
                                mistakes.add("  " + String.format(java.util.Locale.US, "%.1f", (now() - t0) / 1000.0) + " с: после шага «" +
                                    (if (ls.a) "зажать" else "отпустить") + "» рыба вылетела из удочки (теперь " +
                                    String.format(java.util.Locale.US, "%.1f", aiD) + " полуширин от центра, шанс зажать был " +
                                    String.format(java.util.Locale.US, "%.2f", ls.p) + ")")
                            }
                        }
                        val ns = Brain.Step(ax, slotHold, aiP)
                        if (aiLearning && aiLog.size < 6000) aiLog.add(ns)
                        lastStep = ns
                        prevSwitch = slotHold != aiLast
                        prevInRod = aiD < 1.0
                        attemptSteps++
                        if (slotHold != aiLast) {
                            attemptClicks++
                            aiSwitchT = t
                        }
                        aiLast = slotHold
                    } else {
                        acc += pulseF
                        slotHold = acc >= 1.0
                        if (slotHold) acc -= 1.0
                    }
                    slotEnd = t + (if (aiOld) rr(25, 35) else rr(100, 115))
                }
                wantNow = slotHold
                want = wantNow
            }
            if (wantNow && !holding) {
                svc.holdDown(hx, hy)
                holding = true
            } else if (!wantNow && holding) {
                svc.holdUp()
                holding = false
            }
            nap(rr(15, 25).toLong())
        }
        svc.holdUp()
        svc.debug(null, proj.h)
        svc.status(null)
        attemptSecs = (now() - t0) / 1000.0
        if (!(played && moved)) brain?.cancelTrial()
        return played && moved
    }
}
