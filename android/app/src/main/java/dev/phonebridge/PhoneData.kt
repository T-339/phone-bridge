package dev.phonebridge

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Keeps the notification shade readable for Claude, plus a short in-memory history of what arrived. */
class NotifListener : NotificationListenerService() {
    companion object {
        @Volatile var instance: NotifListener? = null
        private const val MAX = 300
        private val history = ArrayDeque<NotifItem>()

        @Synchronized fun remember(i: NotifItem) {
            // Same notification updated with the same text: keep one copy.
            if (history.any { it.key == i.key && it.title == i.title && it.text == i.text }) return
            if (history.size >= MAX) history.removeFirst()
            history.addLast(i)
        }

        @Synchronized fun past(): List<NotifItem> = history.toList()
    }

    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { if (instance === this) instance = null }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        NotifItem.from(this, sbn)?.let { remember(it) }
    }
}

data class NotifItem(val key: String, val pkg: String, val app: String, val title: String, val text: String, val time: Long) {
    companion object {
        fun from(c: Context, sbn: StatusBarNotification): NotifItem? {
            val n = sbn.notification ?: return null
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
            val ex = n.extras ?: return null
            val title = (ex.getCharSequence(Notification.EXTRA_TITLE) ?: ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))?.toString() ?: ""
            val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString(" / ")
            val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: lines ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
            if (title.isBlank() && text.isBlank()) return null
            val app = try {
                c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
            } catch (_: Exception) { sbn.packageName }
            return NotifItem(sbn.key, sbn.packageName, app, title.trim(), text.trim(), sbn.postTime)
        }
    }
}

/** The phone_data tool: reads the phone's own data without opening apps. */
class PhoneData(private val c: Context) {

    private val fmt = SimpleDateFormat("EEE d MMM HH:mm", Locale.UK)
    private fun t(ms: Long) = fmt.format(Date(ms))

    fun run(a: JSONObject): String {
        val limit = a.optInt("limit", 20).coerceIn(1, 100)
        val query = a.optString("query").trim().lowercase()
        return when (val kind = a.optString("kind")) {
            "notifications" -> notifications(query, limit, history = false)
            "notification_history" -> notifications(query, limit, history = true)
            "sms" -> sms(query, a.optString("box", "inbox"), limit)
            "call_log" -> callLog(query, limit)
            "contacts" -> contacts(query, limit)
            "calendar" -> calendar(a.optDouble("days_back", 0.0), a.optDouble("days_ahead", 7.0), query, limit)
            "device_status" -> deviceStatus()
            else -> throw IllegalArgumentException("Unknown kind \"$kind\". Use notifications, notification_history, sms, call_log, contacts, calendar or device_status.")
        }
    }

    // ---------- notifications ----------

    private fun notifications(query: String, limit: Int, history: Boolean): String {
        val l = NotifListener.instance ?: throw IllegalStateException(
            "Phone Bridge can't read notifications yet. In the Phone Bridge app, under \"6. Phone data\", tap " +
            "\"Allow reading notifications\" and switch Phone Bridge on.")
        val blocked = Prefs.blocklist(c)
        val items = if (history) NotifListener.past()
            else (try { l.activeNotifications.toList() } catch (_: Exception) { emptyList() }).mapNotNull { NotifItem.from(c, it) }
        val shown = items.filter { it.pkg !in blocked && it.pkg != c.packageName }
            .filter { query.isEmpty() || "${it.app} ${it.pkg} ${it.title} ${it.text}".lowercase().contains(query) }
            .sortedByDescending { it.time }
            .take(limit)
        val head = if (history) "Notifications that arrived since Phone Bridge last started (newest first; kept in memory only):"
                   else "Notifications in the shade now (newest first):"
        if (shown.isEmpty()) return "$head\n(none${if (query.isNotEmpty()) " matching \"$query\"" else ""})"
        val hidden = items.count { it.pkg in blocked }
        return head + "\n" + shown.joinToString("\n") { "• ${t(it.time)} ${it.app}: ${it.title}${if (it.text.isNotEmpty()) " — ${it.text.take(400)}" else ""}" } +
            if (hidden > 0) "\n($hidden from blocked apps not shown)" else ""
    }

    // ---------- texts, calls, contacts, calendar ----------

    private fun need(perm: String, what: String) {
        if (c.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("Phone Bridge isn't allowed to read $what yet. In the Phone Bridge app, under " +
                "\"6. Phone data\", tap \"Allow reading texts, calls, contacts and calendar\".")
        }
    }

    private val nameCache = HashMap<String, String?>()
    private fun nameFor(number: String?): String? {
        if (number.isNullOrBlank()) return null
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return nameCache.getOrPut(number) {
            try {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
                c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            } catch (_: Exception) { null }
        }
    }

    private fun sms(query: String, box: String, limit: Int): String {
        need(Manifest.permission.READ_SMS, "text messages")
        val uri = Uri.parse(when (box) { "sent" -> "content://sms/sent"; "all" -> "content://sms"; else -> "content://sms/inbox" })
        val out = ArrayList<String>()
        c.contentResolver.query(uri, arrayOf("address", "body", "date", "type"), null, null, "date DESC")?.use { cur ->
            while (cur.moveToNext() && out.size < limit) {
                val addr = cur.getString(0); val body = cur.getString(1) ?: ""; val date = cur.getLong(2)
                val who = nameFor(addr)?.let { "$it ($addr)" } ?: (addr ?: "?")
                if (query.isNotEmpty() && !"$who $body".lowercase().contains(query)) continue
                val dir = if (cur.getInt(3) == 2) "to" else "from"
                out += "• ${t(date)} $dir $who: ${body.replace('\n', ' ').take(500)}"
            }
        }
        return "Text messages ($box, newest first):\n" + out.joinToString("\n").ifEmpty { "(none)" }
    }

    private fun callLog(query: String, limit: Int): String {
        need(Manifest.permission.READ_CALL_LOG, "the call log")
        val out = ArrayList<String>()
        c.contentResolver.query(CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            null, null, "${CallLog.Calls.DATE} DESC")?.use { cur ->
            while (cur.moveToNext() && out.size < limit) {
                val num = cur.getString(0); val name = cur.getString(1) ?: nameFor(num)
                val who = name?.let { "$it ($num)" } ?: (num ?: "unknown")
                if (query.isNotEmpty() && !who.lowercase().contains(query)) continue
                val type = when (cur.getInt(2)) {
                    CallLog.Calls.INCOMING_TYPE -> "incoming"; CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                    CallLog.Calls.MISSED_TYPE -> "MISSED"; CallLog.Calls.REJECTED_TYPE -> "rejected"
                    CallLog.Calls.BLOCKED_TYPE -> "blocked"; else -> "call"
                }
                val secs = cur.getLong(4)
                out += "• ${t(cur.getLong(3))} $type $who${if (secs > 0) ", ${secs / 60}m ${secs % 60}s" else ""}"
            }
        }
        return "Calls (newest first):\n" + out.joinToString("\n").ifEmpty { "(none)" }
    }

    private fun contacts(query: String, limit: Int): String {
        need(Manifest.permission.READ_CONTACTS, "contacts")
        if (query.isEmpty()) throw IllegalArgumentException("Give a query (part of the name, number or email).")
        val people = LinkedHashMap<String, MutableList<String>>()
        c.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null)?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(0) ?: continue; val num = cur.getString(1) ?: continue
                if ("$name $num".lowercase().contains(query)) people.getOrPut(name) { mutableListOf() }.add(num)
            }
        }
        c.contentResolver.query(ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME, ContactsContract.CommonDataKinds.Email.ADDRESS),
            null, null, null)?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(0) ?: continue; val mail = cur.getString(1) ?: continue
                if ("$name $mail".lowercase().contains(query)) people.getOrPut(name) { mutableListOf() }.add(mail)
            }
        }
        return "Contacts matching \"$query\":\n" + people.entries.take(limit)
            .joinToString("\n") { "• ${it.key}: ${it.value.distinct().joinToString(", ")}" }.ifEmpty { "(none)" }
    }

    private fun calendar(back: Double, ahead: Double, query: String, limit: Int): String {
        need(Manifest.permission.READ_CALENDAR, "the calendar")
        val now = System.currentTimeMillis()
        val from = now - (back.coerceIn(0.0, 365.0) * 86_400_000).toLong()
        val to = now + (ahead.coerceIn(0.0, 365.0) * 86_400_000).toLong()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(from.toString()).appendPath(to.toString()).build()
        val out = ArrayList<String>()
        c.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION),
            null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cur ->
            while (cur.moveToNext() && out.size < limit) {
                val title = cur.getString(0) ?: "(no title)"; val loc = cur.getString(4) ?: ""
                if (query.isNotEmpty() && !"$title $loc".lowercase().contains(query)) continue
                val allDay = cur.getInt(3) == 1
                val begin = cur.getLong(1)
                val day = SimpleDateFormat("EEE d MMM", Locale.UK).apply {
                    if (allDay) timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.format(Date(begin))
                val time = if (allDay) "all day" else "${SimpleDateFormat("HH:mm", Locale.UK).format(Date(begin))}–" +
                    SimpleDateFormat("HH:mm", Locale.UK).format(Date(cur.getLong(2)))
                out += "• $day $time $title${if (loc.isNotBlank()) " @ $loc" else ""}"
            }
        }
        return "Calendar ${t(from)} to ${t(to)}:\n" + out.joinToString("\n").ifEmpty { "(nothing)" }
    }

    // ---------- device status ----------

    private fun deviceStatus(): String {
        val bat = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val plugged = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            else -> "other"
        }
        val st = StatFs(Environment.getDataDirectory().path)
        val gbFree = st.availableBytes / 1e9; val gbTotal = st.totalBytes / 1e9
        val am = c.getSystemService(AudioManager::class.java)
        val ringer = when (am.ringerMode) { AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "normal" }
        val dnd = when (c.getSystemService(NotificationManager::class.java).currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "off"; NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> "unknown"; else -> "ON"
        }
        val media = "${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
        return JSONObject()
            .put("battery_percent", level).put("charging", plugged)
            .put("network", net)
            .put("storage_free", "%.1f of %.0f GB".format(gbFree, gbTotal))
            .put("ringer", ringer).put("do_not_disturb", dnd).put("media_volume", media)
            .put("screen_on", c.getSystemService(PowerManager::class.java).isInteractive)
            .put("locked", c.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            .put("time", t(System.currentTimeMillis()))
            .toString(2)
    }
}
