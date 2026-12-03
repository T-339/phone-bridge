package dev.picobridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pico Bridge tools: files, downloads, installs, apps, cleanup and backups. Everything stays inside shared storage
 * (/sdcard). Anything slow runs as a background job: the tool returns a job id at once, job_status reports progress.
 */
class Tools(private val c: Context) {

    private val root: File = Environment.getExternalStorageDirectory().canonicalFile   // /storage/emulated/0
    private val home = File(root, "PicoBridge")
    private val fmt = SimpleDateFormat("d MMM yyyy HH:mm", Locale.UK)
    private val stamp = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.UK)
    private val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()

    /** A tool answer that includes a picture for Claude to look at. */
    class Picture(val text: String, val jpeg: ByteArray)

    fun run(tool: String, a: JSONObject): Any = when (tool) {
        "view_media" -> viewMedia(a.getString("path"), a.optDouble("seconds", -1.0))
        "headset_status" -> statusJson().toString(2)
        "list_files" -> listFiles(a.optString("path", "/sdcard"), a.optBoolean("folder_sizes", false))
        "read_text" -> readText(a.getString("path"))
        "make_folder" -> makeFolder(a.getString("path"))
        "move" -> move(a.getString("from"), a.getString("to"))
        "copy" -> copy(a.getString("from"), a.getString("to"))
        "delete" -> delete(a.getString("path"), a.optBoolean("confirmed", false))
        "download" -> download(a.getString("url"), a.optString("folder", "/sdcard/Download"), a.optString("name"), install = false)
        "install_apk" -> installApk(a.optString("path"), a.optString("url"), a.optString("obb_folder"))
        "jobs" -> jobsText()
        "list_apps" -> listApps(a.optString("sort", "size"), a.optBoolean("include_system", false), a.optString("query"))
        "open_app" -> openApp(a.getString("package"))
        "uninstall_app" -> uninstall(a.getString("package"), a.optBoolean("confirmed", false))
        "backup_app" -> backupApp(a.getString("package"), a.optBoolean("include_obb", true))
        "find_old_obb" -> findOldObb()
        "backup_saves" -> backupSaves(a.getString("package"))
        "restore_saves" -> restoreSaves(a.getString("package"), a.optString("backup"), a.optBoolean("confirmed", false))
        else -> throw IllegalArgumentException("Unknown tool \"$tool\"")
    }

    // ---------- status ----------

    fun statusJson(): JSONObject {
        val st = StatFs(root.path)
        val level = c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val bat = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        return JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE).put("os_build", Build.DISPLAY)
            .put("battery_percent", level)
            .put("charging", (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
            .put("network", if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) "Wi-Fi" else if (caps != null) "other" else "offline")
            .put("storage_free", size(st.availableBytes)).put("storage_total", size(st.totalBytes))
            .put("can_read_storage", root.canRead())
            .put("can_install", c.packageManager.canRequestPackageInstalls())
            .put("running_jobs", jobs.values.count { it.state == "running" })
    }

    // ---------- paths ----------

    /** Resolves a user path ("/sdcard/…", "Download/…") inside shared storage; refuses anything outside it. */
    private fun f(path: String): File {
        val p = path.trim()
        val rel = when {
            p.isEmpty() || p == "/" || p == "/sdcard" || p == "sdcard" -> ""
            p.startsWith("/sdcard/") -> p.removePrefix("/sdcard/")
            p.startsWith(root.path + "/") -> p.removePrefix(root.path + "/")
            p.startsWith("/storage/emulated/0/") -> p.removePrefix("/storage/emulated/0/")
            p.startsWith("/") -> throw IllegalArgumentException("Only shared storage (/sdcard/…) is reachable: $path")
            else -> p
        }
        val file = (if (rel.isEmpty()) root else File(root, rel)).canonicalFile
        if (file != root && !file.path.startsWith(root.path + "/")) throw IllegalArgumentException("Outside shared storage: $path")
        return file
    }

    private fun show(file: File) = "/sdcard" + file.path.removePrefix(root.path)

    private val protectedDirs by lazy {
        listOf("", "Android", "Android/data", "Android/obb", "Android/media", "DCIM", "Download", "Movies", "Music", "Pictures", "Documents", "PicoBridge")
            .map { if (it.isEmpty()) root else File(root, it).canonicalFile }.toSet()
    }

    private fun size(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0)
        b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
        b >= 1024 -> "%.0f KB".format(b / 1024.0)
        else -> "$b B"
    }

    private fun du(file: File, deadline: Long = Long.MAX_VALUE): Long {
        if (System.currentTimeMillis() > deadline) return -1
        if (file.isFile) return file.length()
        var t = 0L
        file.listFiles()?.forEach { val s = du(it, deadline); if (s < 0) return -1; t += s }
        return t
    }

    // ---------- files ----------

    private fun listFiles(path: String, folderSizes: Boolean): String {
        val dir = f(path)
        if (!dir.exists()) throw IllegalArgumentException("Not found: ${show(dir)}")
        if (dir.isFile) return "${show(dir)}  ${size(dir.length())}  ${fmt.format(Date(dir.lastModified()))}"
        val kids = dir.listFiles() ?: throw IllegalStateException("Can't read ${show(dir)} (storage permission missing?)")
        val deadline = System.currentTimeMillis() + 20_000
        val rows = kids.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).take(500).map { k ->
            if (k.isDirectory) {
                val n = k.list()?.size ?: 0
                val s = if (folderSizes) du(k, deadline).let { if (it < 0) "size: too big to count quickly" else size(it) } else ""
                "[dir]  ${k.name}/  ($n items${if (s.isNotEmpty()) ", $s" else ""})"
            } else "       ${k.name}  ${size(k.length())}  ${fmt.format(Date(k.lastModified()))}"
        }
        val st = StatFs(root.path)
        return "${show(dir)}  (${kids.size} items; ${size(st.availableBytes)} free)\n" + rows.joinToString("\n") +
            if (kids.size > 500) "\n… ${kids.size - 500} more not shown" else ""
    }

    private fun readText(path: String): String {
        val file = f(path)
        if (!file.isFile) throw IllegalArgumentException("Not a file: ${show(file)}")
        if (file.length() > 200_000) throw IllegalArgumentException("Too big to read as text (${size(file.length())}); max 200 KB")
        return file.readText()
    }

    private fun makeFolder(path: String): String {
        val d = f(path)
        if (d.exists()) return "Already exists: ${show(d)}"
        if (!d.mkdirs()) throw IllegalStateException("Couldn't create ${show(d)}")
        return "Created ${show(d)}"
    }

    private fun move(from: String, to: String): String {
        val src = f(from); var dst = f(to)
        if (!src.exists()) throw IllegalArgumentException("Not found: ${show(src)}")
        if (src in protectedDirs) throw IllegalArgumentException("Won't move a main folder: ${show(src)}")
        if (dst.isDirectory) dst = File(dst, src.name)
        if (dst.exists()) throw IllegalArgumentException("Already exists: ${show(dst)}")
        dst.parentFile?.mkdirs()
        if (!src.renameTo(dst)) throw IllegalStateException("Move failed: ${show(src)} -> ${show(dst)}")
        return "Moved ${show(src)} -> ${show(dst)}"
    }

    private fun copy(from: String, to: String): String {
        val src = f(from); var dst = f(to)
        if (!src.exists()) throw IllegalArgumentException("Not found: ${show(src)}")
        if (dst.isDirectory) dst = File(dst, src.name)
        if (dst.exists()) throw IllegalArgumentException("Already exists: ${show(dst)}")
        val total = du(src)
        return startJob("Copy ${show(src)} -> ${show(dst)}", total) { job -> copyTree(src, dst, job); "Copied to ${show(dst)}" }
    }

    private fun copyTree(src: File, dst: File, job: Job) {
        if (job.cancelled) throw InterruptedException("cancelled")
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { copyTree(it, File(dst, it.name), job) }
        } else {
            dst.parentFile?.mkdirs()
            src.inputStream().use { i -> dst.outputStream().use { o ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); job.done.addAndGet(n.toLong()) }
            } }
            dst.setLastModified(src.lastModified())
        }
    }

    private fun delete(path: String, confirmed: Boolean): String {
        val file = f(path)
        if (!file.exists()) throw IllegalArgumentException("Not found: ${show(file)}")
        if (file in protectedDirs) throw IllegalArgumentException("Won't delete a main folder: ${show(file)}")
        val s = du(file, System.currentTimeMillis() + 10_000)
        if (!confirmed) {
            return "Not deleted yet. ${show(file)} is ${if (file.isDirectory) "a folder" else "a file"}" +
                (if (s >= 0) " of ${size(s)}" else "") + ". Ask the user, then call delete again with confirmed=true."
        }
        if (!file.deleteRecursively()) throw IllegalStateException("Couldn't fully delete ${show(file)}")
        return "Deleted ${show(file)}" + (if (s >= 0) " (${size(s)} freed)" else "")
    }

    // ---------- jobs ----------

    class Job(val id: Int, val title: String, val total: Long) {
        val done = AtomicLong(0)
        @Volatile var state = "running"
        @Volatile var result = ""
        @Volatile var cancelled = false
        val started = System.currentTimeMillis()
        @Volatile var finished = 0L
    }

    private val jobs = ConcurrentHashMap<Int, Job>()
    private val ids = AtomicInteger(1)
    private val pool = Executors.newFixedThreadPool(2)

    private fun startJob(title: String, total: Long, work: (Job) -> String): String {
        val job = Job(ids.getAndIncrement(), title, total)
        jobs[job.id] = job
        pool.execute {
            val svc = BridgeService.instance
            try {
                job.result = if (svc != null) svc.holdingWake { work(job) } else work(job)
                job.state = "done"
            } catch (e: Throwable) {
                job.state = "failed"; job.result = e.message ?: e.javaClass.simpleName
            }
            job.finished = System.currentTimeMillis()
        }
        return "Started job ${job.id}: $title${if (total > 0) " (${size(total)})" else ""}. Check progress with jobs."
    }

    private fun jobsText(): String {
        val results = ResultLog.lines.toList().takeLast(10)
        val tail = if (results.isEmpty()) "" else "\nInstaller results:\n" + results.joinToString("\n") { "  $it" }
        if (jobs.isEmpty()) return "No jobs since Pico Bridge started.$tail"
        return jobs.values.sortedByDescending { it.id }.take(15).joinToString("\n") { j ->
            val pct = if (j.total > 0) " ${(j.done.get() * 100 / j.total).coerceAtMost(100)}%" else ""
            val secs = ((if (j.finished > 0) j.finished else System.currentTimeMillis()) - j.started) / 1000
            "#${j.id} ${j.state}$pct  ${j.title}  (${size(j.done.get())}${if (j.total > 0) " of ${size(j.total)}" else ""}, ${secs}s)" +
                if (j.result.isNotEmpty()) "\n    ${j.result}" else ""
        } + tail
    }

    // ---------- downloads + installs ----------

    private fun download(url: String, folder: String, name: String, install: Boolean, obb: String = ""): String {
        if (!url.startsWith("https://") && !url.startsWith("http://")) throw IllegalArgumentException("Give an http(s) link")
        val dir = f(folder); dir.mkdirs()
        val fileName = name.ifBlank {
            url.substringBefore('?').substringAfterLast('/').ifBlank { "download_${stamp.format(Date())}" }
        }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val dst = File(dir, fileName)
        return startJob("Download $fileName -> ${show(dir)}", 0) { job ->
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
                val body = r.body ?: throw IllegalStateException("Empty response")
                val tmp = File(dir, "$fileName.part")
                body.byteStream().use { i -> tmp.outputStream().use { o ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        if (job.cancelled) throw InterruptedException("cancelled")
                        val n = i.read(buf); if (n < 0) break
                        o.write(buf, 0, n); job.done.addAndGet(n.toLong())
                    }
                } }
                if (dst.exists()) dst.delete()
                if (!tmp.renameTo(dst)) throw IllegalStateException("Couldn't save ${show(dst)}")
            }
            if (install) "Downloaded ${show(dst)} (${size(dst.length())}). " + installNow(dst, obb)
            else "Saved ${show(dst)} (${size(dst.length())})"
        }
    }

    private fun installApk(path: String, url: String, obbFolder: String): String {
        if (url.isNotBlank()) return download(url, "/sdcard/PicoBridge/Downloads", "", install = true, obb = obbFolder)
        if (path.isBlank()) throw IllegalArgumentException("Give path (an .apk on the headset) or url")
        val apk = f(path)
        if (!apk.isFile) throw IllegalArgumentException("Not found: ${show(apk)}")
        return installNow(apk, obbFolder)
    }

    /** Copies any OBB data into place, then hands the APK to Android's installer: the user taps Install in the headset. */
    private fun installNow(apk: File, obbFolder: String): String {
        if (!c.packageManager.canRequestPackageInstalls()) {
            throw IllegalStateException("Pico Bridge isn't allowed to install apps yet. In Pico Bridge, tap \"Allow installing apps\".")
        }
        val info = c.packageManager.getPackageArchiveInfo(apk.path, 0) ?: throw IllegalArgumentException("${show(apk)} isn't a valid APK")
        val pkg = info.packageName
        var obbNote = ""
        if (obbFolder.isNotBlank()) {
            val src = f(obbFolder)
            if (!src.isDirectory) throw IllegalArgumentException("OBB folder not found: ${show(src)}")
            val dst = File(root, "Android/obb/$pkg"); dst.mkdirs()
            src.listFiles()?.filter { it.isFile && it.name.endsWith(".obb") }?.forEach { it.copyTo(File(dst, it.name), overwrite = true) }
            obbNote = " OBB files copied to ${show(dst)}."
        }
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(pkg) }
        val sid = pi.createSession(params)
        pi.openSession(sid).use { s ->
            apk.inputStream().use { i -> s.openWrite("base.apk", 0, apk.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            s.commit(resultSender("install", pkg))
        }
        return "Installer opened for $pkg ${info.versionName ?: ""}.$obbNote The user must tap Install in the headset; " +
            "check jobs or list_apps afterwards."
    }

    private fun resultSender(what: String, pkg: String) = PendingIntent.getBroadcast(
        c, (what + pkg).hashCode(),
        Intent(c, PackageResultReceiver::class.java).putExtra("what", what).putExtra("pkg", pkg),
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
    ).intentSender

    // ---------- apps ----------

    private data class AppRow(val label: String, val pkg: String, val version: String, val apk: Long, val obb: Long, val data: Long, val system: Boolean) {
        val total get() = apk + obb + data
    }

    private fun appRows(includeSystem: Boolean): List<AppRow> {
        val pm = c.packageManager
        @Suppress("DEPRECATION")
        return pm.getInstalledPackages(0).mapNotNull { p ->
            val ai = p.applicationInfo ?: return@mapNotNull null
            val system = ai.flags and ApplicationInfo.FLAG_SYSTEM != 0 && ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP == 0
            if (system && !includeSystem) return@mapNotNull null
            val apk = (listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())).sumOf { File(it).length() }
            AppRow(pm.getApplicationLabel(ai).toString(), p.packageName, p.versionName ?: "",
                apk, du(File(root, "Android/obb/${p.packageName}")), du(File(root, "Android/data/${p.packageName}")), system)
        }
    }

    private fun listApps(sort: String, includeSystem: Boolean, query: String): String {
        val q = query.lowercase()
        val rows = appRows(includeSystem).filter { q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
            .let { if (sort == "name") it.sortedBy { r -> r.label.lowercase() } else it.sortedByDescending { r -> r.total } }
        val free = StatFs(root.path).availableBytes
        return "${rows.size} apps (${size(rows.sumOf { it.total })} in total; ${size(free)} free). Sizes: app + OBB data + other data.\n" +
            rows.joinToString("\n") { "• ${it.label} (${it.pkg} ${it.version}): ${size(it.total)} = ${size(it.apk)} + ${size(it.obb)} + ${size(it.data)}" }
    }

    private fun openApp(pkg: String): String {
        val i = c.packageManager.getLaunchIntentForPackage(pkg) ?: throw IllegalArgumentException("$pkg isn't installed or can't be opened")
        c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Opened $pkg"
    }

    private fun uninstall(pkg: String, confirmed: Boolean): String {
        val row = appRows(true).firstOrNull { it.pkg == pkg } ?: throw IllegalArgumentException("$pkg isn't installed")
        if (!confirmed) return "Not removed yet. ${row.label} uses ${size(row.total)}. Ask the user (suggest backup_saves first), then call again with confirmed=true."
        c.packageManager.packageInstaller.uninstall(pkg, resultSender("uninstall", pkg))
        return "Uninstall started for ${row.label}. The user must confirm in the headset."
    }

    private fun backupApp(pkg: String, includeObb: Boolean): String {
        val ai = try { c.packageManager.getApplicationInfo(pkg, 0) } catch (e: PackageManager.NameNotFoundException) {
            throw IllegalArgumentException("$pkg isn't installed")
        }
        @Suppress("DEPRECATION")
        val ver = c.packageManager.getPackageInfo(pkg, 0).versionName ?: "v"
        val label = c.packageManager.getApplicationLabel(ai).toString().replace(Regex("[^A-Za-z0-9 ._-]"), "_")
        val dst = File(home, "Backups/${label}_$ver")
        val apks = listOf(File(ai.sourceDir)) + (ai.splitSourceDirs?.map { File(it) } ?: emptyList())
        val obb = File(root, "Android/obb/$pkg")
        val total = apks.sumOf { it.length() } + if (includeObb) du(obb) else 0
        return startJob("Back up $label $ver -> ${show(dst)}", total) { job ->
            dst.mkdirs()
            apks.forEachIndexed { i, a -> copyTree(a, File(dst, if (i == 0) "$pkg.apk" else a.name), job) }
            if (includeObb && obb.isDirectory) copyTree(obb, File(dst, "obb/$pkg"), job)
            "Saved to ${show(dst)}"
        }
    }

    private fun findOldObb(): String {
        val pm = c.packageManager
        val obbRoot = File(root, "Android/obb")
        val out = ArrayList<String>(); var total = 0L
        obbRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            @Suppress("DEPRECATION")
            val code = try { pm.getPackageInfo(dir.name, 0).versionCode } catch (_: PackageManager.NameNotFoundException) { null }
            val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
            if (code == null) {
                val s = du(dir); total += s
                out += "• ${show(dir)}/ (${size(s)}): app not installed"
            } else {
                files.filter { it.name.endsWith(".obb") }.forEach { obb ->
                    val v = obb.name.split('.').getOrNull(1)?.toIntOrNull()
                    if (v != null && v != code && files.any { o -> o.name.split('.').getOrNull(1)?.toIntOrNull() == code && o.name.startsWith(obb.name.substringBefore('.')) }) {
                        total += obb.length(); out += "• ${show(obb)} (${size(obb.length())}): old version $v, installed is $code"
                    }
                }
            }
        }
        return if (out.isEmpty()) "No leftover OBB data found."
        else "Leftover OBB data (${size(total)}). Ask the user before deleting any of it with delete:\n" + out.joinToString("\n")
    }

    // ---------- looking at screenshots and recordings ----------

    /** Returns a picture (or one frame of a video) from the headset, scaled down, for Claude to look at. */
    private fun viewMedia(path: String, seconds: Double): Picture {
        val file = f(path)
        if (!file.isFile) throw IllegalArgumentException("Not found: ${show(file)}")
        val ext = file.name.substringAfterLast('.', "").lowercase()
        var note: String
        val bmp: android.graphics.Bitmap = if (ext in setOf("mp4", "mkv", "webm", "3gp", "mov")) {
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(file.path)
                val durMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val atMs = if (seconds >= 0) (seconds * 1000).toLong().coerceIn(0, durMs) else durMs / 2
                note = "Frame at %.1f s of a %.1f s video (${show(file)}).".format(atMs / 1000.0, durMs / 1000.0)
                r.getFrameAtTime(atMs * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: throw IllegalStateException("Couldn't read a frame from ${show(file)}")
            } finally { r.release() }
        } else {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.path, o)
            if (o.outWidth <= 0) throw IllegalArgumentException("${show(file)} isn't a picture or video")
            var sample = 1
            while (o.outWidth / sample > 3200 || o.outHeight / sample > 3200) sample *= 2
            note = "${show(file)} (${o.outWidth}x${o.outHeight})."
            android.graphics.BitmapFactory.decodeFile(file.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IllegalStateException("Couldn't read ${show(file)}")
        }
        val scale = minOf(1f, 1600f / maxOf(bmp.width, bmp.height))
        val small = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val out = java.io.ByteArrayOutputStream()
        small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
        return Picture(note, out.toByteArray())
    }

    // ---------- save games ----------

    private fun backupSaves(pkg: String): String {
        val src = File(root, "Android/data/$pkg")
        if (!src.isDirectory) throw IllegalArgumentException("No save data for $pkg in ${show(src)} (some games keep saves where apps can't reach)")
        val dst = File(home, "Saves/$pkg/${stamp.format(Date())}")
        return startJob("Back up saves of $pkg -> ${show(dst)}", du(src)) { job ->
            copyTree(src, dst, job); "Saves backed up to ${show(dst)}"
        }
    }

    private fun restoreSaves(pkg: String, backup: String, confirmed: Boolean): String {
        val base = File(home, "Saves/$pkg")
        val list = base.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()
        if (list.isEmpty()) throw IllegalArgumentException("No save backups for $pkg")
        val pick = if (backup.isBlank()) list.first() else list.firstOrNull { it.name == backup }
            ?: throw IllegalArgumentException("No backup \"$backup\". Available: ${list.joinToString { it.name }}")
        if (!confirmed) return "Backups for $pkg: ${list.joinToString { it.name }}. Restoring ${pick.name} overwrites the current saves: ask the user, then call again with confirmed=true."
        val dst = File(root, "Android/data/$pkg")
        return startJob("Restore saves of $pkg from ${pick.name}", du(pick)) { job ->
            copyOver(pick, dst, job); "Restored ${pick.name} into ${show(dst)}"
        }
    }

    private fun copyOver(src: File, dst: File, job: Job) {
        if (src.isDirectory) { dst.mkdirs(); src.listFiles()?.forEach { copyOver(it, File(dst, it.name), job) } }
        else { if (dst.exists()) dst.delete(); copyTree(src, dst, job) }
    }
}

/** Receives the installer's answers; when Android needs the user to confirm, opens its prompt in the headset. */
class PackageResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                val what = intent.getStringExtra("what"); val pkg = intent.getStringExtra("pkg")
                val ok = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_SUCCESS
                ResultLog.lines.add("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.UK).format(java.util.Date())} $what $pkg: ${if (ok) "done" else "not done ($msg)"}")
            }
        }
    }
}

/** Small in-memory log of install/uninstall results (shown in the app and by jobs). */
object ResultLog {
    val lines: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
}
