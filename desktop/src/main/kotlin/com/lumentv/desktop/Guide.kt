package com.lumentv.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.lumentv.core.Featured
import com.lumentv.core.normalize
import com.lumentv.data.sports.FrenchTvGuide
import com.lumentv.ui.kit.KitMenu
import com.lumentv.ui.kit.KitOption
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val HALF_HOUR = 30 * 60_000L
private const val DAY = 86_400_000L
private const val ALL_CHANNELS = "\u0000all"
private const val MY_CHANNELS = "\u0000favs"
/** The channels' column. */
private const val CHANNEL_COL = 210

private val hour = SimpleDateFormat("HH:mm", Locale.FRANCE)
private val longDay = SimpleDateFormat("EEEE d MMMM", Locale.FRANCE)
private fun dayOf(t: Long, now: Long): String = when (longDay.format(Date(t))) {
    longDay.format(Date(now)) -> "Aujourd'hui"
    longDay.format(Date(now + DAY)) -> "Demain"
    longDay.format(Date(now - DAY)) -> "Hier"
    else -> longDay.format(Date(t)).replaceFirstChar { it.uppercase() }
}

/**
 * The TV guide as on the TV and the phone: the channels of a group, their programmes side by side on the hours. A
 * channel plays at a click; a programme shows its card (live, from the start, catch-up).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GuideScreen(state: AppState) {
    val c = state.shownCatalog ?: return
    val par = state.parental
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(30_000); value = System.currentTimeMillis() } }
    val groups = remember(c) { FrenchTvGuide.groupsWithGuide(Featured.frenchFirst(c.channels.map { it.group }.distinct()) { it }) }
    // Only the French channels have programmes (Library.guide).
    val french = remember(c) { FrenchTvGuide.withGuide(c.channels, { it.name }, { it.group }) }
    var group by rememberSaveable(state.activeKey) { mutableStateOf(Featured.startGroup(groups, { it }) { !par.isLocked(it) } ?: ALL_CHANNELS) }
    var filter by rememberSaveable { mutableStateOf("") }
    var windowStart by rememberSaveable { mutableStateOf(now - now % HALF_HOUR) }
    var details by remember { mutableStateOf<Pair<Ch, Prog>?>(null) }
    val favorites = remember(state.doc.favorites, state.activeKey) { state.favorites(Kind.CHANNEL).map { it.uid } }
    // A locked group stays out until its PIN is given, in "Chaînes françaises" and the favourites too.
    val channels = remember(c, group, filter, favorites, par.isOpen(group)) {
        val base = when (group) {
            ALL_CHANNELS -> french
            MY_CHANNELS -> c.channels.associateBy { it.uid }.let { m -> favorites.mapNotNull { m[it] } }
            else -> c.channels.filter { it.group == group }
        }
        val f = normalize(filter)
        base.filter { par.isOpen(it.group) && !FrenchTvGuide.separator(it.name) && (f.isEmpty() || it.norm.contains(f)) }
    }
    val list = rememberLazyListState()
    val days = state.setting("epg_days", "3").toIntOrNull() ?: 3
    fun label(g: String) = when (g) { ALL_CHANNELS -> "Chaînes françaises"; MY_CHANNELS -> "★ Favoris"; else -> g }
    fun at(day: Long, h: Int, m: Int): Long = Calendar.getInstance().run {
        timeInMillis = day; set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0); timeInMillis
    }
    fun move(to: Long) { windowStart = to.coerceIn(now - 7 * DAY, now + days * DAY) }

    Column(Modifier.fillMaxSize()) {
        Text("Guide TV", style = MaterialTheme.typography.titleLarge, color = Pal.text, modifier = Modifier.padding(bottom = 10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 10.dp)) {
            MenuPill("${label(group)}  ▾", (listOf(ALL_CHANNELS, MY_CHANNELS) + groups).map { g ->
                (label(g) + if (par.isLocked(g)) "  🔒" else "") to { if (g == ALL_CHANNELS || g == MY_CHANNELS) group = g else par.guard(g) { group = g } }
            })
            MenuPill("${dayOf(windowStart, now)}  ▾", (0..days).map { d -> dayOf(now + d * DAY, now) to { move(if (d == 0) now - now % HALF_HOUR else at(now + d * DAY, 20, 30)) } })
            Pill("◀  1 h", { move(windowStart - 2 * HALF_HOUR) })
            Pill("Maintenant", { move(now - now % HALF_HOUR) }, primary = true)
            Pill("1 h  ▶", { move(windowStart + 2 * HALF_HOUR) })
            Pill("Ce soir", { move(at(now, 20, 30)) })
        }
        Filter(filter, "Rechercher une chaîne") { filter = it }
        when {
            channels.isEmpty() -> Text(if (group == MY_CHANNELS && filter.isBlank()) "Aucune chaîne en favori : ajoutez-en dans Direct." else "Aucune chaîne.",
                color = Pal.dim, modifier = Modifier.padding(16.dp))
            else -> {
                if (state.guide.isEmpty()) Text("Guide TV en cours de chargement…", color = Pal.dim, modifier = Modifier.padding(bottom = 8.dp))
                GuideGrid(channels, state.guide, windowStart, now, list, onChannel = { state.playChannel(it) }) { ch, pr -> details = ch to pr }
            }
        }
    }

    details?.let { (ch, pr) ->
        val live = now in pr.start until pr.stop
        val back = state.canCatchup(ch) && pr.start <= now && pr.start >= now - ch.catchupDays.coerceAtMost(7) * DAY
        KitMenu(pr.title, listOfNotNull(
            if (live) KitOption("▶  Regarder en direct") { state.playChannel(ch) } else null,
            if (back) KitOption(if (live) "↺  Regarder depuis le début" else "↺  Revoir") { state.playCatchup(ch, pr) } else null,
        ), { details = null }, "${ch.name} · ${dayOf(pr.start, now)}, ${hour.format(Date(pr.start))} – ${hour.format(Date(pr.stop))}\n\n${pr.description?.takeIf { it.isNotBlank() } ?: "Pas de description."}")
    }
}

/** The hours and the rows: 2 to 4 hours wide, by the room there is. */
@Composable
internal fun GuideGrid(channels: List<Ch>, guide: Map<String, List<Prog>>, windowStart: Long, now: Long, list: LazyListState,
                       onChannel: (Ch) -> Unit, onProgram: (Ch, Prog) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val room = maxWidth.value - CHANNEL_COL - 6
    val minutes = when { room < 700 -> 120; room < 1100 -> 180; else -> 240 }
    val perMin = room / minutes
    val windowEnd = windowStart + minutes * 60_000L
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
            Spacer(Modifier.width((CHANNEL_COL + 6).dp))
            Box(Modifier.width((minutes * perMin).dp).height(20.dp)) {
                for (i in 0 until minutes / 30) Text(hour.format(Date(windowStart + i * HALF_HOUR)), color = Pal.dim, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.offset(x = (i * 30 * perMin).dp))
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(channels, key = { it.uid }) { ch ->
                    val shown = remember(guide, ch.uid, windowStart, windowEnd) { guide[ch.uid].orEmpty().filter { it.stop > windowStart && it.start < windowEnd } }
                    Row(Modifier.fillMaxWidth().height(56.dp)) {
                        Row(Modifier.width(CHANNEL_COL.dp).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(Pal.panel).clickable { onChannel(ch) }.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ChannelLogo(ch, 38.dp)
                            Text(ch.name, color = Pal.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(6.dp))
                        if (shown.isEmpty()) Box(Modifier.width((minutes * perMin).dp).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(Pal.panel), contentAlignment = Alignment.CenterStart) {
                            Text("Aucune information", color = Pal.dim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 10.dp))
                        }
                        // Some guides list a programme twice, a few minutes apart: each starts where the one before it stops.
                        var cursor = windowStart
                        shown.forEach { pr ->
                            val from = maxOf(pr.start, cursor); val to = minOf(pr.stop, windowEnd)
                            if (to - from < 60_000L) return@forEach
                            if (from > cursor) Spacer(Modifier.width(((from - cursor) / 60_000f * perMin).dp))
                            GuideCell(pr, (to - from) / 60_000f * perMin, now, ch.catchupDays > 0) { onProgram(ch, pr) }
                            cursor = to
                        }
                    }
                }
            }
            if (now in windowStart until windowEnd) Box(Modifier.offset(x = (CHANNEL_COL + 6 + (now - windowStart) / 60_000f * perMin).dp).width(2.dp).fillMaxHeight().background(Pal.accent.copy(alpha = 0.7f)))
        }
    }
}

@Composable
private fun GuideCell(pr: Prog, width: Float, now: Long, catchup: Boolean, onClick: () -> Unit) {
    val live = now in pr.start until pr.stop
    val past = pr.stop <= now
    Box(Modifier.width(width.dp).fillMaxHeight().padding(end = 2.dp).clip(RoundedCornerShape(8.dp)).background(if (live) Pal.panelHigh else Pal.panel).clickable(onClick = onClick)) {
        if (width >= 34) Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Text(pr.title, color = if (past && !catchup) Pal.dim else Pal.text, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (live) FontWeight.SemiBold else FontWeight.Normal)
            Text(hour.format(Date(pr.start)) + (if (width > 110) " – " + hour.format(Date(pr.stop)) else "") + if (past && catchup) "  ↺" else "", color = Pal.dim, maxLines = 1,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
