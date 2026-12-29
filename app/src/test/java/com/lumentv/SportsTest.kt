package com.lumentv

import com.lumentv.data.sports.EventParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SportsTest {
    @Test fun readsSportCompetitionAndTeams() {
        val e = EventParser.parse("Football : Ligue 2 BKT | Rodez / Annecy")!!
        assertEquals("football", e.sport.id)
        assertEquals("Ligue 2 BKT", e.competition)
        assertEquals("Rodez", e.home)
        assertEquals("Annecy", e.away)
        assertEquals("Rodez – Annecy", e.label)
    }

    @Test fun moreSpecificSportWins() {
        assertEquals("nfl", EventParser.parse("Football américain : NFL | Philadelphia Eagles / Dallas Cowboys")!!.sport.id)
        assertEquals("baseball", EventParser.parse("Baseball : MLB | Tampa Bay Rays / Milwaukee Brewers")!!.sport.id)
    }

    @Test fun otherCommonShapes() {
        val a = EventParser.parse("Ligue 1 - PSG - OM")!!
        assertEquals("football", a.sport.id)
        assertEquals("PSG", a.home)
        assertEquals("OM", a.away)
        val b = EventParser.parse("NBA : Lakers vs Celtics")!!
        assertEquals("basket", b.sport.id)
        assertEquals("Lakers", b.home)
        assertEquals("Celtics", b.away)
        val c = EventParser.parse("Rugby : Top 14 | Toulouse - La Rochelle (J8)")!!
        assertEquals("La Rochelle", c.away)
    }

    @Test fun teamsWithXAndCompetitionAfter() {
        val a = EventParser.parse("Stuttgart x Atlético de Madrid – UEFA Champions League")!!
        assertEquals("football", a.sport.id)
        assertEquals("Stuttgart", a.home)
        assertEquals("Atlético de Madrid", a.away)
        assertEquals("UEFA Champions League", a.competition)
        val b = EventParser.parse("Raiders x Rams – NFL Domestic")!!
        assertEquals("nfl", b.sport.id)
        assertEquals("Rams", b.away)
        assertEquals("NFL Domestic", b.competition)
    }

    @Test fun readsEventChannelNames() {
        val (label, start) = com.lumentv.data.sports.EventChannelParser.parse("PRIME FR 022| Havre vs. PSG (2026-10-30 17:28:00)")!!
        assertEquals("Havre vs. PSG", label)
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = start }
        assertEquals(17, cal.get(java.util.Calendar.HOUR_OF_DAY))
        assertEquals(30, cal.get(java.util.Calendar.DAY_OF_MONTH))
        val e = EventParser.parse(label)
        assertNull(e) // no sport keyword: shown under "Chaînes événement"
        assertNull(com.lumentv.data.sports.EventChannelParser.parse("TF1 HD"))
    }

    @Test fun removesKodiColourTags() {
        val e = EventParser.parse("Golf : [COLOR tomato]PGA Tour[/COLOR] | [B]Zozo Championship[/B]")!!
        assertEquals("golf", e.sport.id)
        assertEquals("PGA Tour", e.competition)
        assertEquals("Zozo Championship", e.label)
    }

    @Test fun individualSportsWithoutTeams() {
        val f1 = EventParser.parse("Formule 1 : Grand Prix du Mexique - Course")
        assertEquals("moteur", f1!!.sport.id)
        assertNull(f1.home)
        assertEquals("tennis", EventParser.parse("Tennis : Rolex Paris Masters | Sinner / Alcaraz")!!.sport.id)
    }

    @Test fun skipsShowsThatAreNotMatches() {
        assertNull(EventParser.parse("Football : Canal Football Club"))
        assertNull(EventParser.parse("Ligue 1 : le résumé du multiplex"))
        assertNull(EventParser.parse("Football : magazine de la Ligue 1"))
        assertNull(EventParser.parse("Journal de 20h"))
        assertNull(EventParser.parse("Transporter T2 E2 Vuelta al pasado"))
        // A team sport needs two teams to be a match.
        assertNull(EventParser.parse("Football : Premier League"))
    }

    /** The quick look at the group must never lose a channel the full one keeps. */
    @Test fun aGroupIsLeftOutOnlyWhenNoneOfItsChannelsIsFrench() {
        val groups = listOf("FR| SPORTS HD", "FR| FRANCE FHD", "UK| SPORT", "4K | SPORT", "VIP| CANAL+", "World live sports", "AR| SPORTS", "SP| DEPORTES",
            "EN FRANCE", "Sans catégorie", "BEIN SPORTS ARABIC", "US SPORT", "8K| CHANNELS", "رياضة")
        val names = listOf("FR| CANAL+ FOOT FHD", "CANAL+ SPORT", "UK| SKY SPORTS", "SP| CANAL+ FOOT FHD", "4K | LIGUE 1+", "beIN 1", "Arsenal v Chelsea", "EUROSPORT EN FRANCE")
        for (g in groups) if (names.any { com.lumentv.data.sports.FrenchTvGuide.french(it, g) }) org.junit.Assert.assertTrue(g, com.lumentv.data.sports.FrenchTvGuide.frenchGroup(g))
    }

    @Test fun theGuideIsLoadedForTheFrenchChannelsOnly() {
        val g = com.lumentv.data.sports.FrenchTvGuide
        val yes = listOf("FR| TF1 HD" to "FR| FRANCE FHD", "FR| LA CHAINE DE L'INFO" to "FR| INFO", "TF1" to "FR| FRANCE HD", "4K | CANAL+" to "FR| FRANCE 4K",
            "FRANCE 2" to "Sans catégorie", "FR| BEIN SPORTS 1 EN" to "World live sports", "SP| CANAL+ FOOT FHD" to "FR| SPORTS HD")
        val no = listOf("UK| BBC ONE" to "UK| ENTERTAINMENT", "DE| ARD" to "DE| GERMANY", "BBC ONE UK" to "UK| ENTERTAINMENT", "ES| LA 1" to "FR| DIVERS",
            "SP| LA 1" to "SP| SPAIN", "EN| CHRISTMAS 1" to "EN| CHRISTMAS", "BR| GLOBO" to "BR| GLOBO")
        yes.forEach { (n, gr) -> org.junit.Assert.assertTrue(n, g.hasGuide(n, gr)) }
        no.forEach { (n, gr) -> org.junit.Assert.assertFalse(n, g.hasGuide(n, gr)) }
        // A list that marks its French channels: one without a country is not French there, it is in a list marking none.
        val marked = listOf("24/7 ALL RISE" to "24/7", "FR| TF1" to "FR| FRANCE", "4K | CANAL+" to "FR| 4K")
        org.junit.Assert.assertEquals(marked.drop(1), g.withGuide(marked, { it.first }, { it.second }))
        org.junit.Assert.assertEquals(listOf("TF1" to "France"), g.withGuide(listOf("TF1" to "France", "BBC" to "UK| ALL"), { it.first }, { it.second }))
        org.junit.Assert.assertEquals(no.size, g.withGuide(no, { it.first }, { it.second }).size)
    }
}
