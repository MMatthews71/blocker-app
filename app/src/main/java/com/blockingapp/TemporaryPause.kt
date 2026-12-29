package com.blockingapp

/**
 * Temporary pause of all blocking (app blocks and the music limit).
 *
 * The end time is a fixed timestamp, not a rolling timer, so it can't be
 * re-triggered: once it passes, this has no effect. Originally set 2026-09-26
 * for 36h; extended 2026-09-28 for 12 more hours; extended 2026-09-29 for 24
 * more hours; extended again 2026-09-30 for "the rest of the night", ending
 * 2026-10-01 06:00 local. To remove, delete this file and its two call sites.
 */
object TemporaryPause {
    private const val PAUSE_ENDS_AT = 1790809200000L

    fun isActive(now: Long = System.currentTimeMillis()): Boolean = now < PAUSE_ENDS_AT
}
