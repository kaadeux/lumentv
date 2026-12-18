package com.lumentv.phone

import com.lumentv.AppCore
import com.lumentv.core.nowMillis
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * The reload of the lists and guides, on every Android device and the iPhone: a list once its period has passed (its
 * "Rechargement auto", every 24 h by default), the guide when it is older than [GUIDE_MS] or was cleared. Only when the
 * app is opened ([start]) or brought back from the background ([appReturned]), never while a stream plays: a reload in
 * the background during an episode made the TV freeze (2026-12). Period 12 h, app opened 10 h later: nothing; 13 h
 * later: the list is reloaded. The guide has its own date: a list reloaded alone, or a guide that failed, does not
 * leave it out of date.
 */
object AutoRefresh {
    private const val HOUR = 3_600_000L
    private const val GUIDE_MS = 12 * HOUR
    private val running = Mutex()
    private var started = false
    private var core: AppCore? = null
    /** Players open now (full screen, preview, mini player): a return to the app waits for them to close. */
    private var players = 0
    private var pending = false

    fun start(core: AppCore) {
        if (started) return
        started = true
        this.core = core
        core.scope.launch { check(core) }
        // Whose device a crash report comes from: the profile signed in, and this device's id.
        com.lumentv.core.CrashReports.deviceId = core.platform.deviceId
        core.scope.launch { core.profile.state.collect { com.lumentv.core.CrashReports.profile = it.name.orEmpty() } }
        // A crash of an earlier session, sent to the sync server where the developer reads it (CrashReports).
        core.scope.launch(com.lumentv.core.IoDispatcher) {
            delay(5_000)
            com.lumentv.core.CrashReports.send(com.lumentv.core.CrashReports.fileIn(core.platform.filesDir), core.platform.http, core.platform.syncUrl)
        }
        // The search ready before the viewer opens it, once the first screen is drawn.
        core.scope.launch { delay(10_000); prewarm(core) }
    }

    /** The search of the list in use readied in the background (done again only after a reload). */
    private suspend fun prewarm(core: AppCore) {
        val lists = core.playlists.all()
        val pid = core.settings.current().activePlaylistId.takeIf { id -> lists.any { it.id == id } } ?: lists.firstOrNull()?.id ?: return
        core.library.prewarmSearch(pid, core.epg, core.index)
    }

    /** The app comes back from the background: the lists that are due, once no stream plays any more. */
    fun appReturned(core: AppCore) {
        if (players > 0) pending = true else core.scope.launch { check(core) }
    }

    /** Called on the main thread by each player when it is built and when it is released. */
    fun playerOpened() { players++ }

    fun playerClosed() {
        players = (players - 1).coerceAtLeast(0)
        if (players == 0 && pending) { pending = false; core?.let { c -> c.scope.launch { check(c) } } }
    }

    suspend fun check(core: AppCore) {
        if (!running.tryLock()) return
        try {
            val now = nowMillis()
            for (p in core.playlists.all()) {
                // A list never read is the first-load screen's job.
                if (p.lastRefresh == 0L || p.id in core.playlists.busy.value) continue
                val listDue = p.refreshHours > 0 && now - p.lastRefresh > p.refreshHours * HOUR
                if (listDue) {
                    if (core.playlists.refresh(p.id).ok && core.epg.epgUrl(p) != null) core.epg.refresh(p.id)
                } else if (core.epg.epgUrl(p) != null && now - p.lastEpgRefresh > GUIDE_MS) {
                    core.epg.refresh(p.id)
                }
            }
            core.epg.prune()
        } finally {
            running.unlock()
        }
        prewarm(core)
    }
}
