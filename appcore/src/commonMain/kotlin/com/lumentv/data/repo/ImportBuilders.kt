package com.lumentv.data.repo

import com.lumentv.core.normalize
import com.lumentv.data.db.ChannelEntity
import com.lumentv.data.db.EpisodeEntity
import com.lumentv.data.db.MovieEntity
import com.lumentv.data.db.SeriesEntity
import com.lumentv.data.m3u.EntryKind
import com.lumentv.data.m3u.M3uClassifier
import com.lumentv.data.m3u.M3uParser
import com.lumentv.data.xtream.XLive
import com.lumentv.data.xtream.XMovie
import com.lumentv.data.xtream.XSeries

const val NO_GROUP = "Sans catégorie"

class ImportResult(
    val channels: List<ChannelEntity>,
    val movies: List<MovieEntity>,
    val series: List<SeriesEntity>,
    val episodes: List<EpisodeEntity>,
    val epgUrl: String?,
    val duplicatesSkipped: Int,
)

/** Hands out unique uids: the second "TF1" in a list becomes "m:tf1|#2". */
private class UidSet {
    private val seen = HashMap<String, Int>()
    fun unique(base: String): String {
        val n = (seen[base] ?: 0) + 1
        seen[base] = n
        return if (n == 1) base else "$base#$n"
    }
}

/** Builds database rows from an M3U playlist. Pure: no database, no network, so it is unit tested. */
object M3uImport {
    /** What a list holds besides its rows, which go one by one to the callbacks of [read]. */
    class Summary(val series: List<SeriesEntity>, val epgUrl: String?, val duplicatesSkipped: Int)

    fun build(playlistId: Long, readLine: () -> String?, dedupe: Boolean): ImportResult {
        val channels = ArrayList<ChannelEntity>()
        val movies = ArrayList<MovieEntity>()
        val episodes = ArrayList<EpisodeEntity>()
        val s = read(playlistId, readLine, dedupe, { channels += it }, { movies += it }, { episodes += it })
        return ImportResult(channels, movies, s.series, episodes, s.epgUrl, s.duplicatesSkipped)
    }

    /** Gives each row as soon as it is read: a list of 300 000 titles never sits whole in memory. */
    fun read(playlistId: Long, readLine: () -> String?, dedupe: Boolean, onChannel: (ChannelEntity) -> Unit,
             onMovie: (MovieEntity) -> Unit, onEpisode: (EpisodeEntity) -> Unit): Summary {
        var channelCount = 0
        var movieCount = 0
        val seriesByUid = LinkedHashMap<String, SeriesEntity>()
        val chUids = UidSet()
        val mvUids = UidSet()
        val epUids = UidSet()
        val seenUrls = HashSet<String>()
        var epgUrl: String? = null
        var dupes = 0

        M3uParser.parse(readLine, onHeader = { h -> if (epgUrl == null) epgUrl = h.epgUrl }) { e ->
            if (dedupe && !seenUrls.add(e.url)) { dupes++; return@parse }
            val group = e.group.ifBlank { NO_GROUP }
            val c = M3uClassifier.classify(e)
            val norm = normalize(e.name)
            when (c.kind) {
                EntryKind.LIVE -> onChannel(ChannelEntity(
                    playlistId = playlistId,
                    uid = chUids.unique("m:" + norm + "|" + (e.tvgId?.lowercase() ?: "")),
                    name = e.name, nameNorm = norm, groupName = group, logo = e.logo, url = e.url,
                    epgId = e.tvgId, number = ++channelCount, userAgent = e.userAgent, referer = e.referer,
                    catchupDays = e.catchupDays, catchupSource = e.catchupSource,
                ))
                EntryKind.MOVIE -> onMovie(MovieEntity(
                    playlistId = playlistId, uid = mvUids.unique("m:$norm"),
                    name = e.name, nameNorm = norm, category = group, poster = e.logo, url = e.url,
                    ext = e.url.substringBefore('?').substringAfterLast('.', "").takeIf { it.length in 2..4 },
                    year = Regex("\\((19|20)\\d{2}\\)").find(e.name)?.value?.trim('(', ')'),
                    number = ++movieCount,
                ))
                EntryKind.EPISODE -> {
                    val seriesName = c.seriesName ?: e.name
                    val sUid = "m:" + normalize(seriesName)
                    seriesByUid.getOrPut(sUid) {
                        SeriesEntity(playlistId = playlistId, uid = sUid, name = seriesName, nameNorm = normalize(seriesName),
                            category = group, cover = e.logo, number = seriesByUid.size + 1)
                    }
                    onEpisode(EpisodeEntity(
                        playlistId = playlistId, seriesUid = sUid,
                        uid = epUids.unique("$sUid:s${c.season}e${c.episode}"),
                        title = e.name, nameNorm = norm, season = c.season, episode = c.episode,
                        url = e.url, image = e.logo,
                        ext = e.url.substringBefore('?').substringAfterLast('.', "").takeIf { it.length in 2..4 },
                    ))
                }
            }
        }
        return Summary(seriesByUid.values.toList(), epgUrl, dupes)
    }
}

/** Builds database rows from Xtream Codes lists. */
object XtreamImport {
    fun channels(playlistId: Long, items: List<XLive>, categories: Map<String, String>): List<ChannelEntity> =
        items.mapIndexed { i, x -> channel(playlistId, x, i + 1, categories) }

    fun channel(playlistId: Long, x: XLive, number: Int, categories: Map<String, String>) =
        ChannelEntity(
            playlistId = playlistId, uid = "x:${x.streamId}", name = x.name, nameNorm = normalize(x.name),
            groupName = categories[x.categoryId]?.takeIf { it.isNotBlank() } ?: NO_GROUP,
            logo = x.icon?.takeIf { it.isNotBlank() }, streamId = x.streamId,
            epgId = x.epgId?.takeIf { it.isNotBlank() }, number = number, catchupDays = x.archiveDays,
        )

    fun movies(playlistId: Long, items: List<XMovie>, categories: Map<String, String>): List<MovieEntity> =
        items.mapIndexed { i, x -> movie(playlistId, x, i + 1, categories) }

    fun movie(playlistId: Long, x: XMovie, number: Int, categories: Map<String, String>) =
        MovieEntity(
            playlistId = playlistId, uid = "x:${x.streamId}", name = x.name, nameNorm = normalize(x.name),
            category = categories[x.categoryId]?.takeIf { it.isNotBlank() } ?: NO_GROUP,
            poster = x.icon?.takeIf { it.isNotBlank() }, streamId = x.streamId, ext = x.ext,
            rating = x.rating, year = x.year, addedAt = x.added, number = number,
        )

    fun series(playlistId: Long, items: List<XSeries>, categories: Map<String, String>): List<SeriesEntity> =
        items.mapIndexed { i, x -> oneSeries(playlistId, x, i + 1, categories) }

    fun oneSeries(playlistId: Long, x: XSeries, number: Int, categories: Map<String, String>) =
        SeriesEntity(
            playlistId = playlistId, uid = "x:${x.seriesId}", seriesId = x.seriesId, name = x.name,
            nameNorm = normalize(x.name), category = categories[x.categoryId]?.takeIf { it.isNotBlank() } ?: NO_GROUP,
            cover = x.cover?.takeIf { it.isNotBlank() }, plot = x.plot, rating = x.rating, year = x.year, number = number, tmdb = x.tmdb, updatedAt = x.updated, backdrop = x.backdrop,
        )
}
