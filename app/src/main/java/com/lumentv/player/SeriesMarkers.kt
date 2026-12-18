package com.lumentv.player

import android.content.Context

/**
 * How long a series' end credits last, learned from the viewer: IPTV providers
 * give no chapter markers. Kept per series, so one correction serves every following episode.
 */
class SeriesMarkers(context: Context) {
    private val prefs = context.getSharedPreferences("series_markers", Context.MODE_PRIVATE).also { p ->
        // The intro ends learned before 2.6.57 serve no more (only real timestamps now): Android keeps this whole file
        // in memory, so they are dropped once.
        if (!p.getBoolean("introsDropped", false))
            p.edit().apply { p.all.keys.filter { it.startsWith("intro:") }.forEach(::remove); putBoolean("introsDropped", true) }.apply()
    }

    /** Length (ms) of the end credits, or 0 when not learned yet. */
    fun creditsLength(seriesKey: String): Long = prefs.getLong("credits:$seriesKey", 0)

    fun setCreditsLength(seriesKey: String, ms: Long) {
        if (ms in MIN_CREDITS..MAX_CREDITS) prefs.edit().putLong("credits:$seriesKey", ms).apply()
    }

    companion object {
        private const val MIN_CREDITS = 10_000L
        private const val MAX_CREDITS = 6 * 60_000L

        /** Before anything is learned: about 2.5 % of the episode, between 30 s and 90 s. */
        fun defaultCredits(durationMs: Long) = (durationMs * 0.025).toLong().coerceIn(30_000L, 90_000L)
    }
}
