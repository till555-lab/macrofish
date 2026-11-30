package com.macrofish.app

import android.os.Build
import java.nio.ByteBuffer

/** Where the macro gets its screen pictures from: screen recording (fast) or accessibility screenshots (about 1 per second). */
interface FrameSource {
    val w: Int
    val h: Int
    fun ensureDisplay(): Boolean

    /** The next withFrame() must bring a fresh picture. */
    fun next() {}

    fun <T> withFrame(block: (Frame) -> T): T?
}

/** "No screen recording" mode: one accessibility screenshot per second, looked at in memory and thrown away. */
class ShotSource(private val svc: MacroService) : FrameSource {
    @Volatile
    override var w = 0

    @Volatile
    override var h = 0
    private var frame: Frame? = null
    private var lastAt = 0L
    private var stale = true

    override fun ensureDisplay(): Boolean {
        val s = svc.screenSize()
        if (w == 0) {
            w = s[0]
            h = s[1]
        }
        return Build.VERSION.SDK_INT >= 30
    }

    override fun next() {
        stale = true
    }

    override fun <T> withFrame(block: (Frame) -> T): T? {
        if (!svc.robloxFg) return null
        if (frame == null || stale) {
            val wait = 1000 - (System.currentTimeMillis() - lastAt)
            if (wait > 0) Thread.sleep(wait)
            val b = svc.grab()
            lastAt = System.currentTimeMillis()
            if (b != null) {
                val bw = b.width
                val bh = b.height
                val buf = ByteBuffer.allocate(bw * bh * 4)
                b.copyPixelsToBuffer(buf)
                buf.rewind()
                b.recycle()
                frame = Frame(buf, bw * 4, 4, bw, bh)
                w = bw
                h = bh
                stale = false
            }
        }
        val f = frame ?: return null
        if (System.currentTimeMillis() - lastAt > 3500) return null
        return block(f)
    }
}
