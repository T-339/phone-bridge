package dev.parallaxwall

import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Live orange code-rain tunnel, drawn in real time by a shader (assets/tunnel.frag).
 * It never repeats: the tunnel scroll and the rain are periodic so there is no loop seam,
 * and the rare flares are random, so no two minutes are the same.
 */
class TunnelWallpaperService : WallpaperService() {

    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, e ->
            recordError("crash on ${th.name}", e)
            prev?.uncaughtException(th, e)
        }
    }

    fun recordError(where: String, e: Throwable) {
        try {
            java.io.File(filesDir, "error.txt").writeText(
                java.util.Date().toString() + " " + where + "\n" + Log.getStackTraceString(e).take(1500)
            )
        } catch (_: Throwable) {
        }
    }

    override fun onCreateEngine(): Engine = TunnelEngine()

    inner class TunnelEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        private val sm = getSystemService(SENSOR_SERVICE) as SensorManager
        private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private var choreographer: Choreographer? = null

        private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
        private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
        private var config: EGLConfig? = null
        private var prog = 0
        private var progFailed = false
        private var locRes = 0
        private var locScroll = 0
        private var locU = 0
        private var locVP = 0
        private var locFA = 0
        private var locFS = 0
        private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
        }

        private var w = 0
        private var h = 0
        private var visible = false
        private var surfaceOk = false
        private var running = false

        private var lastDrawNs = 0L
        private var time = 0.0
        private var scroll = 0.0
        private var ox = 0f
        private var oy = 0f
        private var lastSensorT = 0L
        private var strength = 5
        private var invert = false

        private val rng = Random()
        private val flareA = FloatArray(12)   // x, y, age, kind for each of 3 flares
        private val flareS = FloatArray(3)
        private var sinceFlare = 0f
        private var testKind = 1

        private fun safe(where: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                recordError(where, t)
            }
        }

        private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "strength", "invert" -> handler?.post { readSettings() }
                "flareTest" -> handler?.post {
                    spawnFlare(testKind)
                    testKind = if (testKind == 1) 2 else 1
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            val t = HandlerThread("tunnel").also { it.start() }
            thread = t
            handler = Handler(t.looper).also { it.post { choreographer = Choreographer.getInstance() } }
            readSettings()
            // Draw at about 60% resolution: it is a soft background, and it saves battery.
            val dm = resources.displayMetrics
            val sw = min(dm.widthPixels, dm.heightPixels)
            val sh = max(dm.widthPixels, dm.heightPixels)
            surfaceHolder.setFixedSize((sw * 0.6f).toInt(), (sh * 0.6f).toInt())
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }

        override fun onDestroy() {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            sm.unregisterListener(this)
            val latch = CountDownLatch(1)
            handler?.post {
                running = false
                choreographer?.removeFrameCallback(this)
                safe("teardown") { teardownEgl() }
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
            thread?.quitSafely()
            thread = null
            handler = null
            super.onDestroy()
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            val surface = holder.surface
            handler?.post {
                safe("surfaceChanged") {
                    w = width
                    h = height
                    surfaceOk = setupEgl(surface)
                    updateRunning()
                }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            val latch = CountDownLatch(1)
            handler?.post {
                surfaceOk = false
                updateRunning()
                safe("destroySurface") { destroyEglSurface() }
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            handler?.post {
                this.visible = visible
                if (visible) {
                    lastSensorT = 0L
                    safe("sensor") { gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler) } }
                } else {
                    sm.unregisterListener(this)
                }
                safe("visibility") { updateRunning() }
            }
        }

        private fun readSettings() {
            strength = prefs.getInt("strength", 5).coerceIn(1, 10)
            invert = prefs.getBoolean("invert", false)
        }

        private fun updateRunning() {
            val should = visible && surfaceOk && !progFailed
            if (should && !running) {
                running = true
                lastDrawNs = 0L
                choreographer?.postFrameCallback(this)
            } else if (!should && running) {
                running = false
                choreographer?.removeFrameCallback(this)
            }
        }

        // ---- EGL / GL setup ----

        private fun setupEgl(surface: Surface): Boolean {
            destroyEglSurface()
            if (dpy == EGL14.EGL_NO_DISPLAY) {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val v = IntArray(2)
                if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) return false
                val attribs = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE
                )
                val cfgs = arrayOfNulls<EGLConfig>(1)
                val n = IntArray(1)
                if (!EGL14.eglChooseConfig(dpy, attribs, 0, cfgs, 0, 1, n, 0) || n[0] < 1) return false
                config = cfgs[0]
                ctx = EGL14.eglCreateContext(
                    dpy, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
                )
            }
            surf = EGL14.eglCreateWindowSurface(dpy, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (surf == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return false
            EGL14.eglSwapInterval(dpy, 1)
            if (prog == 0 && !progFailed) buildProgram()
            GLES20.glViewport(0, 0, w, h)
            return !progFailed
        }

        private fun destroyEglSurface() {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
            }
            surf = EGL14.EGL_NO_SURFACE
        }

        private fun teardownEgl() {
            destroyEglSurface()
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglTerminate(dpy)
            }
            dpy = EGL14.EGL_NO_DISPLAY
            ctx = EGL14.EGL_NO_CONTEXT
            prog = 0
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                Log.e("Tunnel", "Shader compile failed: " + GLES20.glGetShaderInfoLog(s))
                GLES20.glDeleteShader(s)
                return 0
            }
            return s
        }

        private fun buildProgram() {
            val vs = compile(GLES20.GL_VERTEX_SHADER, assets.open("tunnel.vert").bufferedReader().use { it.readText() })
            val fs = compile(GLES20.GL_FRAGMENT_SHADER, assets.open("tunnel.frag").bufferedReader().use { it.readText() })
            if (vs == 0 || fs == 0) {
                progFailed = true
                return
            }
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, vs)
            GLES20.glAttachShader(p, fs)
            GLES20.glBindAttribLocation(p, 0, "aPos")
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) {
                Log.e("Tunnel", "Program link failed: " + GLES20.glGetProgramInfoLog(p))
                progFailed = true
                return
            }
            prog = p
            locRes = GLES20.glGetUniformLocation(p, "uRes")
            locScroll = GLES20.glGetUniformLocation(p, "uScroll")
            locU = GLES20.glGetUniformLocation(p, "uU")
            locVP = GLES20.glGetUniformLocation(p, "uVP")
            locFA = GLES20.glGetUniformLocation(p, "uFA")
            locFS = GLES20.glGetUniformLocation(p, "uFS")
        }

        // ---- per-frame ----

        override fun doFrame(frameTimeNanos: Long) = safe("doFrame") { doFrameInner(frameTimeNanos) }

        private fun doFrameInner(frameTimeNanos: Long) {
            if (!running) return
            choreographer?.postFrameCallback(this)
            if (lastDrawNs != 0L && frameTimeNanos - lastDrawNs < 30_000_000L) return  // about 30 fps
            val dt = if (lastDrawNs == 0L) 0.033f else min((frameTimeNanos - lastDrawNs) / 1e9f, 0.1f)
            lastDrawNs = frameTimeNanos
            update(dt)
            render()
        }

        private fun update(dt: Float) {
            time += dt
            scroll = (scroll + 0.6 * dt) % 7.0
            val decay = exp(-dt / 1.2f)
            ox = (ox * decay).coerceIn(-1f, 1f)
            oy = (oy * decay).coerceIn(-1f, 1f)

            for (i in 0 until 3) {
                if (flareA[i * 4 + 3] > 0f) {
                    flareA[i * 4 + 2] += dt
                    val life = if (flareA[i * 4 + 3] < 1.5f) 0.8f else 4.0f
                    if (flareA[i * 4 + 2] > life) flareA[i * 4 + 3] = 0f
                }
            }
            // Rare random flares: about one every 75 seconds on average, never closer than 12 s apart.
            sinceFlare += dt
            if (sinceFlare > 12f && rng.nextFloat() < dt / 75f) {
                spawnFlare(if (rng.nextFloat() < 0.28f) 2 else 1)
            }
        }

        private fun spawnFlare(kind: Int) {
            val i = (0 until 3).firstOrNull { flareA[it * 4 + 3] == 0f } ?: return
            var x: Float
            var y: Float
            var tries = 0
            do {
                x = (rng.nextFloat() * 2f - 1f) * 0.85f
                y = (rng.nextFloat() * 2f - 1f) * 1.6f
                tries++
            } while (x * x + y * y * 0.25f < 0.14f && tries < 20)   // keep it off centre
            flareA[i * 4] = x
            flareA[i * 4 + 1] = y
            flareA[i * 4 + 2] = 0f
            flareA[i * 4 + 3] = kind.toFloat()
            flareS[i] = rng.nextFloat()
            sinceFlare = 0f
        }

        private fun render() {
            if (prog == 0 || surf == EGL14.EGL_NO_SURFACE) return
            val k = strength * 0.025f
            val s = if (invert) -1f else 1f
            GLES20.glUseProgram(prog)
            GLES20.glUniform2f(locRes, w.toFloat(), h.toFloat())
            GLES20.glUniform1f(locScroll, scroll.toFloat())
            GLES20.glUniform1f(locU, ((time % 60.0) / 60.0).toFloat())
            GLES20.glUniform2f(locVP, s * ox * k, s * oy * k)
            GLES20.glUniform4fv(locFA, 3, flareA, 0)
            GLES20.glUniform1fv(locFS, 3, flareS, 0)
            GLES20.glEnableVertexAttribArray(0)
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(dpy, surf)
        }

        // ---- tilt ----

        override fun onSensorChanged(event: SensorEvent) {
            val t = event.timestamp
            if (lastSensorT == 0L) {
                lastSensorT = t
                return
            }
            val dt = (t - lastSensorT) / 1e9f
            lastSensorT = t
            if (dt <= 0f || dt > 0.2f) return
            ox = (ox + event.values[1] * dt / 0.35f).coerceIn(-1f, 1f)
            oy = (oy + event.values[0] * dt / 0.35f).coerceIn(-1f, 1f)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
}
