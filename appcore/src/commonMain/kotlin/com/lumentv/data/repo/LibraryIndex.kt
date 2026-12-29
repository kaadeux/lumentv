package com.lumentv.data.repo

import com.lumentv.core.IoDispatcher
import com.lumentv.core.SmartSearch
import com.lumentv.core.logWarn
import com.lumentv.core.nowMillis
import com.lumentv.data.db.AppDatabase
import com.lumentv.data.db.ChannelLite
import com.lumentv.data.db.TitleEntity
import com.lumentv.data.db.transaction
import com.lumentv.data.discover.TitleIndex
import com.lumentv.data.discover.VodLite
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The whole library of a playlist, light (names only), in memory: for the search (prepared titles) and to find the
 * playlist's copy of a TMDB title ([TitleIndex], shared with the PC). Built once per catalog refresh and kept in the
 * titles table: the next starts read it as it is. About 2 MB per 10 000 titles.
 */
class LibraryIndex(private val db: AppDatabase) {
    class Index(prepared: TitleIndex.Prepared, private val loadChannels: suspend () -> List<ChannelLite>) : TitleIndex(prepared) {
        private val channelLock = Mutex()
        private var channelEntries: List<SmartSearch.Entry<ChannelLite>>? = null

        /** Read and prepared at the first search only: 56 000 channels took most of the time before the Films page could show. */
        suspend fun channels(): List<SmartSearch.Entry<ChannelLite>> = channelLock.withLock {
            channelEntries ?: loadChannels().map { SmartSearch.Entry(it, it.name) }.also { channelEntries = it }
        }
    }

    private val lock = Mutex()
    private val built = HashMap<Long, Pair<Long, Index>>()

    /** The index of [pid], built again after a refresh of the playlist. */
    suspend fun of(pid: Long): Index = lock.withLock {
        val stamp = (db.playlists().get(pid)?.lastRefresh ?: 0) + PREPARED
        built[pid]?.let { (s, i) -> if (s == stamp) return@withLock i }
        val t0 = nowMillis()
        val stored = withContext(IoDispatcher) { stored(pid, stamp) }
        val prepared = stored ?: run {
            prepare(pid, built[pid]?.second).also { p -> save(pid, stamp, p) }
        }
        val i = Index(prepared) { withContext(IoDispatcher) { db.channels().channelIndex(pid) } }
        logWarn("Playlists", "index $pid : ${i.movies.size + i.series.size} titres en ${nowMillis() - t0} ms" + if (stored == null) " (préparés)" else "")
        // Only the list in use: two big lists side by side ran the TV out of memory.
        built.clear()
        built[pid] = stamp to i
        i
    }

    /**
     * The index after a reload, from [changes] when they are few: the titles gone leave it, the new ones are prepared,
     * the 76 000 others stay as they are. Else made again.
     */
    suspend fun follow(pid: Long, changes: ListChanges?) {
        if (changes != null && changes.added + changes.goneMovies.size + changes.goneSeries.size < FEW) lock.withLock {
            val (stamp, old) = built[pid] ?: return@withLock
            if (stamp != changes.from + PREPARED) return@withLock
            val t0 = nowMillis()
            suspend fun part(list: List<SmartSearch.Entry<VodLite>>, gone: LongArray, last: Long, page: suspend (Long) -> List<com.lumentv.data.db.VodIndexRow>): Pair<List<SmartSearch.Entry<VodLite>>, List<SmartSearch.Entry<VodLite>>> {
                val out = gone.toHashSet()
                val new = ArrayList<SmartSearch.Entry<VodLite>>()
                var after = last
                while (true) {
                    val rows = page(after)
                    if (rows.isEmpty()) break
                    after = rows.last().id
                    new += TitleIndex.prepare(rows.map { it.lite() })
                }
                return ((if (out.isEmpty()) list else list.filter { it.item.id !in out }) + new) to new
            }
            withContext(IoDispatcher) {
                val (movies, newMovies) = part(old.movies, changes.goneMovies, changes.lastMovie) { db.vod().movieIndex(pid, it, PAGE) }
                val (series, newSeries) = part(old.series, changes.goneSeries, changes.lastSeries) { db.vod().seriesIndex(pid, it, PAGE) }
                val now = changes.to + PREPARED
                built[pid] = now to Index(TitleIndex.Prepared(movies, series)) { withContext(IoDispatcher) { db.channels().channelIndex(pid) } }
                runCatching {
                    db.transaction {
                        changes.goneMovies.asList().chunked(500).forEach { db.titles().deleteIds(pid, false, it) }
                        changes.goneSeries.asList().chunked(500).forEach { db.titles().deleteIds(pid, true, it) }
                        db.titles().restamp(pid, now)
                        (rows(pid, now, newMovies, false) + rows(pid, now, newSeries, true)).chunked(500).forEach { db.titles().insert(it) }
                    }
                }.onFailure { logWarn("Playlists", "index non gardé : ${it::class.simpleName}") }
                logWarn("Playlists", "index $pid : +${newMovies.size + newSeries.size} titres en ${nowMillis() - t0} ms")
            }
        }
        of(pid)
    }

    /**
     * Every title of the list, read a page at a time and cleaned on every core: only the titles kept stay in memory
     * (76 000 of 265 000 on a big list; all of them held at once took the TV to 830 MB). A title [old] already had, the
     * index before the reload, is not cleaned again: a reload changes a few hundred of them.
     */
    private suspend fun prepare(pid: Long, old: Index?): TitleIndex.Prepared {
        val pool = HashMap<String, String>()
        fun String.one() = pool.getOrPut(this) { this }
        suspend fun all(known: List<SmartSearch.Entry<VodLite>>, page: suspend (Long) -> List<com.lumentv.data.db.VodIndexRow>): List<SmartSearch.Entry<VodLite>> {
            val byName = HashMap<String, SmartSearch.Entry<VodLite>>(known.size * 2)
            known.forEach { byName[it.item.name] = it }
            val out = ArrayList<SmartSearch.Entry<VodLite>>(known.size)
            var after = 0L
            while (true) {
                val rows = withContext(IoDispatcher) { page(after) }
                if (rows.isEmpty()) break
                after = rows.last().id
                coroutineScope {
                    rows.chunked(PAGE / 4).map { part -> async(kotlinx.coroutines.Dispatchers.Default) {
                        part.mapNotNull { r ->
                            val e = byName[r.name]?.takeIf { it.item.category == r.category }
                            if (e != null) SmartSearch.Entry(r.lite().copy(name = e.item.name), e.norm, e.otherLanguage, e.english)
                            else TitleIndex.prepare(listOf(r.lite())).firstOrNull()
                        }
                    } }.awaitAll()
                }.forEach { part -> part.forEach { e ->
                    val v = e.item
                    out += SmartSearch.Entry(v.copy(category = v.category.one(), year = v.year?.one(), rating = v.rating?.one()), e.norm, e.otherLanguage, e.english)
                } }
            }
            return out
        }
        return TitleIndex.Prepared(all(old?.movies.orEmpty()) { db.vod().movieIndex(pid, it, PAGE) }, all(old?.series.orEmpty()) { db.vod().seriesIndex(pid, it, PAGE) })
    }

    /** The titles as the last start or reload left them, read a page at a time; null when there are none. */
    private suspend fun stored(pid: Long, stamp: Long): TitleIndex.Prepared? {
        val pool = HashMap<String, String>()
        val movies = ArrayList<SmartSearch.Entry<VodLite>>()
        val series = ArrayList<SmartSearch.Entry<VodLite>>()
        var after = 0L
        while (true) {
            val rows = db.titles().of(pid, stamp, after, PAGE)
            if (rows.isEmpty()) break
            after = rows.last().seq
            rows.forEach { (if (it.series) series else movies) += it.entry(pool) }
        }
        return if (after == 0L) null else TitleIndex.Prepared(movies, series)
    }

    private fun rows(pid: Long, stamp: Long, list: List<SmartSearch.Entry<VodLite>>, series: Boolean) = list.asSequence().map { e ->
        val v = e.item
        TitleEntity(playlistId = pid, stamp = stamp, series = series, vodId = v.id, uid = v.uid, name = v.name, category = v.category,
            year = v.year, rating = v.rating, norm = e.norm, otherLanguage = e.otherLanguage, english = e.english)
    }

    /** Kept for the next starts; not kept is no harm (prepared again then). */
    private suspend fun save(pid: Long, stamp: Long, p: TitleIndex.Prepared) = withContext(IoDispatcher) {
        runCatching {
            db.transaction {
                db.titles().deleteFor(pid)
                (rows(pid, stamp, p.movies, false) + rows(pid, stamp, p.series, true)).chunked(500).forEach { db.titles().insert(it) }
            }
        }.onFailure { logWarn("Playlists", "index non gardé : ${it::class.simpleName}") }
    }

    private companion object {
        /** Titles read from the database at a time. */
        const val PAGE = 8000
        /** Fewer titles changed than this: the index follows them, else it is made again. */
        const val FEW = 15_000
        /** Raised when the titles are prepared differently: the stored ones are prepared again (4: "FR-4K - …" is French). */
        const val PREPARED = 7L // 7: the language of a category ("|FR| DRAME") too
    }

    // The same category, year or rating once in memory, not once per title (77 000 copies of a few hundred strings).
    private fun TitleEntity.entry(pool: HashMap<String, String>): SmartSearch.Entry<VodLite> {
        fun String.shared() = pool.getOrPut(this) { this }
        return SmartSearch.Entry(VodLite(vodId, uid, name, category.shared(), year?.shared(), rating?.shared()), norm, otherLanguage, english)
    }
}
