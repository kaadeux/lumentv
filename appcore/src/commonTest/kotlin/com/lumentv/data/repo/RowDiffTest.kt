package com.lumentv.data.repo

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A reload written as changes must leave the table as a full rewrite would. */
class RowDiffTest {
    private data class R(val id: Long, val uid: String, val text: String, val number: Int)

    private class Table(var rows: List<R> = emptyList()) { var next = 1L }

    private fun reload(t: Table, list: List<Pair<String, String>>, exact: Boolean): TableChanges {
        val known = KnownRows(t.rows.size)
        t.rows.sortedBy { it.id }.forEach { known.put(it.uid, fingerprint(it.text), it.id, it.number) }
        val staged = ArrayList<R>()
        val d = RowDiff<R>(known, exact, { it.uid }, { fingerprint(it.text) }, { r, n -> r.copy(number = n) }) { staged += it }
        list.forEachIndexed { i, (uid, text) -> d.add(R(0, uid, text, i + 1)) }
        val c = d.finish()
        val gone = c.gone.toHashSet()
        val moved = c.renumbered.associate { it.id to it.number }
        t.rows = t.rows.filter { it.id !in gone }.map { r -> moved[r.id]?.let { r.copy(number = it) } ?: r } + staged.map { it.copy(id = t.next++) }
        // As the screens read it: by number, then by id.
        assertEquals(list, t.rows.sortedWith(compareBy({ it.number }, { it.id })).map { it.uid to it.text }.let { if (exact) it else sameOrder(it, list) })
        if (exact) assertEquals((1..list.size).toList(), t.rows.map { it.number }.sorted())
        return c
    }

    /** Films keep their order up to ties; every row must be there once. */
    private fun sameOrder(got: List<Pair<String, String>>, want: List<Pair<String, String>>): List<Pair<String, String>> {
        assertEquals(want.sortedBy { it.first + it.second }, got.sortedBy { it.first + it.second })
        return want
    }

    private fun list(vararg uids: String) = uids.map { it to "t$it" }

    @Test fun nothingChangedWritesNothing() {
        val t = Table(); reload(t, list("a", "b", "c"), false)
        val c = reload(t, list("a", "b", "c"), false)
        assertEquals(0, c.added); assertEquals(0, c.gone.size); assertEquals(0, c.renumbered.size)
    }

    @Test fun newFilmsAtTheTopDoNotMoveTheOthers() {
        val t = Table(); reload(t, list("a", "b", "c", "d"), false)
        val c = reload(t, list("n1", "n2", "a", "b", "c", "d"), false)
        assertEquals(2, c.added); assertEquals(0, c.renumbered.size)
        assertEquals(listOf("n1", "n2", "a", "b", "c", "d"), t.rows.sortedWith(compareBy({ it.number }, { it.id })).map { it.uid })
    }

    @Test fun oneFilmMovedToTheTopMovesAlone() {
        val t = Table(); reload(t, list("a", "b", "c", "d", "e"), false)
        assertEquals(1, reload(t, list("e", "a", "b", "c", "d"), false).renumbered.size)
    }

    @Test fun channelsKeepTheirExactNumber() {
        val t = Table(); reload(t, list("a", "b", "c"), true)
        assertEquals(2, reload(t, list("a", "n", "b", "c"), true).renumbered.size)
    }

    @Test fun sameUidTwice() {
        val t = Table(); reload(t, listOf("a" to "1", "a" to "1", "a" to "2"), true)
        val c = reload(t, listOf("a" to "1", "a" to "2", "a" to "1"), true)
        assertEquals(0, c.added); assertEquals(0, c.gone.size)
    }

    @Test fun manyChangesAndRandomReloads() {
        val big = Table(); val a = (0 until 30_000).map { "u$it" to "x" }
        reload(big, a, false)
        val c = reload(big, a.map { it.first to if (it.first.length % 2 == 0) "y" else "x" }, false)
        assertTrue(c.added > 20_000)
        val r = Random(7)
        for (exact in listOf(true, false)) {
            val t = Table()
            repeat(60) {
                val from = t.rows.sortedBy { it.number }.map { it.uid to it.text }.filter { r.nextInt(10) > 0 }.toMutableList()
                repeat(r.nextInt(6)) { from.add(r.nextInt(from.size + 1), "r${r.nextInt(80)}" to "t${r.nextInt(3)}") }
                if (from.size > 2 && r.nextBoolean()) from.add(r.nextInt(from.size - 1), from.removeAt(r.nextInt(from.size)))
                reload(t, from, exact)
            }
        }
    }

    @Test fun longSetSaysWhatIsNew() {
        val set = LongSet(); val r = Random(3); val real = HashSet<Long>()
        repeat(50_000) { val n = r.nextLong(-20_000, 20_000) * if (it % 2 == 0) 1 else 3_600_000L; assertEquals(real.add(n), set.add(n)) }
    }

    @Test fun knownRowsTakeAsManyAsTheySay() {
        for (size in listOf(0, 1, 10, 1000, 4096)) {
            val k = KnownRows(size)
            assertTrue(k.room >= size)
            for (i in 1..k.room) k.put(i.toLong(), 1, i.toLong(), 0)
            assertEquals(-1, k.take(-5L, 1))
            for (i in 1..k.room) assertTrue(k.take(i.toLong(), 1) >= 0)
            assertEquals(0, k.notMet().size)
        }
    }
}
