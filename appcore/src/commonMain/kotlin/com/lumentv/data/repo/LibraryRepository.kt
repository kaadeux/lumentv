package com.lumentv.data.repo

import com.lumentv.core.nowMillis
import com.lumentv.core.IoDispatcher
import com.lumentv.core.normalize
import com.lumentv.data.db.AppDatabase
import com.lumentv.data.db.ChannelRow
import com.lumentv.data.db.EpisodeEntity
import com.lumentv.data.db.HistoryEntity
import com.lumentv.data.db.HistoryKind
import com.lumentv.data.db.MovieRow
import com.lumentv.data.db.PrefEntity
import com.lumentv.data.db.PrefKind
import com.lumentv.data.db.ProgramEntity
import com.lumentv.data.db.SeriesRow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class GroupInfo(val name: String, val count: Int, val hidden: Boolean, val locked: Boolean)

/** Results per kind in the global search. */
const val SEARCH_LIMIT = 300

object Groups {
    const val ALL = "\u0001all"
    const val FAVORITES = "\u0001fav"
    /** Not chosen yet: the first French group once the groups are read ([pick]). */
    const val START = "\u0001start"

    /** The group to open on: the first French one not locked nor hidden, else all the channels. */
    fun pick(groups: List<GroupInfo>): String =
        com.lumentv.core.Featured.startGroup(groups, { it.name }) { !it.locked && !it.hidden } ?: ALL
}

data class SearchResults(
    val channels: List<ChannelRow> = emptyList(),
    val movies: List<MovieRow> = emptyList(),
    val series: List<SeriesRow> = emptyList(),
    val episodes: List<EpisodeEntity> = emptyList(),
    val programs: List<Pair<ProgramEntity, ChannelRow?>> = emptyList(),
    /** Actors, directors and creators found by their name, with their titles in the playlist. */
    val people: List<PersonHit> = emptyList(),
) {
    val isEmpty get() = channels.isEmpty() && movies.isEmpty() && series.isEmpty() && episodes.isEmpty() && programs.isEmpty() && people.isEmpty()
}

/** A person found by the search: "Avec Tom Holland", "Réalisé par Christopher Nolan", and their titles of the playlist. */
data class PersonHit(val key: String, val title: String, val movies: List<MovieRow>, val series: List<SeriesRow>)

class LibraryRepository(private val db: AppDatabase) {
    private val _changes = MutableStateFlow(0)
    /** Bumped whenever a favourite, hidden or locked flag changes, so lists reload. */
    val changes: StateFlow<Int> = _changes

    /** Lists reload after data changed underneath them (a profile sync, for instance). */
    fun bump() { _changes.value++ }

    // ---- Live -----------------------------------------------------------------------------------------------

    suspend fun groups(pid: Long, includeHidden: Boolean): List<GroupInfo> = withContext(IoDispatcher) {
        val prefs = db.prefs().allOf(pid, PrefKind.GROUP).associateBy { it.uid }
        com.lumentv.core.Featured.frenchFirst(db.channels().groups(pid).map {
            val p = prefs[it.groupName]
            GroupInfo(it.groupName, it.count, p?.hidden == true, p?.locked == true)
        }.filter { includeHidden || !it.hidden }) { it.name }
    }

    /**
     * The guide's channels: every one that has programmes (the French ones) instead of the whole list, picked by name
     * then read in full; the guide opened on the 51 000 channels of a big list, the first ones foreign and empty.
     */
    suspend fun guideChannels(pid: Long, group: String, includeHidden: Boolean, sort: String): List<ChannelRow> =
        if (group != Groups.ALL) channels(pid, group, includeHidden, sort) else withContext(IoDispatcher) {
            val hidden = db.prefs().allOf(pid, PrefKind.GROUP).filter { it.hidden }.mapTo(HashSet()) { it.uid }
            val ids = com.lumentv.data.sports.FrenchTvGuide.withGuide(db.channels().light(pid), { it.name }, { it.groupName })
                .filter { it.groupName !in hidden && !com.lumentv.data.sports.FrenchTvGuide.separator(it.name) }.map { it.id }
            sortChannels(ids.chunked(500).flatMap { db.channels().byIds(it) }.sortedBy { it.ch.number }, sort)
        }

    suspend fun channels(pid: Long, group: String, includeHidden: Boolean, sort: String): List<ChannelRow> = withContext(IoDispatcher) {
        val rows = when (group) {
            Groups.FAVORITES -> db.channels().favorites(pid)
            Groups.ALL -> {
                val hiddenGroups = if (includeHidden) emptySet() else
                    db.prefs().allOf(pid, PrefKind.GROUP).filter { it.hidden }.mapTo(HashSet()) { it.uid }
                db.channels().inGroup(pid, null).filter { it.ch.groupName !in hiddenGroups }
            }
            else -> db.channels().inGroup(pid, group)
        }
        val visible = if (includeHidden) rows else rows.filter { !it.isHidden }
        if (group == Groups.FAVORITES) visible else sortChannels(visible, sort)
    }

    suspend fun channel(id: Long) = withContext(IoDispatcher) { db.channels().get(id) }
    suspend fun channelByUid(pid: Long, uid: String) = withContext(IoDispatcher) { db.channels().byUid(pid, uid) }

    suspend fun lockedGroups(pid: Long): Set<String> =
        db.prefs().allOf(pid, PrefKind.GROUP).filter { it.locked }.mapTo(HashSet()) { it.uid }

    // ---- Movies & series -----------------------------------------------------------------------------------

    suspend fun movieCategories(pid: Long, includeHidden: Boolean) = withContext(IoDispatcher) {
        val hidden = hiddenSet(pid, PrefKind.MOVIE_CATEGORY)
        db.vod().movieCategories(pid).filter { includeHidden || it.category !in hidden }
    }
    suspend fun movies(pid: Long, category: String?) = withContext(IoDispatcher) { db.vod().movies(pid, category) }
    suspend fun recentMovies(pid: Long) = withContext(IoDispatcher) { db.vod().recentMovies(pid, 60) }
    suspend fun movie(id: Long) = withContext(IoDispatcher) { db.vod().movie(id) }
    suspend fun movieByUid(pid: Long, uid: String) = withContext(IoDispatcher) { db.vod().movieByUid(pid, uid) }

    suspend fun seriesCategories(pid: Long, includeHidden: Boolean) = withContext(IoDispatcher) {
        val hidden = hiddenSet(pid, PrefKind.SERIES_CATEGORY)
        db.vod().seriesCategories(pid).filter { includeHidden || it.category !in hidden }
    }
    suspend fun series(pid: Long, category: String?) = withContext(IoDispatcher) { db.vod().series(pid, category) }
    /** Channels of a playlist whose name contains [q] (normalised), hidden ones included: the copies of a channel. */
    suspend fun channelsNamed(pid: Long, q: String) = withContext(IoDispatcher) { db.channels().search(q, 60).filter { it.ch.playlistId == pid } }
    suspend fun recentSeries(pid: Long) = withContext(IoDispatcher) { db.vod().recentSeries(pid, 120) }

    /**
     * The other copies of a film in the playlist ("4K MULTI", "FHD VF", "VOSTFR"…): same title once the quality and
     * language marks are taken off. The film itself is included.
     */
    suspend fun versions(m: com.lumentv.data.db.MovieEntity): List<MovieRow> = withContext(IoDispatcher) {
        val base = com.lumentv.core.Featured.baseTitle(m.name)
        if (base.length < 2) return@withContext emptyList()
        db.vod().moviesNamed(m.playlistId, base, 800).filter { it.m.playlistId == m.playlistId && com.lumentv.core.Featured.baseTitle(it.m.name) == base &&
                (it.m.id == m.id || !com.lumentv.core.Featured.foreign(it.m.name, it.m.category)) }
            // The French copies first, then the subtitled and the others; the playlist's order in each.
            .sortedWith(compareBy({ com.lumentv.core.SmartSearch.languageRank(it.m.name, it.m.category) }, { it.m.number }))
    }

    /** The copy a film's page opens on: its French one when the list has it, whichever copy was clicked. */
    suspend fun frenchMovie(pid: Long, uid: String): String = movieByUid(pid, uid)?.let { versions(it.m).firstOrNull()?.m?.uid } ?: uid

    /** The copy a series' page opens on: its French one when the list has it. */
    suspend fun frenchSeries(pid: Long, uid: String): String = seriesByUid(pid, uid)?.let { seriesVersions(it.s).firstOrNull()?.s?.uid } ?: uid

    /**
     * The other copies of a series (French, English, 4K, Netflix's…), the given one included, the French ones first:
     * of the same title, or of the same TMDB id ("NF - Russian Doll" is "FR - Poupée russe").
     * Not those of another year: One Piece 2023 is not a copy of One Piece 1999.
     */
    suspend fun seriesVersions(s: com.lumentv.data.db.SeriesEntity): List<SeriesRow> = withContext(IoDispatcher) {
        val base = com.lumentv.core.Featured.baseTitle(s.name)
        val sameId = s.tmdb?.takeIf { it.isNotBlank() && it != "0" }?.let { db.vod().seriesByTmdb(s.playlistId, it, 60) }.orEmpty()
            .filter { o -> o.s.id == s.id || !com.lumentv.core.Featured.foreign(o.s.name, o.s.category) }
        if (base.length < 2) return@withContext sameId
        val year = com.lumentv.core.Featured.yearOf(s.year, s.name)
        (sameId + db.vod().seriesNamed(s.playlistId, base, 800).filter { o -> o.s.playlistId == s.playlistId && com.lumentv.core.Featured.baseTitle(o.s.name) == base &&
                (o.s.id == s.id || !com.lumentv.core.Featured.foreign(o.s.name, o.s.category)) &&
                com.lumentv.core.Featured.yearOf(o.s.year, o.s.name).let { y -> y == null || year == null || kotlin.math.abs(y - year) <= 1 } }).distinctBy { it.s.id }
            .sortedWith(compareBy({ com.lumentv.core.SmartSearch.languageRank(it.s.name, it.s.category) }, { com.lumentv.core.SmartSearch.qualityRank(it.s.name) }))
    }

    /** A category's films or series for a row of the Films / Séries home: one per title, newest first. */
    suspend fun categoryMovies(pid: Long, category: String) = withContext(IoDispatcher) {
        com.lumentv.core.Featured.clean(db.vod().movies(pid, category).sortedByDescending { it.m.addedAt }, { it.m.name }, { it.m.category })
    }
    suspend fun categorySeries(pid: Long, category: String) = withContext(IoDispatcher) {
        com.lumentv.core.Featured.clean(db.vod().series(pid, category).sortedByDescending { it.s.updatedAt }, { it.s.name }, { it.s.category })
    }

    /** A row of the Films / Séries home ("Tendances du moment", a category…). */
    /** A row of the Films / Séries home; [badges]: a poster's pill ("Nouvelle saison"), by title id. */
    /** [seeAll]: its "Tout voir" page (every title, more pages of a TMDB list); null: the row shows all it has. */
    class Shelf<T>(val title: String, val items: List<T>, val badges: Map<Long, String> = emptyMap(),
                   val seeAll: com.lumentv.data.discover.SeeAll<T>? = null)

    suspend fun seriesByUid(pid: Long, uid: String) = withContext(IoDispatcher) { db.vod().seriesByUid(pid, uid) }
    suspend fun storedEpisodes(pid: Long, seriesUid: String) = withContext(IoDispatcher) { db.vod().episodes(pid, seriesUid) }

    suspend fun favoriteMovies() = withContext(IoDispatcher) { db.vod().favoriteMovies() }
    suspend fun favoriteSeries() = withContext(IoDispatcher) { db.vod().favoriteSeries() }
    suspend fun favoriteChannelsAll() = withContext(IoDispatcher) { db.channels().favoritesAll() }

    /** The uids of [kind] hidden in a playlist (categories, groups, channels). */
    suspend fun hiddenOf(pid: Long, kind: String): Set<String> = withContext(IoDispatcher) { hiddenSet(pid, kind) }

    private suspend fun hiddenSet(pid: Long, kind: String) =
        db.prefs().allOf(pid, kind).filter { it.hidden }.mapTo(HashSet()) { it.uid }

    // ---- Prefs ---------------------------------------------------------------------------------------------

    suspend fun toggleFavorite(pid: Long, kind: String, uid: String): Boolean = withContext(IoDispatcher) {
        val cur = db.prefs().get(pid, kind, uid) ?: PrefEntity(pid, kind, uid)
        val fav = !cur.favorite
        db.prefs().upsert(cur.copy(favorite = fav, favOrder = if (fav) db.prefs().maxFavOrder() + 1 else 0))
        _changes.value++
        fav
    }

    suspend fun setHidden(pid: Long, kind: String, uid: String, hidden: Boolean) = withContext(IoDispatcher) {
        val cur = db.prefs().get(pid, kind, uid) ?: PrefEntity(pid, kind, uid)
        db.prefs().upsert(cur.copy(hidden = hidden))
        _changes.value++
    }

    suspend fun setLocked(pid: Long, group: String, locked: Boolean) = withContext(IoDispatcher) {
        val cur = db.prefs().get(pid, PrefKind.GROUP, group) ?: PrefEntity(pid, PrefKind.GROUP, group)
        db.prefs().upsert(cur.copy(locked = locked))
        _changes.value++
    }

    suspend fun setEpgOverride(pid: Long, uid: String, epgKey: String?) = withContext(IoDispatcher) {
        val cur = db.prefs().get(pid, PrefKind.CHANNEL, uid) ?: PrefEntity(pid, PrefKind.CHANNEL, uid)
        db.prefs().upsert(cur.copy(epgOverride = epgKey?.lowercase()))
        _changes.value++
    }

    /** Moves a favourite channel one place up (-1) or down (+1) in the favourites list. */
    suspend fun moveFavorite(pid: Long, uid: String, delta: Int) = withContext(IoDispatcher) {
        val favs = db.channels().favorites(pid)
        val i = favs.indexOfFirst { it.ch.uid == uid }
        val j = i + delta
        if (i < 0 || j !in favs.indices) return@withContext
        val list = favs.toMutableList()
        val moved = list.removeAt(i)
        list.add(j, moved)
        db.prefs().upsertAll(list.mapIndexed { idx, r ->
            (db.prefs().get(pid, PrefKind.CHANNEL, r.ch.uid) ?: PrefEntity(pid, PrefKind.CHANNEL, r.ch.uid)).copy(favorite = true, favOrder = idx + 1L)
        })
        _changes.value++
    }

    // ---- History -------------------------------------------------------------------------------------------

    /** What was watched, newest first; not the lines kept aside (HistoryTransfer.RESERVE), which no list shows. */
    fun observeHistory(limit: Int = 100) = db.history().observeRecent(limit)
        .map { list -> list.filter { it.playlistId != HistoryTransfer.RESERVE } }

    suspend fun history(key: String) = withContext(IoDispatcher) { db.history().get(key) }

    suspend fun record(h: HistoryEntity) = withContext(IoDispatcher) {
        db.history().upsert(h)
        // An episode: the series' last episode now, so only the episodes that come out later count as new.
        if (h.kind == HistoryKind.EPISODE && h.parentUid != null) markSeen(h.playlistId, h.parentUid)
    }

    /** Remembers the last episode [seriesUid] has in the playlist now ("Nouveaux épisodes de vos séries"). */
    suspend fun markSeen(pid: Long, seriesUid: String) = withContext(IoDispatcher) {
        // Asked at each save of the position (every 10 s): two indexed one-row reads, a write only when it changed.
        val last = db.vod().lastEpisode(pid, seriesUid) ?: return@withContext
        val key = seenKey(pid, seriesUid)
        val known = db.history().seen(key)
        if (known?.season == last.season && known.episode == last.episode) return@withContext
        db.history().saveSeen(com.lumentv.data.db.SeriesSeenEntity(key, last.season, last.episode, nowMillis()))
    }

    // ---- One title, whatever its copy (4K, French, English…) -------------------------------------------------
    // What is watched, where it was left and its rating belong to the title: a copy switched to keeps them.

    /** The uids of every copy of a series (itself included). */
    suspend fun seriesCopies(pid: Long, uid: String): List<String> =
        seriesByUid(pid, uid)?.let { s -> seriesVersions(s.s).map { it.s.uid }.ifEmpty { listOf(uid) } } ?: listOf(uid)

    /** The uids of every copy of a film (itself included). */
    suspend fun movieCopies(pid: Long, uid: String): List<String> =
        movieByUid(pid, uid)?.let { m -> versions(m.m).map { it.m.uid }.ifEmpty { listOf(uid) } } ?: listOf(uid)

    /** Where a film was left, in whichever copy it was watched last. */
    suspend fun movieHistory(pid: Long, copies: List<String>): HistoryEntity? = withContext(IoDispatcher) {
        db.history().getAll(copies.map { key(HistoryKind.MOVIE, pid, it) }).maxByOrNull { it.watchedAt }
    }

    /** Where an episode was left: its own copy's line, else the same season and number watched in another copy. */
    suspend fun episodeHistory(pid: Long, copies: List<String>, e: EpisodeEntity): HistoryEntity? = withContext(IoDispatcher) {
        db.history().get(key(HistoryKind.EPISODE, pid, e.uid))
            ?: db.history().episodesOf(pid, copies).filter { com.lumentv.core.Resume.seasonEpisode(it.subtitle) == (e.season to e.episode) }.maxByOrNull { it.watchedAt }
    }

    /** "Non vu" on an episode: its lines in every copy go, or another copy would still mark it. */
    suspend fun forgetEpisode(pid: Long, copies: List<String>, e: EpisodeEntity) = withContext(IoDispatcher) {
        db.history().delete(key(HistoryKind.EPISODE, pid, e.uid))
        db.history().episodesOf(pid, copies).filter { com.lumentv.core.Resume.seasonEpisode(it.subtitle) == (e.season to e.episode) }
            .forEach { db.history().delete(it.key) }
    }

    suspend fun deleteHistory(key: String) = withContext(IoDispatcher) { db.history().delete(key) }
    suspend fun clearHistory() = withContext(IoDispatcher) { db.history().clear(); db.history().clearSeen() }

    // ---- Personal ratings ------------------------------------------------------------------------------------

    fun observeRatings() = db.ratings().observeAll()

    /**
     * 1 to 5 stars, or 0 to remove the rating. [kind]: mv (film) or se (series). One rating per title: the other
     * [copies]' ratings go.
     */
    suspend fun rate(kind: String, pid: Long, uid: String, stars: Int, title: String, image: String?, copies: List<String> = emptyList()) = withContext(IoDispatcher) {
        val key = key(kind, pid, uid)
        copies.filter { it != uid }.forEach { db.ratings().delete(key(kind, pid, it)) }
        if (stars <= 0) db.ratings().delete(key)
        else db.ratings().upsert(com.lumentv.data.db.RatingEntity(key, kind, pid, uid, stars.coerceIn(1, 5), nowMillis(), title, image))
    }

    // ---- Search ----------------------------------------------------------------------------------------------

    /**
     * Channels, films and series by a tolerant search in the playlist's titles (see [com.lumentv.core.SmartSearch]),
     * plus the films and series TMDB finds under another title (French or original) that the playlist has; then
     * episodes and programmes as before (by words). [pid] is the active playlist.
     */
    suspend fun search(query: String, epg: EpgRepository, pid: Long?, index: LibraryIndex, tmdb: com.lumentv.data.Tmdb): SearchResults = withContext(IoDispatcher) {
        val q = normalize(query)
        if (q.length < 2) return@withContext SearchResults()
        val sq = com.lumentv.core.SmartSearch.Query(query)
        val t0 = com.lumentv.core.nowMillis()
        fun lap(what: String) = com.lumentv.core.logDebug("Search") { "$what +${com.lumentv.core.nowMillis() - t0} ms" }
        val idx = pid?.let { index.of(it) }.also { lap("index") }
        // Films, series and people: the same search as the PC (TitleSearch).
        val found = idx?.let { com.lumentv.data.discover.TitleSearch.search(query, it, tmdb, SEARCH_LIMIT) }.also { lap("titles") }
        val people = found?.people.orEmpty().map { h ->
            val mv = db.vod().moviesByIds(h.movies.map { it.id }).associateBy { it.m.id }
            val se = db.vod().seriesByIds(h.series.map { it.id }).associateBy { it.s.id }
            PersonHit(h.key, h.title, h.movies.mapNotNull { mv[it.id] }, h.series.mapNotNull { se[it.id] })
        }
        val movieIds = found?.movies?.map { it.id }
        val seriesIds = found?.series?.map { it.id }
        val channelIds = idx?.let { com.lumentv.core.SmartSearch.search(sq, it.channels(), SEARCH_LIMIT) }?.map { it.id }
        lap("channels")
        val programs = db.epg().search(q, nowMillis(), SEARCH_LIMIT).also { lap("programmes") }
        // The channel of each programme: only those rows are read (all 56 000 of a big list were, at every search).
        val keys = programs.groupBy { it.playlistId }.mapValues { (plId, _) -> channelOfKey(plId, epg) }
        val rows = programs.mapNotNull { keys[it.playlistId]?.get(it.epgKey) }.distinct().chunked(500)
            .flatMap { db.channels().byIds(it) }.associateBy { it.ch.id }
        val progPairs = programs.map { p -> p to keys[p.playlistId]?.get(p.epgKey)?.let { rows[it] } }.also { lap("programme channels") }
        // The search's order kept (the rows come back from the database in any order).
        fun <T, K> ordered(ids: List<K>, rows: List<T>, key: (T) -> K): List<T> { val m = rows.associateBy(key); return ids.mapNotNull { m[it] } }
        SearchResults(
            channels = channelIds?.let { ids -> ordered(ids, ids.chunked(500).flatMap { db.channels().byIds(it) }) { it.ch.id } } ?: db.channels().search(q, SEARCH_LIMIT),
            movies = movieIds?.let { ids -> ordered(ids, db.vod().moviesByIds(ids)) { it.m.id } } ?: db.vod().searchMovies(q, SEARCH_LIMIT),
            series = seriesIds?.let { ids -> ordered(ids, db.vod().seriesByIds(ids)) { it.s.id } } ?: db.vod().searchSeries(q, SEARCH_LIMIT),
            episodes = db.vod().searchEpisodes(q, SEARCH_LIMIT),
            programs = progPairs,
            people = people,
        )
    }

    /**
     * Readies the search of [pid] in the background: its channels prepared for the search and its programmes' channels.
     * Done at the first search, they took 8 s of the 9 the box needed for it on a list of 56 000 channels.
     */
    suspend fun prewarmSearch(pid: Long, epg: EpgRepository, index: LibraryIndex) = withContext(IoDispatcher) {
        runCatching { index.of(pid).channels().size }
        runCatching { channelOfKey(pid, epg) }
    }

    /** Guide key → the first channel showing it, per playlist; made again when the list, the guide or a channel changes. */
    private val guideChannels = HashMap<Long, Pair<String, Map<String, Long>>>()

    private val guideLock = kotlinx.coroutines.sync.Mutex()

    // Under a lock: the background preparation and a search may ask at the same time.
    private suspend fun channelOfKey(pid: Long, epg: EpgRepository): Map<String, Long> = guideLock.withLock {
        val version = "${db.playlists().get(pid)?.lastRefresh}:${epg.version.value}:${changes.value}"
        guideChannels[pid]?.let { (v, m) -> if (v == version) return@withLock m }
        val m = epg.matcher(pid)
        val out = HashMap<String, Long>()
        db.channels().guideKeys(pid).sortedBy { it.id }.forEach { c -> m.keyFor(c.epgOverride, c.epgId, c.name)?.let { if (it !in out) out[it] = c.id } }
        guideChannels.clear()
        guideChannels[pid] = version to out
        out
    }

    companion object {
        fun key(kind: String, pid: Long, uid: String) = "$kind:$pid:$uid"

        fun seenKey(pid: Long, seriesUid: String) = "$pid:$seriesUid"

        /**
         * A series' progress by episode of the copy shown ([episodes]), from the lines of all its copies ([copies]):
         * a line of another copy counts for the episode of the same season and number; the last watched wins.
         */
        fun copyProgress(history: List<HistoryEntity>, copies: Collection<String>, episodes: List<EpisodeEntity>?): Map<String, HistoryEntity> {
            val out = HashMap<String, HistoryEntity>()
            val own = episodes?.mapTo(HashSet()) { it.uid }
            val bySe = episodes?.associateBy { it.season to it.episode }.orEmpty()
            for (h in history) {
                if (h.kind != HistoryKind.EPISODE || h.parentUid == null || h.parentUid !in copies) continue
                val uid = if (own == null || h.uid in own) h.uid
                    else com.lumentv.core.Resume.seasonEpisode(h.subtitle)?.let { bySe[it]?.uid } ?: continue
                val cur = out[uid]
                if (cur == null || h.watchedAt > cur.watchedAt) out[uid] = h
            }
            return out
        }

        /** A title's rating, whichever copy was rated. */
        fun ratingOf(ratings: List<com.lumentv.data.db.RatingEntity>, kind: String, pid: Long, copies: Collection<String>): Int {
            val keys = copies.mapTo(HashSet()) { key(kind, pid, it) }
            return ratings.firstOrNull { it.key in keys }?.stars ?: 0
        }

        fun sortChannels(rows: List<ChannelRow>, sort: String): List<ChannelRow> = when (sort) {
            "az" -> rows.sortedBy { it.ch.nameNorm }
            "za" -> rows.sortedByDescending { it.ch.nameNorm }
            else -> rows
        }
    }
}
