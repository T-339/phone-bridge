package dev.phonebridge

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.service.quicksettings.TileService
import android.util.Log
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Cast to Big Screen: streams this phone's screen (H.264) and sound (PCM) over Wi-Fi to the Big Screen
 * app on the Pico headset, which finds it as the "_bigscreen._tcp" service on port 47900.
 * Start: the Phone Bridge button, the "Cast to Big Screen" quick-settings tile, or phonebridge://cast
 * (Claude can open that link). Android then asks the user to allow screen sharing.
 * Stop: the notification, the tile, or phonebridge://cast/stop.
 *
 * Messages: [type u8][length u32][pts us i64][payload]; 1 video config (w, h, SPS+PPS), 2 video frame,
 * 3 audio (48 kHz stereo 16-bit PCM), 4 bye.
 */
class CastActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (data?.lastPathSegment == "stop" || intent?.action == CastService.ACTION_STOP) {
            stopService(Intent(this, CastService::class.java))
            finish(); return
        }
        if (CastService.running) { finish(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED && !askedAudio) {
            askedAudio = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)   // for the phone's sound; casting works without it
        } else askScreen()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) = askScreen()

    private fun askScreen() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val ask = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                  else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(ask, 2)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2 && resultCode == RESULT_OK && data != null) {
            startForegroundService(Intent(this, CastService::class.java)
                .putExtra(CastService.EXTRA_CODE, resultCode)
                .putExtra(CastService.EXTRA_DATA, data)
                .putExtra(CastService.EXTRA_HOST, intent?.data?.getQueryParameter("host")))
        }
        finish()
    }

    companion object { private var askedAudio = false }
}

class CastTileService : TileService() {
    override fun onStartListening() {
        qsTile?.apply {
            state = if (CastService.running) android.service.quicksettings.Tile.STATE_ACTIVE else android.service.quicksettings.Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        if (CastService.running) {
            stopService(Intent(this, CastService::class.java))
            onStartListening()
            return
        }
        val i = Intent(this, CastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 7, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(i)
        }
    }
}

class CastService : Service() {
    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_HOST = "host"
        const val ACTION_STOP = "dev.phonebridge.CAST_STOP"
        const val PORT = 47900
        private const val TAG = "PhoneBridgeCast"
        private const val CHANNEL = "cast"
        @Volatile var running = false
        @Volatile var status = "Not casting"
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    @Volatile private var encoder: MediaCodec? = null
    private var encoderThread: Thread? = null
    private var audioThread: Thread? = null
    private var writerThread: Thread? = null
    private var socket: Socket? = null
    private val queue = LinkedBlockingDeque<ByteArray>()
    @Volatile private var active = false
    @Volatile private var waitKey = false
    private var vw = 0
    private var vh = 0
    private var displayListener: DisplayManager.DisplayListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        createChannel()
        startForeground(3, notification("Looking for Big Screen on the Wi-Fi…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        running = true
        thread = HandlerThread("cast").also { it.start() }
        handler = Handler(thread.looper)
        val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        if (mp == null) { fail("Android didn't allow screen sharing"); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { handler.post { stopSelf() } }
        }, handler)
        val host = intent.getStringExtra(EXTRA_HOST)
        Thread({ start(host) }, "cast-start").start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        running = false
        status = "Not casting"
        queue.clear()
        try { queue.put(packet(4, ByteArray(0), 0)) } catch (_: Exception) {}
        displayListener?.let { getSystemService(DisplayManager::class.java).unregisterDisplayListener(it) }
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        Thread { Thread.sleep(300); try { socket?.close() } catch (_: Exception) {} }.start()
        if (::thread.isInitialized) thread.quitSafely()
        TileService.requestListeningState(this, android.content.ComponentName(this, CastTileService::class.java))
        super.onDestroy()
    }

    private fun fail(why: String) {
        status = why
        Log.w(TAG, why)
        getSystemService(NotificationManager::class.java).notify(4, Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow).setContentTitle("Cast to Big Screen").setContentText(why)
            .setStyle(Notification.BigTextStyle().bigText(why)).build())
        handler.post { stopSelf() }
    }

    // ---------- finding the headset ----------

    private fun findHeadset(): InetSocketAddress? {
        val nsd = getSystemService(NsdManager::class.java)
        val found = CountDownLatch(1)
        var result: InetSocketAddress? = null
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { found.countDown() }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onServiceFound(s: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val h = s.host ?: return
                        if (result == null) { result = InetSocketAddress(h, s.port); found.countDown() }
                    }
                })
            }
        }
        nsd.discoverServices("_bigscreen._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        found.await(10, TimeUnit.SECONDS)
        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        return result
    }

    private fun start(host: String?) {
        try {
            val addr = if (!host.isNullOrBlank()) InetSocketAddress(InetAddress.getByName(host), PORT) else findHeadset()
            if (addr == null) {
                fail("Big Screen not found. Open Big Screen in the headset, and make sure the phone is on the same Wi-Fi.")
                return
            }
            val s = Socket()
            s.tcpNoDelay = true
            s.sendBufferSize = 1 shl 20
            s.connect(addr, 4000)
            socket = s
            active = true
            status = "Casting to ${addr.address.hostAddress}"
            getSystemService(NotificationManager::class.java).notify(3, notification("Casting to Big Screen"))
            writerThread = Thread({ writeLoop(s) }, "cast-write").also { it.start() }
            handler.post { startVideo() }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                audioThread = Thread({ audioLoop() }, "cast-audio").also { it.start() }
            }
        } catch (e: Exception) {
            fail("Couldn't connect to Big Screen: ${e.message}")
        }
    }

    private fun writeLoop(s: Socket) {
        try {
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
            while (true) {
                val p = queue.poll(500, TimeUnit.MILLISECONDS) ?: if (active) continue else break
                out.write(p)
                if (queue.isEmpty()) out.flush()
                if (p[0].toInt() == 4) break
            }
            out.flush()
        } catch (e: Exception) {
            if (active) fail("Big Screen stopped receiving (${e.message ?: "connection closed"})")
        }
    }

    private fun packet(type: Int, payload: ByteArray, ptsUs: Long): ByteArray {
        val b = java.nio.ByteBuffer.allocate(13 + payload.size)
        b.put(type.toByte()).putInt(payload.size).putLong(ptsUs).put(payload)
        return b.array()
    }

    // ---------- video ----------

    /** Picture size: the phone's screen in its current orientation, scaled so the long side is 1920. */
    private fun screenSize(): Pair<Int, Int> {
        val d = getSystemService(DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val p = android.graphics.Point()
        @Suppress("DEPRECATION") d.getRealSize(p)
        val scale = 1920f / max(p.x, p.y)
        fun r16(v: Float) = max(16, (v / 16f).roundToInt() * 16)
        return r16(p.x * scale) to r16(p.y * scale)
    }

    private fun startVideo() {
        if (!active) return
        val (w, h) = screenSize()
        val surface = newEncoder(w, h)
        val dpi = resources.displayMetrics.densityDpi
        val d = display
        if (d == null) {
            display = projection?.createVirtualDisplay("BigScreenCast", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, handler)
            val l = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) {}
                override fun onDisplayRemoved(id: Int) {}
                override fun onDisplayChanged(id: Int) {
                    if (id != android.view.Display.DEFAULT_DISPLAY || !active) return
                    val (nw, nh) = screenSize()
                    if (nw != vw || nh != vh) startVideo()   // rotated: new size
                }
            }
            getSystemService(DisplayManager::class.java).registerDisplayListener(l, handler)
            displayListener = l
        } else {
            d.resize(w, h, dpi)
            d.surface = surface
        }
    }

    /** (Re)creates the H.264 encoder for w x h and returns its input surface. */
    private fun newEncoder(w: Int, h: Int): Surface {
        val old = encoder
        val oldThread = encoderThread
        vw = w; vh = h
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)   // keep sending when the screen is still
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 60f)   // the phone screen runs at 120 Hz: send an even 60
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Fall back to the plainest settings if the encoder dislikes any of the extras.
            f.removeKey(MediaFormat.KEY_BITRATE_MODE); f.removeKey(MediaFormat.KEY_LATENCY)
            f.removeKey(MediaFormat.KEY_COLOR_STANDARD); f.removeKey(MediaFormat.KEY_COLOR_RANGE)
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = enc.createInputSurface()
        enc.start()
        encoder = enc
        waitKey = false
        encoderThread = Thread({ drain(enc, w, h) }, "cast-encode").also { it.start() }
        // Retire the previous encoder (after a rotation) once the display points at the new one.
        if (old != null) handler.postDelayed({
            try { old.stop() } catch (_: Exception) {}
            try { old.release() } catch (_: Exception) {}
            oldThread?.join(500)
        }, 300)
        return surface
    }

    private fun drain(enc: MediaCodec, w: Int, h: Int) {
        val info = MediaCodec.BufferInfo()
        while (active && encoder === enc) {
            val idx = try { enc.dequeueOutputBuffer(info, 20_000) } catch (_: Exception) { return }
            if (idx < 0) continue
            try {
                val buf = enc.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset); buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        val cfg = java.nio.ByteBuffer.allocate(8 + bytes.size).putInt(w).putInt(h).put(bytes).array()
                        queue.put(packet(1, cfg, 0))
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        // Wi-Fi can't keep up: throw away the backlog and restart from a fresh key frame,
                        // so the delay never builds up.
                        if (queue.size > 12) {
                            queue.removeIf { it[0].toInt() == 2 || it[0].toInt() == 3 }
                            waitKey = true
                            try { enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
                        }
                        if (key) waitKey = false
                        if (!waitKey) queue.put(packet(2, bytes, info.presentationTimeUs))
                    }
                }
            } catch (_: Exception) {}
            try { enc.releaseOutputBuffer(idx, false) } catch (_: Exception) { return }
        }
    }

    // ---------- sound ----------

    @android.annotation.SuppressLint("MissingPermission")
    private fun audioLoop() {
        val mp = projection ?: return
        val rec = try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg).setAudioFormat(fmt)
                .setBufferSizeInBytes(48000 * 4 / 5).build()
        } catch (e: Exception) { Log.w(TAG, "no sound capture", e); return }
        try {
            rec.startRecording()
            val chunk = ByteArray(48000 * 4 / 100)   // 10 ms
            while (active) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                if (queue.size < 24) queue.put(packet(3, chunk.copyOf(n), 0))
            }
        } catch (e: Exception) {
            Log.w(TAG, "sound capture stopped", e)
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
    }

    // ---------- notification ----------

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Cast to Big Screen", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(text: String): Notification {
        val stop = PendingIntent.getService(this, 5, Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("Cast to Big Screen")
            .setContentText(text)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop casting", stop).build())
            .build()
    }
}
