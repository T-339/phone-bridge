package dev.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class Result(val text: String?, val image: String? = null, val mime: String = "image/jpeg")

class Commands(private val svc: AccessibilityService) {

    /** Elements from the last get_screen call; the list index is the id Claude uses. */
    private val nodes = ArrayList<AccessibilityNodeInfo>()

    private val allowedWhenBlocked = setOf("phone_status", "press_key", "open_app", "list_apps", "recent_events", "phone_data")

    /** Tools that work fine with the screen off, so they don't wake the phone. */
    private val noWake = setOf("phone_status", "recent_events", "list_apps", "phone_data")

    fun run(tool: String, a: JSONObject): Result {
        if (tool !in noWake && !(tool == "press_key" && a.optString("key") == "lock_screen")) ensureAwake()
        if (tool !in allowedWhenBlocked) {
            Guard.blockedOnScreen(svc)?.let {
                throw IllegalStateException("$it is on the blocked list in Phone Bridge and is on screen, so Claude can't " +
                    "read or act on the screen right now. Go home or close that app.")
            }
        }
        return when (tool) {
            "phone_status" -> Result(deviceInfo().toString(2))
            "get_screen" -> Result(dumpScreen(a.optBoolean("all", false)))
            "screenshot" -> screenshot(a.optInt("max_size", 1000).coerceIn(200, 1600))
            "tap" -> tapAt(a.getDouble("x").toFloat(), a.getDouble("y").toFloat(), a.optBoolean("long", false))
            "tap_element" -> tapElement(a.getInt("id"), a.optBoolean("long", false))
            "swipe" -> swipe(a)
            "scroll" -> scroll(a.getString("direction"), if (a.has("id")) a.getInt("id") else null)
            "type_text" -> typeText(a.getString("text"), if (a.has("id")) a.getInt("id") else null,
                a.optBoolean("append", false), a.optBoolean("submit", false))
            "press_key" -> pressKey(a.getString("key"))
            "open_app" -> openApp(a.getString("name"))
            "list_apps" -> listApps(a.optString("filter", ""))
            "open_url" -> openUrl(a.getString("url"))
            "recent_events" -> Result(EventLog.dump(a.optBoolean("clear", false)))
            "run_steps" -> runSteps(a)
            "phone_data" -> Result(PhoneData(svc).run(a))
            "wait_for" -> waitForTool(a)
            else -> throw IllegalArgumentException("Unknown tool $tool")
        }
    }

    // ---------- wake ----------

    /**
     * If the screen is off (or on the swipe screen), turn it on and dismiss the swipe screen.
     * If the phone is properly locked (needs PIN/fingerprint), say so instead of waking it in a pocket.
     */
    private fun ensureAwake() {
        val pm = svc.getSystemService(PowerManager::class.java)
        val km = svc.getSystemService(KeyguardManager::class.java)
        if (pm.isInteractive && !km.isKeyguardLocked) return
        if (km.isDeviceLocked) {
            throw IllegalStateException("The phone is locked (needs your fingerprint or PIN), so Claude can't use it. " +
                "Unlock it, or use \"Lock after screen timeout\" so turning the screen off doesn't lock it straight away.")
        }
        EventLog.add("wake    turning the screen on for Claude")
        val i = Intent(svc, WakeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        svc.startActivity(i)
        val until = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < until && (!pm.isInteractive || km.isKeyguardLocked)) Thread.sleep(100)
        Thread.sleep(400) // let the app behind redraw
        if (!pm.isInteractive) throw IllegalStateException("Couldn't turn the screen on.")
    }

    // ---------- info ----------

    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        svc.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    private fun foregroundPackage(): String? = try {
        svc.rootInActiveWindow?.packageName?.toString()
    } catch (_: Exception) { null }

    fun deviceInfo(): JSONObject {
        val (w, h) = screenSize()
        val battery = svc.getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return JSONObject()
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE)
            .put("screen", "${w}x$h")
            .put("battery_percent", battery)
            .put("screen_on", svc.getSystemService(PowerManager::class.java).isInteractive)
            .put("locked", svc.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            .put("foreground_app", foregroundPackage() ?: "unknown")
    }

    // ---------- reading the screen ----------

    private fun dumpScreen(all: Boolean): String {
        nodes.clear()
        secretNow = Guard.secret(svc)
        val blocked = Prefs.blocklist(svc)
        val (w, h) = screenSize()
        val sb = StringBuilder()
        sb.append("Screen ${w}x$h, foreground app: ${foregroundPackage() ?: "unknown"}\n")
        val windows = try { svc.windows.sortedByDescending { it.layer } } catch (_: Exception) { emptyList() }
        if (windows.isEmpty()) {
            val root = svc.rootInActiveWindow ?: return sb.append("(screen content not available)").toString()
            walk(root, 0, all, sb)
        } else {
            for (win in windows) {
                val root = win.root ?: continue
                if (root.packageName?.toString() in blocked) { sb.append("== (blocked app hidden) ==\n"); continue }
                sb.append("== ").append(windowType(win.type))
                win.title?.let { sb.append(" \"").append(it).append('"') }
                root.packageName?.let { sb.append(" (").append(it).append(')') }
                sb.append(" ==\n")
                walk(root, 0, all, sb)
            }
        }
        if (nodes.size >= MAX_NODES) sb.append("… (truncated at $MAX_NODES elements)\n")
        return sb.toString()
    }

    private fun windowType(t: Int) = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
        else -> "window"
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, all: Boolean, sb: StringBuilder) {
        if (nodes.size >= MAX_NODES) return
        if (!n.isVisibleToUser) return
        val text = if (n.isPassword) "(hidden)" else
            n.text?.toString()?.takeIf { it.isNotBlank() && !n.isShowingHintText }?.let { Guard.mask(it, secretNow) }
        val desc = n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { Guard.mask(it, secretNow) }
        val hint = n.hintText?.toString()?.takeIf { it.isNotBlank() }
        val interesting = all || n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable ||
            n.isCheckable || text != null || desc != null
        var childDepth = depth
        if (interesting) {
            val id = nodes.size
            nodes.add(n)
            val r = Rect().also { n.getBoundsInScreen(it) }
            sb.append(" ".repeat(min(depth, 10)))
            sb.append('[').append(id).append("] ")
            sb.append(n.className?.toString()?.substringAfterLast('.') ?: "View")
            text?.let { sb.append(" \"").append(clip(it)).append('"') }
            if (desc != null && desc != text) sb.append(" desc=\"").append(clip(desc)).append('"')
            hint?.let { sb.append(" hint=\"").append(clip(it)).append('"') }
            val flags = ArrayList<String>()
            if (n.isClickable) flags.add("click")
            if (n.isLongClickable) flags.add("long")
            if (n.isEditable) flags.add("edit")
            if (n.isScrollable) flags.add("scroll")
            if (n.isCheckable) flags.add(if (n.isChecked) "checked" else "unchecked")
            if (n.isFocused) flags.add("focused")
            if (n.isSelected) flags.add("selected")
            if (!n.isEnabled) flags.add("disabled")
            if (flags.isNotEmpty()) sb.append(" {").append(flags.joinToString(",")).append('}')
            sb.append(" [").append(r.left).append(',').append(r.top).append("][")
                .append(r.right).append(',').append(r.bottom).append("]\n")
            childDepth = depth + 1
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, childDepth, all, sb)
        }
    }

    private fun clip(s: String) = s.replace('\n', ' ').let { if (it.length > 160) it.take(160) + "…" else it }

    private fun node(id: Int): AccessibilityNodeInfo {
        val n = nodes.getOrNull(id) ?: throw IllegalArgumentException("No element [$id]. Call get_screen again.")
        if (!n.refresh()) throw IllegalStateException("Element [$id] is gone from the screen. Call get_screen again.")
        return n
    }

    // ---------- screenshot ----------

    private fun screenshot(maxSize: Int): Result {
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        var err: String? = null
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(s: AccessibilityService.ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                        bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                    } catch (e: Exception) {
                        err = "could not read screenshot: ${e.message}"
                    } finally {
                        s.hardwareBuffer.close()
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    err = when (errorCode) {
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "too soon after the last screenshot, try again"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "this app blocks screenshots (secure window); use get_screen"
                        else -> "screenshot failed (code $errorCode)"
                    }
                    latch.countDown()
                }
            })
        if (!latch.await(10, TimeUnit.SECONDS)) throw IllegalStateException("screenshot timed out")
        err?.let { throw IllegalStateException(it) }
        val full = bmp ?: throw IllegalStateException("screenshot empty")
        val scale = min(1f, maxSize.toFloat() / max(full.width, full.height))
        val img = if (scale < 1f)
            Bitmap.createScaledBitmap(full, (full.width * scale).roundToInt(), (full.height * scale).roundToInt(), true)
        else full
        val out = ByteArrayOutputStream()
        img.compress(Bitmap.CompressFormat.JPEG, 70, out)
        val factor = full.width.toFloat() / img.width
        val text = "Screenshot ${img.width}x${img.height} of a ${full.width}x${full.height} screen. " +
            "Multiply image coordinates by ${"%.3f".format(factor)} to get screen coordinates for tap/swipe."
        if (img !== full) img.recycle()
        full.recycle()
        return Result(text, Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
    }

    // ---------- gestures ----------

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000))
        val g = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var ok = false
        val sent = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }, null)
        if (!sent) return false
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun clampPoint(x: Float, y: Float): Pair<Float, Float> {
        val (w, h) = screenSize()
        return x.coerceIn(0f, (w - 1).toFloat()) to y.coerceIn(0f, (h - 1).toFloat())
    }

    private fun tapAt(x: Float, y: Float, long: Boolean): Result {
        val (cx, cy) = clampPoint(x, y)
        val p = Path().apply { moveTo(cx, cy) }
        if (!gesture(p, if (long) 800 else 60)) throw IllegalStateException("tap was cancelled")
        return Result("${if (long) "Long-pressed" else "Tapped"} at ${cx.roundToInt()},${cy.roundToInt()}.")
    }

    private fun tapElement(id: Int, long: Boolean): Result {
        val n = node(id)
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var target: AccessibilityNodeInfo? = n
        while (target != null && !(if (long) target.isLongClickable else target.isClickable)) target = target.parent
        if (target != null && target.performAction(action)) {
            return Result("${if (long) "Long-pressed" else "Tapped"} [$id].")
        }
        val r = Rect().also { n.getBoundsInScreen(it) }
        return tapAt(r.exactCenterX(), r.exactCenterY(), long)
    }

    private fun swipe(a: JSONObject): Result {
        val (x1, y1) = clampPoint(a.getDouble("x1").toFloat(), a.getDouble("y1").toFloat())
        val (x2, y2) = clampPoint(a.getDouble("x2").toFloat(), a.getDouble("y2").toFloat())
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        if (!gesture(p, a.optLong("duration_ms", 300))) throw IllegalStateException("swipe was cancelled")
        return Result("Swiped.")
    }

    private fun scroll(dir: String, id: Int?): Result {
        if (id != null) {
            val n = node(id)
            val act = when (dir) {
                "down" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                "up" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                "left" -> AccessibilityAction.ACTION_SCROLL_LEFT.id
                "right" -> AccessibilityAction.ACTION_SCROLL_RIGHT.id
                else -> throw IllegalArgumentException("direction must be up/down/left/right")
            }
            if (n.performAction(act)) return Result("Scrolled [$id] $dir.")
            // fall through to a gesture inside the element
            val r = Rect().also { n.getBoundsInScreen(it) }
            return Result(swipeIn(r, dir))
        }
        val (w, h) = screenSize()
        return Result(swipeIn(Rect(0, (h * 0.15).toInt(), w, (h * 0.85).toInt()), dir))
    }

    private fun swipeIn(r: Rect, dir: String): String {
        val cx = r.exactCenterX(); val cy = r.exactCenterY()
        val dx = r.width() * 0.3f; val dy = r.height() * 0.3f
        val p = Path()
        when (dir) {
            "down" -> { p.moveTo(cx, cy + dy); p.lineTo(cx, cy - dy) }   // finger moves up = content scrolls down
            "up" -> { p.moveTo(cx, cy - dy); p.lineTo(cx, cy + dy) }
            "right" -> { p.moveTo(cx + dx, cy); p.lineTo(cx - dx, cy) }
            "left" -> { p.moveTo(cx - dx, cy); p.lineTo(cx + dx, cy) }
            else -> throw IllegalArgumentException("direction must be up/down/left/right")
        }
        if (!gesture(p, 350)) throw IllegalStateException("scroll gesture was cancelled")
        return "Scrolled $dir."
    }

    // ---------- typing + keys ----------

    private fun focusedInput(): AccessibilityNodeInfo? {
        svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        try {
            for (w in svc.windows) w.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        } catch (_: Exception) {}
        return null
    }

    private fun typeText(text: String, id: Int?, append: Boolean, submit: Boolean): Result =
        typeInto(if (id != null) node(id) else null, text, append, submit)

    private fun typeInto(target: AccessibilityNodeInfo?, text: String, append: Boolean, submit: Boolean): Result {
        var n = target ?: focusedInput()
            ?: throw IllegalStateException("No text field is focused. Tap one first or pass its id.")
        if (!n.isEditable) {
            n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Thread.sleep(300)
            n = focusedInput()?.takeIf { it.isEditable }
                ?: throw IllegalStateException("That element is not a text field.")
        }
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = if (append && !n.isShowingHintText) n.text?.toString() ?: "" else ""
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
        }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            throw IllegalStateException("The field did not accept the text.")
        }
        var msg = "Typed ${text.length} characters."
        if (submit) {
            Thread.sleep(150)
            n.refresh()
            msg += if (n.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) " Pressed enter."
            else " Enter key not supported here; tap the send/search button instead."
        }
        return Result(msg)
    }

    private fun pressKey(key: String): Result {
        if (key == "enter") {
            val n = focusedInput() ?: throw IllegalStateException("No text field is focused.")
            if (!n.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) {
                throw IllegalStateException("Enter key not supported here; tap the send/search button instead.")
            }
            return Result("Pressed enter.")
        }
        val action = when (key) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "lock_screen" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            "power_dialog" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            else -> throw IllegalArgumentException("Unknown key $key")
        }
        if (!svc.performGlobalAction(action)) throw IllegalStateException("$key did not work")
        return Result("Pressed $key.")
    }

    // ---------- apps + links ----------

    private data class App(val label: String, val pkg: String)

    private fun apps(): List<App> {
        val pm = svc.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(intent, 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }

    private fun listApps(filter: String): Result {
        val f = filter.lowercase()
        val list = apps().filter { f.isEmpty() || it.label.lowercase().contains(f) || it.pkg.lowercase().contains(f) }
        return Result(list.joinToString("\n") { "${it.label} — ${it.pkg}" }.ifEmpty { "No matching apps." })
    }

    private fun openApp(name: String): Result {
        val q = name.trim().lowercase()
        val all = apps()
        val app = all.firstOrNull { it.pkg.lowercase() == q }
            ?: all.firstOrNull { it.label.lowercase() == q }
            ?: all.firstOrNull { it.label.lowercase().startsWith(q) }
            ?: all.firstOrNull { it.label.lowercase().contains(q) }
            ?: throw IllegalArgumentException("No app called \"$name\". Use list_apps to see what is installed.")
        if (app.pkg in Prefs.blocklist(svc)) throw IllegalStateException("${app.label} is on the blocked list.")
        val launch = svc.packageManager.getLaunchIntentForPackage(app.pkg)
            ?: throw IllegalStateException("${app.label} can't be launched.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        svc.startActivity(launch)
        return Result("Opened ${app.label} (${app.pkg}).")
    }

    private fun openUrl(url: String): Result {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            svc.startActivity(i)
        } catch (e: ActivityNotFoundException) {
            throw IllegalStateException("No app can open $url")
        }
        return Result("Opened $url.")
    }

    // ---------- several steps in one call ----------

    private class StepFailed(msg: String) : Exception(msg)

    /** Runs a list of steps on the phone, finding each target again on the current screen, then returns the screen. */
    private fun runSteps(a: JSONObject): Result {
        val steps = a.optJSONArray("steps") ?: throw IllegalArgumentException("steps must be an array")
        if (steps.length() !in 1..25) throw IllegalArgumentException("steps must have 1-25 items")
        val deadline = System.currentTimeMillis() + 36_000
        val log = StringBuilder()
        var stopped: String? = null
        for (i in 0 until steps.length()) {
            val st = steps.getJSONObject(i)
            val label = describeStep(st)
            if (System.currentTimeMillis() > deadline) { stopped = "time limit reached before step ${i + 1}"; break }
            try {
                checkBlocked()
                val msg = runStep(st, deadline)
                log.append("${i + 1}. $label: ok").append(if (msg.isNotEmpty()) " ($msg)" else "").append('\n')
            } catch (e: Exception) {
                if (st.optBoolean("optional", false) && e is StepFailed) {
                    log.append("${i + 1}. $label: skipped (${e.message})\n")
                    continue
                }
                log.append("${i + 1}. $label: FAILED (${e.message})\n")
                stopped = "stopped at step ${i + 1}; later steps were not run"
                break
            }
        }
        if (stopped != null) log.append(stopped.replaceFirstChar { it.uppercase() }).append(".\n")
        else log.append("All ${steps.length()} steps done.\n")
        if (a.optBoolean("screen", true)) {
            log.append("\nScreen now:\n").append(dumpScreen(false))
        }
        return Result(log.toString())
    }

    private fun describeStep(st: JSONObject): String {
        val act = st.optString("action")
        val what = listOf("text", "field", "name", "url", "key", "direction", "id_name")
            .firstNotNullOfOrNull { k -> st.optString(k).takeIf { it.isNotEmpty() }?.let { "\"${clip(it).take(40)}\"" } }
            ?: if (st.has("x")) "${st.optInt("x")},${st.optInt("y")}" else ""
        return "$act $what".trim()
    }

    private fun checkBlocked() {
        Guard.blockedOnScreen(svc)?.let { throw IllegalStateException("$it is on the blocked list and on screen") }
    }

    private fun runStep(st: JSONObject, deadline: Long): String {
        return when (val act = st.optString("action")) {
            "open_app" -> openApp(st.getString("name")).text.also { settle(2500) } ?: ""
            "open_url" -> openUrl(st.getString("url")).text.also { settle(2500) } ?: ""
            "tap", "long_press" -> {
                val long = act == "long_press" || st.optBoolean("long", false)
                if (st.has("x") && st.has("y")) {
                    tapAt(st.getDouble("x").toFloat(), st.getDouble("y").toFloat(), long)
                    settle(1500); ""
                } else {
                    val n = findOrWait(st, deadline)
                    val note = clickNode(n, long)
                    settle(1500); note
                }
            }
            "type" -> {
                val field = if (st.has("field") || st.has("id_name")) findOrWait(st, deadline, textKey = "field", editable = true) else null
                val msg = typeInto(field, st.getString("text"), st.optBoolean("append", false), st.optBoolean("submit", false)).text ?: ""
                settle(1000); msg
            }
            "scroll" -> { scroll(st.optString("direction", "down"), null); settle(1000); "" }
            "swipe" -> {
                val args = JSONObject().put("x1", st.getDouble("x1")).put("y1", st.getDouble("y1"))
                    .put("x2", st.getDouble("x2")).put("y2", st.getDouble("y2")).put("duration_ms", st.optLong("duration_ms", 300))
                swipe(args); settle(1000); ""
            }
            "key" -> { pressKey(st.getString("key")); settle(1200); "" }
            "back" -> { pressKey("back"); settle(1200); "" }
            "wait_for" -> {
                val gone = st.optBoolean("gone", false)
                val ms = (st.optDouble("timeout", 8.0) * 1000).toLong().coerceIn(200, 20_000)
                val t0 = System.currentTimeMillis()
                if (!waitUntil(minOf(System.currentTimeMillis() + ms, deadline)) { (findTarget(st, "text") != null) != gone })
                    throw StepFailed("\"${st.optString("text")}\" did not ${if (gone) "go away" else "appear"} within ${ms / 1000.0} s")
                "after ${(System.currentTimeMillis() - t0) / 100 / 10.0} s"
            }
            "pause" -> { Thread.sleep((st.optDouble("seconds", 1.0) * 1000).toLong().coerceIn(0, 10_000)); "" }
            else -> throw IllegalArgumentException("unknown action \"$act\"")
        }
    }

    /** Finds the step's target now, or waits briefly for it to appear (screens are often still loading). */
    private fun findOrWait(st: JSONObject, deadline: Long, textKey: String = "text", editable: Boolean = false): AccessibilityNodeInfo {
        val wait = (st.optDouble("timeout", 4.0) * 1000).toLong().coerceIn(0, 20_000)
        var hit: AccessibilityNodeInfo? = null
        waitUntil(minOf(System.currentTimeMillis() + wait, deadline)) { hit = findTarget(st, textKey, editable); hit != null }
        return hit ?: throw StepFailed("nothing on screen matching ${targetLabel(st, textKey)}")
    }

    private fun targetLabel(st: JSONObject, textKey: String) =
        st.optString(textKey).takeIf { it.isNotEmpty() }?.let { "\"$it\"" } ?: "id \"${st.optString("id_name")}\""

    /**
     * Looks for a visible element by its text or description (exact match first, then starts-with, then contains,
     * ignoring case) and/or by the end of its resource id. Top windows are searched first. `index` picks the nth match.
     */
    private fun findTarget(st: JSONObject, textKey: String = "text", editable: Boolean = false): AccessibilityNodeInfo? {
        val want = st.optString(textKey).trim().lowercase()
        val idName = st.optString("id_name").trim()
        if (want.isEmpty() && idName.isEmpty()) throw IllegalArgumentException("give $textKey or id_name")
        val exact = ArrayList<AccessibilityNodeInfo>(); val starts = ArrayList<AccessibilityNodeInfo>(); val contains = ArrayList<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            if (!editable || n.isEditable) {
                val idOk = idName.isEmpty() || (n.viewIdResourceName?.endsWith(idName) == true)
                if (idOk) {
                    if (want.isEmpty()) exact.add(n)
                    else {
                        val labels = listOfNotNull(n.text?.toString(), n.contentDescription?.toString(),
                            if (editable) n.hintText?.toString() else null).map { it.trim().lowercase() }
                        when {
                            labels.any { it == want } -> exact.add(n)
                            labels.any { it.startsWith(want) } -> starts.add(n)
                            labels.any { it.contains(want) } -> contains.add(n)
                        }
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { visit(it) }
        }
        val roots = try { svc.windows.sortedByDescending { it.layer }.mapNotNull { it.root } } catch (_: Exception) { emptyList() }
        val blockedPkgs = Prefs.blocklist(svc)
        for (r in roots.ifEmpty { listOfNotNull(svc.rootInActiveWindow) }) if (r.packageName?.toString() !in blockedPkgs) visit(r)
        val list = exact.ifEmpty { starts.ifEmpty { contains } }
        return list.getOrNull(st.optInt("index", 0))
    }

    private fun clickNode(n: AccessibilityNodeInfo, long: Boolean): String {
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var t: AccessibilityNodeInfo? = n
        while (t != null && !(if (long) t.isLongClickable else t.isClickable)) t = t.parent
        if (t != null && t.performAction(action)) return ""
        val r = Rect().also { n.getBoundsInScreen(it) }
        tapAt(r.exactCenterX(), r.exactCenterY(), long)
        return "tapped its position"
    }

    /** Polls every 200 ms until cond() is true or the deadline passes. */
    private fun waitUntil(deadline: Long, cond: () -> Boolean): Boolean {
        while (true) {
            try { if (cond()) return true } catch (e: IllegalArgumentException) { throw e } catch (_: Exception) {}
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(200)
        }
    }

    /** A cheap fingerprint of what's visible, to tell when the screen has stopped changing. */
    private fun screenSignature(): String {
        val sb = StringBuilder()
        var count = 0
        fun visit(n: AccessibilityNodeInfo) {
            if (count > 400 || !n.isVisibleToUser) return
            count++
            n.text?.let { sb.append(it) }
            n.contentDescription?.let { sb.append(it) }
            val r = Rect().also { n.getBoundsInScreen(it) }
            sb.append(r.left).append(',').append(r.top).append(';')
            for (i in 0 until n.childCount) n.getChild(i)?.let { visit(it) }
        }
        try { for (w in svc.windows) w.root?.let { visit(it) } } catch (_: Exception) {}
        return sb.toString()
    }

    /** Waits until two readings 250 ms apart match, up to maxMs. Returns true if the screen settled. */
    private fun settle(maxMs: Long): Boolean {
        val end = System.currentTimeMillis() + maxMs
        Thread.sleep(150)
        var last = screenSignature()
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250)
            val now = screenSignature()
            if (now == last) return true
            last = now
        }
        return false
    }

    // ---------- waiting for the screen ----------

    private fun waitForTool(a: JSONObject): Result {
        val secs = a.optDouble("timeout", 10.0).coerceIn(0.5, 30.0)
        val t0 = System.currentTimeMillis()
        val deadline = t0 + (secs * 1000).toLong()
        val hasTarget = a.optString("text").isNotEmpty() || a.optString("id_name").isNotEmpty()
        val gone = a.optBoolean("gone", false)
        val ok = if (hasTarget) waitUntil(deadline) { (findTarget(a) != null) != gone }
                 else settle(deadline - System.currentTimeMillis())
        val took = (System.currentTimeMillis() - t0) / 100 / 10.0
        val what = when {
            !hasTarget -> if (ok) "Screen settled after $took s." else "Screen still changing after $took s (animations or video can do this)."
            ok -> "\"${a.optString("text").ifEmpty { a.optString("id_name") }}\" ${if (gone) "went away" else "appeared"} after $took s."
            else -> "Gave up after $took s: \"${a.optString("text").ifEmpty { a.optString("id_name") }}\" did not ${if (gone) "go away" else "appear"}."
        }
        val sb = StringBuilder(what)
        if (a.optBoolean("screen", true)) sb.append("\n\nScreen now:\n").append(dumpScreen(false))
        return Result(sb.toString())
    }

    private var secretNow: String? = null

    companion object {
        private const val MAX_NODES = 350
    }
}
