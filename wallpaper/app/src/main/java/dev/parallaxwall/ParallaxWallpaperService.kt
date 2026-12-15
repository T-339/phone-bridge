package dev.parallaxwall

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

class ParallaxWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = ParallaxEngine()

    inner class ParallaxEngine : Engine(), SensorEventListener {
        private val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        private val sm = getSystemService(SENSOR_SERVICE) as SensorManager
        private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private val lock = Any()

        private var bitmap: Bitmap? = null
        private var w = 0
        private var h = 0
        private var surfaceOk = false

        private var ox = 0f
        private var oy = 0f
        private var lastT = 0L
        private var drawnX = Float.NaN
        private var drawnY = Float.NaN

        @Volatile private var strength = 5
        @Volatile private var invert = false

        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 46f
        }
        private val matrix = Matrix()

        private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "imageVersion" -> handler?.post { loadBitmap(); draw(true) }
                "strength", "invert" -> handler?.post { readSettings(); draw(true) }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            val t = HandlerThread("parallax").also { it.start() }
            thread = t
            handler = Handler(t.looper)
            readSettings()
            handler?.post { loadBitmap() }
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }

        override fun onDestroy() {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            sm.unregisterListener(this)
            thread?.quitSafely()
            thread = null
            handler = null
            synchronized(lock) {
                bitmap?.recycle()
                bitmap = null
            }
            super.onDestroy()
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            synchronized(lock) {
                w = width
                h = height
                surfaceOk = true
            }
            handler?.post { draw(true) }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            synchronized(lock) { surfaceOk = false }
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            if (visible) {
                lastT = 0L
                gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler) }
                handler?.post { draw(true) }
            } else {
                sm.unregisterListener(this)
            }
        }

        private fun readSettings() {
            strength = prefs.getInt("strength", 5).coerceIn(1, 10)
            invert = prefs.getBoolean("invert", false)
        }

        private fun loadBitmap() {
            val f = File(filesDir, "bg.jpg")
            val fresh = if (f.exists()) try {
                BitmapFactory.decodeFile(f.path)
            } catch (e: Throwable) {
                null
            } else null
            val old: Bitmap?
            synchronized(lock) {
                old = bitmap
                bitmap = fresh
            }
            old?.recycle()
        }

        override fun onSensorChanged(event: SensorEvent) {
            val t = event.timestamp
            if (lastT == 0L) {
                lastT = t
                return
            }
            val dt = (t - lastT) / 1e9f
            lastT = t
            if (dt <= 0f || dt > 0.2f) return

            val s = if (invert) -1f else 1f
            ox += s * event.values[1] * dt / 0.35f
            oy += s * event.values[0] * dt / 0.35f
            val decay = exp(-dt / 1.2f)
            ox = (ox * decay).coerceIn(-1f, 1f)
            oy = (oy * decay).coerceIn(-1f, 1f)
            draw(false)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        private fun draw(force: Boolean) {
            synchronized(lock) {
                if (!surfaceOk || w == 0 || h == 0) return
                val m = strength * 0.012f
                val dx = ox * m * w
                val dy = oy * m * h
                if (!force && abs(dx - drawnX) < 0.5f && abs(dy - drawnY) < 0.5f) return
                val c = try {
                    surfaceHolder.lockHardwareCanvas()
                } catch (e: Exception) {
                    null
                } ?: return
                try {
                    drawFrame(c, dx, dy, m)
                } finally {
                    try {
                        surfaceHolder.unlockCanvasAndPost(c)
                    } catch (e: Exception) {
                    }
                }
                drawnX = dx
                drawnY = dy
            }
        }

        private fun drawFrame(c: Canvas, dx: Float, dy: Float, m: Float) {
            val bmp = bitmap
            if (bmp == null || bmp.isRecycled) {
                val p = Paint().apply {
                    shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.rgb(20, 24, 40), Color.rgb(5, 5, 10), Shader.TileMode.CLAMP)
                }
                c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
                c.drawText("Open Parallax Wallpaper to pick a picture", w / 2f, h / 2f, textPaint)
                return
            }
            val scale = max(w / bmp.width.toFloat(), h / bmp.height.toFloat()) * (1f + 2f * m)
            matrix.reset()
            matrix.setScale(scale, scale)
            matrix.postTranslate((w - bmp.width * scale) / 2f + dx, (h - bmp.height * scale) / 2f + dy)
            c.drawBitmap(bmp, matrix, paint)
        }
    }
}
