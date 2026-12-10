package dev.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.os.PowerManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Essential Key (Nothing hardware button) -> talk to Claude.
 *
 * The key arrives as KEYCODE_UNKNOWN (code 0) with scan code 250, so it is matched on the scan code.
 * When the feature is off, nothing here touches the key and Essential Space works as normal.
 * When it is on, the key is consumed (so Essential Space should not open), and:
 *   - press        -> wake if needed, open Claude, start voice input, one buzz = listening
 *   - press again  -> stop and send ("new chat …" / "cancel" handled by the app)
 * Essential Space: switch the key back to normal from the notification.
 */
class EssentialKey(private val svc: AccessibilityService) {

    companion object {
        const val SCAN_CODE = 250
        const val CLAUDE_PKG = "com.anthropic.claude"
        const val ESSENTIAL_PKG = "com.nothing.ntessentialrecorder"
        private const val HOLD_MS = 400L
        private const val ARM_MS = 2000L
        private const val SEGMENT_MS = 300L
        private val STOP_WORDS = Regex("(?i)(stop (speech|dictat|listen|record|voice))|^done$|^finish|end voice|stop$")
    }

    private val main = Handler(Looper.getMainLooper())
    private var downAt = 0L
    private var held = false            // key currently down
    private var holdStarted = false     // passed the hold threshold
    private var voiceActive = false     // we started voice input
    private var holdPoint: Pair<Float, Float>? = null
    private var currentStroke: GestureDescription.StrokeDescription? = null
    private var lastKeyAt = 0L
    private var lastShortUpAt = 0L
    private var passThrough = false     // this press belongs to Essential Space (tap, then press again)
    private var toggleMode = false      // started from screen off: talk, then press again to stop
    private var swallowUp = false       // the press that stopped toggle mode

    /** Wakes the screen if needed, then opens Claude and starts voice. */
    private fun startVoiceFlow() {
        val pm = svc.getSystemService(PowerManager::class.java)
        val km = svc.getSystemService(KeyguardManager::class.java)
        if (km.isDeviceLocked) {
            EventLog.add("essential  phone is locked (needs fingerprint/PIN) -> can't dictate")
            toggleMode = false
            buzz(false)
            return
        }
        val delay = if (!pm.isInteractive || km.isKeyguardLocked) {
            EventLog.add("essential  waking the screen")
            svc.startActivity(Intent(svc, WakeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            700L
        } else 0L
        main.postDelayed({ openClaude(); waitForClaude(0) }, delay)
    }

    fun isEssentialKey(e: KeyEvent) = e.keyCode == KeyEvent.KEYCODE_UNKNOWN && e.scanCode == SCAN_CODE

    private var downSeen = false

    /**
     * Returns true to consume the key. Only called when the feature is on.
     * Press to talk, press again to send. A "press" is a key-down, or a key-up with no key-down before it
     * (with the screen off the system uses the key-down to wake the screen, so only the key-up arrives).
     */
    fun onKey(e: KeyEvent): Boolean {
        lastKeyAt = SystemClock.uptimeMillis()
        when (e.action) {
            KeyEvent.ACTION_DOWN -> if (e.repeatCount == 0 && !downSeen) { downSeen = true; press("down") }
            KeyEvent.ACTION_UP -> if (downSeen) downSeen = false else press("up only, screen was off")
        }
        return true
    }

    private fun press(how: String) {
        if (toggleMode && !voiceActive) {
            EventLog.add("essential  press ($how) while still starting -> ignored")
            return
        }
        if (toggleMode) {
            toggleMode = false
            if (isListening()) {
                EventLog.add("essential  press ($how) -> stop and send")
                stopVoice()
                return
            }
            EventLog.add("essential  dictation had already stopped")
        }
        EventLog.add("essential  press ($how) -> open Claude and start voice")
        toggleMode = true
        holdStarted = true
        voiceActive = false
        captureThenStart()
    }

    // ---------- "look at this": a screenshot of what was on screen before Claude opened ----------

    private var pendingShot: Bitmap? = null
    private var pendingShotApp: String? = null

    private fun dropShot() { pendingShot?.recycle(); pendingShot = null; pendingShotApp = null }

    /** Takes a screenshot of the app in front (kept in memory only), then opens Claude. */
    private var shotAt = 0L

    private fun captureThenStart() {
        val fg0 = try { svc.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        // Starting from inside Claude (e.g. a retry): keep the last screenshot for 2 minutes.
        if (fg0 == CLAUDE_PKG && pendingShot != null && SystemClock.uptimeMillis() - shotAt < 120_000) {
            EventLog.add("essential  keeping the screenshot of $pendingShotApp from ${(SystemClock.uptimeMillis() - shotAt) / 1000} s ago")
            startVoiceFlow(); return
        }
        dropShot()
        val pm = svc.getSystemService(PowerManager::class.java)
        val km = svc.getSystemService(KeyguardManager::class.java)
        val fg = try { svc.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        val worthIt = Prefs.essentialLookAtThis(svc) && pm.isInteractive && !km.isKeyguardLocked &&
            fg != null && fg != CLAUDE_PKG && fg != svc.packageName && fg != "com.android.systemui" &&
            Guard.blockedOnScreen(svc) == null
        if (!worthIt) { startVoiceFlow(); return }
        var started = false
        fun go() { if (!started) { started = true; startVoiceFlow() } }
        main.postDelayed({ go() }, 900) // never let a slow screenshot hold up the voice input
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(s: AccessibilityService.ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                        pendingShot = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        pendingShotApp = fg
                        shotAt = SystemClock.uptimeMillis()
                        hw?.recycle()
                    } catch (_: Exception) {} finally { s.hardwareBuffer.close() }
                    go()
                }
                override fun onFailure(errorCode: Int) { go() }
            })
        } catch (_: Exception) { go() }
    }

    /** Essential Space opened anyway (the system handled the key before us): close it and go back to Claude. */
    fun onWindow(pkg: String?) {
        if (pkg != ESSENTIAL_PKG) return
        if (SystemClock.uptimeMillis() - lastKeyAt > 3000) return
        if (passThrough) return
        if (!Prefs.essentialCloseOverlay(svc)) {
            EventLog.add("essential  Essential Space still opened (auto-close is off)")
            return
        }
        EventLog.add("essential  Essential Space still opened -> closing it")
        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        main.postDelayed({ openClaude() }, 250)
    }

    private fun openClaude() {
        val i = svc.packageManager.getLaunchIntentForPackage(CLAUDE_PKG)
        if (i == null) {
            EventLog.add("essential  Claude app not found")
            return
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try { svc.startActivity(i) } catch (e: Exception) { EventLog.add("essential  couldn't open Claude: ${e.message}") }
    }

    /** Polls until Claude's input bar is on screen, then starts voice. */
    private fun waitForClaude(tries: Int) {
        if (!holdStarted) return
        val holdMode = Prefs.essentialVoiceMethod(svc) == Prefs.VOICE_HOLD_BOX && !toggleMode
        // In hold-the-box mode there's no point starting once the key is already up.
        if (holdMode && !held && !toggleMode) { EventLog.add("essential  let go before Claude was ready"); return }
        val root = claudeRoot()
        if (root != null) {
            if (holdMode) {
                val box = find(root) { n -> n.isEditable } ?: find(root) { n -> desc(n).contains("hold to talk", true) }
                if (box != null) { startHold(box); return }
            } else {
                val mic = find(root) { n -> desc(n).equals("Start speech input", true) }
                    ?: find(root) { n -> val d = desc(n); d.startsWith("Start", true) && (d.contains("speech", true) || d.contains("dictat", true) || d.contains("voice", true)) }
                if (mic != null) {
                    val ok = click(mic)
                    voiceActive = ok
                    if (!ok) toggleMode = false
                    EventLog.add("essential  tapped \"${desc(mic)}\" ok=$ok")
                    if (ok) waitForListening(0) else buzz(false)
                    if (ok && !held && !toggleMode) main.postDelayed({ release() }, 600)
                    return
                }
            }
        }
        if (tries >= 30) {
            EventLog.add("essential  gave up: Claude's reply box/mic not found")
            toggleMode = false
            buzz(false)
            dumpButtons()
            return
        }
        main.postDelayed({ waitForClaude(tries + 1) }, 150)
    }

    // ---------- method 1: hold the reply box with a continuous touch ----------

    private fun startHold(box: AccessibilityNodeInfo) {
        val r = Rect().also { box.getBoundsInScreen(it) }
        val p = r.exactCenterX() to r.exactCenterY()
        holdPoint = p
        voiceActive = true
        EventLog.add("essential  holding reply box at ${p.first.toInt()},${p.second.toInt()}")
        val path = Path().apply { moveTo(p.first, p.second) }
        val s = GestureDescription.StrokeDescription(path, 0, SEGMENT_MS, true)
        dispatch(s)
        main.postDelayed({ if (voiceActive) buzz(true) }, 500)
    }

    // ---------- vibration: one buzz = listening, two = voice didn't start ----------

    /** Claude shows "Stop dictation" once it is actually listening. */
    private fun waitForListening(tries: Int) {
        val root = claudeRoot()
        val stop = root?.let { r -> find(r) { n -> isStopControl(n) } }
        if (stop != null) {
            EventLog.add("essential  listening (\"${desc(stop)}\" showing) -> buzz")
            buzz(true)
            return
        }
        if (tries >= 60) { EventLog.add("essential  voice didn't seem to start"); buzz(false); toggleMode = false; return }
        main.postDelayed({ waitForListening(tries + 1) }, 75)
    }

    private fun buzz(ok: Boolean) {
        try {
            val v = svc.getSystemService(Vibrator::class.java) ?: return
            val effect = if (ok) VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)
                         else VibrationEffect.createWaveform(longArrayOf(0, 70, 90, 70), -1)
            if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ACCESSIBILITY))
            } else {
                @Suppress("DEPRECATION") v.vibrate(effect)
            }
        } catch (e: Exception) { EventLog.add("essential  couldn't vibrate: ${e.message}") }
    }

    private fun dispatch(s: GestureDescription.StrokeDescription) {
        currentStroke = s
        val g = GestureDescription.Builder().addStroke(s).build()
        val sent = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!s.willContinue()) return
                val p = holdPoint ?: return
                val path = Path().apply { moveTo(p.first, p.second) }
                // Keep the finger down while the key is held, lift it shortly after release.
                val next = if (held) s.continueStroke(path, 0, SEGMENT_MS, true)
                           else s.continueStroke(path, 0, 50, false)
                dispatch(next)
                if (!next.willContinue()) { voiceActive = false; EventLog.add("essential  lifted touch") }
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                voiceActive = false
                EventLog.add("essential  hold gesture was cancelled")
            }
        }, null)
        if (!sent) { voiceActive = false; EventLog.add("essential  couldn't send hold gesture") }
    }

    // ---------- method 2: tap the mic, tap stop on release ----------

    private fun release() {
        if (Prefs.essentialVoiceMethod(svc) == Prefs.VOICE_HOLD_BOX) return // gesture loop lifts itself
        stopVoice()
    }

    private fun stopVoice() {
        if (!voiceActive) return
        voiceActive = false
        main.postDelayed({
            val root = claudeRoot() ?: return@postDelayed
            val stop = find(root) { n -> desc(n).equals("Stop dictation", true) }
                ?: find(root) { n -> isStopControl(n) }
            if (stop != null) {
                val ok = click(stop)
                EventLog.add("essential  tapped \"${desc(stop)}\" to stop voice ok=$ok")
                if (ok && Prefs.essentialAutoSend(svc)) main.postDelayed({ finishDictation(0) }, 250)
            } else {
                EventLog.add("essential  no stop button found; buttons on screen:")
                dumpButtons()
            }
        }, 150)
    }

    // ---------- after dictation: send, new chat, cancel ----------

    private val NEW_CHAT = Regex("^\\s*new\\s+(chat|conversation|session)\\b[\\s,.:;!?-]*(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val CANCEL = Regex("^\\s*(cancel( that| it)?|scratch that|never ?mind|forget (it|that)|delete (it|that))[\\s.!]*$", RegexOption.IGNORE_CASE)

    private fun isListening(): Boolean =
        claudeRoot()?.let { r -> find(r) { n -> isStopControl(n) } } != null

    private fun replyBox(root: AccessibilityNodeInfo) = find(root) { n -> n.isEditable }

    private val INVISIBLE = Regex("[\\u200B-\\u200F\\u2060-\\u2064\\uFEFF]")

    private fun boxText(box: AccessibilityNodeInfo): String =
        if (box.isShowingHintText) "" else (box.text ?: "").toString().replace(INVISIBLE, "").trim()

    /** Waits for Claude to finish turning speech into text, then acts on it. */
    private fun finishDictation(tries: Int) {
        val root = claudeRoot()
        val stillListening = root?.let { r -> find(r) { n -> isStopControl(n) } } != null
        val box = root?.let { replyBox(it) }
        val text = box?.let { boxText(it) } ?: ""
        if ((stillListening || text.isEmpty()) && tries < 25) {
            main.postDelayed({ finishDictation(tries + 1) }, 120)
            return
        }
        if (box == null || text.isEmpty()) { EventLog.add("essential  nothing to send"); return }
        handleText(root, box, text)
    }

    private fun handleText(root: AccessibilityNodeInfo, box: AccessibilityNodeInfo, text: String) {
        if (CANCEL.matches(text)) {
            setText(box, "")
            EventLog.add("essential  \"$text\" -> cleared, not sent")
            buzz(false)
            return
        }
        val nc = NEW_CHAT.find(text)
        val look = LOOK.find(if (nc != null) nc.groupValues[2] else text)
        if (look != null) {
            val shot = pendingShot
            if (shot == null) {
                EventLog.add("essential  \"look at this\" but no screenshot (screen was off, a blocked app, or Claude itself) -> sending text only")
                buzz(false)
                send(root)
                return
            }
            val rest = look.groupValues[1].trim().ifEmpty { "What's this?" }
            setText(box, "")
            val wantNew = nc != null
            EventLog.add("essential  \"look at this\" -> sharing the screenshot of $pendingShotApp to ${if (wantNew) "a new chat" else "the current chat"}")
            shareShot(shot, rest, wantNew)
            return
        }
        val m = NEW_CHAT.find(text)
        if (m != null) {
            val rest = m.groupValues[2].trim()
            EventLog.add("essential  \"new chat\" -> opening a new chat" + if (rest.isNotEmpty()) " and sending the rest" else ", then listening")
            openNewChat(text, rest, 0)
            return
        }
        send(root)
    }

    /**
     * Finds Claude's "New chat" button. Some chat screens (a chat opened from a project or the chat list) have
     * only "Go back" at the top, so step back (up to 3 times) until the button shows. The dictated text is only
     * cleared once the button is found; if it never is, the text is left in the box so nothing is lost.
     */
    private fun openNewChat(fullText: String, rest: String, backs: Int) {
        val root = claudeRoot() ?: run { EventLog.add("essential  Claude not in front for new chat"); buzz(false); return }
        val newBtn = find(root) { n ->
            val d = desc(n)
            d.equals("New session", true) || d.equals("New chat", true) || d.equals("Start new chat", true)
        }
        if (newBtn != null) {
            replyBox(root)?.let { setText(it, "") }
            click(newBtn)
            if (backs > 0) EventLog.add("essential  found New chat after going back $backs time(s)")
            main.postDelayed({ afterNewChat(rest, 0) }, 600)
            return
        }
        val back = find(root) { n ->
            val d = desc(n)
            d.equals("Go back", true) || d.equals("Navigate up", true) || d.equals("Back", true)
        }
        if (back != null && backs < 3) {
            // Keep the words safe before leaving this screen: the box may not survive going back.
            if (backs == 0) replyBox(root)?.let { setText(it, "") }
            click(back)
            main.postDelayed({ openNewChat(fullText, rest, backs + 1) }, 500)
            return
        }
        EventLog.add("essential  New chat button not found")
        dumpButtons()
        // Put the words back where the user can see them, so nothing is lost.
        replyBox(root)?.let { setText(it, fullText) }
        buzz(false)
    }

    private fun afterNewChat(rest: String, tries: Int) {
        val root = claudeRoot()
        val box = root?.let { replyBox(it) }
        if (box == null) {
            if (tries < 20) main.postDelayed({ afterNewChat(rest, tries + 1) }, 150)
            else { EventLog.add("essential  new chat didn't open"); buzz(false) }
            return
        }
        if (rest.isNotEmpty()) {
            setText(box, rest)
            main.postDelayed({ claudeRoot()?.let { send(it) } }, 300)
        } else {
            // Listen again in the new chat; press the key once to stop and send.
            toggleMode = true
            holdStarted = true
            waitForClaude(0)
        }
    }

    private val LOOK = Regex("^\\s*(?:(?:hey|hi|ok|okay|so|right|yeah|yes|yep|um|uh|er|claude)[\\s,.:;!?-]+){0,3}(?:look at (?:this|that)|what(?:'s| is) (?:this|that)|check this(?: out)?|what am i looking at)\\b[\\s,.:;!?-]*(.*)$",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** Shares the screenshot plus the question into Claude (a new chat), then taps Send once the image is attached. */
    private fun shareShot(shot: Bitmap, question: String, wantNew: Boolean) {
        try {
            val uri = ShotProvider.save(svc, shot)
            dropShot()
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, question)
                clipData = android.content.ClipData.newRawUri("screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(CLAUDE_PKG)
            }
            svc.startActivity(i)
            main.postDelayed({ sendShared(question, wantNew, 0) }, 1200)
        } catch (e: Exception) {
            EventLog.add("essential  couldn't share the screenshot: ${e.message}")
            buzz(false)
        }
    }

    private val NEW_CHAT_BTN = Regex("^(new chat|start a new chat|start new chat|new conversation|new session)$", RegexOption.IGNORE_CASE)

    /**
     * After sharing, Claude may show a "which chat?" picker. Log what's there once, pick "new chat" if offered,
     * then send once a composer with the question and an enabled Send button is showing.
     */
    private fun sendShared(question: String, wantNew: Boolean, tries: Int) {
        val root = claudeRoot()
        if (root != null) {
            val box = replyBox(root)
            val picker = box == null && find(root) { n -> desc(n).equals("Send to", true) || desc(n).equals("Recents", true) } != null
            if (picker) {
                // Claude's "Send to" sheet: New session, then Recents (the top one is the chat you were just in).
                val target = if (wantNew) find(root) { n -> NEW_CHAT_BTN.matches(desc(n).trim()) } else firstRecent(root)
                if (target != null) {
                    EventLog.add("essential  picker -> tapping \"${desc(target)}\"")
                    click(target)
                    main.postDelayed({ sendShared(question, wantNew, tries + 1) }, 800)
                    return
                }
                if (tries == 0) { EventLog.add("essential  picker, but no target found:"); dumpAll() }
            }
            if (box != null) {
                if (boxText(box).isEmpty()) setText(box, question)
                val btn = find(root) { n -> desc(n).startsWith("Send", true) && !desc(n).equals("Send to", true) }
                if (btn != null && btn.isEnabled && boxText(box).isNotEmpty()) {
                    val ok = click(btn)
                    EventLog.add("essential  sent screenshot + question via \"${desc(btn)}\" ok=$ok")
                    return
                }
            }
        }
        if (tries >= 40) {
            EventLog.add("essential  couldn't send after sharing; leaving it for you")
            dumpAll(); buzz(false)
            return
        }
        main.postDelayed({ sendShared(question, wantNew, tries + 1) }, 300)
    }

    /** The first chat listed under "Recents" in Claude's Send-to sheet. */
    private fun firstRecent(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val labelled = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.isVisibleToUser && desc(n).isNotBlank()) labelled.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        val i = labelled.indexOfFirst { desc(it).equals("Recents", true) }
        return if (i >= 0) labelled.getOrNull(i + 1) else null
    }

    /** Logs every labelled element in Claude's windows (to learn its share screens). */
    private fun dumpAll() {
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size > 60) return
            val d = desc(n)
            if (d.isNotEmpty() && n.isVisibleToUser) out += "\"${d.take(40)}\"${if (n.isClickable) "*" else ""}${if (n.isEditable) "(edit)" else ""}"
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        try { for (w in svc.windows) w.root?.takeIf { it.packageName == CLAUDE_PKG }?.let { walk(it) } } catch (_: Exception) {}
        EventLog.add("essential  screen: " + out.joinToString(", ").ifEmpty { "(nothing)" })
    }

    /** A dictation control (a short-labelled button), not message text that happens to contain the words. */
    private fun isStopControl(n: AccessibilityNodeInfo): Boolean {
        val d = desc(n)
        return d.isNotEmpty() && d.length <= 30 && (n.isClickable || n.className?.contains("Button") == true) &&
            !d.contains("responding", true) && STOP_WORDS.containsMatchIn(d)
    }

    private fun send(root: AccessibilityNodeInfo, tries: Int = 0) {
        val r = claudeRoot() ?: root
        val btn = find(r) { n -> val d = desc(n); (d.equals("Send", true) || d.equals("Send message", true)) && n.isEnabled }
        if (btn == null) {
            if (tries < 10) { main.postDelayed({ send(root, tries + 1) }, 250); return }
            EventLog.add("essential  Send button not found"); dumpButtons(); buzz(false); return
        }
        val ok = click(btn)
        EventLog.add("essential  tapped \"${desc(btn)}\" ok=$ok")
    }

    private fun setText(n: AccessibilityNodeInfo, t: String) {
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t) }
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }

    // ---------- node helpers ----------

    private fun claudeRoot(): AccessibilityNodeInfo? =
        (svc.windows.firstNotNullOfOrNull { w -> w.root?.takeIf { it.packageName == CLAUDE_PKG } }
            ?: svc.rootInActiveWindow?.takeIf { it.packageName == CLAUDE_PKG })
            ?.also { try { it.refresh() } catch (_: Exception) {} }

    private fun desc(n: AccessibilityNodeInfo) = (n.contentDescription ?: n.text ?: "").toString()

    private fun find(n: AccessibilityNodeInfo?, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null) return null
        if (n.isVisibleToUser && pred(n)) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            try { c.refresh() } catch (_: Exception) {}
            find(c, pred)?.let { return it }
        }
        return null
    }

    private fun click(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        while (cur != null) {
            if (cur.isClickable) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = cur.parent
        }
        // Nothing clickable in the tree: tap its centre instead.
        val r = Rect().also { n.getBoundsInScreen(it) }
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        return svc.dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50)).build(), null, null)
    }

    private fun dumpButtons() {
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val d = desc(n)
            if ((n.isClickable || n.isEditable) && d.isNotEmpty()) out += "\"${d.take(40)}\""
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(claudeRoot() ?: svc.rootInActiveWindow)
        EventLog.add("essential  buttons: " + out.joinToString(", ").ifEmpty { "(none)" })
    }
}
