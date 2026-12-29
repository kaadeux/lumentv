package com.lumentv.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

data class ChannelRow(
    @Embedded val ch: ChannelEntity,
    val favorite: Boolean?,
    val favOrder: Long?,
    val hidden: Boolean?,
    val epgOverride: String?,
) {
    val isFavorite get() = favorite == true
    val isHidden get() = hidden == true
}

data class MovieRow(@Embedded val m: MovieEntity, val favorite: Boolean?) {
    val isFavorite get() = favorite == true
}

data class SeriesRow(@Embedded val s: SeriesEntity, val favorite: Boolean?) {
    val isFavorite get() = favorite == true
}

/** A programme without its prepared title. */
data class ProgramLite(val id: Long, val epgKey: String, val start: Long, val stop: Long, val title: String, val description: String?)

/** A channel as the guide's import reads it. */
data class GuideChannel(val name: String, val groupName: String, val epgId: String?, val catchupDays: Int, val epgOverride: String?)

data class GroupCount(val groupName: String, val count: Int, val firstNumber: Int)

private const val CH_SELECT = """
    SELECT c.*, p.favorite AS favorite, p.favOrder AS favOrder, p.hidden AS hidden, p.epgOverride AS epgOverride
    FROM channels c LEFT JOIN prefs p ON p.playlistId = c.playlistId AND p.kind = 'ch' AND p.uid = c.uid
"""

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlists ORDER BY createdAt")
    fun observeAll(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists ORDER BY createdAt")
    suspend fun all(): List<PlaylistEntity>

    @Query("SELECT * FROM playlists WHERE id = :id")
    suspend fun get(id: Long): PlaylistEntity?

    @Insert
    suspend fun insert(p: PlaylistEntity): Long

    @Update
    suspend fun update(p: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface ChannelDao {
    @Query("SELECT id, name, number FROM channels WHERE playlistId = :pid")
    suspend fun channelIndex(pid: Long): List<ChannelLite>

    @Query("SELECT c.id AS id, c.name AS name, c.epgId AS epgId, p.epgOverride AS epgOverride FROM channels c LEFT JOIN prefs p ON p.playlistId = c.playlistId AND p.kind = 'ch' AND p.uid = c.uid WHERE c.playlistId = :pid")
    suspend fun guideKeys(pid: Long): List<ChannelGuideKey>

    @Query("SELECT id, name, groupName FROM channels WHERE playlistId = :pid")
    suspend fun light(pid: Long): List<ChannelNameGroup>

    @Query("SELECT id, name, groupName FROM channels WHERE playlistId = :pid AND groupName IN (:groups)")
    suspend fun namesAndGroups(pid: Long, groups: List<String>): List<ChannelNameGroup>

    @Query("$CH_SELECT WHERE c.id IN (:ids) AND IFNULL(p.hidden, 0) = 0")
    suspend fun byIds(ids: List<Long>): List<ChannelRow>

    // Two queries, not "(:group IS NULL OR …)": with it the database cannot use its index and reads the whole list each time.
    suspend fun inGroup(pid: Long, group: String?): List<ChannelRow> = if (group == null) allOf(pid) else ofGroup(pid, group)

    @Query("$CH_SELECT WHERE c.playlistId = :pid ORDER BY c.number")
    suspend fun allOf(pid: Long): List<ChannelRow>

    @Query("$CH_SELECT WHERE c.playlistId = :pid AND c.groupName = :group ORDER BY c.number")
    suspend fun ofGroup(pid: Long, group: String): List<ChannelRow>

    @Query("$CH_SELECT WHERE c.playlistId = :pid AND p.favorite = 1 ORDER BY p.favOrder, c.number")
    suspend fun favorites(pid: Long): List<ChannelRow>

    @Query("$CH_SELECT WHERE p.favorite = 1 ORDER BY p.favOrder, c.number")
    suspend fun favoritesAll(): List<ChannelRow>

    @Query("$CH_SELECT WHERE c.id = :id")
    suspend fun get(id: Long): ChannelRow?

    @Query("$CH_SELECT WHERE c.playlistId = :pid AND c.uid = :uid LIMIT 1")
    suspend fun byUid(pid: Long, uid: String): ChannelRow?

    @Query("$CH_SELECT WHERE c.playlistId > 0 AND c.nameNorm LIKE '%' || :q || '%' AND IFNULL(p.hidden, 0) = 0 ORDER BY LENGTH(c.nameNorm), c.number LIMIT :limit")
    suspend fun search(q: String, limit: Int): List<ChannelRow>

    /** Channels whose name holds a date such as "(2026-10-30 17:28:00)": pay-per-view event channels. */
    @Query("$CH_SELECT WHERE c.playlistId = :pid AND c.name GLOB '*20[0-9][0-9]-[0-1][0-9]-[0-3][0-9]*' ORDER BY c.number")
    suspend fun withDates(pid: Long): List<ChannelRow>

    @Query("SELECT groupName, COUNT(*) AS count, MIN(number) AS firstNumber FROM channels WHERE playlistId = :pid GROUP BY groupName ORDER BY firstNumber")
    suspend fun groups(pid: Long): List<GroupCount>

    @Query("SELECT COUNT(*) FROM channels WHERE playlistId = :pid")
    suspend fun count(pid: Long): Int

    @Query("SELECT COUNT(*) FROM channels WHERE playlistId > 0")
    fun observeTotal(): Flow<Int>

    @Insert
    suspend fun insertAll(items: List<ChannelEntity>)

    @Query("DELETE FROM channels WHERE playlistId = :pid")
    suspend fun deleteFor(pid: Long)

    /**
     * A list being loaded is written aside, under its id made negative ([PlaylistRepository]): this hands its channels
     * to the list, once complete. The searches over every list leave the negative ones out.
     */
    @Query("UPDATE channels SET playlistId = :pid WHERE playlistId = :staged")
    suspend fun adopt(staged: Long, pid: Long)

    /** The rows by pages, to compare a reload with them (RowDiff). "+": read by id, no sort. */
    @Query("SELECT * FROM channels WHERE +playlistId = :pid AND id > :after ORDER BY id LIMIT :limit")
    suspend fun page(pid: Long, after: Long, limit: Int): List<ChannelEntity>

    @Query("DELETE FROM channels WHERE id IN (:ids)")
    suspend fun deleteIds(ids: List<Long>)

    @Update(entity = ChannelEntity::class)
    suspend fun renumber(rows: List<com.lumentv.data.repo.RowNumber>)

    /** What the guide's import needs of each channel, and nothing else. */
    @Query("SELECT c.name AS name, c.groupName AS groupName, c.epgId AS epgId, c.catchupDays AS catchupDays, p.epgOverride AS epgOverride FROM channels c LEFT JOIN prefs p ON p.playlistId = c.playlistId AND p.kind = 'ch' AND p.uid = c.uid WHERE c.playlistId = :pid ORDER BY c.number")
    suspend fun forGuide(pid: Long): List<GuideChannel>
}

/** One film or series for the search index (VodLite of :shared, which Room cannot read from another module on iOS). */
data class VodIndexRow(val id: Long, val uid: String, val name: String, val category: String, val year: String?, val rating: String?) {
    fun lite() = com.lumentv.data.discover.VodLite(id, uid, name, category, year, rating)
}

/** [com.lumentv.core.Featured.foreignTags], for the database: platform tags ("NF - ") are not languages. */
private const val OTHER_LANGUAGES = "'DE', 'NL', 'GR', 'SC', 'SE', 'NO', 'DK', 'FI', 'IS', 'AL', 'IR', 'AR', 'ES', 'IT', 'PT', 'BR', 'TR', 'PL', 'RU', 'IN', 'RO', 'HU', 'CZ', 'SK', 'BG', 'HR', 'RS', 'SI', 'UA', 'IL', 'KR', 'JP', 'CN', 'TH', 'VN', 'PH', 'ID', 'MY', 'PK', 'BD', 'AF', 'KU', 'LA', 'MX', 'EX', 'BS', 'MK', 'LT', 'LV', 'EE', 'GE', 'AM', 'AZ', 'KZ', 'UZ', 'TW', 'HK'"

@Dao
interface VodDao {
    /** The index's titles, a page at a time after the row [after] ("+": by id, no sort): not the copies written for another language ("DE - …"), which it leaves out anyway. */
    @Query("SELECT id, uid, name, category, year, rating FROM movies WHERE +playlistId = :pid AND id > :after AND NOT ((name GLOB '[A-Z][A-Z] - *' OR name GLOB '[A-Z][A-Z]|*' OR name GLOB '[A-Z][A-Z] |*' OR name GLOB '[A-Z][A-Z]-[A-Z]* - *') AND substr(name, 1, 2) IN ($OTHER_LANGUAGES)) ORDER BY id LIMIT :limit")
    suspend fun movieIndex(pid: Long, after: Long, limit: Int): List<VodIndexRow>

    @Query("SELECT id, uid, name, category, year, rating FROM series WHERE +playlistId = :pid AND id > :after AND NOT ((name GLOB '[A-Z][A-Z] - *' OR name GLOB '[A-Z][A-Z]|*' OR name GLOB '[A-Z][A-Z] |*' OR name GLOB '[A-Z][A-Z]-[A-Z]* - *') AND substr(name, 1, 2) IN ($OTHER_LANGUAGES)) ORDER BY id LIMIT :limit")
    suspend fun seriesIndex(pid: Long, after: Long, limit: Int): List<VodIndexRow>

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.id IN (:ids)""")
    suspend fun moviesByIds(ids: List<Long>): List<MovieRow>

    @Query("""SELECT s.*, p.favorite AS favorite FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.id IN (:ids)""")
    suspend fun seriesByIds(ids: List<Long>): List<SeriesRow>

    @Query("SELECT COUNT(*) FROM series WHERE playlistId = :pid AND tmdb IS NOT NULL")
    suspend fun seriesWithTmdb(pid: Long): Int

    @Query("SELECT category, COUNT(*) AS count, MIN(number) AS firstNumber FROM movies WHERE playlistId = :pid GROUP BY category ORDER BY firstNumber")
    suspend fun movieCategories(pid: Long): List<CategoryCount>

    // Two queries: see ChannelDao.inGroup (ten rows of the home read 218 000 films each, a core of the TV busy for seconds).
    suspend fun movies(pid: Long, category: String?): List<MovieRow> = if (category == null) allMovies(pid) else moviesIn(pid, category)

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.playlistId = :pid ORDER BY m.number""")
    suspend fun allMovies(pid: Long): List<MovieRow>

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.playlistId = :pid AND m.category = :category ORDER BY m.number""")
    suspend fun moviesIn(pid: Long, category: String): List<MovieRow>

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.id IN (SELECT id FROM movies WHERE playlistId = :pid ORDER BY addedAt DESC, number DESC LIMIT :limit) ORDER BY m.addedAt DESC, m.number DESC""")
    suspend fun recentMovies(pid: Long, limit: Int): List<MovieRow>

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE p.favorite = 1 ORDER BY p.favOrder""")
    suspend fun favoriteMovies(): List<MovieRow>

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.id = :id""")
    suspend fun movie(id: Long): MovieRow?

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.playlistId = :pid AND m.uid = :uid LIMIT 1""")
    suspend fun movieByUid(pid: Long, uid: String): MovieRow?

    @Query("""SELECT m.*, NULL AS favorite FROM movies m WHERE m.playlistId > 0 AND m.nameNorm LIKE '%' || :q || '%' ORDER BY LENGTH(m.nameNorm) LIMIT :limit""")
    suspend fun searchMovies(q: String, limit: Int): List<MovieRow>

    @Query("""SELECT s.*, p.favorite AS favorite FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.id IN (SELECT id FROM series WHERE playlistId = :pid ORDER BY updatedAt DESC, number LIMIT :limit) ORDER BY s.updatedAt DESC, s.number""")
    suspend fun recentSeries(pid: Long, limit: Int): List<SeriesRow>

    @Query("SELECT category, COUNT(*) AS count, MIN(number) AS firstNumber FROM series WHERE playlistId = :pid GROUP BY category ORDER BY firstNumber")
    suspend fun seriesCategories(pid: Long): List<CategoryCount>

    // Two queries: see ChannelDao.inGroup (ten rows of the home read 218 000 films each, a core of the TV busy for seconds).
    suspend fun series(pid: Long, category: String?): List<SeriesRow> = if (category == null) allSeries(pid) else seriesIn(pid, category)

    /** Without the summaries: the grid shows none, and 47 000 of them are most of what these rows weigh. */
    @Query("""SELECT s.id, s.playlistId, s.uid, s.seriesId, s.name, s.nameNorm, s.category, s.cover, NULL AS plot, s.rating, s.year, s.number, s.tmdb, s.updatedAt, s.backdrop, p.favorite AS favorite
        FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.playlistId = :pid ORDER BY s.number""")
    suspend fun allSeries(pid: Long): List<SeriesRow>

    @Query("""SELECT s.*, p.favorite AS favorite FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.playlistId = :pid AND s.category = :category ORDER BY s.number""")
    suspend fun seriesIn(pid: Long, category: String): List<SeriesRow>

    @Query("""SELECT s.*, p.favorite AS favorite FROM series s JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE p.favorite = 1 ORDER BY p.favOrder""")
    suspend fun favoriteSeries(): List<SeriesRow>

    @Query("""SELECT s.*, p.favorite AS favorite FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.playlistId = :pid AND s.uid = :uid LIMIT 1""")
    suspend fun seriesByUid(pid: Long, uid: String): SeriesRow?

    @Query("""SELECT s.*, NULL AS favorite FROM series s WHERE s.playlistId > 0 AND s.nameNorm LIKE '%' || :q || '%' ORDER BY LENGTH(s.nameNorm) LIMIT :limit""")
    suspend fun searchSeries(q: String, limit: Int): List<SeriesRow>

    /** Titles of one playlist containing [q], for the copies of a title: the search's 80, all playlists together, missed some of "Elle". */
    @Query("""SELECT s.*, p.favorite AS favorite FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.playlistId = :pid AND s.nameNorm LIKE '%' || :q || '%' ORDER BY LENGTH(s.nameNorm) LIMIT :limit""")
    suspend fun seriesNamed(pid: Long, q: String, limit: Int): List<SeriesRow>

    @Query("""SELECT m.*, p.favorite AS favorite FROM movies m LEFT JOIN prefs p ON p.playlistId = m.playlistId AND p.kind = 'mv' AND p.uid = m.uid
        WHERE m.playlistId = :pid AND m.nameNorm LIKE '%' || :q || '%' ORDER BY LENGTH(m.nameNorm) LIMIT :limit""")
    suspend fun moviesNamed(pid: Long, q: String, limit: Int): List<MovieRow>

    /** The copies of a series under any title: "NF - Russian Doll" and "FR - Poupée russe" have one TMDB id. */
    @Query("""SELECT s.*, p.favorite AS favorite FROM series s LEFT JOIN prefs p ON p.playlistId = s.playlistId AND p.kind = 'se' AND p.uid = s.uid
        WHERE s.playlistId = :pid AND s.tmdb = :tmdb LIMIT :limit""")
    suspend fun seriesByTmdb(pid: Long, tmdb: String, limit: Int): List<SeriesRow>

    @Query("SELECT * FROM episodes WHERE playlistId = :pid AND seriesUid = :seriesUid ORDER BY season, episode, id")
    suspend fun episodes(pid: Long, seriesUid: String): List<EpisodeEntity>

    /** The last episode of a series: its numbers only (no title, summary or picture read). */
    @Query("SELECT season, episode FROM episodes WHERE playlistId = :pid AND seriesUid = :seriesUid ORDER BY season DESC, episode DESC LIMIT 1")
    suspend fun lastEpisode(pid: Long, seriesUid: String): EpisodeNumber?

    /** The seasons of the episodes after S[season]E[episode], one number per episode. */
    @Query("SELECT season FROM episodes WHERE playlistId = :pid AND seriesUid = :seriesUid AND (season > :season OR (season = :season AND episode > :episode))")
    suspend fun seasonsAfter(pid: Long, seriesUid: String, season: Int, episode: Int): List<Int>

    @Query("SELECT * FROM episodes WHERE playlistId > 0 AND nameNorm LIKE '%' || :q || '%' ORDER BY LENGTH(nameNorm) LIMIT :limit")
    suspend fun searchEpisodes(q: String, limit: Int): List<EpisodeEntity>

    @Query("SELECT COUNT(*) FROM movies WHERE playlistId > 0")
    fun observeMovieTotal(): Flow<Int>

    @Query("SELECT COUNT(*) FROM series WHERE playlistId > 0")
    fun observeSeriesTotal(): Flow<Int>

    @Insert suspend fun insertMovies(items: List<MovieEntity>)
    @Insert suspend fun insertSeries(items: List<SeriesEntity>)
    @Insert suspend fun insertEpisodes(items: List<EpisodeEntity>)

    @Query("DELETE FROM movies WHERE playlistId = :pid") suspend fun deleteMovies(pid: Long)
    @Query("DELETE FROM series WHERE playlistId = :pid") suspend fun deleteSeries(pid: Long)
    @Query("DELETE FROM episodes WHERE playlistId = :pid") suspend fun deleteEpisodes(pid: Long)
    @Query("SELECT * FROM movies WHERE +playlistId = :pid AND id > :after ORDER BY id LIMIT :limit") suspend fun moviePage(pid: Long, after: Long, limit: Int): List<MovieEntity>
    @Query("SELECT * FROM series WHERE +playlistId = :pid AND id > :after ORDER BY id LIMIT :limit") suspend fun seriesPage(pid: Long, after: Long, limit: Int): List<SeriesEntity>
    @Query("DELETE FROM movies WHERE id IN (:ids)") suspend fun deleteMovieIds(ids: List<Long>)
    @Query("DELETE FROM series WHERE id IN (:ids)") suspend fun deleteSeriesIds(ids: List<Long>)
    /** The episodes kept of series that changed: read again when the series is opened. */
    @Query("DELETE FROM episodes WHERE playlistId = :pid AND seriesUid IN (SELECT uid FROM series WHERE id IN (:ids))") suspend fun deleteEpisodesOfIds(pid: Long, ids: List<Long>)
    @Update(entity = MovieEntity::class) suspend fun renumberMovies(rows: List<com.lumentv.data.repo.RowNumber>)
    @Update(entity = SeriesEntity::class) suspend fun renumberSeries(rows: List<com.lumentv.data.repo.RowNumber>)

    /** See ChannelDao.adopt. */
    @Query("UPDATE movies SET playlistId = :pid WHERE playlistId = :staged") suspend fun adoptMovies(staged: Long, pid: Long)
    @Query("UPDATE series SET playlistId = :pid WHERE playlistId = :staged") suspend fun adoptSeries(staged: Long, pid: Long)
    @Query("UPDATE episodes SET playlistId = :pid WHERE playlistId = :staged") suspend fun adoptEpisodes(staged: Long, pid: Long)
    @Query("DELETE FROM episodes WHERE playlistId = :pid AND seriesUid = :seriesUid")
    suspend fun deleteEpisodesOf(pid: Long, seriesUid: String)
}

data class CategoryCount(val category: String, val count: Int, val firstNumber: Int)

@Dao
interface PrefDao {
    @Query("SELECT * FROM prefs WHERE playlistId = :pid AND kind = :kind AND uid = :uid")
    suspend fun get(pid: Long, kind: String, uid: String): PrefEntity?

    @Query("SELECT * FROM prefs WHERE playlistId = :pid AND kind = :kind")
    suspend fun allOf(pid: Long, kind: String): List<PrefEntity>

    @Query("SELECT * FROM prefs")
    suspend fun everything(): List<PrefEntity>

    @Query("SELECT IFNULL(MAX(favOrder), 0) FROM prefs WHERE favorite = 1")
    suspend fun maxFavOrder(): Long

    @Upsert
    suspend fun upsert(p: PrefEntity)

    @Upsert
    suspend fun upsertAll(p: List<PrefEntity>)

    @Query("DELETE FROM prefs WHERE playlistId = :pid")
    suspend fun deleteFor(pid: Long)
}

@Dao
interface EpgDao {
    @Query("SELECT * FROM programs WHERE playlistId = :pid AND epgKey = :key AND stop > :from AND start < :to ORDER BY start")
    suspend fun programs(pid: Long, key: String, from: Long, to: Long): List<ProgramEntity>

    @Query("SELECT * FROM programs WHERE playlistId = :pid AND epgKey IN (:keys) AND stop > :from AND start < :to ORDER BY epgKey, start")
    suspend fun programsFor(pid: Long, keys: List<String>, from: Long, to: Long): List<ProgramEntity>

    @Query("SELECT * FROM programs WHERE titleNorm LIKE '%' || :q || '%' AND stop > :now ORDER BY start LIMIT :limit")
    suspend fun search(q: String, now: Long, limit: Int): List<ProgramEntity>

    @androidx.room.RawQuery
    suspend fun raw(query: androidx.room.RoomRawQuery): List<ProgramEntity>

    @Query("SELECT COUNT(*) FROM programs WHERE playlistId = :pid")
    suspend fun count(pid: Long): Int

    @Query("SELECT COUNT(*) FROM programs")
    fun observeTotal(): Flow<Int>

    @Insert suspend fun insertPrograms(items: List<ProgramEntity>)
    @Insert suspend fun insertChannels(items: List<EpgChannelEntity>)

    @Query("SELECT * FROM epg_channels WHERE playlistId = :pid")
    suspend fun channels(pid: Long): List<EpgChannelEntity>

    @Query("DELETE FROM programs WHERE playlistId = :pid") suspend fun deletePrograms(pid: Long)
    /** A new guide is written after the old one, deleted once the new one is complete (see EpgRepository.Staging). */
    @Query("SELECT IFNULL(MAX(id), 0) FROM programs") suspend fun lastProgramId(): Long
    @Query("DELETE FROM programs WHERE playlistId = :pid AND id <= :last") suspend fun deleteProgramsUpTo(pid: Long, last: Long)
    @Query("DELETE FROM programs WHERE playlistId = :pid AND id > :last") suspend fun deleteProgramsAfter(pid: Long, last: Long)
    /** The programmes there are, by pages, to compare a new guide with them ("+": read by id). */
    @Query("SELECT id, epgKey, start, stop, title, description FROM programs WHERE +playlistId = :pid AND id > :after ORDER BY id LIMIT :limit")
    suspend fun programPage(pid: Long, after: Long, limit: Int): List<ProgramLite>
    @Query("DELETE FROM programs WHERE id IN (:ids)") suspend fun deleteProgramIds(ids: List<Long>)
    @Query("DELETE FROM epg_channels WHERE playlistId = :pid") suspend fun deleteChannels(pid: Long)
    @Query("DELETE FROM programs WHERE stop < :before") suspend fun deleteOlderThan(before: Long)
    @Query("DELETE FROM programs") suspend fun clearPrograms()
    @Query("DELETE FROM epg_channels") suspend fun clearChannels()
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history ORDER BY watchedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<HistoryEntity>>

    @Query("SELECT * FROM history WHERE kind = :kind ORDER BY watchedAt DESC LIMIT :limit")
    suspend fun recentOf(kind: String, limit: Int): List<HistoryEntity>

    @Query("SELECT * FROM history WHERE key = :key")
    suspend fun get(key: String): HistoryEntity?

    @Upsert
    suspend fun upsert(h: HistoryEntity)

    @Query("DELETE FROM history WHERE key = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM history")
    suspend fun clear()

    @Query("SELECT * FROM history")
    suspend fun everything(): List<HistoryEntity>

    @Query("SELECT COUNT(*) || ':' || IFNULL(MAX(watchedAt), 0) || ':' || IFNULL(SUM(positionMs), 0) FROM history")
    fun observeFingerprint(): Flow<String>

    @Query("DELETE FROM history WHERE playlistId = :pid")
    suspend fun deleteFor(pid: Long)

    /** The episodes watched of a series, in all its copies ([seriesUids]). */
    @Query("SELECT * FROM history WHERE playlistId = :pid AND kind = 'ep' AND parentUid IN (:seriesUids)")
    suspend fun episodesOf(pid: Long, seriesUids: List<String>): List<HistoryEntity>

    @Query("SELECT * FROM history WHERE `key` IN (:keys)")
    suspend fun getAll(keys: List<String>): List<HistoryEntity>

    @Query("SELECT * FROM series_seen WHERE `key` = :key")
    suspend fun seen(key: String): SeriesSeenEntity?

    @Upsert
    suspend fun saveSeen(s: SeriesSeenEntity)

    @Query("DELETE FROM series_seen")
    suspend fun clearSeen()
}

@Dao
interface TransferDao {
    @Query("SELECT * FROM transfers ORDER BY CASE status WHEN 'running' THEN 0 WHEN 'scheduled' THEN 1 ELSE 2 END, startAt DESC")
    fun observeAll(): Flow<List<TransferEntity>>

    @Query("SELECT * FROM transfers WHERE id = :id")
    suspend fun get(id: Long): TransferEntity?

    @Query("SELECT * FROM transfers WHERE status IN ('scheduled', 'running')")
    suspend fun pending(): List<TransferEntity>

    @Query("SELECT * FROM transfers WHERE kind = 'dl' AND status = 'done' AND playlistId = :pid AND refUid = :uid LIMIT 1")
    suspend fun downloaded(pid: Long, uid: String): TransferEntity?

    @Insert suspend fun insert(t: TransferEntity): Long
    @Update suspend fun update(t: TransferEntity)

    @Query("UPDATE transfers SET bytes = :bytes, totalBytes = :total WHERE id = :id")
    suspend fun progress(id: Long, bytes: Long, total: Long)

    @Query("DELETE FROM transfers WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface ReminderDao {
    @Query("SELECT * FROM reminders WHERE stop > :now ORDER BY start")
    suspend fun upcoming(now: Long): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE id = :id")
    suspend fun get(id: Long): ReminderEntity?

    @Query("SELECT * FROM reminders WHERE playlistId = :pid AND channelUid = :uid AND start = :start LIMIT 1")
    suspend fun find(pid: Long, uid: String, start: Long): ReminderEntity?

    @Insert suspend fun insert(r: ReminderEntity): Long

    @Query("DELETE FROM reminders WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM reminders WHERE stop < :before")
    suspend fun prune(before: Long)
}

@Dao
interface RatingDao {
    @Query("SELECT * FROM ratings ORDER BY ratedAt DESC")
    fun observeAll(): Flow<List<RatingEntity>>

    @Query("SELECT * FROM ratings")
    suspend fun all(): List<RatingEntity>

    @Upsert
    suspend fun upsert(r: RatingEntity)

    @Query("DELETE FROM ratings WHERE key = :key")
    suspend fun delete(key: String)

    @Query("SELECT * FROM tmdb_links WHERE key = :key")
    suspend fun link(key: String): TmdbLinkEntity?

    @Upsert
    suspend fun saveLink(l: TmdbLinkEntity)
}

@Dao
interface TitleDao {
    /** A page of the titles, after the row [after]: 76 000 of them read at once doubled the app's memory at each start. */
    @Query("SELECT * FROM titles WHERE playlistId = :pid AND stamp = :stamp AND seq > :after ORDER BY seq LIMIT :limit")
    suspend fun of(pid: Long, stamp: Long, after: Long, limit: Int): List<TitleEntity>

    @Insert
    suspend fun insert(items: List<TitleEntity>)

    /** After a reload that changed a few titles: the others stay, under the list's new date. */
    @Query("UPDATE titles SET stamp = :stamp WHERE playlistId = :pid")
    suspend fun restamp(pid: Long, stamp: Long)

    @Query("DELETE FROM titles WHERE playlistId = :pid AND series = :series AND vodId IN (:ids)")
    suspend fun deleteIds(pid: Long, series: Boolean, ids: List<Long>)

    @Query("DELETE FROM titles WHERE playlistId = :pid")
    suspend fun deleteFor(pid: Long)
}
