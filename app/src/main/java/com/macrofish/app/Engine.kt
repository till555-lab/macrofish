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
            cast(proj)
            if (!alive()) break
            if (waitShake(proj)) {
                fails = 0
                minigame(proj)
                pauseMs(svc.gapMs())
            } else {
                if (!alive()) break
                fails++
                if (fails >= 4) {
                    svc.toast("Не вижу воды: кнопка SHAKE не появляется. Макрос остановлен.")
                    return
                }
                reelIn(proj)
                pauseMs(svc.gapMs())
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
     * Keeps the rod bar under the fish marker. The press is a long hold whose length grows with the
     * distance (short near the middle). The macro also learns which way "hold" moves the bar.
     * If the bar cannot be seen, it presses at random for a while until it finds it again.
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
        var holdRight = true      // does holding move the bar to the right?
        var holdStartC = -1.0
        var holdStartT = 0L
        var wrong = 0

        while (alive() && now() - t0 < 90_000) {
            val obs = proj.withFrame { Vision.observe(it) }
            val t = now()
            if (obs == null) {
                nap(40)
                continue
            }
            if (!obs.active) {
                if (inactiveSince == 0L) inactiveSince = t
                if (t - inactiveSince > 700) break
                nap(40)
                continue
            }
            inactiveSince = 0L
            val bars = obs.bars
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
                    swapAt = t + rr(120, 320)
                }
                svc.holdMs = 160L
                wantNow = want
                lastC = -1.0
                holdStartC = -1.0
            } else {
                noBarsSince = 0L
                val c = bars.center
                val dt = (t - lastT) / 1000.0
                val vel = if (lastC >= 0 && dt > 0.0 && dt < 0.4) (c - lastC) / dt else 0.0
                lastC = c
                lastT = t
                if (bars.fishSeen) {
                    lastFish = bars.fishX
                    lastFishT = t
                }

                // learn the direction: while holding, which way does the bar really go?
                if (holding) {
                    if (holdStartC < 0) {
                        holdStartC = c
                        holdStartT = t
                    } else if (t - holdStartT > 280) {
                        val moved = (c - holdStartC) * (if (holdRight) 1 else -1)
                        val minMove = 0.012 * proj.w
                        if (moved < -minMove) {
                            wrong++
                            if (wrong >= 2) {
                                holdRight = !holdRight
                                wrong = 0
                            }
                        } else if (moved > minMove) {
                            wrong = 0
                        }
                        holdStartC = c
                        holdStartT = t
                    }
                } else {
                    holdStartC = -1.0
                }

                val known = bars.fishSeen || (lastFish >= 0 && t - lastFishT < 500)
                if (!known) {
                    // fish is not visible (inside the bar / hidden): hover with short alternating presses
                    if (t >= swapAt) {
                        want = !want
                        swapAt = t + rr(90, 170)
                    }
                    svc.holdMs = 140L
                    wantNow = want
                } else {
                    val fx = if (bars.fishSeen) bars.fishX else lastFish
                    val pred = c + vel * 0.12
                    val th = bars.half * 0.12
                    // err > 0: the bar must move right
                    val err = fx - pred
                    val needHold = if (holdRight) err > th else err < -th
                    val needRelease = if (holdRight) err < -th else err > th
                    wantNow = if (needHold) true else if (needRelease) false else want
                    // long press when far, short when close to the middle
                    val far = Math.abs(err) / bars.half
                    svc.holdMs = (120 + far * 240).toLong().coerceIn(120L, 420L)
                }

                // "beginner" slips: now and then the macro gets distracted and loses the fish
                if (t >= slipAt) {
                    if (slipUntil == 0L) slipUntil = t + rr(2500, 4000)
                    if (t < slipUntil) wantNow = !wantNow else slipAt = Long.MAX_VALUE
                }
                if (rnd.nextInt(100) < 3) wantNow = want
            }
            want = wantNow

            if (wantNow && !holding) {
                svc.holdDown(hx, hy)
                holding = true
            } else if (!wantNow && holding) {
                svc.holdUp()
                holding = false
            }
            nap(rr(25, 45).toLong())
        }
        svc.holdUp()
    }
}
