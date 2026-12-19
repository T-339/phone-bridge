package dev.parallaxwall

import android.Manifest
import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

class SettingsActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("prefs", MODE_PRIVATE) }
    private lateinit var status: TextView
    private var wantCurrentWallpaper = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun label(t: String, size: Float = 16f) = TextView(this).apply {
            text = t
            textSize = size
            setPadding(0, pad / 2, 0, pad / 4)
        }
        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            setOnClickListener { onClick() }
        }

        col.addView(label("Parallax Wallpaper", 26f))
        col.addView(label("Your picture sits behind your icons and shifts as you tilt the phone, so the icons look like they float above it."))
        status = label("")
        col.addView(status)

        col.addView(button("1. Use my current wallpaper") { useCurrentWallpaper() })
        col.addView(button("Or choose a picture") {
            startActivityForResult(
                Intent.createChooser(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), "Choose a picture"), 1
            )
        })

        col.addView(label("Strength"))
        col.addView(SeekBar(this).apply {
            max = 9
            progress = prefs.getInt("strength", 5) - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) prefs.edit().putInt("strength", p + 1).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
        col.addView(CheckBox(this).apply {
            text = "Invert direction"
            isChecked = prefs.getBoolean("invert", false)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("invert", on).apply() }
        })

        col.addView(label(""))
        col.addView(button("2. Set picture wallpaper") { setAsWallpaper(ParallaxWallpaperService::class.java) })
        col.addView(label("The Helm: an OVA mech head that looks up to meet you, then lightning and a red eye:"))
        col.addView(button("Set The Helm wallpaper") { setAsWallpaper(HelmWallpaperService::class.java) })
        col.addView(label("Or the live code-rain tunnel (warm orange, with rare random flares):"))
        col.addView(button("Set code tunnel wallpaper") { setAsWallpaper(TunnelWallpaperService::class.java) })
        col.addView(button("Show me a flare (tunnel)") {
            prefs.edit().putLong("flareTest", System.currentTimeMillis()).apply()
        })

        setContentView(ScrollView(this).apply {
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        if (wantCurrentWallpaper && hasStorageAccess()) {
            wantCurrentWallpaper = false
            useCurrentWallpaper()
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        val err = File(filesDir, "error.txt")
        val errText = if (err.exists()) "\n\nLast wallpaper error:\n" + err.readText().take(700) else ""
        status.text = (if (File(filesDir, "bg.jpg").exists()) "Picture ready. Tap \"Set as wallpaper\" if you haven't yet."
        else "No picture yet.") + errText
    }

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun useCurrentWallpaper() {
        if (!hasStorageAccess()) {
            wantCurrentWallpaper = true
            Toast.makeText(this, "Allow access to all files, then come back", Toast.LENGTH_LONG).show()
            if (Build.VERSION.SDK_INT >= 30) {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } else {
                requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 2)
            }
            return
        }
        try {
            val d = WallpaperManager.getInstance(this).drawable
            if (d == null) {
                Toast.makeText(this, "Couldn't read your current wallpaper", Toast.LENGTH_LONG).show()
                return
            }
            val bmp = if (d is BitmapDrawable && d.bitmap != null) d.bitmap else {
                val b = Bitmap.createBitmap(d.intrinsicWidth.coerceAtLeast(1), d.intrinsicHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                d.setBounds(0, 0, b.width, b.height)
                d.draw(Canvas(b))
                b
            }
            saveBitmap(bmp)
            Toast.makeText(this, "Saved your current wallpaper", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't read your wallpaper: ${e.message}", Toast.LENGTH_LONG).show()
        }
        refreshStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2 && hasStorageAccess()) {
            wantCurrentWallpaper = false
            useCurrentWallpaper()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 1 && resultCode == RESULT_OK && uri != null) {
            try {
                val src = ImageDecoder.createSource(contentResolver, uri)
                val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val (tw, th) = targetSize(info.size.width, info.size.height)
                    decoder.setTargetSize(tw, th)
                }
                saveBitmap(bmp)
                Toast.makeText(this, "Picture saved", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Couldn't load that picture: ${e.message}", Toast.LENGTH_LONG).show()
            }
            refreshStatus()
        }
    }

    /** About 1.3x the screen height, never above 4096 on either side, never upscaled. */
    private fun targetSize(w: Int, h: Int): Pair<Int, Int> {
        val screenH = resources.displayMetrics.heightPixels
        val scale = minOf(1f, screenH * 1.3f / h, 4096f / maxOf(w, h))
        return Pair((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
    }

    private fun saveBitmap(src: Bitmap) {
        val (tw, th) = targetSize(src.width, src.height)
        val bmp = if (tw != src.width) Bitmap.createScaledBitmap(src, tw, th, true) else src
        val tmp = File(filesDir, "bg.tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        tmp.renameTo(File(filesDir, "bg.jpg"))
        prefs.edit().putLong("imageVersion", System.currentTimeMillis()).apply()
    }

    private fun setAsWallpaper(service: Class<*>) {
        val component = ComponentName(this, service)
        try {
            startActivity(
                Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                    .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
            )
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
        }
    }
}
