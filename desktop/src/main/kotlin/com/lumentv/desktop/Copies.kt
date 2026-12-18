package com.lumentv.desktop

import com.lumentv.core.Resume
import com.lumentv.sync.ProfileMerge
import com.lumentv.sync.SyncHistory

// ---- One title, whatever its copy (4K, French, English…) -----------------------------------------------------
// What is watched, where it was left and its rating belong to the title, as on the TV and the phones: a copy
// switched to keeps them. An episode of another copy counts for the one of the same season and number.

/** The uids of every copy of a film (itself included). */
fun AppState.movieCopies(m: Mv): List<String> = (catalog?.let { vod.versions(it, m).map { v -> v.uid } }.orEmpty() + m.uid).distinct()

/** The uids of every copy of a series (itself included). */
fun AppState.seriesCopies(s: Se): List<String> = (catalog?.let { vod.versions(it, s).map { v -> v.uid } }.orEmpty() + s.uid).distinct()

/** Where a film was left, in whichever copy it was watched last. */
fun AppState.movieProgress(copies: List<String>): SyncHistory? = copies.mapNotNull { progress(Kind.MOVIE, it) }.maxByOrNull { it.watchedAt }

/** A series' progress by episode of the copy shown ([eps]), from the lines of all its [copies]; the last watched wins. */
fun AppState.episodeProgress(copies: Collection<String>, eps: List<Ep>): Map<String, SyncHistory> {
    val k = activeKeyOrFirst ?: return emptyMap()
    val set = copies.toHashSet()
    val own = eps.mapTo(HashSet()) { it.uid }
    val bySe = eps.associateBy { it.season to it.episode }
    val out = HashMap<String, SyncHistory>()
    for (h in doc.history.values) {
        if (h.playlist != k || h.deleted || h.kind != Kind.EPISODE || h.parentUid !in set) continue
        val uid = if (h.uid in own) h.uid else Resume.seasonEpisode(h.subtitle)?.let { bySe[it]?.uid } ?: continue
        val cur = out[uid]
        if (cur == null || h.watchedAt > cur.watchedAt) out[uid] = h
    }
    return out
}

/** Seen to the end (the TV's rule). */
fun done(h: SyncHistory?): Boolean = h != null && Resume.watched(h.positionMs, h.durationMs)

/** "Non vu": the lines of these episodes in the other copies go too, or they would still mark them. */
fun AppState.forgetEpisodeCopies(copies: Collection<String>, eps: List<Ep>) {
    val k = activeKeyOrFirst ?: return
    val set = copies.toHashSet()
    val numbers = eps.mapTo(HashSet()) { it.season to it.episode }
    val now = System.currentTimeMillis()
    val gone = doc.history.filter { (_, h) ->
        h.playlist == k && !h.deleted && h.kind == Kind.EPISODE && h.parentUid in set && Resume.seasonEpisode(h.subtitle) in numbers
    }.mapValues { (_, h) -> h.copy(deleted = true, at = now) }
    if (gone.isNotEmpty()) updateDoc { it.copy(history = it.history + gone) }
}

/** A title's rating, whichever copy was rated. */
fun AppState.ratingOf(kind: String, copies: List<String>): Int = copies.map { rating(kind, it) }.firstOrNull { it > 0 } ?: 0

/** Rates the title: the other copies' ratings go, one rating per title. */
fun AppState.rateTitle(kind: String, uid: String, copies: List<String>, stars: Int, title: String, image: String?) {
    val k = activeKeyOrFirst ?: return
    val now = System.currentTimeMillis()
    val others = copies.filter { it != uid }.mapNotNull { u ->
        ProfileMerge.itemKey(k, kind, u).let { key -> doc.ratings[key]?.takeIf { !it.deleted }?.let { key to it.copy(deleted = true, at = now) } }
    }
    if (others.isNotEmpty()) updateDoc { it.copy(ratings = it.ratings + others) }
    rate(kind, uid, stars, title, image)
}
