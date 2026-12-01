package dev.phonebridge

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityWindowInfo

/** Safety checks shared by the tools and the Essential Key. */
object Guard {
    /** The first blocked app that has a window on screen (split screen, pop-up window, behind a pulled-down shade…). */
    fun blockedOnScreen(svc: AccessibilityService): String? {
        val blocked = Prefs.blocklist(svc)
        if (blocked.isEmpty()) return null
        val fg = try { svc.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        if (fg != null && fg in blocked) return fg
        return try {
            svc.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root?.packageName?.toString() }
                .firstOrNull { it in blocked }
        } catch (_: Exception) { null }
    }

    /** The secret part of the relay URL (last path segment), so it can be hidden wherever it appears. */
    fun secret(svc: AccessibilityService): String? =
        Prefs.relayUrl(svc).trimEnd('/').substringAfterLast('/').takeIf { it.length >= 12 }

    fun mask(text: String, secret: String?): String =
        if (secret == null || !text.contains(secret)) text else text.replace(secret, "••••(relay secret hidden)")
}
