package com.macrofish.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import java.nio.ByteBuffer

/** One captured screen frame (RGBA_8888), read straight from the image buffer. */
class Frame(
    private val buf: ByteBuffer,
    private val rowStride: Int,
    private val pixelStride: Int,
    val w: Int,
    val h: Int
) {
    fun r(x: Int, y: Int): Int = buf.get(y * rowStride + x * pixelStride).toInt() and 0xFF
    fun g(x: Int, y: Int): Int = buf.get(y * rowStride + x * pixelStride + 1).toInt() and 0xFF
    fun b(x: Int, y: Int): Int = buf.get(y * rowStride + x * pixelStride + 2).toInt() and 0xFF

    fun toBitmap(scale: Float): Bitmap {
        val full = Bitmap.createBitmap(rowStride / pixelStride, h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        full.copyPixelsFromBuffer(buf)
        val cropped = Bitmap.createBitmap(full, 0, 0, w, h)
        val scaled = Bitmap.createScaledBitmap(cropped, (w * scale).toInt(), (h * scale).toInt(), true)
        if (cropped !== full) full.recycle()
        if (scaled !== cropped) cropped.recycle()
        return scaled
    }
}

class ProjectionService : Service(), FrameSource {

    companion object {
        @Volatile
        var instance: ProjectionService? = null
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "macrofish"
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var held: Image? = null

    @Volatile
    override var w = 0

    @Volatile
    override var h = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "MacroFish", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("MacroFish")
            .setContentText("Работает на устройстве, без интернета")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    release()
                    val svc = MacroService.instance
                    if (svc != null && !svc.exited) {
                        svc.engine.stop()
                        svc.say("Запись экрана оборвалась. Нажми ▶ ВКЛЮЧИТЬ, чтобы разрешить её снова.")
                    }
                }
            }, Handler(Looper.getMainLooper()))
            projection = p
            instance = this
        } catch (e: Throwable) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Creates (or resizes) the virtual display so it matches the current screen size. */
    @Suppress("DEPRECATION")
    @Synchronized
    override fun ensureDisplay(): Boolean {
        val p = projection ?: return false
        val dm = DisplayMetrics()
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val nw = dm.widthPixels
        val nh = dm.heightPixels
        if (display != null && reader != null && nw == w && nh == h) return true
        val nr = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 3)
        try {
            val d = display
            if (d == null) {
                display = p.createVirtualDisplay(
                    "macrofish", nw, nh, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, nr.surface, null, null
                )
            } else {
                d.resize(nw, nh, dm.densityDpi)
                d.surface = nr.surface
            }
        } catch (e: Throwable) {
            nr.close()
            return false
        }
        try { held?.close() } catch (_: Throwable) {}
        held = null
        try { reader?.close() } catch (_: Throwable) {}
        reader = nr
        w = nw
        h = nh
        return true
    }

    /** Runs [block] on the newest frame. Returns null if no frame has arrived yet. */
    @Synchronized
    override fun <T> withFrame(block: (Frame) -> T): T? {
        val rd = reader ?: return null
        try {
            val im = rd.acquireLatestImage()
            if (im != null) {
                try { held?.close() } catch (_: Throwable) {}
                held = im
            }
        } catch (_: Throwable) {
        }
        val im = held ?: return null
        // privacy: only Roblox frames are ever looked at; anything else counts as black
        val svc = MacroService.instance
        if (svc != null && !svc.robloxFg) return null
        val pl = im.planes[0]
        return block(Frame(pl.buffer, pl.rowStride, pl.pixelStride, im.width, im.height))
    }

    @Synchronized
    private fun release() {
        instance = null
        try { held?.close() } catch (_: Throwable) {}
        held = null
        try { display?.release() } catch (_: Throwable) {}
        display = null
        try { reader?.close() } catch (_: Throwable) {}
        reader = null
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }
}
