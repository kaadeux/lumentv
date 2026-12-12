package com.lumentv.data.sports

import com.lumentv.core.Http
import com.lumentv.core.HttpRequest
import com.lumentv.core.IoDispatcher
import com.lumentv.core.normalize
import com.lumentv.core.nowMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * A competition of the official calendar. [path] is ESPN's (free scoreboard, no key) or, when [sportsDb], a
 * TheSportsDB league id (free key) for what ESPN lacks. [sport] is a [SportsCatalog] id. [tvFr]: usual broadcaster in
 * France, shown when no channel of the playlist announces a game. [badgesFrom]: the same league on TheSportsDB, for the
 * club crests ESPN lacks or gets wrong (it gives Vannes the flag of Vanuatu, Perpignan the one of the USA). [lnr]: the
 * league's own results page (LNR), for the live score and clock TheSportsDB's free key gives late or not at all.
 * [parts]: several ESPN competitions offered as one filter (the national teams: Nations League, qualifiers, friendlies),
 * each game labelled with its own ("Équipes nationales (foot) · Ligue des nations").
 */
data class League(val id: String, val sport: String, val label: String, val path: String, val tvFr: String? = null, val sportsDb: Boolean = false,
                  val badgesFrom: String? = null, val lnr: String? = null, val parts: List<Pair<String, String>> = emptyList())

/** A team of the filter: its name as the games show it, its sport, and whether it is a nation (else a club). */
data class TeamEntry(val name: String, val sport: String, val nation: Boolean)

data class Team(val name: String, val short: String?, val abbr: String?, val logo: String?) {
    /** Names a guide may use for this team, normalised: "Paris Saint-Germain", "PSG", "Le Havre AC" → "le havre", "havre". */
    val aliases: List<String> by lazy {
        val out = LinkedHashSet<String>()
        listOfNotNull(name, short, abbr?.takeIf { it.length >= 3 }).forEach { n ->
            val x = normalize(n)
            out += x
            val stripped = x.split(' ').filter { it !in noise }.joinToString(" ")
            if (stripped.length >= 3) out += stripped
            stripped.split(' ').filter { it.length >= 5 }.maxByOrNull { it.length }?.let { out += it }
            // Short club prefixes dropped: "SU Agen Lot-et-Garonne" → "agen", "ASM Clermont Auvergne" → "clermont".
            x.split(' ').dropWhile { it.length <= 3 }.firstOrNull()?.takeIf { it.length >= 4 && it !in noise }?.let { out += it }
            // City + initials, as guides write it: "Paris Saint-Germain" → "paris sg".
            stripped.split(' ').takeIf { it.size >= 3 }?.let { w -> out += w[0] + " " + w.drop(1).joinToString("") { it.take(1) } }
        }
        // The French names the guides use ("Napoli" → "naples", "Como" → "come", "Bayern Munich" → "bayern munich").
        out.toList().forEach { a -> a.split(' ').forEach { w -> frenchNames[w]?.let { out += it } }; frenchNames[a]?.let { out += it } }
        out.filter { it.length >= 3 }
    }

    companion object {
        /** A national team's French name ("Italy" → "Italie", "Ireland Women" → "Irlande féminines"); null for a club. */
        fun country(name: String): String? {
            val women = name.endsWith(" Women")
            val base = name.removeSuffix(" Women").removeSuffix(" U21").trim()
            val fr = countries[base] ?: return null
            return fr + when { women -> " féminines"; name.endsWith(" U21") -> " Espoirs"; else -> "" }
        }

        private val countries = mapOf(
            "France" to "France", "Italy" to "Italie", "Turkey" to "Turquie", "Türkiye" to "Turquie", "Germany" to "Allemagne", "Spain" to "Espagne",
            "England" to "Angleterre", "Scotland" to "Écosse", "Wales" to "Pays de Galles", "Ireland" to "Irlande", "Northern Ireland" to "Irlande du Nord",
            "Republic of Ireland" to "Irlande", "Belgium" to "Belgique", "Netherlands" to "Pays-Bas", "Portugal" to "Portugal", "Switzerland" to "Suisse",
            "Austria" to "Autriche", "Croatia" to "Croatie", "Serbia" to "Serbie", "Poland" to "Pologne", "Czechia" to "Tchéquie", "Czech Republic" to "Tchéquie",
            "Slovakia" to "Slovaquie", "Slovenia" to "Slovénie", "Hungary" to "Hongrie", "Romania" to "Roumanie", "Bulgaria" to "Bulgarie", "Greece" to "Grèce",
            "Denmark" to "Danemark", "Sweden" to "Suède", "Norway" to "Norvège", "Finland" to "Finlande", "Iceland" to "Islande", "Ukraine" to "Ukraine",
            "Russia" to "Russie", "Georgia" to "Géorgie", "Armenia" to "Arménie", "Azerbaijan" to "Azerbaïdjan", "Albania" to "Albanie",
            "North Macedonia" to "Macédoine du Nord", "Bosnia-Herzegovina" to "Bosnie-Herzégovine", "Bosnia and Herzegovina" to "Bosnie-Herzégovine",
            "Montenegro" to "Monténégro", "Kosovo" to "Kosovo", "Israel" to "Israël", "Cyprus" to "Chypre", "Luxembourg" to "Luxembourg", "Malta" to "Malte",
            "Estonia" to "Estonie", "Latvia" to "Lettonie", "Lithuania" to "Lituanie", "Belarus" to "Biélorussie", "Moldova" to "Moldavie", "Kazakhstan" to "Kazakhstan",
            "Faroe Islands" to "Îles Féroé", "Andorra" to "Andorre", "San Marino" to "Saint-Marin", "Liechtenstein" to "Liechtenstein", "Gibraltar" to "Gibraltar",
            "Brazil" to "Brésil", "Argentina" to "Argentine", "Uruguay" to "Uruguay", "Colombia" to "Colombie", "Chile" to "Chili", "Peru" to "Pérou",
            "Ecuador" to "Équateur", "Paraguay" to "Paraguay", "Venezuela" to "Venezuela", "Bolivia" to "Bolivie", "Mexico" to "Mexique",
            "United States" to "États-Unis", "USA" to "États-Unis", "Canada" to "Canada", "Morocco" to "Maroc", "Algeria" to "Algérie", "Tunisia" to "Tunisie",
            "Senegal" to "Sénégal", "Ivory Coast" to "Côte d'Ivoire", "Côte d'Ivoire" to "Côte d'Ivoire", "Cameroon" to "Cameroun", "Egypt" to "Égypte",
            "Nigeria" to "Nigeria", "Ghana" to "Ghana", "Mali" to "Mali", "South Africa" to "Afrique du Sud", "Japan" to "Japon", "South Korea" to "Corée du Sud",
            "Korea Republic" to "Corée du Sud", "Australia" to "Australie", "New Zealand" to "Nouvelle-Zélande", "Saudi Arabia" to "Arabie saoudite",
            "Qatar" to "Qatar", "Iran" to "Iran", "China" to "Chine", "Fiji" to "Fidji", "Samoa" to "Samoa", "Tonga" to "Tonga", "Namibia" to "Namibie",
        )

        private val noise = setOf("fc", "ac", "as", "sc", "cf", "afc", "ssc", "us", "sco", "ogc", "rc", "stade", "olympique", "club", "de", "du", "la", "le", "les", "real", "sporting")

        /** A club's name in French TV guides, by the (normalised) name or word ESPN uses. */
        private val frenchNames = mapOf(
            "napoli" to "naples", "como" to "come", "milan" to "milan ac", "ac milan" to "milan ac", "internazionale" to "inter milan",
            "inter" to "inter milan", "roma" to "as rome", "lazio" to "lazio rome", "fiorentina" to "fiorentina", "bayern munich" to "bayern munich",
            "bayern" to "bayern munich", "munchen" to "munich", "barcelona" to "barcelone", "sevilla" to "seville", "atletico madrid" to "atletico madrid",
            "athletic club" to "athletic bilbao", "copenhagen" to "copenhague", "kobenhavn" to "copenhague", "brugge" to "bruges", "club brugge" to "club bruges",
            "olympiacos" to "olympiakos", "red star belgrade" to "etoile rouge", "crvena zvezda" to "etoile rouge", "dynamo kyiv" to "dynamo kiev",
            "shakhtar donetsk" to "shakhtar donetsk", "sporting cp" to "sporting portugal", "sporting" to "sporting portugal", "frankfurt" to "francfort",
            "eintracht frankfurt" to "eintracht francfort", "slavia prague" to "slavia prague", "slavia praha" to "slavia prague", "sparta praha" to "sparta prague",
            "bodo glimt" to "bodo glimt", "young boys" to "young boys", "salzburg" to "salzbourg", "red bull salzburg" to "salzbourg", "celtic" to "celtic glasgow",
            "rangers" to "glasgow rangers", "psv" to "psv eindhoven", "feyenoord" to "feyenoord rotterdam", "monchengladbach" to "monchengladbach",
            "genoa" to "genes", "torino" to "turin", "venezia" to "venise", "galatasaray" to "galatasaray", "fenerbahce" to "fenerbahce", "ferencvaros" to "ferencvaros",
            "anderlecht" to "anderlecht", "betis" to "betis seville", "real betis" to "betis seville", "tottenham hotspur" to "tottenham", "wolverhampton" to "wolverhampton",
        )
    }
}

data class Fixture(
    val id: String, val league: League, val start: Long,
    /** "pre" (upcoming) or "in" (live). Finished games are not kept. */
    val state: String, val detail: String,
    val home: Team?, val away: Team?, val name: String,
    val homeScore: String? = null, val awayScore: String? = null,
    /** "Journée 10" when the calendar says it, and the stadium ("Stade Océane, Le Havre"). */
    val round: String? = null, val venue: String? = null,
) {
    /** "⚽ Football · Ligue 1 · Journée 10" */
    val details get() = listOfNotNull(SportsCatalog.byId(league.sport)?.let { "${it.emoji} ${it.label}" }, league.label, round).joinToString(" · ")
    val live get() = state == "in"
    /** Where a live game stands: "67'", "Mi-temps", "QT3 5:21"… or "En cours" when the calendar does not say. */
    val clock get() = detail.ifBlank { "En cours" }
    /** "Habituellement sur Canal+", or null when unknown. */
    val usualBroadcaster get() = league.tvFr?.let { "Habituellement sur $it" }
    /** The channels can be opened during the game and from [OPEN_BEFORE_MS] before kick-off, not earlier. */
    fun channelsOpen(now: Long = nowMillis()) = live || start - now <= OPEN_BEFORE_MS
    /** "Chaînes accessibles dès 20:00 (1 h avant le match)", in the device's time zone. */
    val opensNote get() = Instant.fromEpochMilliseconds(start - OPEN_BEFORE_MS).toLocalDateTime(TimeZone.currentSystemDefault()).let { t ->
        "Chaînes accessibles dès " + t.hour.toString().padStart(2, '0') + ":" + t.minute.toString().padStart(2, '0') + " (1 h avant le match)"
    }
    val label get() = if (home != null && away != null) "${home.short ?: home.name} – ${away.short ?: away.name}" else name

    companion object {
        const val OPEN_BEFORE_MS = 3_600_000L
    }
}

/**
 * Upcoming and live games of the chosen competitions, from ESPN's public scoreboard: a few small requests
 * (about 15 KB per competition and day), kept 5 minutes. Replays never appear: only real games are listed.
 */
class FixtureClient(
    /** TheSportsDB answers "429" when asked too often: give a client that retries a little later (fixtureClient on the JVM). */
    private val http: Http,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = HashMap<String, Pair<Long, List<Fixture>>>()
    /** Guards [cache] and [lnrCache]: the requests run in parallel. */
    private val lock = SynchronizedObject()

    suspend fun fixtures(leagues: Collection<League>, days: Int): List<Fixture> = withContext(IoDispatcher) {
        val now = nowMillis()
        refused = false
        // ESPN days are US days: start one day back so tonight's European games are not missed.
        val dates = (-1..days.coerceIn(1, SportsFunnel.MAX_DAYS)).map { now + it * 86_400_000L }
        // "20261105", the UTC day.
        val compact = dates.map { t ->
            Instant.fromEpochMilliseconds(t).toLocalDateTime(TimeZone.UTC).date.let { d ->
                d.year.toString().padStart(4, '0') + d.monthNumber.toString().padStart(2, '0') + d.dayOfMonth.toString().padStart(2, '0')
            }
        }
        val end = now + (days.coerceIn(1, SportsFunnel.MAX_DAYS) + 1) * 86_400_000L
        val rounds = days / 7 + 2
        coroutineScope {
            val crests = leagues.mapNotNull { l -> l.badgesFrom?.let { id -> id to async { rounds(l, id, rounds) } } }.toMap()
            leagues.flatMap { l ->
                if (l.sportsDb) listOf(async { rounds(l, l.path, rounds).let { list -> if (l.lnr != null) withLnr(list, l.lnr) else list } })
                else if (l.parts.isNotEmpty()) l.parts.flatMap { (path, label) ->
                    // The usual broadcaster (TF1, France 2) is the Bleus's: not for Turkey - Georgia.
                    val part = l.copy(label = "${l.label} · $label", path = path)
                    compact.map { d -> async { day(part, d).map { f -> if (f.home?.name?.startsWith("France") == true || f.away?.name?.startsWith("France") == true) f
                        else f.copy(league = part.copy(tvFr = null)) } } }
                }
                else compact.map { d -> async { day(l, d).let { list -> l.badgesFrom?.let { id -> withCrests(list, crests.getValue(id).await()) } ?: list } } }
            }.awaitAll().flatten()
        }.distinctBy { it.id }.filter { it.state == "in" || (it.state == "pre" && it.start > now - 3 * 3_600_000L && it.start < end) }
            .sortedWith(compareBy({ !it.live }, { it.start }))
    }

    private fun day(l: League, date: String): List<Fixture> =
        cached("${l.path}/$date") { get("https://site.api.espn.com/apis/site/v2/sports/${l.path}/scoreboard?dates=$date")?.let { parse(l, it) } }

    /**
     * The next [count] rounds of a TheSportsDB league: its free key gives at most 3 games per day request (Pro D2 plays
     * 8 on a Friday) but whole rounds, found from the next game's round number.
     */
    private fun rounds(l: League, id: String, count: Int): List<Fixture> = cached("sdb/$id/$count", ttl = 15 * 60_000L) {
        val next = get("https://www.thesportsdb.com/api/v1/json/123/eventsnextleague.php?id=$id")?.let { body ->
            ((json.parseToJsonElement(body) as? JsonObject)?.get("events") as? JsonArray)?.firstOrNull() as? JsonObject
        } ?: return@cached null
        val round = next.s("intRound")?.toIntOrNull() ?: return@cached null
        val season = next.s("strSeason") ?: return@cached null
        (round until round + count).flatMap { r ->
            // The next round is needed; the later ones are a bonus when the free key refuses them.
            get("https://www.thesportsdb.com/api/v1/json/123/eventsround.php?id=$id&r=$r&s=$season")?.let { parseSportsDb(l, it) }
                ?: if (r == round) return@cached null else emptyList()
        }
    }

    /** ESPN's missing or wrong crests (a country's flag for a club) replaced by TheSportsDB's for the same game. */
    private fun withCrests(list: List<Fixture>, other: List<Fixture>): List<Fixture> = list.map { f ->
        fun bad(t: Team?) = t != null && (t.logo == null || "/countries/" in t.logo)
        if (!bad(f.home) && !bad(f.away)) return@map f
        val same = other.firstOrNull { o ->
            kotlin.math.abs(o.start - f.start) < 2 * 3_600_000L && sameClub(f.home, o.home) && sameClub(f.away, o.away)
        } ?: return@map f.copy(home = f.home?.takeUnless { bad(it) } ?: f.home?.copy(logo = null), away = f.away?.takeUnless { bad(it) } ?: f.away?.copy(logo = null))
        f.copy(home = if (bad(f.home)) f.home?.copy(logo = same.home?.logo) else f.home, away = if (bad(f.away)) f.away?.copy(logo = same.away?.logo) else f.away)
    }

    private class LnrMatch(val home: String, val away: String, val status: String, val homeScore: Int?, val awayScore: Int?,
                           val first: Long?, val firstEnd: Long?, val second: Long?, val secondEnd: Long?)
    private val lnrCache = HashMap<String, Pair<Long, List<LnrMatch>>>()

    /**
     * The live score and clock from the league's own page, for the games under way (TheSportsDB's free key gave 3-3 in
     * the 1st half when it was 13-3 in the 2nd). Asked only while a game is on; a game LNR calls over leaves the list.
     */
    private fun withLnr(list: List<Fixture>, url: String): List<Fixture> {
        val now = nowMillis()
        if (list.none { now >= it.start - 10 * 60_000L }) return list
        val matches = lnrMatches(url) ?: return list
        return list.mapNotNull { f ->
            val m = matches.firstOrNull { lnrSame(f.home, it.home) && lnrSame(f.away, it.away) } ?: return@mapNotNull f
            when {
                m.status == "not-started" -> f.copy(state = "pre", homeScore = null, awayScore = null, detail = "")
                m.status != "live" || m.secondEnd != null -> null // over
                else -> f.copy(state = "in", homeScore = m.homeScore?.toString(), awayScore = m.awayScore?.toString(), detail = lnrClock(m, now))
            }
        }
    }

    /** "US Dax" and "US Dax", "Provence" and "Provence Rugby", "Soyaux Angoulême XV Charente" and "Soyaux-Angoulême XV". */
    private fun lnrSame(t: Team?, name: String): Boolean {
        fun stems(n: String) = normalize(n).split(' ', '-').filter { it.length >= 3 && it !in clubWords }.map { it.take(5) }.toSet()
        return t != null && stems(t.name).intersect(stems(name)).isNotEmpty()
    }

    /** "Mi-temps", or the minute from the halves' kick-offs: "12'", "54'", "80'+". */
    private fun lnrClock(m: LnrMatch, now: Long): String {
        fun min(from: Long) = ((now - from) / 60_000 + 1).toInt()
        return when {
            m.second != null -> (40 + min(m.second)).let { if (it > 80) "80'+" else "$it'" }
            m.firstEnd != null -> "Mi-temps"
            m.first != null && now >= m.first -> min(m.first).let { if (it > 40) "40'+" else "$it'" }
            else -> "En cours"
        }
    }

    /** The games of the page's score banner (a JSON list in its HTML). */
    private fun lnrMatches(url: String): List<LnrMatch>? {
        synchronized(lock) { lnrCache[url]?.let { (t, list) -> if (nowMillis() - t < LIVE_REFRESH_MS - 2_000) return list } }
        val list = runCatching {
            val page = get(url, mapOf("User-Agent" to "Mozilla/5.0")) ?: return null
            val attr = Regex(":matches='([^']*)'").find(page)?.groupValues?.get(1) ?: return null
            val text = attr.replace("&quot;", "\"").replace("&#039;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
            fun JsonObject.time(k: String) = s(k)?.let { isoMillis(it) }
            (json.parseToJsonElement(text) as JsonArray).mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val score = (o["score"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content?.toIntOrNull() }
                val timer = o["timer"] as? JsonObject
                LnrMatch((o["hosting_club"] as? JsonObject)?.s("name") ?: return@mapNotNull null, (o["visiting_club"] as? JsonObject)?.s("name") ?: return@mapNotNull null,
                    o.s("status").orEmpty(), score?.getOrNull(0), score?.getOrNull(1),
                    timer?.time("firstPeriodStartDate"), timer?.time("firstPeriodEndDate"), timer?.time("secondPeriodStartDate"), timer?.time("secondPeriodEndDate"))
            }
        }.getOrNull() ?: return null
        synchronized(lock) { lnrCache[url] = nowMillis() to list }
        return list
    }

    /** "Bayonne" and "Aviron Bayonnais", "La Rochelle" and "Stade Rochelais": a common word start. */
    private fun sameClub(a: Team?, b: Team?): Boolean {
        fun stems(t: Team) = normalize(t.name).split(' ').filter { it.length >= 4 && it !in clubWords }.map { it.take(5) }.toSet()
        return a != null && b != null && stems(a).intersect(stems(b)).isNotEmpty()
    }

    /**
     * One more try on failure; a failure is not cached, so the next visit asks again instead of showing nothing. Kept
     * 5 minutes, but only [LIVE_REFRESH_MS] while one of its games is live or about to start: the score follows.
     * [ttl] instead for a calendar only (TheSportsDB's free key allows few requests: the live score comes from LNR).
     */
    private fun cached(key: String, ttl: Long? = null, load: () -> List<Fixture>?): List<Fixture> {
        synchronized(lock) {
            cache[key]?.let { (t, list) ->
                val age = nowMillis() - t
                if (age < (ttl ?: if (hasLive(list)) LIVE_REFRESH_MS - 2_000 else 5 * 60_000L)) return list
            }
        }
        // A failure (TheSportsDB's free key refuses bursts) keeps the last answer rather than emptying the list.
        val list = (1..2).firstNotNullOfOrNull { runCatching { load() }.getOrNull() }
            ?: return synchronized(lock) { cache[key]?.second } ?: emptyList<Fixture>().also { refused = true }
        synchronized(lock) { cache[key] = nowMillis() to list }
        return list
    }

    /**
     * The last calendar lacks answers: an empty one is then no "Aucun match". ESPN refuses many VPN servers (403), which
     * left the panel saying there was no game for a week.
     */
    @kotlin.concurrent.Volatile var refused = false
        private set

    private val teamsCache = HashMap<String, Pair<Long, List<TeamEntry>>>()

    /**
     * Every club and nation of [leagues], from ESPN's team lists (kept a day): the team filter offers them even when
     * they do not play in the period (the international break leaves Rennes out of the games). Friendlies are left out:
     * they list the 198 nations of the world.
     */
    suspend fun teams(leagues: Collection<League>): List<TeamEntry> = withContext(IoDispatcher) {
        val paths = leagues.filter { !it.sportsDb }.flatMap { l ->
            if (l.parts.isEmpty()) listOf(Triple(l.path, l.sport, false))
            else l.parts.map { it.first }.filter { "friendly" !in it }.map { Triple(it, l.sport, true) }
        }.distinct()
        coroutineScope {
            paths.map { (path, sport, nation) -> async {
                synchronized(lock) { teamsCache[path]?.takeIf { nowMillis() - it.first < 86_400_000L }?.second }?.let { return@async it }
                val list = runCatching { get("https://site.api.espn.com/apis/site/v2/sports/$path/teams?limit=500") }.getOrNull()?.let { body ->
                    val sports = (json.parseToJsonElement(body) as? JsonObject)?.get("sports") as? JsonArray
                    val league = ((sports?.firstOrNull() as? JsonObject)?.get("leagues") as? JsonArray)?.firstOrNull() as? JsonObject
                    (league?.get("teams") as? JsonArray).orEmpty().mapNotNull { t ->
                        ((t as? JsonObject)?.get("team") as? JsonObject)?.s("displayName")?.let { n -> TeamEntry(Team.country(n) ?: n, sport, nation) }
                    }
                } ?: return@async emptyList()
                synchronized(lock) { teamsCache[path] = nowMillis() to list }
                list
            } }.awaitAll().flatten()
        }
    }

    private fun get(url: String, headers: Map<String, String> = emptyMap()): String? =
        http.execute(HttpRequest(url, headers = headers, timeoutMs = 10_000)).use { r -> if (r.isSuccessful) r.text() else null }

    private fun parse(l: League, body: String): List<Fixture> {
        val events = (json.parseToJsonElement(body) as? JsonObject)?.get("events") as? JsonArray ?: return emptyList()
        return events.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val start = o.s("date")?.let { isoMillis(it) } ?: return@mapNotNull null
            val status = (o["status"] as? JsonObject)?.get("type") as? JsonObject
            val state = status?.s("state") ?: "pre"
            if (state == "post") return@mapNotNull null
            val comp = (o["competitions"] as? JsonArray)?.firstOrNull() as? JsonObject
            val sides = (comp?.get("competitors") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            fun side(where: String) = sides.firstOrNull { it.s("homeAway") == where }
            fun team(c: JsonObject?): Team? {
                val t = (c?.get("team") as? JsonObject) ?: (c?.get("athlete") as? JsonObject) ?: return null
                val name = t.s("displayName") ?: return null
                // National teams by their French name ("Italy" → "Italie"), as on screen and in the TV guides.
                val fr = Team.country(name)
                return Team(fr ?: name, if (fr != null) fr else t.s("shortDisplayName"), t.s("abbreviation"), t.s("logo"))
            }
            Fixture(
                id = o.s("id") ?: return@mapNotNull null, league = l, start = start, state = state,
                detail = (if (state == "in") status?.s("shortDetail") else null)?.let { liveFr(it) }.orEmpty(),
                home = team(side("home")) ?: sides(o.s("name"))?.first, away = team(side("away")) ?: sides(o.s("name"))?.second, name = o.s("name").orEmpty(),
                homeScore = side("home")?.s("score")?.takeIf { state == "in" }, awayScore = side("away")?.s("score")?.takeIf { state == "in" },
                venue = (comp?.get("venue") as? JsonObject)?.let { v ->
                    listOfNotNull(v.s("fullName"), ((v["address"] as? JsonObject)?.s("city"))?.takeIf { c -> v.s("fullName")?.contains(c) != true }).joinToString(", ")
                }?.takeIf { it.isNotBlank() },
            )
        }
    }

    /** TheSportsDB day list: no live state, so a game is "live" from kick-off for two hours unless marked finished. */
    private fun parseSportsDb(l: League, body: String): List<Fixture> {
        val events = (json.parseToJsonElement(body) as? JsonObject)?.get("events") as? JsonArray ?: return emptyList()
        val now = nowMillis()
        return events.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            // UTC, whatever follows the seconds.
            val start = o.s("strTimestamp")?.let { isoMillis(it.take(19)) } ?: return@mapNotNull null
            val status = o.s("strStatus").orEmpty()
            if (status in setOf("FT", "AET", "AOT", "Match Finished", "CANC", "PST") || now > start + 2 * 3_600_000L) return@mapNotNull null
            val live = now >= start
            Fixture(
                id = "sdb" + (o.s("idEvent") ?: return@mapNotNull null), league = l, start = start, state = if (live) "in" else "pre",
                detail = if (live) sportsDbStatus(status, o.s("strProgress")) else "",
                home = o.s("strHomeTeam")?.let { Team(it, null, null, o.s("strHomeTeamBadge")) },
                away = o.s("strAwayTeam")?.let { Team(it, null, null, o.s("strAwayTeamBadge")) },
                name = o.s("strEvent").orEmpty(),
                homeScore = o.s("intHomeScore")?.takeIf { live }, awayScore = o.s("intAwayScore")?.takeIf { live },
                round = o.s("intRound")?.takeIf { it != "0" }?.let { "Journée $it" }, venue = o.s("strVenue"),
            )
        }
    }

    /** TheSportsDB's live status ("1H", "HT", "2H", and the minute when it gives one), or "" when it does not say. */
    private fun sportsDbStatus(status: String, progress: String?): String {
        val minute = progress?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() }?.let { "$it'" }
        return when (status.uppercase()) {
            "HT" -> "Mi-temps"
            "1H" -> minute ?: "1re mi-temps"
            "2H" -> minute ?: "2e mi-temps"
            "ET" -> "Prolongations"
            "P", "PEN" -> "Tirs au but"
            else -> minute.orEmpty()
        }
    }

    /** ESPN's live status in French ("Halftime" → "Mi-temps", "2nd Half" → "2e mi-temps", "Q3 5:21" → "QT3 5:21"…). */
    internal fun liveFr(d: String): String {
        val t = d.trim()
        fun n(x: String) = x.replace(Regex("(st|nd|rd|th)$"), "").let { if (it == "1") "1re" else "${it}e" }
        Regex("(?i)^(1st|2nd|3rd|\\d+th)\\s+half$").find(t)?.let { return n(it.groupValues[1]) + " mi-temps" }
        Regex("(?i)^end of (1st|2nd|3rd|\\d+th)(\\s+\\w+)?$").find(t)?.let { return "Fin " + n(it.groupValues[1]).let { o -> if (o == "1re") "1er" else o } + " temps" }
        Regex("(?i)^(1st|2nd|3rd|\\d+th)\\s+(period|quarter)$").find(t)?.let { return n(it.groupValues[1]) + if (it.groupValues[2].lowercase() == "period") " période" else " quart-temps" }
        Regex("(?i)^q(\\d)\\b(.*)$").find(t)?.let { return "QT${it.groupValues[1]}${it.groupValues[2]}" }
        Regex("(?i)^(\\d+)(st|nd|rd|th)\\b(.*)$").find(t)?.let { return n(it.groupValues[1]) + it.groupValues[3] }
        Regex("(?i)^lap (.+)$").find(t)?.let { return "Tour ${it.groupValues[1]}" }
        Regex("(?i)^round (.+)$").find(t)?.let { return "Round ${it.groupValues[1]}" }
        return when (t.lowercase()) {
            "halftime", "ht", "half" -> "Mi-temps"
            "ft", "full time", "final" -> "Terminé"
            "et", "extra time" -> "Prolongations"
            "aet" -> "Après prolongations"
            "pen", "penalties", "shootout" -> "Tirs au but"
            "ot", "overtime" -> "Prolongation"
            "delayed" -> "Retardé"
            "postponed" -> "Reporté"
            "suspended" -> "Suspendu"
            "in progress" -> "En cours"
            else -> t
        }
    }

    /** "UFC Fight Night: Moicano vs. Nolan" → Moicano and Nolan (MMA events list their fights, not two teams). */
    private fun sides(name: String?): Pair<Team, Team>? {
        val main = name?.substringAfter(':', name)?.trim() ?: return null
        val parts = main.split(Regex("\\s+vs\\.?\\s+", RegexOption.IGNORE_CASE))
        if (parts.size != 2 || parts.any { it.isBlank() || it.length > 40 }) return null
        return Team(parts[0].trim(), null, null, null) to Team(parts[1].trim(), null, null, null)
    }

    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }

    companion object {
        /** What the panel says when the calendar is empty because its source did not answer ([refused]). */
        const val REFUSED_TITLE = "Calendrier des matchs injoignable"
        const val REFUSED_TEXT = "Le site du calendrier ne répond pas ou refuse la connexion, ce qui arrive avec un VPN. Essayez un autre serveur VPN, ou sans VPN."

        /** How often a list with a live game is asked again (score, minute, half-time). */
        const val LIVE_REFRESH_MS = 30_000L

        /** A game live, or starting within 15 minutes: worth following closely. */
        fun hasLive(list: List<Fixture>, now: Long = nowMillis()) = list.any { it.live || it.start - now in 0..15 * 60_000L }

        private val isoTime = Regex("^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2})(?::(\\d{2}))?(?:\\.\\d+)?\\s*(Z|[+-]\\d{2}:?\\d{2})?")

        /**
         * "2026-11-05T20:00Z" (ESPN), "2026-11-05T20:00:00+01:00" (LNR), "2026-11-05T20:00:00" (TheSportsDB, UTC):
         * epoch ms, or null. No offset means UTC.
         */
        internal fun isoMillis(text: String): Long? {
            val m = isoTime.find(text.trim()) ?: return null
            val g = m.groupValues
            val day = runCatching { LocalDate(g[1].toInt(), g[2].toInt(), g[3].toInt()) }.getOrNull() ?: return null
            val h = g[4].toInt(); val min = g[5].toInt(); val sec = g[6].ifEmpty { "0" }.toInt()
            if (h > 23 || min > 59 || sec > 59) return null
            var ms = day.toEpochDays() * 86_400_000L + (h * 3600L + min * 60L + sec) * 1000
            val tz = g[7]
            if (tz.isNotEmpty() && tz != "Z") {
                val digits = tz.substring(1).replace(":", "")
                val offset = (digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()) * 60_000L
                ms -= if (tz[0] == '-') -offset else offset
            }
            return ms
        }

        private val clubWords = setOf("stade", "union", "club", "rugby", "olympique", "sporting")
        val leagues = listOf(
            League("fra1", "football", "Ligue 1", "soccer/fra.1", "Ligue 1+ ou beIN Sports"),
            League("fra2", "football", "Ligue 2", "soccer/fra.2", "beIN Sports"),
            League("cdf", "football", "Coupe de France", "soccer/fra.coupe_de_france", "France Télévisions ou beIN Sports"),
            League("ucl", "football", "Ligue des champions", "soccer/uefa.champions", "Canal+"),
            League("uel", "football", "Ligue Europa", "soccer/uefa.europa", "Canal+"),
            League("uecl", "football", "Ligue Conférence", "soccer/uefa.europa.conf", "Canal+"),
            League("eng1", "football", "Premier League", "soccer/eng.1", "Canal+"),
            League("esp1", "football", "Liga", "soccer/esp.1", "beIN Sports"),
            League("ita1", "football", "Serie A", "soccer/ita.1", "beIN Sports"),
            League("ger1", "football", "Bundesliga", "soccer/ger.1", "beIN Sports"),
            // National teams, one filter: the Bleus' games were missing.
            League("nat_foot", "football", "Équipes nationales (foot)", "soccer/uefa.nations", "TF1", parts = listOf(
                "soccer/uefa.nations" to "Ligue des nations", "soccer/uefa.euroq" to "Qualifications Euro",
                "soccer/fifa.worldq.uefa" to "Qualifications Mondial", "soccer/fifa.friendly" to "Match amical")),
            League("top14", "rugby", "Top 14", "rugby/270559", "Canal+", badgesFrom = "4430"),
            League("prod2", "rugby", "Pro D2", "5172", "Canal+", sportsDb = true, lnr = "https://prod2.lnr.fr/calendrier-et-resultats"),
            League("rcc", "rugby", "Champions Cup (rugby)", "rugby/271937", "France Télévisions ou beIN Sports"),
            League("6n", "rugby", "Six Nations", "rugby/180659", "France 2"),
            League("nat_rugby", "rugby", "Équipes nationales (rugby)", "rugby/17567", "France 2", parts = listOf(
                "rugby/17567" to "Tests de juillet et novembre", "rugby/289234" to "Test international")),
            League("nba", "basket", "NBA", "basketball/nba", "beIN Sports"),
            League("f1", "moteur", "Formule 1", "racing/f1", "Canal+"),
            League("nfl", "nfl", "NFL", "football/nfl"),
            League("nhl", "hockey", "NHL", "hockey/nhl"),
            League("ufc", "combat", "UFC", "mma/ufc"),
        )
        fun league(id: String) = leagues.firstOrNull { it.id == id }
    }
}

/** Finds, in a guide, the programmes that show a game of the official calendar. */
object FixtureMatcher {
    /** Window around the kick-off where a programme of the game must start. */
    const val BEFORE_MS = 45 * 60_000L
    const val AFTER_MS = 30 * 60_000L
    /** Event channels carry the time of their pre-show (or another time zone): a wider window. */
    const val CHANNEL_BEFORE_MS = 4 * 3_600_000L
    const val CHANNEL_AFTER_MS = 2 * 3_600_000L

    /** Words to pre-filter the guide with (team names and short names). */
    fun searchWords(f: Fixture): List<String> = listOfNotNull(f.home, f.away).flatMap { it.aliases }.ifEmpty {
        SportsCatalog.byId(f.league.sport)?.keywords.orEmpty()
    }

    /**
     * Whether a programme title (normalised) starting at [start] shows [f]: both teams named, or one team and the right
     * sport / competition; for races and fights (no teams), the sport's keywords. Replays fall outside the window.
     */
    fun matches(f: Fixture, titleNorm: String, start: Long, channelName: Boolean = false): Boolean {
        val before = if (channelName) CHANNEL_BEFORE_MS else BEFORE_MS
        val after = if (channelName) CHANNEL_AFTER_MS else AFTER_MS
        if (start < f.start - before || start > f.start + after) return false
        // A channel name must name both teams: one team is too weak on its own there.
        if (channelName && f.home != null && f.away != null) {
            val t = " $titleNorm "
            return listOf(f.home, f.away).all { team -> team.aliases.any { a -> t.contains(" $a ") || (a.length >= 6 && t.contains(a)) } }
        }
        val t = " $titleNorm "
        fun named(team: Team?) = team != null && team.aliases.any { a -> t.contains(" $a ") || (a.length >= 6 && t.contains(a)) }
        if (f.home != null && f.away != null) {
            val h = named(f.home); val a = named(f.away)
            if (h && a) return true
            if (!h && !a) return false
            val sport = SportsCatalog.byId(f.league.sport)
            return sport?.normKeywords?.any { t.contains(" $it ") || t.contains(it) } == true || t.contains(normalize(f.league.label))
        }
        return SportsCatalog.byId(f.league.sport)?.normKeywords?.any { t.contains(it) } == true
    }
}
