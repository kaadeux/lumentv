package com.lumentv.data.sports

import com.lumentv.core.normalize
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FixturesTest {
    private val ligue1 = FixtureClient.league("fra1")!!
    private val psg = Team("Paris Saint-Germain", "PSG", "PSG", null)
    private val havre = Team("Le Havre AC", "Le Havre AC", "HAC", null)
    private val game = Fixture("1", ligue1, start = 1_000_000_000L, state = "pre", detail = "", home = havre, away = psg, name = "PSG at Le Havre")

    @Test fun guideTitlesMatchTheGame() {
        assertTrue(FixtureMatcher.matches(game, normalize("Football : Ligue 1 | Le Havre / PSG"), game.start - 15 * 60_000))
        assertTrue(FixtureMatcher.matches(game, normalize("Havre vs. PSG"), game.start))
        assertTrue(FixtureMatcher.matches(game, normalize("Ligue 1 McDonald's : Le Havre - Paris Saint-Germain"), game.start + 5 * 60_000))
        assertTrue(FixtureMatcher.matches(game, normalize("Football - Ligue 1 : PSG en direct"), game.start)) // one team + the competition
    }

    @Test fun replaysAndOtherGamesDoNot() {
        assertFalse(FixtureMatcher.matches(game, normalize("Ligue 1 : Le Havre / PSG"), game.start + 6 * 3_600_000L)) // replay later
        assertFalse(FixtureMatcher.matches(game, normalize("Ligue 1 : Lens / Lille"), game.start))
        assertFalse(FixtureMatcher.matches(game, normalize("Journal des sports"), game.start))
    }

    @Test fun eventChannelNamesWithTheirPreShowTime() {
        assertTrue(FixtureMatcher.matches(game, normalize("Havre vs. PSG"), game.start - 92 * 60_000, channelName = true))
        assertFalse(FixtureMatcher.matches(game, normalize("PSG vs. Lens"), game.start - 60 * 60_000, channelName = true))
    }

    @Test fun frenchGuideNamesAndChannels() {
        val l = Listing("Ligue 1+", game.start, normalize("Le Havre / Paris-SG"))
        // The guide's DAZN 1 is Belgium's: never the list's "FR| DAZN 1".
        assertEquals(listOf(l), FrenchTvGuide.broadcasts(game, listOf(Listing("DAZN 1", game.start, l.title), l)))
        assertTrue(FrenchTvGuide.broadcast(game, listOf(l)) != null)
        assertTrue(FrenchTvGuide.channelKey("CANAL+ SPORT360 FHD") == FrenchTvGuide.channelKey("Canal+ Sport 360"))
        assertFalse(FrenchTvGuide.channelKey("CANAL+ SPORT+") == FrenchTvGuide.channelKey("Canal+ Sport"))
        assertTrue(FrenchTvGuide.channelKey("FR | CANAL+ SPORT [H265]") == FrenchTvGuide.channelKey("Canal+ Sport"))
        // Tags in small raised letters, and "VIP:" in front (no country): the guide's "Ligue 1+ 4" all the same.
        assertTrue(FrenchTvGuide.channelKey("FR: LIGUE1+ 4 ⱽᴵᴾ ᴴᴰ") == FrenchTvGuide.channelKey("Ligue 1+ 4"))
        assertTrue(FrenchTvGuide.channelKey("VIP: LIGUE 1+ 4 ᴴᴰ") == FrenchTvGuide.channelKey("Ligue 1+ 4"))
        assertTrue(FrenchTvGuide.channelKey("FR: LIGUE 1+ ◉ ᴿᴬᵂ") == FrenchTvGuide.channelKey("Ligue 1+"))
        assertTrue(FrenchTvGuide.frenchOrPlain("VIP: LIGUE 1+ 4 ᴴᴰ"))
        assertFalse(FrenchTvGuide.frenchOrPlain("UK: LIGUE 1 PPV | MATCH 4"))
        assertEquals(listOf("FR| LIGUE 1+ 1 HD · France sport vip raw", "FR| LIGUE 1+ 1 HD · World live sports", "FR| LIGUE1 + 1"), FrenchTvGuide.labels(listOf(
            "FR| LIGUE 1+ 1 HD" to "FR| FRANCE SPORT VIP ᴿᴬᵂ", "FR| LIGUE 1+ 1 HD" to "WORLD LIVE SPORTS", "FR| LIGUE1 + 1" to "FR| LIGUE 1+")))
        assertTrue(FrenchTvGuide.french("4K | CANAL+ FOOT ", "4K UHD"))
        assertTrue(FrenchTvGuide.french("FR: CANAL+ FOOT ᴿᴬᵂ", "8K| SPORT ON AIR ⁸ᴷ"))
        assertFalse(FrenchTvGuide.french("PL: CANAL+ SPORT ᴿᴬᵂ", "8K| SPORT ON AIR ⁸ᴷ"))
        // Another provider's names: the main Ligue 1+ numbered 1, "SP|" for sport in a French group.
        assertEquals(FrenchTvGuide.channelKey("Ligue 1+"), FrenchTvGuide.channelKey("FR| LIGUE 1+ 1 HD"))
        assertEquals(FrenchTvGuide.channelKey("Ligue 1+ 4"), FrenchTvGuide.channelKey("FR| LIGUE1 + 4"))
        assertEquals(FrenchTvGuide.channelKey("Canal+ Sport 360"), FrenchTvGuide.channelKey("SP| CANAL+ 360 FHD"))
        assertTrue(FrenchTvGuide.french("SP| CANAL+ FOOT FHD", "FR| SPORTS HD"))
        assertFalse(FrenchTvGuide.french("SP| DAZN 1 FHD", "SP| DEPORTES"))
        assertTrue(FrenchTvGuide.french("FR| SPORT EN FRANCE", "FR| SPORTS HD"))
        assertEquals(listOf("FR: LIGUE1+ 4 ⱽᴵᴾ ᴴᴰ"), FrenchTvGuide.best(listOf("##### LIGUE1+ ⱽᴵᴾ ᴴᴰ ######", "FR: LIGUE1+ 4 ⱽᴵᴾ ᴴᴰ")) { it })
        // Every copy, the best first: the 4K one too.
        assertEquals(listOf("FR: CANAL+ LIVE 2 ᴴᴰ", "FR: CANAL+ FOOT 4K", "FR: CANAL+ FOOT ᴿᴬᵂ", "FR: CANAL+ FOOT HEVC"),
            FrenchTvGuide.best(listOf("FR: CANAL+ FOOT HEVC", "FR: CANAL+ FOOT 4K", "FR: CANAL+ LIVE 2 ᴴᴰ", "FR: CANAL+ FOOT ᴿᴬᵂ")) { it })
        val pro = Fixture("2", FixtureClient.league("prod2")!!, game.start, "pre", "", Team("Colomiers", null, null, null), Team("SU Agen Lot-et-Garonne", null, null, null), "")
        assertTrue(FrenchTvGuide.broadcast(pro, listOf(Listing("Canal+ Sport 360", game.start, normalize("Colomiers / Agen")))) != null)
    }

    /** Live check of the public calendar: SPORTS_LIVE=1. */
    @Test fun calendarAnswers() = runBlocking {
        assumeTrue(System.getenv("SPORTS_LIVE") == "1")
        val list = fixtureClient(OkHttpClient()).fixtures(listOf(ligue1, FixtureClient.league("top14")!!, FixtureClient.league("ufc")!!, FixtureClient.league("prod2")!!), SportsFunnel.DAYS)
        java.io.File("build/fixtures.txt").writeText(list.joinToString("\n") { "${java.util.Date(it.start)} ${it.state} ${it.clock} ${it.homeScore}-${it.awayScore} | ${it.details} | ${it.label} | ${it.venue} | ${it.home?.logo} | ${it.away?.logo}" })
        assertTrue(list.isNotEmpty())
        // Whole Pro D2 rounds (the day request gives 3 games at most), and no country flag for a club.
        assertTrue(list.count { it.league.id == "prod2" } > 3)
        assertFalse(list.any { it.league.id == "top14" && listOfNotNull(it.home?.logo, it.away?.logo).any { u -> "/countries/" in u } })
    }

    @Test fun liveStatusInFrench() {
        val c = fixtureClient(OkHttpClient())
        org.junit.Assert.assertEquals("Mi-temps", c.liveFr("Halftime"))
        org.junit.Assert.assertEquals("2e mi-temps", c.liveFr("2nd Half"))
        org.junit.Assert.assertEquals("1re période", c.liveFr("1st Period"))
        org.junit.Assert.assertEquals("QT3 5:21", c.liveFr("Q3 5:21"))
        org.junit.Assert.assertEquals("Fin 1er temps", c.liveFr("End of 1st Quarter"))
        org.junit.Assert.assertEquals("67'", c.liveFr("67'"))
    }

    /** A source out of reach (ESPN refuses VPN servers) is not "no game". */
    @Test fun refusedCalendar() = runBlocking {
        val dead = FixtureClient(object : com.lumentv.core.Http {
            override fun execute(request: com.lumentv.core.HttpRequest): com.lumentv.core.HttpResponse = throw java.io.IOException("refused")
        })
        assertTrue(dead.fixtures(listOf(ligue1), 1).isEmpty())
        assertTrue(dead.refused)
    }
}
