package com.lumentv.data.repo

import com.lumentv.core.Http
import com.lumentv.core.HttpBody
import com.lumentv.core.HttpRequest
import com.lumentv.core.IoDispatcher
import com.lumentv.core.lineReader
import com.lumentv.core.logWarn
import com.lumentv.core.nowMillis
import com.lumentv.core.openFile
import com.lumentv.core.ungzipped
import com.lumentv.data.db.transaction
import com.lumentv.data.db.LIST_INDEXES
import com.lumentv.data.db.execInTransaction
import com.lumentv.core.FormatException
import com.lumentv.core.HttpStatusException
import com.lumentv.core.Redact
import com.lumentv.core.SecretBox
import com.lumentv.core.userMessage
import com.lumentv.data.db.AppDatabase
import com.lumentv.data.db.ChannelEntity
import com.lumentv.data.db.EpisodeEntity
import com.lumentv.data.db.PlaylistEntity
import com.lumentv.data.db.PlaylistType
import com.lumentv.data.xtream.XLive
import com.lumentv.data.xtream.XMovie
import com.lumentv.data.xtream.XSeries
import com.lumentv.data.xtream.XtreamApi
import com.lumentv.data.xtream.XtreamCredentials
import com.lumentv.core.normalize
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

data class RefreshOutcome(val ok: Boolean, val message: String)

/** Where the loading of a list is: "Chargement des films · 12 000", and how far along it is (0..1; null: not known). */
data class LoadStep(val label: String, val fraction: Float?)

/**
 * What a reload changed among the films and series, for the index to follow ([LibraryIndex.follow]): those gone, by id,
 * and the new ones, whose ids come after [lastMovie] and [lastSeries]. [from] and [to]: the list's date before and after.
 */
class ListChanges(val from: Long, val to: Long, val goneMovies: LongArray, val goneSeries: LongArray, val lastMovie: Long, val lastSeries: Long, val added: Int)

/** Adds, edits, refreshes and deletes playlists. Refresh writes the new list beside the old one, then swaps them in one transaction. */
class PlaylistRepository(
    private val db: AppDatabase,
    private val http: Http,
    private val defaultUserAgent: suspend () -> String,
) {
    private val locks = HashMap<Long, Mutex>()
    private val locksLock = SynchronizedObject()
    private val _busy = MutableStateFlow<Set<Long>>(emptySet())
    /** Playlists being refreshed right now, for the progress indicators. */
    val busy: StateFlow<Set<Long>> = _busy
    private val _progress = MutableStateFlow<Map<Long, LoadStep>>(emptyMap())
    /** The step of each list being loaded, for the progress bar of every app. */
    val progress: StateFlow<Map<Long, LoadStep>> = _progress

    private fun step(id: Long, label: String, fraction: Float) { _progress.value = _progress.value + (id to LoadStep(label, fraction)) }

    /** "Chargement des films · 12 000" every 2 000 titles, the bar moving from [from] towards [to] meanwhile. */
    private fun counter(id: Long, label: String, from: Float, to: Float): (Int) -> Unit {
        step(id, label, from)
        return { n -> if (n % 2000 == 0) step(id, "$label · ${thousands(n)}", from + (to - from) * (1f - 1f / (1f + n / 20_000f))) }
    }

    fun observe(): Flow<List<PlaylistEntity>> = db.playlists().observeAll()
    suspend fun all() = db.playlists().all()
    suspend fun get(id: Long) = db.playlists().get(id)

    suspend fun save(p: PlaylistEntity): Long =
        if (p.id == 0L) db.playlists().insert(p) else { db.playlists().update(p); p.id }

    /** A list loaded for the first time: the history kept aside is looked for in it (set by AppCore). */
    var onFirstLoad: (suspend (Long) -> Unit)? = null

    suspend fun delete(id: Long) = db.transaction {
        // Its films and episodes watched are kept aside (no list shows them), for a list added later (HistoryTransfer).
        db.history().everything().filter { it.playlistId == id && (it.kind == com.lumentv.data.db.HistoryKind.MOVIE || it.kind == com.lumentv.data.db.HistoryKind.EPISODE) }.forEach { h ->
            val key = LibraryRepository.key(h.kind, HistoryTransfer.RESERVE, h.uid)
            val there = db.history().get(key)
            if (there == null || there.watchedAt < h.watchedAt) db.history().upsert(h.copy(key = key, playlistId = HistoryTransfer.RESERVE))
        }
        db.channels().deleteFor(id)
        db.vod().deleteMovies(id)
        db.vod().deleteSeries(id)
        db.vod().deleteEpisodes(id)
        db.prefs().deleteFor(id)
        db.epg().deletePrograms(id)
        db.epg().deleteChannels(id)
        db.history().deleteFor(id)
        db.titles().deleteFor(id)
        db.playlists().delete(id)
    }

    fun credentials(p: PlaylistEntity) = XtreamCredentials(SecretBox.decrypt(p.sourceEnc), p.username, SecretBox.decrypt(p.passwordEnc))

    suspend fun xtream(p: PlaylistEntity) = XtreamApi(http, credentials(p), userAgentFor(p))

    suspend fun userAgentFor(p: PlaylistEntity): String? = p.userAgent.ifBlank { defaultUserAgent() }.ifBlank { null }

    /** A list loaded again: its index prepared and kept for the next starts (set by AppCore). */
    var onRefreshed: (suspend (Long, ListChanges?) -> Unit)? = null

    suspend fun refresh(id: Long): RefreshOutcome = withContext(IoDispatcher) {
        var changes: ListChanges? = null
        loadNow(id) { changes = it }.also { if (it.ok) runCatching { onRefreshed?.invoke(id, changes) } }
    }

    private suspend fun loadNow(id: Long, changed: (ListChanges) -> Unit): RefreshOutcome {
        val lock = synchronized(locksLock) { locks.getOrPut(id) { Mutex() } }
        return lock.withLock {
            val p = db.playlists().get(id) ?: return RefreshOutcome(false, "Playlist introuvable.")
            _busy.value = _busy.value + id
            try {
                val summary = when (p.type) {
                    PlaylistType.XTREAM -> refreshXtream(p, changed)
                    else -> refreshM3u(p)
                }
                if (p.lastRefresh == 0L) runCatching { onFirstLoad?.invoke(id) }
                RefreshOutcome(true, summary)
            } catch (t: Throwable) {
                logWarn(TAG, "refresh failed: ${Redact.text(t.toString())}")
                val msg = userMessage(t)
                db.playlists().get(id)?.let { db.playlists().update(it.copy(lastError = msg)) }
                RefreshOutcome(false, msg)
            } finally {
                _busy.value = _busy.value - id
                _progress.value = _progress.value - id
            }
        }
    }

    /** Set by AutoRefresh: true while a stream plays. The load then leaves the TV time to breathe between batches. */
    var playing: () -> Boolean = { false }

    /** The rows [page] gives, as [KnownRows]: a page in memory at a time. */
    private suspend fun <T> known(size: Int, page: suspend (Long) -> List<T>, id: (T) -> Long, put: KnownRows.(T) -> Unit): KnownRows {
        var rows = page(0)
        // The count the list was saved with sizes the table; more rows than that (never seen) are read again, larger.
        val known = KnownRows(maxOf(size, rows.size))
        val limit = maxOf(size, rows.size) * 2
        while (rows.isNotEmpty()) {
            if (known.size + rows.size > limit) return known(limit * 2, page, id, put)
            rows.forEach { known.put(it) }
            rows = page(id(rows.last()))
        }
        return known
    }

    /**
     * Reads one table's rows from the provider ([read] gives each to its callback) and compares them with those it had:
     * the new and changed ones are written aside. The old ones are read while the server prepares its answer.
     */
    private suspend fun <T> compare(known: suspend () -> KnownRows, exact: Boolean, uid: (T) -> String, print: (T) -> Long, withNumber: (T, Int) -> T,
                                    insert: suspend (List<T>) -> Unit, read: ((T) -> Unit) -> Unit): TableChanges = kotlinx.coroutines.coroutineScope {
        val old = async(IoDispatcher) { known() }
        val w = BatchWriter(this, playing, insert)
        val diff by lazy(LazyThreadSafetyMode.NONE) { RowDiff(kotlinx.coroutines.runBlocking { old.await() }, exact, uid, print, withNumber) { w.add(it) } }
        read { diff.add(it) }
        val changes = diff.finish()
        w.finish()
        changes
    }

    /** The rows of a load cut short (the app closed meanwhile), or failed. */
    private suspend fun dropStaged(staged: Long) {
        db.channels().deleteFor(staged); db.vod().deleteMovies(staged); db.vod().deleteSeries(staged); db.vod().deleteEpisodes(staged)
    }

    /**
     * Loads a list beside the one on screen, under its id made negative, then puts it in its place in one transaction:
     * complete, or not at all.
     */
    private suspend fun <R> staged(p: PlaylistEntity, load: suspend (Long) -> R): R {
        val staged = -p.id
        dropStaged(staged)
        var done = false
        try { return load(staged).also { done = true } }
        finally { if (!done) withContext(kotlinx.coroutines.NonCancellable) { runCatching { dropStaged(staged) } } }
    }

    /** Removes the rows gone, moves the staged ones in and saves [p]; [mv] and [se] null: left as they were. */
    private suspend fun apply(p: PlaylistEntity, staged: Long, ch: TableChanges, mv: TableChanges?, se: TableChanges?) = db.transaction {
        // Many rows are deleted and moved much faster without their indexes, made again once at the end.
        val many = listOfNotNull(ch, mv, se).sumOf { it.gone.size + it.added } > 40_000
        if (many) LIST_INDEXES.forEach { (name, _) -> db.execInTransaction("DROP INDEX IF EXISTS `$name`") }
        ch.gone.asList().chunked(CHUNK).forEach { db.channels().deleteIds(it) }
        ch.renumbered.chunked(CHUNK).forEach { db.channels().renumber(it) }
        db.channels().adopt(staged, p.id)
        if (mv != null) {
            mv.gone.asList().chunked(CHUNK).forEach { db.vod().deleteMovieIds(it) }
            mv.renumbered.chunked(CHUNK).forEach { db.vod().renumberMovies(it) }
            db.vod().adoptMovies(staged, p.id)
        }
        if (se != null) {
            se.gone.asList().chunked(CHUNK).forEach { db.vod().deleteEpisodesOfIds(p.id, it); db.vod().deleteSeriesIds(it) }
            se.renumbered.chunked(CHUNK).forEach { db.vod().renumberSeries(it) }
            db.vod().adoptSeries(staged, p.id)
        }
        if (many) LIST_INDEXES.forEach { (_, create) -> db.execInTransaction(create) }
        db.playlists().update(p)
    }

    /** Puts the staged rows in place of all the old ones, and saves [p]. */
    private suspend fun swap(p: PlaylistEntity, staged: Long) = db.transaction {
        // Rows are deleted and moved much faster without their indexes, made again once at the end.
        LIST_INDEXES.forEach { (name, _) -> db.execInTransaction("DROP INDEX IF EXISTS `$name`") }
        db.channels().deleteFor(p.id); db.channels().adopt(staged, p.id)
        db.vod().deleteMovies(p.id); db.vod().adoptMovies(staged, p.id)
        db.vod().deleteSeries(p.id); db.vod().adoptSeries(staged, p.id)
        db.vod().deleteEpisodes(p.id); db.vod().adoptEpisodes(staged, p.id)
        step(p.id, "Enregistrement", 0.95f)
        LIST_INDEXES.forEach { (_, create) -> db.execInTransaction(create) }
        db.playlists().update(p)
    }

    private suspend fun refreshM3u(p: PlaylistEntity): String = staged(p) { staged ->
        val source = SecretBox.decrypt(p.sourceEnc)
        step(p.id, "Téléchargement de la liste", 0.05f)
        val counted = counter(p.id, "Téléchargement de la liste", 0.05f, 0.75f)
        var ch = 0; var mv = 0; var ep = 0
        val list = openSource(source, userAgentFor(p)).use { stream ->
            kotlinx.coroutines.coroutineScope {
                val channels = BatchWriter(this, playing) { db.channels().insertAll(it) }
                val movies = BatchWriter(this, playing) { db.vod().insertMovies(it) }
                val episodes = BatchWriter(this, playing) { db.vod().insertEpisodes(it) }
                val s = M3uImport.read(staged, stream.lineReader(), p.dedupe,
                    { channels.add(it); counted(++ch + mv + ep) }, { movies.add(it); counted(ch + ++mv + ep) }, { episodes.add(it); counted(ch + mv + ++ep) })
                channels.finish(); movies.finish(); episodes.finish()
                s
            }
        }
        step(p.id, "Enregistrement", 0.8f)
        list.series.chunked(CHUNK).forEach { db.vod().insertSeries(it) }
        swap(p.copy(
            lastRefresh = nowMillis(), lastError = null, channelCount = ch, movieCount = mv, seriesCount = list.series.size,
            autoEpgUrlEnc = list.epgUrl?.let { SecretBox.encrypt(resolveRelative(source, it)) } ?: p.autoEpgUrlEnc,
        ), staged)
        summary(ch, mv, list.series.size) + if (list.duplicatesSkipped > 0) " · ${list.duplicatesSkipped} doublons ignorés" else ""
    }

    private suspend fun refreshXtream(p: PlaylistEntity, changed: (ListChanges) -> Unit): String = staged(p) { staged ->
        val api = xtream(p)
        val times = Timings()
        step(p.id, "Connexion au serveur", 0.02f)
        val account = times("connexion") { api.authenticate() }
        var lastMovie = 0L
        var lastSeries = 0L
        val liveCats = times("catégories chaînes") { api.liveCategories() }
        val ch = times("chaînes") { counter(p.id, "Chargement des chaînes", 0.05f, 0.25f).let { c ->
            var n = 0
            compare<ChannelEntity>({ known(p.channelCount, { db.channels().page(p.id, it, PAGE) }, { it.id }) { put(it.uid, print(it), it.id, it.number) } }, true,
                { it.uid }, { print(it) }, { r, i -> r.copy(number = i) }, { db.channels().insertAll(it) }) { add -> api.liveStreams { add(XtreamImport.channel(staged, it, ++n, liveCats)); c(n) } }
        } }
        val vodCats = times("catégories films") { runCatching { api.vodCategories() }.getOrDefault(emptyMap()) }
        // Null: the server failed on them. The films (or series) the list had are kept then, not replaced by none.
        val mv = times("films") { counter(p.id, "Chargement des films", 0.25f, 0.55f).let { c -> part("films") {
            var n = 0
            compare<com.lumentv.data.db.MovieEntity>({ known(p.movieCount, { db.vod().moviePage(p.id, it, PAGE) }, { it.id }) { lastMovie = maxOf(lastMovie, it.id); put(it.uid, print(it), it.id, it.number) } }, false,
                { it.uid }, { print(it) }, { r, i -> r.copy(number = i) }, { db.vod().insertMovies(it) }) { add -> api.vodStreams { add(XtreamImport.movie(staged, it, ++n, vodCats)); c(n) } }
        } } }
        val seriesCats = times("catégories séries") { runCatching { api.seriesCategories() }.getOrDefault(emptyMap()) }
        val se = times("séries") { counter(p.id, "Chargement des séries", 0.55f, 0.8f).let { c -> part("séries") {
            var n = 0
            compare<com.lumentv.data.db.SeriesEntity>({ known(p.seriesCount, { db.vod().seriesPage(p.id, it, PAGE) }, { it.id }) { lastSeries = maxOf(lastSeries, it.id); put(it.uid, print(it), it.id, it.number) } }, false,
                { it.uid }, { print(it) }, { r, i -> r.copy(number = i) }, { db.vod().insertSeries(it) }) { add -> api.series { add(XtreamImport.oneSeries(staged, it, ++n, seriesCats)); c(n) } }
        } } }
        if (ch.count == 0 && (mv?.count ?: 0) == 0 && (se?.count ?: 0) == 0) {
            throw FormatException("Le serveur Xtream n'a renvoyé aucune chaîne, aucun film et aucune série.")
        }
        step(p.id, "Enregistrement", 0.8f)
        times("enregistrement") {
            // What was read before a failure is not a list: left out, the old one stays.
            if (mv == null) db.vod().deleteMovies(staged)
            if (se == null) db.vod().deleteSeries(staged)
            val now = nowMillis()
            apply(p.copy(
                lastRefresh = now, lastError = null,
                channelCount = ch.count, movieCount = mv?.count ?: p.movieCount, seriesCount = se?.count ?: p.seriesCount,
                accountInfo = account.summary().ifBlank { null }, serverTimeZone = account.timeZone,
            ), staged, ch, mv, se)
            if (p.lastRefresh > 0) changed(ListChanges(p.lastRefresh, now, mv?.gone ?: LongArray(0), se?.gone ?: LongArray(0), lastMovie, lastSeries,
                (mv?.added ?: 0) + (se?.added ?: 0)))
        }
        fun TableChanges?.told() = this?.let { "$count (+$added −${gone.size}, ${renumbered.size} déplacés)" }
        logWarn(TAG, "chargement ${ch.told()}/${mv.told()}/${se.told()} : $times")
        summary(ch.count, mv?.count ?: p.movieCount, se?.count ?: p.seriesCount)
    }

    private fun print(c: ChannelEntity) = fingerprint(c.name, c.groupName, c.logo, c.streamId, c.epgId, c.catchupDays)
    private fun print(m: com.lumentv.data.db.MovieEntity) = fingerprint(m.name, m.category, m.poster, m.streamId, m.ext, m.rating, m.year, m.addedAt)
    private fun print(s: com.lumentv.data.db.SeriesEntity) = fingerprint(s.name, s.category, s.cover, s.plot, s.rating, s.year, s.tmdb, s.updatedAt, s.backdrop)

    /** The films or the series of a list: null when the server fails on them (some have no series at all). */
    private suspend fun part(what: String, read: suspend () -> TableChanges): TableChanges? = try { read() }
        catch (t: kotlinx.coroutines.CancellationException) { throw t }
        catch (t: Exception) { logWarn(TAG, "$what : ${Redact.text(t.toString())}"); null }

    /** Xtream episodes are fetched when a series is opened, then cached in the episodes table. */
    suspend fun loadXtreamEpisodes(p: PlaylistEntity, seriesUid: String, seriesId: Long): List<EpisodeEntity> = withContext(IoDispatcher) {
        val eps = xtream(p).seriesInfo(seriesId).map {
            EpisodeEntity(
                playlistId = p.id, seriesUid = seriesUid, uid = "x:${it.id}", title = it.title.ifBlank { "Épisode ${it.episode}" },
                nameNorm = normalize(it.title), season = it.season, episode = it.episode, streamId = it.id, ext = it.ext,
                image = it.image, plot = it.plot, durationSecs = it.durationSecs,
            )
        }
        db.transaction {
            db.vod().deleteEpisodesOf(p.id, seriesUid)
            eps.chunked(CHUNK).forEach { db.vod().insertEpisodes(it) }
        }
        // Read them back: the rows built above all have id 0, and the episode lists use the id as their key.
        db.vod().episodes(p.id, seriesUid)
    }

    /** Opens an http(s) URL or a local file, transparently un-gzipping either. Close it once read. */
    fun openSource(source: String, userAgent: String?): HttpBody {
        val raw: HttpBody = if (source.startsWith("http://", true) || source.startsWith("https://", true)) {
            val resp = http.execute(HttpRequest(source, headers = userAgent?.let { mapOf("User-Agent" to it) }.orEmpty()))
            if (!resp.isSuccessful) { resp.close(); throw HttpStatusException(resp.code) }
            resp.body
        } else {
            openFile(source.removePrefix("file://").removePrefix("file:"))
        }
        return raw.ungzipped()
    }

    private fun thousands(n: Int): String = n.toString().reversed().chunked(3).joinToString(" ").reversed()

    private fun summary(ch: Int, mv: Int, se: Int) =
        listOfNotNull("$ch chaîne" + (if (ch > 1) "s" else ""), mv.takeIf { it > 0 }?.let { "$it film" + if (it > 1) "s" else "" },
            se.takeIf { it > 0 }?.let { "$it série" + if (it > 1) "s" else "" }).joinToString(" · ")

    /** How long each step of a load took, for the log: "connexion 0,4 s · chaînes 3,1 s…". */
    private class Timings {
        private val parts = ArrayList<Pair<String, Long>>()
        private val start = nowMillis()
        inline operator fun <T> invoke(label: String, block: () -> T): T {
            val t = nowMillis()
            try { return block() } finally { parts += label to (nowMillis() - t) }
        }
        override fun toString() = (parts + ("total" to (nowMillis() - start))).joinToString(" · ") { (l, ms) -> "$l ${ms / 100 / 10.0} s" }
    }

    companion object {
        private const val TAG = "Playlists"
        private const val CHUNK = 500
        private const val PAGE = 2000

        /** "guide.xml" next to "http://h/lists/tv.m3u" -> "http://h/lists/guide.xml"; same for local files. */
        fun resolveRelative(base: String, ref: String): String {
            if (ref.contains("://") || ref.startsWith("/")) return ref
            if (base.contains("://")) {
                // As URI.resolve: the base's folder (query and fragment dropped), then "." and ".." folded.
                val clean = base.substringBefore('#').substringBefore('?')
                val root = clean.indexOf('/', clean.indexOf("://") + 3).let { if (it < 0) clean.length else it }
                val host = clean.substring(0, root)
                val dir = clean.substring(root).substringBeforeLast('/', "")
                val parts = ArrayList<String>()
                "$dir/$ref".split('/').forEachIndexed { i, seg ->
                    when (seg) {
                        "." -> {}
                        ".." -> if (parts.size > 1) parts.removeAt(parts.size - 1)
                        "" -> if (i == 0) parts += ""
                        else -> parts += seg
                    }
                }
                if (ref.endsWith("/") || ref.endsWith("/.") || ref.endsWith("/..")) parts += ""
                return host + parts.joinToString("/").let { if (it.startsWith("/")) it else "/$it" }
            }
            val path = base.removePrefix("file://").removePrefix("file:")
            val parent = path.replace('\\', '/').substringBeforeLast('/', "")
            return if (parent.isEmpty()) ref else "$parent/$ref"
        }
    }
}
