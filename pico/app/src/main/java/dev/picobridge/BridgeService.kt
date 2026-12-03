package dev.picobridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Keeps a WebSocket open to the relay and runs Claude's tool calls. Started at boot, by the app, and after updates. */
class BridgeService : Service() {

    companion object {
        private const val TAG = "PicoBridge"
        private const val CHANNEL = "status"
        @Volatile var instance: BridgeService? = null
        @Volatile var status: String = "Not started"
        var statusListener: ((String) -> Unit)? = null

        fun start(c: Context) {
            if (!Prefs.enabled(c)) return
            c.startForegroundService(Intent(c, BridgeService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(3)
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var ws: WebSocket? = null
    @Volatile private var connected = false
    private var retryDelay = 2000L
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var wake: PowerManager.WakeLock? = null
    lateinit var tools: Tools
        private set
    private val reconnectRunnable = Runnable { connect() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        tools = Tools(this)
        createChannel()
        startForeground(1, notification("Starting…"))
        watchNetwork()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!connected) { main.removeCallbacks(reconnectRunnable); retryDelay = 2000L; connect() }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(reconnectRunnable)
        try { ws?.close(1000, "service stopped") } catch (_: Exception) {}
        netCallback?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        worker.shutdownNow()
        super.onDestroy()
    }

    fun reconnectNow() = main.post {
        try { ws?.cancel() } catch (_: Exception) {}
        connected = false; retryDelay = 2000L; connect()
    }

    private fun connect() {
        val url = Prefs.relayUrl(this)
        if (url.isBlank()) { setStatus("No relay URL – open Pico Bridge"); return }
        val req = try { Request.Builder().url(url).build() } catch (e: IllegalArgumentException) {
            setStatus("Relay URL is not valid"); return
        }
        setStatus("Connecting…")
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                connected = true; retryDelay = 2000L
                setStatus("Connected – Claude can manage this headset")
                webSocket.send(JSONObject().put("type", "hello").put("info", tools.statusJson()).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                worker.execute { webSocket.send(handle(text)) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                val why = when (response?.code) {
                    404 -> "relay says wrong secret (404)"
                    null -> t.message ?: t.javaClass.simpleName
                    else -> "HTTP ${response.code}"
                }
                scheduleReconnect("Disconnected: $why")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                scheduleReconnect("Relay closed the connection")
            }
        })
    }

    private fun scheduleReconnect(why: String) {
        connected = false
        setStatus("$why – retrying in ${retryDelay / 1000}s")
        main.removeCallbacks(reconnectRunnable)
        main.postDelayed(reconnectRunnable, retryDelay)
        retryDelay = (retryDelay * 2).coerceAtMost(60_000L)
    }

    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    if (!connected) { main.removeCallbacks(reconnectRunnable); retryDelay = 2000L; main.postDelayed(reconnectRunnable, 1500) }
                }
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        netCallback = cb
    }

    private fun handle(text: String): String {
        var id: Any = JSONObject.NULL
        return try {
            val msg = JSONObject(text)
            id = msg.opt("id") ?: JSONObject.NULL
            val tool = msg.getString("tool")
            val args = msg.optJSONObject("args") ?: JSONObject()
            setStatus("Claude: $tool")
            val out = holdingWake { tools.run(tool, args) }
            setStatus("Connected – Claude can manage this headset")
            val reply = JSONObject().put("id", id).put("ok", true)
            if (out is Tools.Picture) {
                reply.put("text", out.text)
                    .put("image", android.util.Base64.encodeToString(out.jpeg, android.util.Base64.NO_WRAP))
                    .put("mime", "image/jpeg")
            } else reply.put("text", out.toString())
            reply.toString()
        } catch (e: Throwable) {
            Log.w(TAG, "tool failed", e)
            JSONObject().put("id", id).put("ok", false).put("error", e.message ?: e.javaClass.simpleName).toString()
        }
    }

    /** Keeps the CPU awake while a tool or a background job runs (the headset may be asleep on the desk). */
    fun <T> holdingWake(block: () -> T): T {
        val wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "picobridge:tool")
        wl.acquire(10 * 60_000L)
        try { return block() } finally { if (wl.isHeld) wl.release() }
    }

    // ---------- status + notification ----------

    private fun setStatus(s: String) {
        status = s
        statusListener?.let { l -> main.post { l(s) } }
        getSystemService(NotificationManager::class.java).notify(1, notification(s))
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Pico Bridge status", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getBroadcast(this, 1, Intent(this, StopReceiver::class.java), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle("Pico Bridge")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Turn off", stop).build())
            .build()
    }
}

class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Prefs.setEnabled(context, false)
        context.stopService(Intent(context, BridgeService::class.java))
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            BridgeService.start(context)
        }
    }
}
