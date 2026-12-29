package com.blockingapp

/** Picks one element of a screen snapshot; returns its index, or null if absent. */
typealias ScreenFinder = (List<FeatureBlocks.ScreenNode>) -> Int?

/** Works out an area of the screen from a snapshot, or null if it isn't showing. */
typealias AreaFinder = (List<FeatureBlocks.ScreenNode>) -> FeatureBlocks.Bounds?

/**
 * Apps where we restrict certain *sections* instead of the whole app (mode
 * [com.blockingapp.data.BlockedApp.MODE_FEATURE]). The rest of the app keeps
 * working, and the normal daily breaks lift these restrictions too.
 *
 * Each [Section] looks at a snapshot of what's on screen. When it matches, the
 * section is either *blocked* (the app is stepped back and the block screen
 * appears), *redirected* (we tap through the app for the user, e.g. sending
 * Instagram's feed to Messages), *walled* (the list is scrolled back so the
 * user can't scroll into it), or *limited to the first item* (e.g. the one reel
 * a friend sent you, but not the next one swiped to).
 *
 * Detection reads the app's on-screen labels through the accessibility service,
 * so the rules must match what the app actually shows. When an app update changes
 * them, use the debug log (Logcat tag "FocusFeature") to see the new labels.
 */
object FeatureBlocks {

    /**
     * An area to black out while [area] finds it on screen. If [openedBy]
     * matches the element the user taps (e.g. a tab button), the area is blacked
     * out the instant they tap it, before the new screen is even drawn.
     */
    data class Blackout(val area: AreaFinder, val openedBy: ((ScreenNode) -> Boolean)? = null)

    /** A rectangle on screen, in pixels. */
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** One visible on-screen element. Text and description are trimmed and lowercased. */
    data class ScreenNode(
        val text: String?,
        val desc: String?,
        /** Full view id, e.g. "com.instagram.android:id/title_logo", or null. */
        val id: String?,
        val clickable: Boolean,
        val selected: Boolean,
        val focused: Boolean,
        /** An empty text field showing its placeholder (e.g. "Search"). */
        val showingHint: Boolean,
        /** A text field. */
        val editable: Boolean = false,
        /** Where it is on screen. */
        val bounds: Bounds? = null,
        /** True if this node currently has room to scroll backward (e.g. up/left) at all. */
        val canScrollBackward: Boolean = false,
        val scrollable: Boolean = false
    )

    /**
     * Takes over input on part of a screen while [area] finds it there: nothing
     * under it can be scrolled, everything from [blackTop] down is drawn black,
     * and a tap above that is passed through as a click on whatever's under it.
     * Because the shield itself handles those taps, it knows the instant one
     * leaves the screen (and drops at once) instead of waiting for the app's
     * accessibility events to catch up — that wait is what made a black patch
     * that follows the screen visibly lag behind it.
     */
    data class Shield(
        val area: AreaFinder,
        /** Where the black starts; null means the whole [area] is black. */
        val blackTop: (List<ScreenNode>) -> Int?,
        /** A passed-through tap that opens a popup over this screen: the black stays, touches go to the popup. */
        val popupOn: (ScreenNode) -> Boolean = { false },
        /**
         * A passed-through tap that opens something full-screen straight over
         * this screen (e.g. a story): the shield drops a moment after it rather
         * than waiting for the app to say so, which can take most of a second.
         */
        val fullScreenOn: (ScreenNode) -> Boolean = { false },
        /** A tap elsewhere in the app that comes back to this screen: put the shield back at once. */
        val openedBy: (ScreenNode) -> Boolean = { false },
        /** The activity this screen lives in, to put the shield back at once on returning to it. */
        val activity: String? = null,
        /**
         * Text or descriptions only this screen shows, found with one quick
         * search rather than a full scan: watched for after leaving the screen
         * through the shield (e.g. into a story), to cover it again the moment
         * it's back.
         */
        val markers: List<String> = emptyList()
    )

    data class Section(
        /** Shown on the block screen and in the app list, e.g. "Spotlight". */
        val name: String,
        /** The element proving this section is open right now, or null. */
        val detect: ScreenFinder,
        /**
         * Null: block the section. Otherwise tap these elements in order instead,
         * each looked up on the screen as it is at that step.
         */
        val redirect: List<ScreenFinder>? = null,
        /**
         * If set, neither block nor redirect: scroll the list containing the
         * detected element back up, and show this message. Acts as a wall at the
         * end of a feed.
         */
        val wall: String? = null,
        /**
         * If set, the first item [detect] finds after the section opens is
         * allowed; moving on to a different one (told apart by its label) steps
         * back out and shows this message.
         */
        val onlyFirst: String? = null
    )

    data class Feature(
        val sections: List<Section>,
        /** The choice offered when adding the app in Focus Blocker. */
        val optionLabel: String,
        /** What the app list shows for this restriction, e.g. "Discover & Spotlight blocked". */
        val summary: String,
        /**
         * Buttons to hide: while one is on screen, a solid patch is drawn over it
         * that also swallows taps, so the button is effectively gone.
         */
        val covers: List<ScreenFinder> = emptyList(),
        /** Whole areas to black out (taps swallowed too) while they're showing. */
        val blackouts: List<Blackout> = emptyList(),
        val shield: Shield? = null
    ) {
        /** Short name for dialogs and the app list, e.g. "Discover & Spotlight". */
        val name: String get() = sections.map { it.name }.distinct().joinToString(" & ")
    }

    private fun first(match: (ScreenNode) -> Boolean): ScreenFinder = { screen ->
        screen.indexOfFirst(match).takeIf { it >= 0 }
    }

    // Taller than any top bar/tray-style horizontal scroller, shorter than a
    // genuine full-screen feed list — used to tell Instagram's Home feed list
    // apart from its (separately, horizontally) scrollable stories tray.
    private const val MIN_FEED_LIST_HEIGHT = 1000

    // ---- Snapchat ---------------------------------------------------------

    private val snapchat = Feature(
        sections = listOf(
            // "Discover" heading on the Stories page. Unselected buttons are
            // ignored: a button that *leads* there isn't the section being open.
            Section("Discover", first {
                (it.text == "discover" || it.desc == "discover") && !(it.clickable && !it.selected)
            }),
            // The bottom-bar Spotlight button only has "Spotlight" as its
            // description and is never marked selected; the Spotlight page itself
            // shows "Spotlight" as title *text*.
            Section("Spotlight", first { it.text == "spotlight" }),
            // The Map page: its root is described "Snap Map", and its overlay
            // views carry "map_chrome/…" ids. Catches swiping in from Chat,
            // since the tab button itself is covered.
            Section("Map", first { it.desc == "snap map" || it.id?.contains("map_chrome") == true })
        ),
        optionLabel = "Block Discover, Spotlight & Map only (rest of app works)",
        summary = "🚫 Discover, Spotlight & Map blocked · their tabs hidden",
        // The tab buttons: the label only as a description (the pages' titles
        // have it as text instead). Discover has no tab of its own; it lives on
        // the Stories page, so the Stories button is the way in.
        covers = listOf(
            first { it.desc == "stories" && it.text.isNullOrEmpty() && it.clickable },
            first { it.desc == "spotlight" && it.text.isNullOrEmpty() && it.clickable },
            first { it.desc == "map" && it.text.isNullOrEmpty() && it.clickable }
        )
    )

    // ---- Instagram --------------------------------------------------------
    // The algorithm-picked Home feed is blacked out (stories and the header —
    // Create/switcher/notifications — stay visible and usable, so you can
    // still open stories or switch to the Following feed yourself), Reels is
    // sent to Messages, and the Search tab's Explore grid is blacked out below
    // the search box so you can still look people up without the grid.
    // Instagram hides its view ids (all null), so these rules use the bottom
    // tabs' descriptions and selected state, which a device log confirmed.

    private fun ScreenNode.labelStartsWith(vararg prefixes: String): Boolean =
        prefixes.any { p -> text?.startsWith(p) == true || desc?.startsWith(p) == true }

    /** A bottom-bar tab button, by its description. */
    private fun instagramTab(tab: String): ScreenFinder =
        first { it.desc == tab && it.text.isNullOrEmpty() && it.clickable }

    // Instagram has been moving the DM icon around (top-right <-> bottom nav)
    // and A/B-testing its label through 2025-2026, so this matches on any of
    // the descriptions seen in the wild rather than the single one originally
    // observed ("message"). Widening this, rather than tightening it, is the
    // safe direction: a miss here only means the redirect-to-Messages step
    // below fails over to the plain block (see instagramTabToMessages). No
    // text.isNullOrEmpty() check here (unlike instagramTab below): an unread
    // badge would otherwise show up as this node's own text and break the match.
    private val messageTabDescriptions =
        setOf("message", "messages", "direct", "direct messages", "messenger", "inbox")
    private val instagramMessagesTab: ScreenFinder =
        first { it.desc in messageTabDescriptions && it.clickable }

    /**
     * The bottom-bar [tab] is the open one. This used to also require the
     * Messages tab/icon to be visible on screen, on the assumption it's
     * always there to redirect to — but Instagram's DM icon isn't reliably
     * on screen (it isn't shown on the full-screen Reels tab at all, and its
     * placement/label has been in flux), so that precondition made this
     * finder silently fail to detect the Home/Reels tab being open whenever
     * the DM icon happened to be missing or mislabeled — i.e. most of the
     * time on Reels, and unpredictably on Home. The redirect step already
     * has its own retry/failure handling if the Messages tab can't be found.
     */
    private fun instagramOnTab(tab: String): ScreenFinder = first {
        it.desc == tab && it.selected && it.clickable
    }

    // The Home tab is open. Instagram's SELECTED flags on the bottom tabs can't
    // be trusted for this (confirmed live): Home isn't flagged at all when it's
    // just the tab the app opened on, and an old flag can linger — "Message"
    // still flagged with the Home feed on screen — for seconds. So go by what's
    // only on the Home feed: its header ("Instagram Home Feed") or its stories
    // tray. Only with both scrolled away fall back to the flags.
    private val otherMainTabs = setOf("reels", "search and explore", "profile")
    private fun instagramHomeOpen(): ScreenFinder = { screen ->
        val home = screen.indexOfFirst { it.desc == "home" && it.clickable }
        val onFeed = screen.any {
            it.desc == "reels tray container" ||
                (it.desc?.startsWith("instagram") == true && it.desc.endsWith("feed"))
        }
        val otherSelected = screen.any {
            it.clickable && it.selected && (it.desc in otherMainTabs || it.desc in messageTabDescriptions)
        }
        home.takeIf { it >= 0 && (onFeed || (screen[it].selected && !otherSelected)) }
    }

    /** Sends the [tab] page to Messages; if that ever fails, blocks it instead. */
    private fun instagramTabToMessages(name: String, detect: ScreenFinder): List<Section> = listOf(
        Section(name = name, detect = detect, redirect = listOf(instagramMessagesTab)),
        Section(name = name, detect = detect)
    )

    /**
     * The algorithmic Home feed's whole list (the tallest scrollable view,
     * header and stories tray included, down to the bottom bar). The shield
     * over it stops the list from scrolling at all — so the black part never
     * has to chase a moving edge — while still letting the stories and header
     * be tapped. Gated to the Home tab via [instagramHomeOpen], so Search,
     * Profile, Messages and the Following view are left alone.
     */
    private val instagramFeedShieldArea: AreaFinder = area@{ screen ->
        if (instagramHomeOpen()(screen) == null) return@area null
        val list = screen.filter { it.scrollable }
            .maxByOrNull { n -> n.bounds?.let { it.bottom - it.top } ?: 0 }
            ?.bounds ?: return@area null
        val bottom = screen.filter { it.desc == "home" && it.clickable }.mapNotNull { it.bounds?.top }.minOrNull()
            ?: list.bottom
        Bounds(list.left, list.top, list.right, minOf(list.bottom, bottom)).takeIf { it.bottom > it.top }
    }

    /** Below the stories tray (or the header, with no stories); null once both are scrolled away. */
    private val instagramFeedBlackTop: (List<ScreenNode>) -> Int? = { screen ->
        screen.firstOrNull { it.desc == "reels tray container" }?.bounds?.bottom
            ?: screen.firstOrNull { it.desc?.startsWith("instagram") == true }?.bounds?.bottom
    }

    /**
     * The Home feed's list having been scrolled down at all (e.g. Instagram
     * restoring an old scroll position on returning to Home). Picks the
     * tallest node that reports room to scroll back, not the stories tray,
     * whose own horizontal scroll state is unrelated. A [Section.wall] then
     * scrolls it back to the top, where the shield's black lines up again.
     */
    private fun instagramFeedWall(): ScreenFinder = { screen ->
        if (instagramHomeOpen()(screen) == null) {
            null
        } else {
            screen.withIndex()
                .filter { (_, n) -> n.canScrollBackward && (n.bounds?.let { it.bottom - it.top } ?: 0) > MIN_FEED_LIST_HEIGHT }
                .maxByOrNull { (_, n) -> n.bounds?.let { it.bottom - it.top } ?: 0 }
                ?.index
        }
    }

    /** The search box at the top of the Search tab (placeholder "Search with Meta AI"). */
    private val instagramSearchBox: ScreenFinder = first { it.editable }

    /**
     * The Explore grid: the search box sitting idle above it, on the Search tab
     * or above the grid's tiles ("… at row 1, column 2"; the bar can be hidden
     * mid-transition). While you type, or once a search has run, it's left alone.
     */
    private val instagramExploreGrid: ScreenFinder = { screen ->
        instagramSearchBox(screen)?.takeIf { i ->
            val box = screen[i]
            val idle = !box.focused && (box.text.isNullOrEmpty() || box.showingHint ||
                box.text == "search" || box.labelStartsWith("search with meta ai", "ask meta ai"))
            val onGrid = screen.any { it.desc == "search and explore" && it.selected } ||
                screen.any { it.desc?.contains(" at row ") == true }
            idle && onGrid
        }
    }

    /** Everything below the idle search box down to the bottom bar: the Explore grid and its topic chips. */
    private val instagramExploreGridArea: AreaFinder = area@{ screen ->
        val box = instagramExploreGrid(screen)?.let { screen[it].bounds } ?: return@area null
        val bottom = screen.filter { it.desc == "home" && it.clickable }.mapNotNull { it.bounds?.top }.minOrNull()
            ?: screen.mapNotNull { it.bounds?.bottom }.maxOrNull() ?: return@area null
        val right = screen.mapNotNull { it.bounds?.right }.maxOrNull() ?: return@area null
        Bounds(0, box.bottom, right, bottom).takeIf { bottom > box.bottom }
    }

    private val instagram = Feature(
        sections = listOf(
            Section(
                name = "Feed",
                detect = instagramFeedWall(),
                wall = "Tap the dropdown at the top and choose Following to scroll your feed."
            )
        ) +
            instagramTabToMessages("Reels", instagramOnTab("reels")) +
            // A reel opened from a chat or a profile: watch that one, but swiping
            // up to the next (algorithm-picked) reel steps back out. (On the
            // Reels tab itself the rules above already apply.)
            Section(
                name = "More reels",
                // The full-screen player ("Reel by x. Double tap to play or
                // pause"), not grid tiles or feed posts that are also "Reel by …".
                detect = first { it.labelStartsWith("reel by ") && it.desc?.contains("double tap") == true },
                onlyFirst = "Just the reel you opened."
            ),
        optionLabel = "Black out the Home feed, Reels & Explore (stories & the Following feed still work)",
        summary = "⬛ Home feed blacked out & locked · stories & Following still work · Reels hidden · Explore blacked out",
        // Home isn't covered: tapping it is fine, it just lands on the
        // (blacked-out) algorithmic feed. Reels still is, since it's fully
        // redirected away.
        covers = listOf(instagramTab("reels")),
        blackouts = listOf(
            Blackout(instagramExploreGridArea, openedBy = { it.desc == "search and explore" })
        ),
        shield = Shield(
            area = instagramFeedShieldArea,
            blackTop = instagramFeedBlackTop,
            // The feed-switcher dropdown opens a popup menu (its own window)
            // over the feed; "Following" in it leads to the real feed.
            popupOn = { it.desc?.startsWith("instagram") == true },
            // Story bubbles: "kylabellani's story, 1 of 12, seen."
            fullScreenOn = { it.desc?.contains("'s story") == true || it.desc?.startsWith("your story") == true },
            openedBy = { it.desc == "home" },
            activity = "com.instagram.android.activity.MainTabActivity",
            markers = listOf("Instagram Home Feed", "reels tray container")
        )
    )

    private val features = mapOf(
        "com.snapchat.android" to snapchat,
        "com.instagram.android" to instagram
    )

    fun forPackage(packageName: String): Feature? = features[packageName]
}
