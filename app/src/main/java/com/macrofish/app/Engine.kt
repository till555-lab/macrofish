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

    private fun now() = System.currentTimeMillis()
    private fun rr(a: Int, b: Int) = a + rnd.nextInt(b - a + 1)
    private fun jit(v: Int) = (rnd.nextInt(2 * v + 1) - v).toFloat()
    private fun nap(ms: Long) {
        Thread.sleep(ms)
    }

    fun start() {
        if (running) return
        running = true
        fgAt = 0L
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

    private fun pauseMs(ms: Long) {
        var left = ms
        while (left > 0 && alive()) {
            val s = minOf(left, 120L)
            nap(s)
            left -= s
        }
    }

    private fun loop() {
        val proj = ProjectionService.instance
        if (proj == null) {
            svc.toast("Нет записи экрана. Откройте MacroFish заново.")
            return
        }
        var fails = 0
        var nextAfk = now() + svc.afkMs()
        while (alive()) {
            if (!proj.ensureDisplay()) {
                svc.toast("Не удалось начать запись экрана.")
                return
            }
            if (svc.afkOn() && now() >= nextAfk) {
                jump(proj)
                nextAfk = now() + svc.afkMs()
            }
            if (svc.autoCast()) {
                svc.status("заброс")
                cast(proj)
            }
            if (!alive()) break
            svc.status("жду SHAKE / мини-игру")
            if (waitShake(proj)) {
                fails = 0
                minigame(proj)
                svc.status("пауза после рыбы")
                pauseMs(svc.gapMs())
            } else {
                if (!alive()) break
                if (svc.autoCast()) {
                    fails++
                    if (fails >= 4) {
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

    private fun castPoint(proj: ProjectionService): FloatArray {
        val p = svc.castPoint(proj.w, proj.h)
        return floatArrayOf(p.first + jit(8), p.second + jit(8))
    }

    /** One long press on the cast button. Length comes from the menu (random around it if enabled). */
    private fun cast(proj: ProjectionService) {
        val p = castPoint(proj)
        svc.tap(p[0], p[1], svc.castDuration())
        pause(700, 1000)
    }

    private fun reelIn(proj: ProjectionService) {
        val p = castPoint(proj)
        svc.tap(p[0], p[1], rr(50, 90).toLong())
    }

    private fun jump(proj: ProjectionService) {
        svc.afkJump(proj.w, proj.h)
    }

    /** Taps SHAKE (found by its text) until the reel minigame shows up. */
    private fun waitShake(proj: ProjectionService): Boolean {
        val t0 = now()
        var shakes = 0
        var lastSeen = now()
        var miss = 0
        var lastX = -100f
        var lastY = -100f
        while (alive()) {
            val obs = proj.withFrame { Vision.observe(it) }
            if (obs != null && obs.active) return true
            if (!svc.autoShake()) {
                // SHAKE is pressed by the player: just wait for the minigame
                if (now() - t0 > 120_000) return false
                nap(80)
                continue
            }
            // an inventory opened by a stray tap: close it with the red X
            val inv = proj.withFrame { Vision.inventoryOpen(it) }
            if (inv == true) {
                svc.tap(proj.w * 0.796f + jit(6), proj.h * 0.301f + jit(6), rr(50, 90).toLong())
                pause(500, 800)
                continue
            }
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
                }
                bmp.recycle()
            }
            svc.status(if (px >= 0f) "SHAKE найден, жму" else "SHAKE: не вижу")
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
                pause(180, 300)
                continue
            }
            miss++
            if (shakes == 0 && now() - t0 > 14000) return false
            if (shakes > 0 && now() - lastSeen > 4500) return false
            nap(80)
        }
        return false
    }

    /**
     * Keeps the rod bar under the fish marker with a REAL hold (one long press): hold = the bar goes
     * right, release = it goes left. If the bar cannot be seen, it presses at random for a while.
     */
    private fun minigame(proj: ProjectionService) {
        val t0 = now()
        val slipAtInit = if (rnd.nextDouble() < svc.pFail()) t0 + rr(2500, 6500) else Long.MAX_VALUE
        var slipAt = slipAtInit
        var slipUntil = 0L
        val hx = proj.w * 0.70f + jit(12)
        val hy = proj.h * 0.30f + jit(12)
        var holding = false
        var want = false
        var lastC = -1.0
        var lastT = 0L
        var inactiveSince = 0L
        var noBarsSince = 0L
        var swapAt = 0L
        var lastFish = -1.0
        var lastFishT = 0L
        var velS = 0.0
        var lastDbg = 0L
        val trackL = proj.w * 0.319f
        val trackR = proj.w * 0.680f

        while (alive() && now() - t0 < 90_000) {
            val obs = proj.withFrame { Vision.observe(it) }
            val t = now()
            if (obs == null) {
                nap(40)
                continue
            }
            if (!obs.active) {
                if (inactiveSince == 0L) inactiveSince = t
                if (t - inactiveSince > 2500) break
                nap(40)
                continue
            }
            inactiveSince = 0L
            val bars = obs.bars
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
                            if (bars.fishSeen) bars.fishX.toFloat() else Float.NaN
                        ), proj.h
                    )
                }
            }
            svc.status(
                if (bars == null) "мини-игра: ВИЖУ, полосу НЕ нашёл"
                else "мини-игра: полоса " + (if (bars.fishSeen) "и рыбка есть" else "есть, рыбки нет") +
                    ", " + (if (holding) "ЗАЖАТО" else "отпущено")
            )
            if (!svc.autoMini()) {
                // the player plays the minigame: only wait until it ends
                nap(80)
                continue
            }
            var wantNow: Boolean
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
            } else {
                noBarsSince = 0L
                val c = bars.center
                val dt = (t - lastT) / 1000.0
                val velRaw = if (lastC >= 0 && dt > 0.0 && dt < 0.4) (c - lastC) / dt else 0.0
                velS = 0.5 * velS + 0.5 * velRaw
                val vel = velS
                lastC = c
                lastT = t
                if (bars.fishSeen) {
                    lastFish = bars.fishX
                    lastFishT = t
                }
                val known = bars.fishSeen || (lastFish >= 0 && t - lastFishT < 1500)
                if (!known) {
                    // fish is not visible (inside the bar / hidden): hover with alternating holds
                    if (t >= swapAt) {
                        want = !want
                        swapAt = t + rr(120, 260)
                    }
                    wantNow = want
                } else {
                    val fx = if (bars.fishSeen) bars.fishX else lastFish
                    val pred = c + vel * 0.12
                    val th = bars.half * 0.15
                    wantNow = if (pred < fx - th) true else if (pred > fx + th) false else want
                }

                // "beginner" slips: now and then the macro gets distracted and loses the fish
                if (t >= slipAt) {
                    if (slipUntil == 0L) slipUntil = t + rr(2500, 4000)
                    if (t < slipUntil) wantNow = !wantNow else slipAt = Long.MAX_VALUE
                }
            }
            want = wantNow

            if (wantNow && !holding) {
                svc.holdDown(hx, hy)
                holding = true
            } else if (!wantNow && holding) {
                svc.holdUp()
                holding = false
            }
            nap(rr(20, 35).toLong())
        }
        svc.holdUp()
        svc.debug(null, proj.h)
        svc.status(null)
    }
}
