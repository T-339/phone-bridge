package dev.picobridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Status and one-time setup. The relay URL (which contains the secret) is normally set by the laptop install script:
 *   am start -n dev.picobridge/.MainActivity --es relay wss://…
 * It is only accepted while no URL is saved, so another app can't redirect the bridge.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var checksView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.getStringExtra("relay")?.let { url ->
            if (Prefs.relayUrl(this).isBlank() && (url.startsWith("wss://") || url.startsWith("ws://"))) Prefs.setRelayUrl(this, url)
        }

        val pad = 32
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad * 2, pad, pad * 2, pad) }
        fun text(size: Float, bold: Boolean = false) = TextView(this).apply {
            textSize = size; setTextColor(Color.WHITE); setPadding(0, 12, 0, 12)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 18f; setOnClickListener { onClick(); refresh() }
        }

        col.addView(text(28f, true).apply { text = "Pico Bridge" })
        col.addView(text(16f).apply { text = "Lets Claude manage files and install apps on this headset. Turn it off any time from the notification." })
        statusView = text(20f, true); col.addView(statusView)
        checksView = text(16f); col.addView(checksView)

        col.addView(button("Allow storage access") {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        })
        col.addView(button("Allow installing apps") {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        })
        col.addView(button("Allow showing install prompts") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        col.addView(button("Keep running in standby") {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
        col.addView(button("Turn on / reconnect") {
            Prefs.setEnabled(this, true)
            BridgeService.start(this)
            BridgeService.instance?.reconnectNow()
        })
        col.addView(button("Turn off") {
            Prefs.setEnabled(this, false)
            stopService(Intent(this, BridgeService::class.java))
            BridgeService.status = "Turned off"
        })
        col.addView(button("Forget relay address") {
            Prefs.setRelayUrl(this, "")
            stopService(Intent(this, BridgeService::class.java))
            BridgeService.status = "No relay URL – run the laptop setup again"
        })

        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(24, 26, 32)); addView(col) })
        col.gravity = Gravity.START
        BridgeService.start(this)
    }

    override fun onResume() {
        super.onResume()
        BridgeService.statusListener = { refresh() }
        refresh()
    }

    override fun onPause() {
        BridgeService.statusListener = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        refresh()
    }

    private fun refresh() {
        val on = Prefs.enabled(this)
        statusView.text = if (!on) "Off" else BridgeService.status
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        val storage = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        val install = packageManager.canRequestPackageInstalls()
        val overlay = Settings.canDrawOverlays(this)
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val relay = Prefs.relayUrl(this).isNotBlank()
        checksView.text = listOf(
            "${mark(relay)} Relay address set",
            "${mark(storage)} Storage access",
            "${mark(install)} Can install apps",
            "${mark(overlay)} Can show install prompts",
            "${mark(battery)} Runs in standby",
        ).joinToString("\n") + ResultLog.lines.toList().takeLast(3).let { if (it.isEmpty()) "" else "\n\nRecent:\n" + it.joinToString("\n") }
    }
}
