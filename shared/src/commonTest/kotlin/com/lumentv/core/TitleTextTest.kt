package com.lumentv.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/** The title helpers the Films screens call for every poster, run on every platform (the iPhone's regex engine differs). */
class TitleTextTest {
    private val names = listOf(
        "FR - Heart of the Beast (2026)", "4K-SC-HDR - Heart of the Beast (2026)", "The Dog Stars (2026) 4K MULTI",
        "Breach (2026) VOSTFR", "Heart of the Beast (2026) قلب هیولا", "AR | The Greatest", "NF - From Scratch",
        "EN - FROM (2022) (US)", "Spider-man (IT)", "Les Misérables - 2012", "ᴿᴬᵂ Dune ⁶⁰ᶠᵖˢ (2021)", "🎬 Film",
    )

    @Test fun everyHelperAnswers() {
        for (n in names) {
            Featured.versionLabel(n)
            Featured.posterLine("2026", "7.2", n)
            Featured.shortTitle(n); Featured.searchTitle(n); Featured.baseTitle(n); Featured.untagged(n)
            Featured.otherLanguage(n); Featured.foreign(n, "Films"); Featured.frenchRank(n)
            SmartSearch.languageRank(n); SmartSearch.qualityRank(n)
            SmartSearch.score(SmartSearch.Query("from"), SmartSearch.Entry(n, n))
        }
    }

    @Test fun versionLabels() {
        assertEquals("VOSTFR", Featured.versionLabel("Breach (2026) VOSTFR"))
        assertEquals("4K MULTI", Featured.versionLabel("The Dog Stars (2026) 4K MULTI"))
        assertEquals("Français", Featured.versionLabel("FR - Heart of the Beast (2026)"))
        assertEquals("4K · Scandinave · HDR", Featured.versionLabel("4K-SC-HDR - Heart of the Beast (2026)"))
        assertEquals("Version", Featured.versionLabel("Heart of the Beast (2026) قلب هیولا"))
    }

    @Test fun englishMarksStayNearTheTop() {
        assertTrue(SmartSearch.Entry(1, "EN - FROM (2022) (US)").english)
        assertTrue(!SmartSearch.Entry(1, "Spider-man (IT)").english)
    }
}

class CopiesTest {
    @Test fun oneFilmWhateverTheCopy() {
        val names = listOf("4K-TOP - Spider-Man: Brand New Day (2026)", "TOP - Spider-Man: Brand New Day (2026)",
            "EN - Spider-Man: Brand New Day  (2026)", "FR - Spider-Man: Brand New Day (2026)", "SE-CAM - Spider-Man: Brand New Day (2026)")
        assertEquals(1, names.map { Featured.baseTitle(it) }.distinct().size)
        assertEquals("From Scratch", Featured.untagged("NF - From Scratch"))
        assertEquals("LOL - Qui rit sort", Featured.untagged("LOL - Qui rit sort"))
    }
}

class HistoryNamesTest {
    @Test fun readableNames() {
        assertEquals("Heart of the Beast", Featured.shortTitle("4K-TOP - Heart of the Beast (2026)"))
        assertEquals("FROM", Featured.shortTitle("FR - FROM (2022) (US)"))
        assertEquals("S1 E8 · Le Changement de ligne", Featured.episodeLine("S1 E8 · FR - Off Campus (2026) (US) - S01E08 - Le Changement de ligne"))
        assertEquals("S1 E1 · Long Day's Journey Into Night", Featured.episodeLine("S1 E1 · FR - From - S01E01 - Long Day's Journey Into Night"))
        assertEquals("S2 E3 · Le retour", Featured.episodeLine("S2 E3 · Le retour"))
    }

    @Test fun sportCategories() {
        listOf("SOCCER BASKETBALL", "FR - F1", "EN - UFC", "NORDIC SPORT", "GR - FIFA WORLD CUP 2026", "ES - MOTOGP", "DE - FORMULA 1", "EN - BOXING")
            .forEach { assertTrue(Featured.sport(it), it) }
        listOf("FR - BOX OFFICE", "IT - DRAMMA/ROMANCE", "SVENSKA 2020 & GAMMAL", "FR - ACTION", "Films", "")
            .forEach { assertFalse(Featured.sport(it), it) }
    }

    @Test fun frenchCopyBeforeEnglishTag() {
        val names = listOf("EN - One Piece", "FR - One Piece (1999) (JP)", "FR - One Piece (2023) (US)")
        val found = SmartSearch.search(SmartSearch.Query("one piece"), names.map { SmartSearch.Entry(it, it) }, 10)
        assertEquals("FR - One Piece (1999) (JP)", found.first { Featured.baseTitle(it) == "one piece" })
    }

    @Test fun sameNameOtherYearStays() {
        fun v(id: Long, name: String, year: String?) = com.lumentv.data.discover.VodLite(id, "u$id", name, "", year, null)
        val kept = com.lumentv.data.discover.TitleSearch.sameTitleOnce(listOf(
            v(1, "FR - One Piece (1999) (JP)", "1999"), v(2, "EN - One Piece", "1999"), v(3, "FR - One Piece (2023) (US)", "2023"),
            v(4, "One Piece", null), v(5, "4K-FR - One Piece (2023) (US)", "2023"),
        ))
        assertEquals(listOf(1L, 3L), kept.map { it.id })
    }

    @Test fun frenchCopyMadeInUs() {
        val names = listOf("NF - ONE PIECE (2023) (US)", "EN - ONE PIECE (2023) (US)", "FR - One Piece (2023) (US)")
        assertEquals("FR - One Piece (2023) (US)", SmartSearch.search(SmartSearch.Query("one piece"), names.map { SmartSearch.Entry(it, it) }, 10).first())
        assertEquals("FR - One Piece (2023) (US)", names.minBy { SmartSearch.languageRank(it) })
        assertEquals(2, SmartSearch.languageRank("FR - Breach (2026) VOSTFR"))
        assertEquals(1, SmartSearch.languageRank("TOP - Heart of the Beast (2026)"))
        assertEquals(0, SmartSearch.languageRank("FR-4K - Squid Game (2021) (KR)"))
    }

    @Test fun streamingCopies() {
        assertEquals("one piece", Featured.baseTitle("NF - ONE PIECE (2023) (US)"))
        assertEquals("campus drivers", Featured.baseTitle("AMZ - Campus Drivers (2026) (FR)"))
        assertEquals("stick", Featured.baseTitle("4K-A+ - Stick (2025) (US)"))
        assertEquals("Netflix", Featured.versionLabel("NF - ONE PIECE (2023) (US)"))
        assertEquals("4K · Apple TV+", Featured.versionLabel("4K-A+ - Stick (2025) (US)"))
        assertEquals("Français", Featured.versionLabel("FR - Stick (2025) (US)"))
        assertEquals("Anglais", Featured.versionLabel("EN - Stick (2025) (US)"))
    }

    /** A list that writes the language in the category: "|FR| …", "|IN| TAMIL MOVIES". */
    @Test fun languageOfTheCategory() {
        assertTrue(Featured.french("4K - Elle (2026) (CA)", "|FR| 4K/UHD SERIES"))
        assertFalse(Featured.french("EN - Elle (2026)", "|FR| 4K/UHD SERIES"))
        assertEquals(0, SmartSearch.languageRank("4K - Elle (2026) (CA)", "|FR| 4K/UHD SERIES"))
        assertTrue(Featured.otherLanguage("TM - Ayogya", "|IN| TAMIL MOVIES"))
        assertTrue(Featured.otherLanguage("Gül Masalı 16. Bölüm", "|TR| DIZI/SERIE"))
        assertTrue(Featured.otherLanguage("ENG - Layer Cake  (2004)", "|IN| HINDI SUBS"))
        assertFalse(Featured.otherLanguage("QFR - Pédalo (2025)", "|QC| FILMS"))
        assertFalse(Featured.otherLanguage("NF - Wentworth", "|MULTI| NETFLIX SERIES"))
        assertFalse(Featured.otherLanguage("FR - The Union (2024)", "|FR| FILMS UHD"))
        assertFalse(Featured.otherLanguage("Dune (2021)", "Séries TF1+ | M6+ | FTV"))
        assertEquals("pédalo".replace("é", "e"), Featured.baseTitle("QFR - Pédalo (2025)"))
        assertEquals("Québécois", Featured.versionLabel("QFR - Pédalo (2025)"))
    }

    @Test fun versionLabelsNeverAlike() {
        assertEquals(listOf("4K · Français", "Français · Action/aventure", "Français · Saga"), Featured.versionLabels(listOf(
            "FR - Jumanji (1995)" to "|FR| FILMS UHD", "FR - Jumanji (1995)" to "|FR| ACTION/AVENTURE", "FR - Jumanji  (1995)" to "|FR| SAGA")))
        assertEquals(listOf("Français · Saga", "Français · Saga (2)", "Anglais"), Featured.versionLabels(listOf(
            "FR - Scream 3 (2000)" to "|FR| SAGA", "FR - Scream 3  (2000)" to "|FR| SAGA", "EN - Scream 3 (2000)" to "|EN| HORROR")))
        assertEquals("4K · Français", Featured.versionLabel("4K - Elle (2026) (CA)", "|FR| 4K/UHD SERIES"))
        assertEquals("Français", Featured.versionLabel("Mufasa: The Lion King (2024)", "|FR| SAGA"))
        assertEquals("Suédois", Featured.versionLabel("[SE] Bad Blood", "|SE| SWEDISH SERIES"))
    }
}
