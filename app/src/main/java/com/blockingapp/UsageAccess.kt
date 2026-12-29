package com.blockingapp

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process

/**
 * Foreground-app detection backed by UsageStatsManager, used as a second
 * source of truth alongside the accessibility service's own window-state
 * events and [android.view.accessibility.AccessibilityNodeInfo] polling.
 *
 * Some apps (Instagram among them) don't reliably fire a
 * TYPE_WINDOW_STATE_CHANGED accessibility event when their existing task is
 * simply brought back to the front (e.g. from Recents or a notification) if
 * their window was never torn down — so nothing tells the accessibility
 * service a new app is in front, and `rootInActiveWindow` can briefly return
 * a stale or null package while that window is still settling. UsageEvents
 * come straight from the system's own foreground-app tracking and don't
 * depend on the accessibility tree at all, so they catch that case.
 */
object UsageAccess {

    @Suppress("DEPRECATION") // checkOpNoThrow, not unsafeCheckOpNoThrow: minSdk 26 predates API 29.
    fun isGranted(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * The package most recently moved to the foreground within [windowMs] of
     * now, per the system's own usage events — or null if none were reported
     * (e.g. access not granted, or nothing changed foreground recently).
     */
    @Suppress("DEPRECATION") // MOVE_TO_FOREGROUND, not ACTIVITY_RESUMED: minSdk 26 predates API 29.
    fun currentForegroundPackage(context: Context, windowMs: Long = 10_000L): String? {
        if (!isGranted(context)) return null
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - windowMs, now)
        val event = UsageEvents.Event()
        var latestPackage: String? = null
        var latestTime = -1L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            if (event.timeStamp >= latestTime) {
                latestTime = event.timeStamp
                latestPackage = event.packageName
            }
        }
        return latestPackage
    }
}
