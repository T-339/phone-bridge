package dev.parallaxwall

import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The Helm: an OVA-style medieval mech head. Its eye finds you, the head lifts to meet you,
 * then lightning drops it into silhouette while the eye burns red. Port of helm.html
 * (C:\Games\parallax\mech on the PC); tilting the phone stands in for head tracking.
 */
class HelmWallpaperService : WallpaperService() {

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
                java.util.Date().toString() + " helm " + where + "\n" + Log.getStackTraceString(e).take(1500)
            )
        } catch (_: Throwable) {
        }
    }

    override fun onCreateEngine(): Engine = HelmEngine()

    inner class HelmEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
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
        private var progScene = 0
        private var progPost = 0
        private var failed = false
        private val uS = HashMap<String, Int>()
        private val uP = HashMap<String, Int>()
        private val tex = IntArray(12)          // sky, skyflash, body, bodysil, headsil, head0..6
        private var fbo = 0
        private var fboTex = 0
        private var fboW = 0
        private var fboH = 0
        private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
        }

        private var w = 0
        private var h = 0
        private var visible = false
        private var surfaceOk = false
        private var running = false
        private var lastDrawNs = 0L

        // tilt
        private var ox = 0f
        private var oy = 0f
        private var hx = 0f
        private var hy = 0f
        private var lastSensorT = 0L
        private var strength = 5
        private var invert = false

        // ---- the performance (same beat sheet as the PC version) ----
        private val rng = Random()
        private fun rnd() = rng.nextFloat()
        private val rise = arrayOf(intArrayOf(1, 3), intArrayOf(2, 2), intArrayOf(3, 2), intArrayOf(4, 2), intArrayOf(5, 3), intArrayOf(6, 5))
        private val lower = arrayOf(intArrayOf(5, 4), intArrayOf(4, 4), intArrayOf(3, 4), intArrayOf(2, 5), intArrayOf(1, 6), intArrayOf(0, 1))
        private var time = 0f
        private var beat = "down"
        private var beatT = 0f
        private var beatLen = 2.5f + rnd() * 1.5f
        private var seq: Array<IntArray>? = null
        private var seqI = 0
        private var seqF = 0f
        private var drawing = 0
        private var eyeDim = 1f
        private var glowI = 0.15f
        private var glowR = 0f
        private var flash = 0f
        private var sil = 0f
        private var overshoot = 0f
        private var steam = 0f
        private var kick = 0f
        private var shakeX = 0f
        private var shakeY = 0f
        private var tick = 0
        private var wind = 0.18f
        private var farFlash = 6f + rnd() * 5f
        private var farT = -1f
        private val strikeT = FloatArray(6)
        private val strikeA = FloatArray(6)
        private var strikeN = 0

        private val eyeUp = floatArrayOf(586f, 567f)
        private val eyeDown = floatArrayOf(601f, 622f)

        private fun safe(where: String, block: () -> Unit) {
            try { block() } catch (t: Throwable) { recordError(where, t) }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            val t = HandlerThread("helm").also { it.start() }
            thread = t
            handler = Handler(t.looper).also { it.post { choreographer = Choreographer.getInstance() } }
            strength = prefs.getInt("strength", 5).coerceIn(1, 10)
            invert = prefs.getBoolean("invert", false)
        }

        override fun onDestroy() {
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
                } else sm.unregisterListener(this)
                safe("visibility") { updateRunning() }
            }
        }

        private fun updateRunning() {
            val should = visible && surfaceOk && !failed
            if (should && !running) {
                running = true
                lastDrawNs = 0L
                choreographer?.postFrameCallback(this)
            } else if (!should && running) {
                running = false
                choreographer?.removeFrameCallback(this)
            }
        }

        // ---- EGL / GL ----

        private fun setupEgl(surface: Surface): Boolean {
            destroyEglSurface()
            if (dpy == EGL14.EGL_NO_DISPLAY) {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val v = IntArray(2)
                if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) return false
                val attribs = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */, EGL14.EGL_NONE
                )
                val cfgs = arrayOfNulls<EGLConfig>(1)
                val n = IntArray(1)
                if (!EGL14.eglChooseConfig(dpy, attribs, 0, cfgs, 0, 1, n, 0) || n[0] < 1) return false
                config = cfgs[0]
                ctx = EGL14.eglCreateContext(dpy, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            }
            surf = EGL14.eglCreateWindowSurface(dpy, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (surf == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return false
            EGL14.eglSwapInterval(dpy, 1)
            if (progScene == 0 && !failed) build()
            makeTarget()
            return !failed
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
            progScene = 0; progPost = 0; fbo = 0; fboTex = 0; fboW = 0; fboH = 0
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(s)
                recordError("shader", RuntimeException(log))
                GLES30.glDeleteShader(s)
                return 0
            }
            return s
        }

        private fun link(vsSrc: String, fsSrc: String, names: List<String>, into: HashMap<String, Int>): Int {
            val vs = compile(GLES30.GL_VERTEX_SHADER, vsSrc)
            val fs = compile(GLES30.GL_FRAGMENT_SHADER, fsSrc)
            if (vs == 0 || fs == 0) { failed = true; return 0 }
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, vs); GLES30.glAttachShader(p, fs)
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) { recordError("link", RuntimeException(GLES30.glGetProgramInfoLog(p))); failed = true; return 0 }
            for (n in names) into[n] = GLES30.glGetUniformLocation(p, n)
            return p
        }

        private fun asset(name: String) = assets.open(name).bufferedReader().use { it.readText() }

        private fun loadTex(name: String): Int {
            val bmp = assets.open("helm/$name").use { BitmapFactory.decodeStream(it) }
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            return t[0]
        }

        private fun build() {
            val vs = asset("helm/quad.vert")
            progScene = link(vs, asset("helm/scene.frag"), listOf(
                "uSky", "uSkyFlash", "uBody", "uBodySil", "uHead", "uHeadSil", "uRes", "uImg", "uFocus", "uZoom", "uParallax",
                "uTime", "uHead3", "uHeadBox", "uBodyDy", "uHeadDy", "uFlash", "uSil", "uSilHead", "uEye", "uEyeDim", "uGlow",
                "uWind", "uShake", "uSteam"), uS)
            progPost = link(vs, asset("helm/post.frag"), listOf("uScene", "uRes", "uTime", "uFlashP"), uP)
            if (failed) return
            val names = listOf("helm_sky.webp", "helm_skyflash.webp", "helm_body.webp", "helm_body_sil.webp", "helm_head_sil.webp") +
                (0..6).map { "helm_head$it.webp" }
            names.forEachIndexed { i, n -> tex[i] = loadTex(n) }
        }

        private fun makeTarget() {
            if (fboW == w && fboH == h && fbo != 0) return
            if (fboTex != 0) GLES30.glDeleteTextures(1, intArrayOf(fboTex), 0)
            if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            val t = IntArray(1); GLES30.glGenTextures(1, t, 0); fboTex = t[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
            val levels = floor(log2(max(w, h).toFloat())).toInt() + 1
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, levels, GLES30.GL_RGBA8, w, h)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            val f = IntArray(1); GLES30.glGenFramebuffers(1, f, 0); fbo = f[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboTex, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            fboW = w; fboH = h
        }

        // ---- per frame ----

        override fun doFrame(frameTimeNanos: Long) = safe("doFrame") {
            if (!running) return@safe
            choreographer?.postFrameCallback(this)
            if (lastDrawNs != 0L && frameTimeNanos - lastDrawNs < 30_000_000L) return@safe   // about 30 fps
            val dt = if (lastDrawNs == 0L) 0.033f else min((frameTimeNanos - lastDrawNs) / 1e9f, 0.05f)
            lastDrawNs = frameTimeNanos
            sim(dt)
            render()
        }

        private fun go(b: String, len: Float) { beat = b; beatT = 0f; beatLen = len }

        private fun planStrike() {
            strikeN = 0
            fun add(t: Float, a: Float) { strikeT[strikeN] = t; strikeA[strikeN] = a; strikeN++ }
            add(0f, 1f); add(0.07f, 0.15f); add(0.13f, 1f); add(0.22f, 0.75f)
            if (rnd() < 0.5f) { val o = rnd() * 0.3f; add(0.55f + o, 0.9f); add(0.62f + o, 0.6f) }
        }

        private fun strikeLevel(t: Float): Float {
            var lv = 0f
            for (i in 0 until strikeN) {
                val d = t - strikeT[i]
                if (d >= 0f) lv = max(lv, strikeA[i] * exp(-max(0f, d - 0.05f) * 2.2f))
            }
            return lv
        }

        private fun sim(dt: Float) {
            time += dt
            beatT += dt
            when (beat) {
                "down" -> if (beatT > beatLen) go("eyes", 0.18f)
                "eyes" -> { val k = min(1f, beatT / 0.18f); eyeDim = 1f - k; glowI = 0.2f + 0.7f * k; if (beatT > beatLen) go("gaze", 0.7f + rnd() * 0.4f) }
                "gaze" -> if (beatT > beatLen) { go("rise", 99f); seq = rise; seqI = 0; seqF = 0f }
                "rise", "lower" -> {
                    val s = seq!!
                    seqF += dt * 24f
                    while (seqI < s.size && seqF >= s[seqI][1]) { seqF -= s[seqI][1]; seqI++ }
                    if (seqI < s.size) drawing = s[seqI][0]
                    else if (beat == "rise") { drawing = 6; overshoot = 1f; go("stare", 0.9f + rnd() * 0.6f) }
                    else { drawing = 0; go("down", 3f + rnd() * 2.5f) }
                    if (beat == "lower") { glowI = max(0.15f, glowI - dt * 0.4f); eyeDim = min(1f, eyeDim + dt * 0.6f) }
                }
                "stare" -> if (beatT > beatLen) { go("strike", 2.6f); planStrike() }
                "strike" -> if (beatT > beatLen) go("after", 4f + rnd() * 3f)
                "after" -> if (beatT > beatLen) { go("lower", 99f); seq = lower; seqI = 0; seqF = 0f }
            }
            var lv = if (beat == "strike") strikeLevel(beatT) else 0f
            farFlash -= dt
            if (farFlash < 0f && beat != "strike") {
                farFlash = 5f + rnd() * 7f
                strikeN = 0; strikeT[0] = 0f; strikeA[0] = 0.35f; strikeT[1] = 0.1f; strikeA[1] = 0.25f; strikeN = 2
                farT = 0f
            }
            if (farT >= 0f) { farT += dt; lv = max(lv, strikeLevel(farT) * 0.6f); if (farT > 0.6f) farT = -1f }
            flash = lv
            val silTarget = if (beat == "strike") 1f else 0f
            val sT = max(silTarget, if (beat == "strike") flash else flash * 0.6f)
            sil = if (sT > sil) sT else sil + (sT - sil) * min(1f, dt * 0.9f)
            if (beat == "strike" || (beat == "after" && beatT < 1.5f)) {
                val lit = beat == "after" || beatT > 0.22f
                if (!lit) glowI += (0f - glowI) * min(1f, dt * 20f)
                else { glowR = min(1f, glowR + dt * 6f); glowI += (0.9f + lv * 2f - glowI) * min(1f, dt * 10f) }
            } else if (beat == "after") { glowR = max(0f, glowR - dt * 0.5f); glowI += (0.9f - glowI) * dt * 2f }
            else glowR = max(0f, glowR - dt * 0.8f)
            overshoot *= 0.004f.pow(dt)
            steam += ((if (glowR > 0.5f && glowI > 0.5f) 1f else 0f) - steam) * min(1f, dt * (if (steam < 0.5f) 3f else 0.8f))
            kick = max(kick * 0.02f.pow(dt), if (beat == "strike") lv * (if (beatT < 0.3f) 1f else 0.4f) else 0f)
            if (tick++ % 2 == 0) { val a = rnd() * 6.283f; shakeX = cos(a) * kick * 9f; shakeY = sin(a) * kick * 9f }
            wind = 0.18f + 0.12f * sin(time / 2.3f)
            // tilt eases back to centre, like the tunnel
            val decay = exp(-dt / 1.2f)
            ox *= decay; oy *= decay
            val k = strength / 5f * (if (invert) -1f else 1f)
            hx += (ox * 0.9f * k - hx) * 0.15f
            hy += (oy * 0.6f * k - hy) * 0.15f
        }

        private fun render() {
            if (progScene == 0 || surf == EGL14.EGL_NO_SURFACE) return
            val br = sin(time * 2 * PI / 4.2).toFloat()
            val brLag = sin((time - 0.45f) * 2 * PI / 4.2).toFloat()
            val bodyDy = -br * 7f
            val headDy = -brLag * 2.4f - overshoot * 5f
            val eyeT = drawing / 6f
            val ex = eyeDown[0] + (eyeUp[0] - eyeDown[0]) * eyeT
            val ey = eyeDown[1] + (eyeUp[1] - eyeDown[1]) * eyeT - (if (beat == "eyes" || beat == "gaze") 3f else 0f)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(progScene)
            val bind = listOf(tex[0] to "uSky", tex[1] to "uSkyFlash", tex[2] to "uBody", tex[3] to "uBodySil", tex[5 + drawing] to "uHead", tex[4] to "uHeadSil")
            bind.forEachIndexed { i, (t, n) ->
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + i); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t); GLES30.glUniform1i(uS[n]!!, i)
            }
            fun f1(n: String, v: Float) = GLES30.glUniform1f(uS[n]!!, v)
            GLES30.glUniform2f(uS["uRes"]!!, w.toFloat(), h.toFloat())
            GLES30.glUniform2f(uS["uImg"]!!, 928f, 1232f)
            GLES30.glUniform2f(uS["uFocus"]!!, 470f, 560f)
            f1("uZoom", 1.0f); f1("uParallax", 0.13f); f1("uTime", time)
            GLES30.glUniform3f(uS["uHead3"]!!, hx, hy, 0f)
            GLES30.glUniform4f(uS["uHeadBox"]!!, 0f, 100f, 928f, 1119f)
            f1("uBodyDy", bodyDy); f1("uHeadDy", headDy); f1("uFlash", flash); f1("uSil", sil)
            f1("uSilHead", if (drawing == 6) 1f else 0f)
            GLES30.glUniform3f(uS["uEye"]!!, ex, ey, 18f); f1("uEyeDim", eyeDim)
            GLES30.glUniform3f(uS["uGlow"]!!, glowI, glowR, 0f); f1("uWind", wind)
            GLES30.glUniform2f(uS["uShake"]!!, shakeX * w / 1080f, shakeY * w / 1080f); f1("uSteam", steam)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(progPost)
            GLES30.glUniform1i(uP["uScene"]!!, 0)
            GLES30.glUniform2f(uP["uRes"]!!, w.toFloat(), h.toFloat())
            GLES30.glUniform1f(uP["uTime"]!!, time)
            GLES30.glUniform1f(uP["uFlashP"]!!, flash)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(dpy, surf)
        }

        // ---- tilt ----

        override fun onSensorChanged(event: SensorEvent) {
            val t = event.timestamp
            if (lastSensorT == 0L) { lastSensorT = t; return }
            val dt = (t - lastSensorT) / 1e9f
            lastSensorT = t
            if (dt <= 0f || dt > 0.2f) return
            ox = (ox + event.values[1] * dt / 0.35f).coerceIn(-1f, 1f)
            oy = (oy + event.values[0] * dt / 0.35f).coerceIn(-1f, 1f)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
}
