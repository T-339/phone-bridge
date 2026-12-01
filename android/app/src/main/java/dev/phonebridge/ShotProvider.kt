package dev.phonebridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Serves the one "look at this" screenshot to Claude. The file is replaced on each use and deleted after 10 minutes. */
class ShotProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "dev.phonebridge.shots"
        private const val NAME = "screen.jpg"
        private fun file(c: Context) = File(c.cacheDir, "shots").apply { mkdirs() }.let { File(it, NAME) }

        fun save(c: Context, bmp: Bitmap): Uri {
            val scale = minOf(1f, 1600f / max(bmp.width, bmp.height))
            val img = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).roundToInt(), (bmp.height * scale).roundToInt(), true) else bmp
            val f = file(c)
            FileOutputStream(f).use { img.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (img !== bmp) img.recycle()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ f.delete() }, 10 * 60_000L)
            return Uri.parse("content://$AUTHORITY/$NAME?t=${System.currentTimeMillis()}")
        }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/jpeg"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = file(context!!)
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>(NAME, f.length())) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(context!!), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
