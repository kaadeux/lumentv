package com.lumentv.data.epg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrenchFillTest {
    private val h = 3_600_000L
    private fun FrenchFill.on(id: String, start: Long, stop: Long) = buildList { programme(id, start, stop) { k, s -> add(k to s) } }

    @Test fun onlyWhatTheProviderLeavesEmpty() {
        val fill = FrenchFill(now = 100 * h, ends = mapOf("tf1.fr" to 101 * h, "m6.fr" to 150 * h))
        fill.add("FR| TF1 FHD", "FR| FRANCE FHD", "tf1.fr")
        fill.add("FR| M6 FHD", "FR| FRANCE FHD", "m6.fr")
        fill.add("FR| CANAL+LIVE 1 HD", "FR| CANAL+ LIVE", "fr:canal+live1")
        fill.add("ES| EUROSPORT 1 HD", "ES| DEPORTES", "fr:eurosport1")
        fill.add("FR| DAZN 1 HD", "FR| DAZN PPV", "fr:dazn1")
        listOf("a" to "TF1", "b" to "M6", "c" to "Canal+ Live 1", "d" to "Eurosport 1", "e" to "DAZN 1").forEach { (id, n) -> fill.channel(id, listOf(n)) }
        assertTrue(fill.on("a", 99 * h, 100 * h).isEmpty()) // the provider has it
        assertEquals(listOf("tf1.fr" to 101 * h), fill.on("a", 100 * h, 103 * h)) // the rest of it
        assertEquals(listOf("tf1.fr" to 103 * h), fill.on("a", 103 * h, 104 * h))
        assertTrue(fill.on("b", 103 * h, 104 * h).isEmpty()) // its guide goes on long enough
        assertEquals(listOf("fr:canal+live1" to 98 * h), fill.on("c", 98 * h, 104 * h))
        assertTrue(fill.on("d", 103 * h, 104 * h).isEmpty()) // Spain's
        assertTrue(fill.on("e", 103 * h, 104 * h).isEmpty()) // Belgium's there
    }

    @Test fun storedNamesForFrenchChannelsOnly() {
        val m = EpgMatcher(listOf("fr:eurosport1"), mapOf("fr:eurosport1" to "fr:eurosport1"))
        assertEquals("fr:eurosport1", m.keyFor(null, null, "FR| EUROSPORT 1 FHD", "FR| SPORTS HD"))
        assertNull(m.keyFor(null, null, "ES| EUROSPORT 1 FHD", "ES| DEPORTES"))
    }
}
