package com.lumentv.data.epg

import com.lumentv.data.sports.FrenchTvGuide

/**
 * Fills the French channels a provider's guide leaves empty, from the free French guide (xmltvfr.fr, the sports
 * panel's): a list's own one stopped at 5 pm the same day for TF1, Canal+, beIN… The provider's programmes stay, the
 * French ones only follow the last of them.
 *
 * [ends]: for each key of the app (a channel of the provider's guide, or a playlist channel), when its programmes
 * stop. Give the playlist's channels to [add], then the French guide's channels and programmes as they are read.
 */
class FrenchFill(private val now: Long, private val ends: Map<String, Long>) {
    private val targets = HashMap<String, MutableSet<String>>()
    private val guideKeys = HashMap<String, String>()

    /** [key]: where the channel's programmes are looked for; nothing is asked when they go on for [ENOUGH_MS]. */
    fun add(name: String, group: String, key: String) {
        if (FrenchTvGuide.separator(name) || !FrenchTvGuide.french(name, group)) return
        if ((ends[key] ?: 0) < now + ENOUGH_MS) targets.getOrPut(FrenchTvGuide.channelKey(name)) { HashSet() } += key
    }

    /** No French channel lacks programmes: the guide need not be downloaded. */
    val isEmpty get() = targets.isEmpty()

    fun channel(id: String, names: List<String>) {
        // "DAZN 1" is Belgium's there.
        names.firstOrNull { !FrenchTvGuide.belgian(it) && FrenchTvGuide.channelKey(it) in targets }?.let { guideKeys[id] = FrenchTvGuide.channelKey(it) }
    }

    /** The keys the programme of the French guide's channel [id] goes to, with its start there (after what the provider gave). */
    inline fun programme(id: String, start: Long, stop: Long, emit: (key: String, start: Long) -> Unit) {
        for (key in keysOf(id)) {
            val end = endOf(key)
            if (stop - maxOf(start, end) >= MIN_MS) emit(key, maxOf(start, end))
        }
    }

    /** Whether the programmes of the French guide's channel [id] can be of use. */
    fun wants(id: String): Boolean = keysOf(id).isNotEmpty()

    @PublishedApi internal fun keysOf(id: String): Set<String> = guideKeys[id]?.let { targets[it] }.orEmpty()
    @PublishedApi internal fun endOf(key: String): Long = ends[key] ?: 0

    companion object {
        const val ENOUGH_MS = 6 * 3_600_000L
        /** The rest of a programme the provider's last one cuts into: not under 5 minutes. */
        const val MIN_MS = 5 * 60_000L
        /** Stored names of the French guide's channels, told from the provider's. */
        const val PREFIX = "fr:"
    }
}
