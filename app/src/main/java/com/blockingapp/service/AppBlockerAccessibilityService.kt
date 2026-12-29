package com.blockingapp.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.abs
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.blockingapp.BlockerRepository
import com.blockingapp.FeatureBlocks
import com.blockingapp.FocusApp
import com.blockingapp.R
import com.blockingapp.ScreenFinder
import com.blockingapp.TrustedClock
import com.blockingapp.UninstallGate
import com.blockingapp.data.BlockedApp
import com.blockingapp.ui.BlockActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class AppBlockerAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    private val repository by lazy { BlockerRepository.getInstance(this) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }

    private var blockedPackages: Set<String> = emptySet()

    // Apps where only one section is blocked (e.g. Snapchat -> Discover).
    @Volatile private var featurePackages: Map<String, FeatureBlocks.Feature> = emptyMap()
    private val appLabels = HashMap<String, String>()
    private var lastFeatureScanAt = 0L
    // No new section block/redirect before this uptime (lets the last one finish).
    private var featureQuietUntil = 0L

    // Polling safety net. Window-state events only fire when a window first
    // appears — not while scrolling inside an already-open app. If the process
    // was killed during idle and rebound mid-scroll, no event fires until you
    // navigate elsewhere. Polling the live foreground window catches it fast.
    private val pollRunnable = object : Runnable {
        override fun run() {
            // Never let an exception here kill the service — it would take the
            // whole blocker process down and force a slow system rebind.
            try {
                if (powerManager.isInteractive) {
                    checkAndBlockForeground()
                    updateHeartbeat()
                }
            } catch (t: Throwable) {
                // Swallow and keep polling.
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    // In-memory break state to avoid a DB round-trip on every window event.
    // Set immediately when a break starts so the next window-state event
    // (triggered when the blocked app becomes visible again) sees the break.
    @Volatile var inMemoryBreakEndsAt: Long = 0L

    private var lastForegroundPackage: String? = null

    // App label ("Focus Blocker"), lowercased, used to recognize the settings /
    // package-installer screens that talk about *our* app.
    private var appLabel: String = ""

    // Debounce so we bounce out of an escape screen at most once per interval,
    // rather than firing HOME repeatedly while the screen is up.
    private var lastBounceAt: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        appLabel = runCatching {
            applicationInfo.loadLabel(packageManager).toString().lowercase()
        }.getOrDefault("focus blocker")

        startForegroundService(Intent(this, BlockerForegroundService::class.java))

        // Load blocked packages and break state before subscribing to changes,
        // so no window events slip through while the Flow emits its first value.
        scope.launch {
            blockedPackages = repository.getBlockModePackages().toSet()
            val allApps = repository.getAllBlockedApps()
            featurePackages = featureMap(allApps)
            inMemoryBreakEndsAt = repository.getDailyState().breakEndsAt
            diag(
                "service started. blocked apps: " +
                    allApps.joinToString { "${it.packageName}=${it.mode}" } +
                    " | section-blocked: ${featurePackages.keys}" +
                    " | on break: ${isOnBreakFast()}"
            )

            // Check immediately, then start the polling safety net.
            mainHandler.post { checkAndBlockForeground() }
            mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)

            // Only full-block apps trigger the block screen; section-blocked apps
            // stay usable and are handled by checkFeatureBlock().
            repository.blockedAppsFlow
                .onEach { apps ->
                    blockedPackages = apps
                        .filter { it.mode == com.blockingapp.data.BlockedApp.MODE_BLOCK }
                        .map { it.packageName }
                        .toSet()
                    featurePackages = featureMap(apps)
                }
                .launchIn(scope)
        }
    }

    private fun featureMap(apps: List<BlockedApp>): Map<String, FeatureBlocks.Feature> =
        apps.filter { it.mode == BlockedApp.MODE_FEATURE }
            .mapNotNull { app -> FeatureBlocks.forPackage(app.packageName)?.let { app.packageName to it } }
            .toMap()

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // The keyboard opening or closing: re-fit the covers around it.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Also a popup (e.g. Instagram's feed switcher) opening or closing
            // over a shielded screen.
            if (shieldDropPending) {
                // see passShieldTap
            } else if (shieldLeaving()) {
                shieldPkg?.let { checkFeatureBlock(it) }
            } else if (coverViews.isNotEmpty() || shieldView != null || keyboardTop() != null) {
                lastForegroundPackage?.takeIf { featurePackages.containsKey(it) }
                    ?.let { scheduleFeatureScan(it) }
            }
            return
        }
        val pkg = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (pkg == packageName) {
                // Our own cover window announces itself like this too; only one
                // of our screens (e.g. the block screen) means the button is gone.
                if (event.className?.toString()?.endsWith("Activity") == true) hideOverlays()
            } else if (featurePackages.containsKey(pkg)) {
                diag("$pkg: window ${event.className}")
                // Put the cover back where it was straight away; the scan below
                // corrects it if the button has moved or isn't on this screen.
                if (!isOnBreakFast()) {
                    lastCoverRects[pkg]?.let { showCover(it) }
                    val shield = featurePackages[pkg]?.shield
                    if (shield?.activity != null && shield.activity == event.className?.toString()) {
                        showLastShield(pkg)
                    }
                }
            } else {
                // Another app or the notification shade: the button isn't showing.
                hideOverlays()
            }
        }
        if (pkg == packageName) return // never block our own app

        // A tap is the earliest sign a blackout area is about to open or close:
        // react to it straight away instead of waiting for the screen to redraw.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val feature = featurePackages[pkg] ?: return
            if (!isOnBreakFast()) onFeatureClick(pkg, feature, event)
            scheduleFeatureScan(pkg)
            return
        }

        // Section blocks: switching tabs inside an app (e.g. to Snapchat's
        // Discover) only fires content-changed events, not window-state ones.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // Leaving a shielded screen: check every change, unthrottled, so the
            // shield drops the instant the next screen is up.
            if (shieldDropPending) return // see passShieldTap
            if (shieldLeaving() && pkg == shieldPkg) checkFeatureBlock(pkg)
            else if (featurePackages.containsKey(pkg)) scheduleFeatureScan(pkg)
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        // Uninstall protection: bounce the user away from the screens they'd use
        // to delete the app or turn off protection, unless the 24-hour wait has
        // elapsed. Wrapped so a traversal failure can never kill the service.
        try {
            if (isEscapeRoutePackage(pkg) && UninstallGate.shouldGuard(this) && isEscapeScreen()) {
                bounceFromEscapeScreen()
                return
            }
        } catch (t: Throwable) {
            // Swallow — never let uninstall-guarding take down the blocker.
        }

        if (pkg == "android" || pkg == "com.android.systemui") return

        lastForegroundPackage = pkg

        if (isOnBreakFast()) return
        if (featurePackages.containsKey(pkg)) {
            checkFeatureBlock(pkg)
            return
        }
        if (!blockedPackages.contains(pkg)) return

        mainHandler.post { launchBlockActivity() }
    }

    private var pendingScanPkg: String? = null
    private val pendingScan = Runnable {
        val pkg = pendingScanPkg ?: return@Runnable
        pendingScanPkg = null
        lastFeatureScanAt = android.os.SystemClock.uptimeMillis()
        checkFeatureBlock(pkg)
    }

    /**
     * Scans [pkg] now, or as soon as the throttle allows. Changes that arrive
     * while throttled are never dropped: the last one is scanned at the end of
     * the window, so the cover follows the screen without lagging behind.
     */
    private fun scheduleFeatureScan(pkg: String, minDelayMs: Long = 0L) {
        pendingScanPkg = pkg
        mainHandler.removeCallbacks(pendingScan)
        val sinceLast = android.os.SystemClock.uptimeMillis() - lastFeatureScanAt
        val wait = maxOf(minDelayMs, FEATURE_SCAN_THROTTLE_MS - sinceLast, 0L)
        if (wait == 0L) pendingScan.run() else mainHandler.postDelayed(pendingScan, wait)
    }

    /**
     * If [pkg] is showing a restricted section right now, either redirect (tap
     * through the app for the user) or step out of it and show the block screen.
     * Everything else in the app is left alone.
     */
    private fun checkFeatureBlock(pkg: String) {
        if (shieldDropPending) return // see passShieldTap
        try {
            if (isOnBreakFast()) {
                hideOverlays()
                diagThrottled(pkg, "$pkg: skipped, on a break")
                return
            }
            val feature = featurePackages[pkg] ?: run { hideOverlays(); return }
            val root = rootInActiveWindow
            if (root == null) {
                diagThrottled(pkg, "$pkg: no window content available")
                scheduleFeatureScan(pkg, EMPTY_WINDOW_RETRY_MS) // the app is still drawing
                return
            }
            if (root.packageName?.toString() != pkg) {
                // Being touched, our own overlay counts as the active window;
                // the app is still underneath, so keep the shield up.
                if (root.packageName?.toString() == packageName && ourOverlayActive()) {
                    updateShield(pkg, feature, null)
                    return
                }
                hideOverlays()
                diagThrottled(pkg, "$pkg: active window belongs to ${root.packageName}")
                return
            }
            val snapshot = snapshotScreen(root)
            updateCover(pkg, feature, snapshot)
            updateShield(pkg, feature, root.windowId to snapshot, root)
            val nowMs = android.os.SystemClock.uptimeMillis()
            val section = feature.sections.firstOrNull { candidate ->
                // A redirect that recently couldn't complete steps aside, so the
                // next matching section (e.g. a wall) handles the screen instead.
                (candidate.redirect == null ||
                    (failedRedirectUntil["$pkg/${candidate.name}"] ?: 0L) <= nowMs) &&
                    candidate.detect(snapshot.nodes) != null
            }
            if (shouldDiag(pkg)) {
                diag("$pkg: open section = ${section?.name ?: "none"}. Visible elements:\n" + describeScreen(root))
            }
            trackOnlyFirst(pkg, feature, section, nowMs)
            if (section == null) return

            val now = android.os.SystemClock.uptimeMillis()
            val onlyFirst = section.onlyFirst
            if (onlyFirst != null) {
                val index = section.detect(snapshot.nodes) ?: return
                val node = snapshot.nodes[index]
                val label = node.desc ?: node.text ?: return
                val key = "$pkg/${section.name}"
                val first = firstItems[key]
                if (first == null) {
                    firstItems[key] = label
                    diag("$pkg: ${section.name}: allowing the first one")
                    return
                }
                if (first == label || now < featureQuietUntil) return
                // Moved on to a different item: step back out of it.
                featureQuietUntil = now + FEATURE_BLOCK_DEBOUNCE_MS
                firstItems.remove(key)
                diag("$pkg: ${section.name}: moved past the first one, stepping back")
                performGlobalAction(GLOBAL_ACTION_BACK)
                showWallMessage(onlyFirst)
                return
            }

            if (now < featureQuietUntil) return
            val redirect = section.redirect
            val wall = section.wall
            featureQuietUntil = now + when {
                wall != null -> WALL_QUIET_MS
                redirect != null -> REDIRECT_QUIET_MS
                else -> FEATURE_BLOCK_DEBOUNCE_MS
            }

            if (wall != null) {
                val index = section.detect(snapshot.nodes) ?: return
                val scrolled = scrollBack(snapshot.infos[index])
                diag("$pkg: wall at ${section.name}, scrolled back=$scrolled")
                showWallMessage(wall)
                return
            }

            if (redirect != null) {
                // Unthrottled (unlike the periodic dump above): the screen right
                // before a redirect fires is otherwise very hard to capture, since
                // the redirect itself follows within ~100ms of the section opening.
                diag("$pkg: redirecting away from ${section.name}. Visible elements:\n" + describeScreen(root))
                runRedirect(pkg, section.name, redirect, 0, snapshot, retriesLeft = REDIRECT_RETRIES)
                return
            }

            // Step the app back out of the section first, so closing the block
            // screen lands the user somewhere usable instead of right back on it.
            // Launch after a short delay so this BACK can't close the block screen.
            performGlobalAction(GLOBAL_ACTION_BACK)
            mainHandler.postDelayed({
                launchBlockActivity(section.name, appLabel(pkg))
            }, FEATURE_BLOCK_LAUNCH_DELAY_MS)
        } catch (t: Throwable) {
            // Never let a traversal failure take down the blocker.
        }
    }

    /**
     * Taps the element [steps][index] finds on the current screen, then moves on
     * to the next step once the app has had a moment to react. If a step's
     * element isn't on screen yet, it's retried a couple of times, then dropped.
     */
    /** "pkg/section" → the label of the one item an [FeatureBlocks.Section.onlyFirst] section allows. */
    private val firstItems = HashMap<String, String>()
    /** "pkg/section" → when that section was last on screen. */
    private val firstItemsSeenAt = HashMap<String, Long>()

    /**
     * Forgets the allowed item once its section has been off screen for a
     * moment, so the next time it's opened (e.g. another reel from a chat) that
     * item is allowed in turn. A brief gap (a frame while loading) is ignored.
     */
    private fun trackOnlyFirst(
        pkg: String,
        feature: FeatureBlocks.Feature,
        current: FeatureBlocks.Section?,
        now: Long
    ) {
        for (s in feature.sections) {
            if (s.onlyFirst == null) continue
            val key = "$pkg/${s.name}"
            if (s === current) {
                firstItemsSeenAt[key] = now
            } else if (now - (firstItemsSeenAt[key] ?: 0L) > ONLY_FIRST_RESET_MS) {
                firstItems.remove(key)
            }
        }
    }

    /** "pkg/section" → when a redirect that couldn't complete may be tried again. */
    private val failedRedirectUntil = HashMap<String, Long>()

    private fun runRedirect(
        pkg: String,
        sectionName: String,
        steps: List<ScreenFinder>,
        index: Int,
        snapshot: Snapshot?,
        retriesLeft: Int
    ) {
        if (index >= steps.size) return
        try {
            val shot = snapshot ?: rootInActiveWindow
                ?.takeIf { it.packageName?.toString() == pkg }
                ?.let { snapshotScreen(it) }
            val target = shot?.let { steps[index](it.nodes) }
            if (shot == null || target == null) {
                if (retriesLeft > 0) {
                    mainHandler.postDelayed({
                        runRedirect(pkg, sectionName, steps, index, null, retriesLeft - 1)
                    }, REDIRECT_STEP_DELAY_MS)
                } else {
                    diag("$pkg: redirect step ${index + 1} found nothing to tap; giving up")
                    failedRedirectUntil["$pkg/$sectionName"] =
                        android.os.SystemClock.uptimeMillis() + REDIRECT_FAILURE_BACKOFF_MS
                    // Close whatever an earlier step opened (e.g. a menu).
                    if (index > 0) performGlobalAction(GLOBAL_ACTION_BACK)
                }
                return
            }
            val tapped = tap(shot.infos[target])
            diag("$pkg: redirect step ${index + 1} tapped=$tapped")
            val isLastStep = index + 1 >= steps.size
            mainHandler.postDelayed({
                if (isLastStep) {
                    // Diagnostic: what the last step's tap actually landed on.
                    rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg }?.let {
                        diag("$pkg: after redirect step ${index + 1}. Visible elements:\n" + describeScreen(it))
                    }
                }
                runRedirect(pkg, sectionName, steps, index + 1, null, REDIRECT_RETRIES)
            }, REDIRECT_STEP_DELAY_MS)
        } catch (t: Throwable) {
            // Never let a redirect failure take down the blocker.
        }
    }

    /** Scrolls the nearest scrollable list containing [node] back (up) a couple of pages. */
    private fun scrollBack(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth <= SCROLL_ANCESTOR_DEPTH) {
            if (current.isScrollable) {
                val list = current
                val ok = list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                mainHandler.postDelayed({
                    runCatching { list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }
                }, WALL_SECOND_SCROLL_DELAY_MS)
                return ok
            }
            current = current.parent
            depth++
        }
        return false
    }

    private var lastWallMessageAt = 0L

    private fun showWallMessage(message: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastWallMessageAt < WALL_MESSAGE_INTERVAL_MS) return
        lastWallMessageAt = now
        mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    // ---- Covers: hide a button by drawing over it --------------------------

    /** A solid patch: where, and in what colour. [blackout] is the index of its blackout area, or -1 for a button. */
    private data class CoverPatch(val rect: Rect, val color: Int, val blackout: Int = -1)

    /** "pkg/index" → where that blackout area last was, to black it out instantly next time. */
    private val lastBlackouts = HashMap<String, Rect>()
    /** pkg → keep the blackout predicted by a tap until then, while the new screen draws. */
    private val blackoutHoldUntil = HashMap<String, Long>()
    /** pkg → don't redraw blackouts until then: a tap is leaving the area. */
    private val blackoutSuppressUntil = HashMap<String, Long>()

    /**
     * Tapping something that opens a blackout area (e.g. Instagram's Search
     * tab) blacks it out at once, where it last was. Any other tap closes the
     * area (the area itself can't be tapped: its patch swallows touches).
     */
    private fun onFeatureClick(pkg: String, feature: FeatureBlocks.Feature, event: AccessibilityEvent) {
        val source = event.source
        // Some clickable wrappers carry no label of their own (e.g. Instagram's
        // feed-switcher dropdown: "Instagram Home Feed" sits on a child), so
        // fall back to a label inside it.
        val desc = source?.contentDescription?.toString()?.trim()?.lowercase()?.ifEmpty { null }
            ?: firstDescendantDesc(source)
            ?: event.contentDescription?.toString()?.trim()?.lowercase()?.ifEmpty { null }
        if (feature.shield?.openedBy?.invoke(screenNodeOf(source, desc)) == true) showLastShield(pkg)
        if (feature.blackouts.isEmpty()) return
        val clicked = FeatureBlocks.ScreenNode(
            text = (source?.text ?: event.text.joinToString(" ").ifEmpty { null })?.toString()?.trim()?.lowercase(),
            desc = desc,
            id = source?.viewIdResourceName,
            clickable = true,
            selected = source?.isSelected ?: false,
            focused = source?.isFocused ?: false,
            showingHint = false,
            editable = source?.isEditable ?: false
        )
        val now = android.os.SystemClock.uptimeMillis()
        val buttons = coverPatches.filter { it.blackout < 0 }
        val opened = feature.blackouts.withIndex().firstOrNull { it.value.openedBy?.invoke(clicked) == true }
        val rect = opened?.let { lastBlackouts["$pkg/${it.index}"] }
        if (opened != null && rect != null) {
            blackoutHoldUntil[pkg] = now + BLACKOUT_HOLD_MS
            blackoutSuppressUntil.remove(pkg)
            showCover(buttons + CoverPatch(Rect(rect), Color.BLACK, opened.index))
        } else if (opened == null) {
            blackoutHoldUntil.remove(pkg)
            blackoutSuppressUntil[pkg] = now + BLACKOUT_SUPPRESS_MS
            if (coverPatches.any { it.blackout >= 0 }) {
                if (buttons.isEmpty()) hideCover() else showCover(buttons)
            }
        }
    }

    /** The first non-empty description among [node] and its descendants, bounded like [collectScreenText]. */
    private fun firstDescendantDesc(node: AccessibilityNodeInfo?, maxVisited: Int = 40): String? {
        node ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(node)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxVisited) {
            val current = queue.removeFirst()
            visited++
            current.contentDescription?.toString()?.trim()?.lowercase()?.ifEmpty { null }?.let { return it }
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /** [node] as a [FeatureBlocks.ScreenNode] for matching, labelled [desc]. */
    private fun screenNodeOf(node: AccessibilityNodeInfo?, desc: String?) = FeatureBlocks.ScreenNode(
        text = node?.text?.toString()?.trim()?.lowercase(),
        desc = desc,
        id = node?.viewIdResourceName,
        clickable = true,
        selected = node?.isSelected ?: false,
        focused = node?.isFocused ?: false,
        showingHint = false
    )

    // ---- Shield: take over input on part of an app's screen ----------------
    // See FeatureBlocks.Shield. One at a time: it's only ever on one screen.

    private inner class ShieldView : View(this@AppBlockerAccessibilityService) {
        /** Where the black starts, in this view's own coordinates. */
        var blackTop = 0
        private val paint = Paint().apply { color = Color.BLACK }
        override fun onDraw(canvas: Canvas) {
            canvas.drawRect(0f, blackTop.toFloat(), width.toFloat(), height.toFloat(), paint)
        }
    }

    private var shieldView: ShieldView? = null
    private var shieldPkg: String? = null
    private var shieldRect: Rect? = null
    /** Where the black starts, in screen coordinates. */
    private var shieldBlackTop = 0
    private var shieldPassthrough = false
    /**
     * Until this uptime a tap the shield passed through is leaving the screen
     * (e.g. opening a story): the black stays, touches go through, and the
     * shield drops the moment the screen is gone.
     */
    private var shieldLeavingUntil = 0L
    /** The shield was dropped ahead of a full-screen view opening (see Shield.fullScreenOn). */
    private var shieldDroppedAhead = false
    /** Don't drop the shield for its screen being missing before this uptime. */
    private var shieldGraceUntil = 0L
    /** A drop ahead of a story is coming up: check nothing until it has happened. */
    private var shieldDropPending = false

    private fun shieldLeaving() = android.os.SystemClock.uptimeMillis() < shieldLeavingUntil
    /** pkg → where its shield last was, to put it back the instant the screen returns. */
    private val lastShields = HashMap<String, Pair<Rect, Int>>()

    private fun hideOverlays() {
        hideCover()
        hideShield()
    }

    private fun hideShield() {
        pendingTap = null
        val view = shieldView ?: return
        runCatching { getSystemService(WindowManager::class.java).removeView(view) }
        shieldView = null
        shieldPkg = null
        shieldRect = null
        shieldPassthrough = false
    }

    private fun showLastShield(pkg: String) {
        if (isOnBreakFast() || shieldLeaving() || shieldView != null) return
        val (rect, blackTop) = lastShields[pkg] ?: return
        showShield(pkg, rect, blackTop, passthrough = false)
    }

    /**
     * Covers [rect] with the shield, black from [blackTop] (screen y) down. In
     * [passthrough] mode it only draws: touches go straight through, for a
     * popup the app has opened over it.
     */
    private fun showShield(pkg: String, rect: Rect, blackTop: Int, passthrough: Boolean) {
        lastShields[pkg] = Rect(rect) to blackTop
        if (!passthrough) pendingTap = null
        val localBlack = (blackTop - rect.top).coerceIn(0, rect.height())
        val existing = shieldView
        try {
            if (existing != null && shieldRect == rect && shieldPassthrough == passthrough) {
                if (existing.blackTop != localBlack) {
                    existing.blackTop = localBlack
                    existing.invalidate()
                }
                shieldBlackTop = blackTop
                return
            }
            val params = coverParams(rect).apply {
                format = PixelFormat.TRANSLUCENT
                if (passthrough) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            val wm = getSystemService(WindowManager::class.java)
            val view = existing ?: ShieldView().apply {
                setOnTouchListener { _, e -> onShieldTouch(e); true }
            }
            view.blackTop = localBlack
            if (existing == null) wm.addView(view, params) else wm.updateViewLayout(view, params)
            view.invalidate()
            shieldView = view
            shieldPkg = pkg
            shieldRect = Rect(rect)
            shieldBlackTop = blackTop
            shieldPassthrough = passthrough
            diag("$pkg: shield ${rect.toShortString()} black from $blackTop" + if (passthrough) " (touch-through)" else "")
        } catch (t: Throwable) {
            diag("shield failed: $t")
            hideShield()
        }
    }

    /** True while the user is touching one of our own overlays (it's the active window then). */
    private fun ourOverlayActive(): Boolean = runCatching {
        windows.firstOrNull { it.isActive }?.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
    }.getOrDefault(false)

    /** An app window well short of the full screen: a popup menu or dialog, not a screen. */
    private fun isPopup(window: AccessibilityWindowInfo): Boolean {
        val r = Rect().also { window.getBoundsInScreen(it) }
        return r.height() < resources.displayMetrics.heightPixels * 3 / 4
    }

    /** [pkg]'s own app windows with their content, bottom-most first. */
    private fun appWindows(pkg: String): List<Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>> =
        runCatching { windows }.getOrNull().orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { w -> w.root?.takeIf { it.packageName?.toString() == pkg }?.let { w to it } }
            .sortedBy { it.first.layer }

    /**
     * Shows [feature]'s shield over whichever of [pkg]'s windows has its screen,
     * or hides it. [active] is the already-taken snapshot of the active window,
     * reused rather than taken twice. A higher window of the same app on top of
     * it is a popup the user opened through the shield: keep the black, let
     * touches through to the popup.
     */
    private fun updateShield(
        pkg: String,
        feature: FeatureBlocks.Feature,
        active: Pair<Int, Snapshot>?,
        activeRoot: AccessibilityNodeInfo? = null
    ) {
        val shield = feature.shield ?: return hideShield()
        val wins = appWindows(pkg)
        // A popup of the app's own (e.g. Instagram's feed switcher) is up over
        // the screen being shielded. While it's open the app dims that screen
        // and hides its content from us (confirmed live), so don't re-measure:
        // keep the black exactly where it was — re-measured, it would cover the
        // popup itself, since the shield sits above every app window — and let
        // touches through to the popup until it closes. The popup isn't always
        // listed as a window of its own (confirmed live), but it is the active
        // window's content then: a small box, not a screen.
        val activeIsPopup = activeRoot?.let {
            val r = Rect().also { b -> it.getBoundsInScreen(b) }
            r.height() < resources.displayMetrics.heightPixels * 3 / 4
        } ?: false
        val shown = shieldRect
        if (shown != null && shieldPkg == pkg && (activeIsPopup || wins.any { isPopup(it.first) })) {
            showShield(pkg, shown, shieldBlackTop, passthrough = true)
            return
        }
        var found: Pair<Rect, Int>? = null
        var popupAbove = false
        for ((i, win) in wins.withIndex()) {
            val nodes = active?.takeIf { it.first == win.first.id }?.second?.nodes
                ?: snapshotScreen(win.second).nodes
            val area = shield.area(nodes) ?: continue
            found = Rect(area.left, area.top, area.right, area.bottom) to (shield.blackTop(nodes) ?: area.top)
            popupAbove = i < wins.size - 1
            break
        }
        if (shieldDroppedAhead) {
            if (shieldLeaving()) {
                // Dropped ahead of a story opening: the app still reports the
                // old screen for a while, so don't cover it again — just wait
                // for it to say it's gone, then watch for the way back.
                if (found == null) {
                    shieldDroppedAhead = false
                    shieldLeavingUntil = 0L
                    if (shield.markers.isNotEmpty()) startAwayWatch(pkg, goneAlready = true)
                }
                return
            }
            shieldDroppedAhead = false // nothing opened after all: cover it again
        }
        found?.let { (rect, blackTop) ->
            showShield(pkg, rect, blackTop, passthrough = shieldLeaving() || popupAbove)
            return
        }
        // Just put back on the way back from a story: the app is still midway
        // through redrawing it and can briefly report it missing (confirmed live).
        if (shieldView != null && android.os.SystemClock.uptimeMillis() < shieldGraceUntil) return
        if (shieldView != null) {
            val after = android.os.SystemClock.uptimeMillis() - (shieldLeavingUntil - SHIELD_LEAVE_MS)
            diag("$pkg: shield dropped (screen gone)" + if (shieldLeaving()) ", ${after}ms after the tap" else "")
            // Moved off the screen within the app (a story, Following, another
            // tab): watch for the way back.
            if (shield.markers.isNotEmpty()) startAwayWatch(pkg, goneAlready = true)
        }
        shieldLeavingUntil = 0L
        hideShield()
    }

    /**
     * The app moved off its shielded screen (into a story, the Following feed,
     * another tab…) and until when to watch for it coming back. Coming back,
     * the app's events can trail the screen by most of a second (confirmed
     * live), long enough to see the feed, so while away its markers are looked
     * for every few frames — on a thread of its own, since each look waits on
     * the app and must never hold up the main thread.
     */
    @Volatile private var shieldAwayPkg: String? = null
    private var shieldAwayUntil = 0L
    /** The screen has been seen gone since leaving: its markers turning up again means it's back. */
    private var shieldAwaySeenGone = false
    private val watchThread = android.os.HandlerThread("shield-watch").apply { start() }
    private val watchHandler = Handler(watchThread.looper)

    /** [goneAlready]: the app has already confirmed the screen is gone. */
    private fun startAwayWatch(pkg: String, goneAlready: Boolean) {
        if (shieldAwayPkg == pkg) {
            shieldAwaySeenGone = shieldAwaySeenGone || goneAlready
            return
        }
        shieldAwayPkg = pkg
        shieldAwaySeenGone = goneAlready
        shieldAwayUntil = android.os.SystemClock.uptimeMillis() + SHIELD_AWAY_MAX_MS
        watchHandler.removeCallbacks(awayProbe)
        watchHandler.postDelayed(awayProbe, SHIELD_AWAY_POLL_MS)
    }

    /** Runs on [watchThread]: one quick look, handed to the main thread to act on. */
    private val awayProbe = object : Runnable {
        override fun run() {
            val pkg = shieldAwayPkg ?: return
            val look = try {
                val root = rootInActiveWindow
                val rootPkg = root?.packageName?.toString()
                val markers = featurePackages[pkg]?.shield?.markers.orEmpty()
                val showing = root != null && rootPkg == pkg && markers.any { m ->
                    root.findAccessibilityNodeInfosByText(m).any { it.isVisibleToUser }
                }
                rootPkg to showing
            } catch (t: Throwable) {
                null
            }
            mainHandler.post { onAwayLook(pkg, look) }
        }
    }

    private fun onAwayLook(pkg: String, look: Pair<String?, Boolean>?) {
        if (shieldAwayPkg != pkg) return
        val now = android.os.SystemClock.uptimeMillis()
        if (shieldView != null || now > shieldAwayUntil || isOnBreakFast()) {
            shieldAwayPkg = null
            return
        }
        if (look != null) {
            val (rootPkg, showing) = look
            if (rootPkg != null && rootPkg != pkg && rootPkg != packageName) {
                shieldAwayPkg = null // left the app altogether
                return
            }
            // Right after a drop ahead of a story the app still reports the
            // old screen; it only counts as back once it's been seen gone.
            if (!showing && rootPkg == pkg) shieldAwaySeenGone = true
            if (showing && shieldAwaySeenGone) {
                shieldAwayPkg = null
                shieldLeavingUntil = 0L
                shieldDroppedAhead = false
                diag("$pkg: back on the shielded screen")
                // Cover it where it was right away: a full check now waits on
                // the app mid-animation for most of a second (confirmed live).
                showLastShield(pkg)
                shieldGraceUntil = now + SHIELD_RETURN_GRACE_MS
                scheduleFeatureScan(pkg)
                mainHandler.postDelayed({ scheduleFeatureScan(pkg) }, SHIELD_RETURN_GRACE_MS + 20)
                return
            }
        }
        watchHandler.postDelayed(awayProbe, SHIELD_AWAY_POLL_MS)
    }

    private var shieldDownX = 0f
    private var shieldDownY = 0f
    private var shieldDownAt = 0L

    /** A tap being sent through the shield, and how many times it has bounced off it. */
    private var pendingTap: Pair<Int, Int>? = null
    private var pendingTapBounces = 0

    /** Swallows every touch; a tap above the black is passed through, a sideways swipe scrolls the stories. */
    private fun onShieldTouch(e: MotionEvent) {
        // Our own tap, sent before the shield had finished becoming
        // touch-through, landed on it instead of the app (confirmed live: the
        // story only opened on a second try). Send it again shortly.
        val bounced = pendingTap
        if (shieldPassthrough && bounced != null) {
            if (e.actionMasked == MotionEvent.ACTION_UP && pendingTapBounces++ < MAX_TAP_BOUNCES) {
                mainHandler.postDelayed({ dispatchTap(bounced.first, bounced.second) }, GESTURE_AFTER_PASSTHROUGH_MS)
            }
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                shieldDownX = e.rawX
                shieldDownY = e.rawY
                shieldDownAt = e.eventTime
            }
            MotionEvent.ACTION_UP -> {
                if (shieldDownY >= shieldBlackTop) return // the black part does nothing
                val dx = e.rawX - shieldDownX
                val dy = e.rawY - shieldDownY
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                val quick = e.eventTime - shieldDownAt < ViewConfiguration.getLongPressTimeout()
                if (abs(dx) < slop && abs(dy) < slop && quick) {
                    passShieldTap(shieldDownX.toInt(), shieldDownY.toInt())
                } else if (abs(dx) > 2 * slop && abs(dx) > 2 * abs(dy)) {
                    passShieldSwipe(shieldDownX.toInt(), shieldDownY.toInt(), forward = dx < 0)
                }
            }
        }
    }

    /** The node under ([x], [y]) on the shielded screen: the smallest one there. */
    private fun shieldedNodeAt(x: Int, y: Int): AccessibilityNodeInfo? {
        val pkg = shieldPkg ?: return null
        val root = appWindows(pkg).firstOrNull()?.second ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        var visited = 0
        val r = Rect()
        while (queue.isNotEmpty() && visited < MAX_FEATURE_NODES_SCANNED) {
            val node = queue.removeFirst()
            visited++
            node.getBoundsInScreen(r)
            if (!node.isVisibleToUser || !r.contains(x, y)) continue
            val area = r.width().toLong() * r.height()
            if (area <= bestArea) {
                best = node
                bestArea = area
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun passShieldTap(x: Int, y: Int) {
        val pkg = shieldPkg ?: return
        val shield = featurePackages[pkg]?.shield ?: return
        val rect = shieldRect ?: return
        var target = shieldedNodeAt(x, y)
        var depth = 0
        while (target != null && !target.isClickable && depth <= TAP_ANCESTOR_DEPTH) {
            target = target.parent
            depth++
        }
        if (target == null || !target.isClickable) return
        val desc = target.contentDescription?.toString()?.trim()?.lowercase()?.ifEmpty { null }
            ?: firstDescendantDesc(target)
        val popup = shield.popupOn(screenNodeOf(target, desc))
        if (!popup) {
            // Leaving this screen (a story, the camera, notifications): keep
            // the black, let touches through, and drop the shield as soon as
            // the next screen is up (see updateShield) — neither the feed
            // showing through nor a stale shield over the new screen.
            shieldLeavingUntil = android.os.SystemClock.uptimeMillis() + SHIELD_LEAVE_MS
            showShield(pkg, rect, shieldBlackTop, passthrough = true)
            mainHandler.postDelayed({ scheduleFeatureScan(pkg) }, SHIELD_LEAVE_MS + 20)
            // Don't wait on the app's events, which can go quiet for most of a
            // second while a story loads (confirmed live): look every few frames.
            val poll = object : Runnable {
                override fun run() {
                    if (!shieldLeaving() || (shieldView == null && !shieldDroppedAhead)) return
                    checkFeatureBlock(pkg)
                    mainHandler.postDelayed(this, SHIELD_LEAVE_POLL_MS)
                }
            }
            if (shield.fullScreenOn(screenNodeOf(target, desc))) {
                // A story opens over the screen almost at once, but the app goes
                // on reporting the old screen for most of a second (confirmed
                // live) — which left the black sitting over the story. Drop it
                // as the story comes up instead. No checks until then: one can
                // take most of a second while the app is busy opening the story,
                // and would hold this up behind it (confirmed live).
                shieldDropPending = true
                mainHandler.postDelayed({
                    shieldDropPending = false
                    if (shieldLeaving() && shieldPkg == pkg) {
                        shieldDroppedAhead = true
                        hideShield()
                        if (shield.markers.isNotEmpty()) startAwayWatch(pkg, goneAlready = false)
                        diag("$pkg: shield dropped ahead of the story")
                    }
                    mainHandler.postDelayed(poll, SHIELD_LEAVE_POLL_MS)
                }, SHIELD_FULLSCREEN_DROP_MS)
            } else {
                mainHandler.postDelayed(poll, SHIELD_LEAVE_POLL_MS)
            }
        }
        // Some buttons (Instagram's story bubbles) ignore an accessibility
        // click; for those, tap the screen itself through the shield. Only the
        // nearest clickable is tried: an outer container "accepts" the click
        // without doing what the tap would have (confirmed live).
        val clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            if (popup) showShield(pkg, rect, shieldBlackTop, passthrough = true)
            pendingTap = x to y
            pendingTapBounces = 0
            mainHandler.postDelayed({ dispatchTap(x, y) }, GESTURE_AFTER_PASSTHROUGH_MS)
        }
        diag("$pkg: shield passed a tap to \"${desc ?: target.text}\", " + if (clicked) "clicked" else "tapping")
    }

    private fun dispatchTap(x: Int, y: Int) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, TAP_GESTURE_MS)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    /** Scrolls the stories tray (the nearest small scrollable around the swipe), never the feed. */
    private fun passShieldSwipe(x: Int, y: Int, forward: Boolean) {
        val shieldHeight = shieldRect?.height() ?: return
        var node = shieldedNodeAt(x, y)
        val r = Rect()
        while (node != null) {
            node.getBoundsInScreen(r)
            if (node.isScrollable) {
                if (r.height() < shieldHeight / 2) {
                    node.performAction(
                        if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    )
                }
                return
            }
            node = node.parent
        }
    }

    /** One view per patch, in the same order as [coverPatches]. */
    private val coverViews = ArrayList<View>()
    private var coverPatches: List<CoverPatch> = emptyList()
    /** Where each app's patches last were, so reopening the app covers them instantly. */
    private val lastCoverRects = HashMap<String, List<CoverPatch>>()
    private val hideCoverRunnable = Runnable { hideCover() }

    /**
     * Puts a patch over each of [feature]'s buttons and blackout areas that's on
     * screen; hides them when none are.
     */
    private fun updateCover(pkg: String, feature: FeatureBlocks.Feature, snapshot: Snapshot) {
        if (feature.covers.isEmpty() && feature.blackouts.isEmpty()) return
        val screenWidth = resources.displayMetrics.widthPixels
        val patches = ArrayList<CoverPatch>()
        for (finder in feature.covers) {
            val index = finder(snapshot.nodes) ?: continue
            val rect = Rect().also { snapshot.infos[index].getBoundsInScreen(it) }
            if (rect.isEmpty) continue
            // Mid-swipe, a button can be reported partly off screen for a frame;
            // keep the patches where they are rather than chasing it.
            if (rect.left < 0 || rect.right > screenWidth) return
            patches.add(CoverPatch(rect, coverColor()))
        }
        val now = android.os.SystemClock.uptimeMillis()
        val suppressed = now < (blackoutSuppressUntil[pkg] ?: 0L)
        val holding = now < (blackoutHoldUntil[pkg] ?: 0L)
        for ((i, blackout) in feature.blackouts.withIndex()) {
            val key = "$pkg/$i"
            val b = blackout.area(snapshot.nodes)
            val rect = b?.let { Rect(it.left, it.top, it.right, it.bottom) }?.takeIf { !it.isEmpty }
            if (rect != null) {
                lastBlackouts[key] = Rect(rect)
                blackoutHoldUntil.remove(pkg) // the screen has caught up
                if (!suppressed) patches.add(CoverPatch(rect, Color.BLACK, i))
            } else if (holding) {
                // Tapped into it a moment ago; the new screen isn't drawn yet.
                coverPatches.firstOrNull { it.blackout == i }?.let { patches.add(it) }
            }
        }
        // Never draw over the keyboard: our patches sit above every window, it
        // included. Drop the ones underneath it, trim the ones reaching into it.
        val keyboard = keyboardTop()
        keyboard?.let { top ->
            for (i in patches.indices) {
                val p = patches[i]
                if (p.rect.bottom > top) patches[i] = p.copy(rect = Rect(p.rect).apply { bottom = top })
            }
            patches.removeAll { it.rect.height() <= 0 }
        }
        if (patches.isEmpty()) {
            // Blackouts go at once; button covers get a moment's grace.
            if (keyboard != null || coverPatches.any { it.blackout >= 0 }) hideCover() else hideCoverSoon()
            return
        }
        if (patches != coverPatches) {
            diag("$pkg: covering ${patches.joinToString { it.rect.toShortString() }}")
        }
        // Remembered for reopening the app: buttons only, since a blackout area
        // isn't necessarily the screen the app reopens on.
        lastCoverRects[pkg] = patches.filter { it.blackout < 0 }.map { it.copy(rect = Rect(it.rect)) }
        showCover(patches)
    }

    /** The top edge of the on-screen keyboard, or null when it isn't showing. */
    private fun keyboardTop(): Int? = runCatching {
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .map { Rect().also { r -> it.getBoundsInScreen(r) } }
            .filter { !it.isEmpty }
            .minOfOrNull { it.top }
    }.getOrNull()

    /**
     * Hides the patches unless something to cover turns up again within a
     * moment, so a single frame where the app's bar is missing doesn't blink.
     */
    private fun hideCoverSoon() {
        if (coverViews.isEmpty()) return
        mainHandler.removeCallbacks(hideCoverRunnable)
        mainHandler.postDelayed(hideCoverRunnable, COVER_HIDE_GRACE_MS)
    }

    private fun showCover(patches: List<CoverPatch>) {
        mainHandler.removeCallbacks(hideCoverRunnable)
        if (patches == coverPatches && coverViews.size == patches.size) return
        val wm = getSystemService(WindowManager::class.java)
        try {
            // Drop views no longer needed, then move/recolour/add one per patch.
            while (coverViews.size > patches.size) {
                runCatching { wm.removeView(coverViews.removeAt(coverViews.size - 1)) }
            }
            patches.forEachIndexed { i, patch ->
                val params = coverParams(patch.rect)
                if (i < coverViews.size) {
                    coverViews[i].setBackgroundColor(patch.color)
                    wm.updateViewLayout(coverViews[i], params)
                } else {
                    val view = View(this).apply {
                        setBackgroundColor(patch.color)
                        // Swallow every tap so what's underneath can't be pressed.
                        setOnTouchListener { _, _ -> true }
                    }
                    wm.addView(view, params)
                    coverViews.add(view)
                }
            }
            coverPatches = patches.map { it.copy(rect = Rect(it.rect)) }
        } catch (t: Throwable) {
            diag("cover failed: $t")
            hideCover()
        }
    }

    private fun coverParams(rect: Rect) = WindowManager.LayoutParams(
        rect.width(),
        rect.height(),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.OPAQUE
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = rect.left
        y = rect.top
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun hideCover() {
        mainHandler.removeCallbacks(hideCoverRunnable)
        if (coverViews.isEmpty()) return
        val wm = getSystemService(WindowManager::class.java)
        coverViews.forEach { view -> runCatching { wm.removeView(view) } }
        coverViews.clear()
        coverPatches = emptyList()
    }

    /** Matches the bottom bar: black in dark mode, white in light mode. */
    private fun coverColor(): Int {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (night == Configuration.UI_MODE_NIGHT_YES) Color.BLACK else Color.WHITE
    }

    /** Clicks [node], or its nearest clickable ancestor when it isn't clickable itself. */
    private fun tap(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth <= TAP_ANCESTOR_DEPTH) {
            if (current.isClickable) return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            current = current.parent
            depth++
        }
        return node.isEditable
    }

    /** The visible elements on screen, plus the live nodes behind them (same order). */
    private class Snapshot(
        val nodes: List<FeatureBlocks.ScreenNode>,
        val infos: List<AccessibilityNodeInfo>
    )

    private fun snapshotScreen(root: AccessibilityNodeInfo): Snapshot {
        val nodes = ArrayList<FeatureBlocks.ScreenNode>()
        val infos = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_FEATURE_NODES_SCANNED) {
            val node = queue.removeFirst()
            visited++
            if (node.isVisibleToUser) {
                nodes.add(
                    FeatureBlocks.ScreenNode(
                        text = node.text?.toString()?.trim()?.lowercase(),
                        desc = node.contentDescription?.toString()?.trim()?.lowercase(),
                        id = node.viewIdResourceName,
                        clickable = node.isClickable,
                        selected = node.isSelected,
                        focused = node.isFocused,
                        showingHint = node.isShowingHintText,
                        editable = node.isEditable,
                        bounds = Rect().also { node.getBoundsInScreen(it) }
                            .let { FeatureBlocks.Bounds(it.left, it.top, it.right, it.bottom) },
                        canScrollBackward = node.actionList.any {
                            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id
                        },
                        scrollable = node.isScrollable
                    )
                )
                infos.add(node)
            } else {
                // Nothing under a hidden view is visible, and every node read
                // waits on the app's UI thread — walking the hidden pages an app
                // keeps loaded (Instagram's other tabs) made one scan take 1–2s
                // and backed every event up behind it (confirmed live).
                continue
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return Snapshot(nodes, infos)
    }

    // ---- Diagnostics (debug builds only) ------------------------------------
    // Filter Logcat by the tag "FocusFeature" to see what the section blocker
    // sees inside an app. Throttled so it doesn't flood the log.

    private val isDebugBuild by lazy {
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }
    private val lastDiagAt = HashMap<String, Long>()

    private fun diag(message: String) {
        if (isDebugBuild) Log.d(DIAG_TAG, message)
    }

    private fun shouldDiag(key: String): Boolean {
        if (!isDebugBuild) return false
        val now = android.os.SystemClock.uptimeMillis()
        val last = lastDiagAt[key] ?: 0L
        if (now - last < DIAG_INTERVAL_MS) return false
        lastDiagAt[key] = now
        return true
    }

    private fun diagThrottled(key: String, message: String) {
        if (shouldDiag(key)) diag(message)
    }

    /** One line per visible element with text/description and its state flags. */
    private fun describeScreen(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        var lines = 0
        while (queue.isNotEmpty() && visited < MAX_FEATURE_NODES_SCANNED && lines < DIAG_MAX_LINES) {
            val (node, depth) = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue // see snapshotScreen
            val text = node.text?.toString()?.trim()?.take(40)
            val desc = node.contentDescription?.toString()?.trim()?.take(40)
            val hasLabel = !text.isNullOrEmpty() || !desc.isNullOrEmpty()
            if (node.isVisibleToUser && (hasLabel || node.isClickable || node.isScrollable || node.isEditable)) {
                val flags = buildList {
                    if (node.isSelected) add("SELECTED")
                    if (node.isChecked) add("CHECKED")
                    if (node.isClickable) add("clickable")
                    if (node.isEditable) add("editable")
                    if (node.isFocused) add("focused")
                    if (node.isShowingHintText) add("hint")
                    if (node.isScrollable) add("scrollable")
                    var p = node.parent
                    var d = 0
                    while (p != null && d < TAB_ANCESTOR_DEPTH) {
                        if (p.isSelected || p.isChecked) { add("parent${d + 1}-selected"); break }
                        p = p.parent
                        d++
                    }
                }
                sb.append("  d=").append(depth)
                    .append(" text=\"").append(text ?: "").append('"')
                    .append(" desc=\"").append(desc ?: "").append('"')
                    .append(" id=").append(node.viewIdResourceName ?: "-")
                    .append(" at=").append(Rect().also { node.getBoundsInScreen(it) }.toShortString())
                    .append(" ").append(flags.joinToString(","))
                    .append('\n')
                lines++
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it to depth + 1) }
            }
        }
        return sb.toString()
    }


    private fun appLabel(pkg: String): String = appLabels.getOrPut(pkg) {
        runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    override fun onInterrupt() {}

    private fun isEscapeRoutePackage(pkg: String): Boolean =
        pkg == "com.android.settings" || pkg.contains("packageinstaller")

    /**
     * True when the current screen is one of the "delete / disable Focus Blocker"
     * routes:
     *  - app-info page (Uninstall / Force stop) and the uninstall confirmation,
     *  - device-admin *deactivation* screen,
     *  - the accessibility "Turn off / Stop Focus Blocker?" confirmation dialog
     *    that Android always shows before disabling our service.
     *
     * Heuristic: the screen mentions our app label AND an escape keyword. We
     * require both to avoid bouncing the user out of unrelated Settings pages,
     * and we deliberately match the *action* words ("deactivate", "turn off",
     * "stop") rather than page words like "device admin"/"accessibility", so the
     * admin activation screen and the general Accessibility list still work — we
     * only intervene at the final confirmation step.
     */
    private fun isEscapeScreen(): Boolean {
        val text = collectScreenText(rootInActiveWindow) ?: return false
        if (!text.contains(appLabel)) return false
        return ESCAPE_KEYWORDS.any { text.contains(it) }
    }

    /** Depth/size-bounded traversal collecting lowercased text from the window. */
    private fun collectScreenText(root: AccessibilityNodeInfo?): String? {
        root ?: return null
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES_SCANNED) {
            val node = queue.removeFirst()
            visited++
            node.text?.let { sb.append(it).append(' ') }
            node.contentDescription?.let { sb.append(it).append(' ') }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return sb.toString().lowercase()
    }

    private fun bounceFromEscapeScreen() {
        val now = System.currentTimeMillis()
        if (now - lastBounceAt < BOUNCE_DEBOUNCE_MS) return
        lastBounceAt = now
        performGlobalAction(GLOBAL_ACTION_HOME)
        mainHandler.post {
            Toast.makeText(
                this,
                "Request the uninstall in Focus Blocker and wait 24 hours first.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun checkAndBlockForeground() {
        val live = rootInActiveWindow?.packageName?.toString()
        if (live != null && live != packageName) lastForegroundPackage = live

        if (live != null && featurePackages.containsKey(live)) {
            checkFeatureBlock(live)
            return
        }
        // Our own overlay being touched: the app underneath is still in front.
        if (live == packageName && ourOverlayActive()) {
            lastForegroundPackage?.takeIf { featurePackages.containsKey(it) }?.let { checkFeatureBlock(it) }
            return
        }
        hideOverlays()
        if (live != null && FeatureBlocks.forPackage(live) != null) {
            diagThrottled(
                live,
                "$live is open but has no section block " +
                    "(full block: ${blockedPackages.contains(live)}). Set it to section-only in the app list."
            )
        }

        val candidates = setOfNotNull(live, lastForegroundPackage)
        for (pkg in candidates) {
            if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") continue
            if (!isOnBreakFast() && blockedPackages.contains(pkg)) {
                launchBlockActivity()
                return
            }
        }
    }

    // Diagnostic heartbeat: stamps the ongoing notification with the time of the
    // last live foreground check. If, after a blocking failure, this time is frozen
    // at when the phone went idle, the process was killed (an OS/battery issue).
    // If the time is current but blocking lagged, it's a detection bug in our code.
    private fun updateHeartbeat() {
        val now = heartbeatFormat.format(Date())
        val notification = NotificationCompat.Builder(this, FocusApp.CHANNEL_ID)
            .setContentTitle("Focus Blocker active")
            .setContentText("Last check: $now")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(BlockerForegroundService.NOTIFICATION_ID, notification)
    }

    private fun isOnBreakFast(): Boolean =
        TrustedClock.now(this) < inMemoryBreakEndsAt

    /** Full block by default; pass [feature] to block just one section of [appLabel]. */
    private fun launchBlockActivity(feature: String? = null, appLabel: String? = null) {
        hideOverlays()
        val intent = Intent(this, BlockActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (feature != null) {
                putExtra(BlockActivity.EXTRA_FEATURE, feature)
                putExtra(BlockActivity.EXTRA_APP_LABEL, appLabel)
            }
        }
        startActivity(intent)
    }

    /** Called by BlockActivity the moment a break is confirmed, before finish(). */
    fun notifyBreakStarted(breakEndsAt: Long) {
        inMemoryBreakEndsAt = breakEndsAt
        mainHandler.post { hideOverlays() } // breaks lift covers too

        // When the break expires, re-check whatever is in the foreground.
        val delay = breakEndsAt - TrustedClock.now(this)
        mainHandler.removeCallbacksAndMessages(BREAK_END_TOKEN)
        mainHandler.postAtTime({
            val pkg = lastForegroundPackage ?: return@postAtTime
            if (pkg == packageName) return@postAtTime
            if (featurePackages.containsKey(pkg)) {
                checkFeatureBlock(pkg)
                return@postAtTime
            }
            if (!isOnBreakFast() && blockedPackages.contains(pkg)) {
                launchBlockActivity()
            }
        }, BREAK_END_TOKEN, android.os.SystemClock.uptimeMillis() + delay + 100)
    }

    override fun onDestroy() {
        hideOverlays()
        shieldAwayPkg = null
        watchThread.quitSafely()
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        instance = null
        stopService(Intent(this, BlockerForegroundService::class.java))
        super.onDestroy()
    }

    private val heartbeatFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    companion object {
        private val BREAK_END_TOKEN = Any()
        private const val POLL_INTERVAL_MS = 1000L

        // Uninstall-guard tuning.
        private const val MAX_NODES_SCANNED = 400
        private const val BOUNCE_DEBOUNCE_MS = 1500L

        // Section-block tuning.
        private const val FEATURE_SCAN_THROTTLE_MS = 150L
        private const val EMPTY_WINDOW_RETRY_MS = 120L
        private const val COVER_HIDE_GRACE_MS = 250L
        private const val FEATURE_BLOCK_DEBOUNCE_MS = 2000L
        private const val FEATURE_BLOCK_LAUNCH_DELAY_MS = 250L
        private const val MAX_FEATURE_NODES_SCANNED = 1500
        private const val TAB_ANCESTOR_DEPTH = 3
        private const val TAP_ANCESTOR_DEPTH = 5
        private const val REDIRECT_STEP_DELAY_MS = 700L
        private const val REDIRECT_RETRIES = 2
        // Two steps with retries can take ~4s; don't start another meanwhile.
        private const val REDIRECT_QUIET_MS = 4500L
        private const val REDIRECT_FAILURE_BACKOFF_MS = 10L * 60 * 1000
        private const val ONLY_FIRST_RESET_MS = 1500L
        private const val BLACKOUT_HOLD_MS = 800L
        // Long enough for the app to confirm a story/camera opened after a
        // passed-through tap (it has taken ~0.9s, confirmed live).
        private const val SHIELD_LEAVE_MS = 2000L
        private const val SHIELD_LEAVE_POLL_MS = 50L
        private const val SHIELD_AWAY_POLL_MS = 100L
        // About as long as a story takes to zoom up over the feed.
        private const val SHIELD_FULLSCREEN_DROP_MS = 200L
        private const val SHIELD_RETURN_GRACE_MS = 800L
        // Stop watching for the way back after this long away (a story binge, say).
        private const val SHIELD_AWAY_MAX_MS = 10L * 60 * 1000
        private const val MAX_TAP_BOUNCES = 5
        // A frame or two for the shield to become touch-transparent before tapping through it.
        private const val GESTURE_AFTER_PASSTHROUGH_MS = 40L
        private const val TAP_GESTURE_MS = 50L
        private const val BLACKOUT_SUPPRESS_MS = 400L
        private const val SCROLL_ANCESTOR_DEPTH = 12
        private const val WALL_QUIET_MS = 700L
        private const val WALL_SECOND_SCROLL_DELAY_MS = 250L
        private const val WALL_MESSAGE_INTERVAL_MS = 6000L

        private const val DIAG_TAG = "FocusFeature"
        private const val DIAG_INTERVAL_MS = 3000L
        private const val DIAG_MAX_LINES = 120
        // Action words on the final confirm step of each escape route:
        //  uninstall / force stop -> app-info page & uninstall dialog
        //  deactivate             -> device-admin deactivation screen
        //  turn off / stop        -> accessibility disable confirmation dialog
        private val ESCAPE_KEYWORDS =
            listOf("uninstall", "force stop", "deactivate", "turn off", "stop")

        @Volatile var instance: AppBlockerAccessibilityService? = null
    }
}
