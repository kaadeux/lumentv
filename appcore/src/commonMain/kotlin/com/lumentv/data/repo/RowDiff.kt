package com.lumentv.data.repo

/** A row's new place in the list. */
class RowNumber(val id: Long, val number: Int)

/** What a reload changes in one table. [gone]: ids of the rows removed or changed (the changed ones come back as new rows). */
internal class TableChanges(val count: Int, val added: Int, val gone: LongArray, val renumbered: List<RowNumber>)

/**
 * The rows a table has before a reload, as numbers only (28 bytes a row: 6 MB for 218 000 films, not 90): what each is
 * ([hash] of its uid), a fingerprint of its content, its id and its place.
 */
internal class KnownRows(size: Int) {
    private val mask = (size.coerceAtLeast(8) * 2).takeHighestOneBit() * 2 - 1
    private val keys = LongArray(mask + 1)
    private val prints = LongArray(mask + 1)
    private val ids = LongArray(mask + 1)
    private val numbers = IntArray(mask + 1)
    private val seen = BooleanArray(mask + 1)
    var size = 0
        private set
    var firstNumber = 1
        private set

    fun put(uid: String, print: Long, id: Long, number: Int) {
        val key = hash(uid)
        var i = slot(key)
        while (ids[i] != 0L) i = (i + 1) and mask
        keys[i] = key; prints[i] = print; ids[i] = id; numbers[i] = number
        if (size == 0 || number < firstNumber) firstNumber = number
        size++
    }

    /** The place of the same row, unchanged and not met yet, or -1. */
    fun take(uid: String, print: Long): Int {
        val key = hash(uid)
        var i = slot(key)
        while (ids[i] != 0L) {
            if (keys[i] == key && prints[i] == print && !seen[i]) { seen[i] = true; return i }
            i = (i + 1) and mask
        }
        return -1
    }

    fun id(slot: Int) = ids[slot]
    fun number(slot: Int) = numbers[slot]
    fun notMet(): LongArray {
        val out = LongArray(ids.indices.count { ids[it] != 0L && !seen[it] })
        var n = 0
        for (i in ids.indices) if (ids[i] != 0L && !seen[i]) out[n++] = ids[i]
        return out
    }

    private fun slot(key: Long) = (key xor (key ushr 32)).toInt() and mask

    companion object {
        /** FNV-1a, 64 bits: two of a list's uids never meet in practice. */
        fun hash(s: String): Long {
            var h = -3750763034362895579L
            for (c in s) h = (h xor c.code.toLong()) * 1099511628211L
            return h
        }
    }
}

/**
 * Compares a list being read with the rows the table has, so that a reload writes what changed (a few hundred rows a
 * day) and not 316 000 rows. The new and changed rows go to [stage], at the end while they are few, at once when they
 * are many (another provider's address in every poster, say).
 *
 * [exact]: the number must be the place in the list (a channel's number is typed on the remote). Else it only gives the
 * order: the rows keep theirs, a new one takes that of the row before it, and only those moved get another.
 */
internal class RowDiff<T>(private val known: KnownRows, private val exact: Boolean, private val uid: (T) -> String,
                          private val print: (T) -> Long, private val withNumber: (T, Int) -> T, private val stage: (T) -> Unit) {
    /** For each row read, its place in [known], or -1 for a new one. */
    private var order = IntArray(known.size + 1024)
    private var count = 0
    private var added = 0
    private var kept: ArrayList<T>? = if (known.size == 0) null else ArrayList()

    /** The next row of the list, its number being its place (from 1). */
    fun add(row: T) {
        if (count == order.size) order = order.copyOf(count * 2)
        val at = if (known.size == 0) -1 else known.take(uid(row), print(row))
        order[count++] = at
        if (at >= 0) return
        added++
        val k = kept
        if (k == null) stage(row)
        else {
            k.add(row)
            if (k.size > MANY) { k.forEach(stage); kept = null }
        }
    }

    fun finish(): TableChanges {
        val renumbered = ArrayList<RowNumber>()
        val k = kept
        if (exact || k == null) {
            k?.forEach(stage)
            for (i in 0 until count) { val at = order[i]; if (at >= 0 && known.number(at) != i + 1) renumbered += RowNumber(known.id(at), i + 1) }
        } else {
            val still = inOrder()
            var last = known.firstNumber - 1
            var n = 0
            for (i in 0 until count) {
                val at = order[i]
                if (at < 0) stage(withNumber(k[n++], last))
                else if (still[i]) last = known.number(at)
                else if (known.number(at) != last) renumbered += RowNumber(known.id(at), last)
            }
        }
        return TableChanges(count, added, known.notMet(), renumbered)
    }

    /** The most rows that can keep their number: the longest run whose numbers never go down. */
    private fun inOrder(): BooleanArray {
        val ends = IntArray(count)
        val before = IntArray(count)
        var length = 0
        for (i in 0 until count) {
            if (order[i] < 0) continue
            val n = known.number(order[i])
            var lo = 0
            var hi = length
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (known.number(order[ends[mid]]) <= n) lo = mid + 1 else hi = mid }
            before[i] = if (lo > 0) ends[lo - 1] else -1
            ends[lo] = i
            if (lo == length) length++
        }
        val out = BooleanArray(count)
        var i = if (length > 0) ends[length - 1] else -1
        while (i >= 0) { out[i] = true; i = before[i] }
        return out
    }

    private companion object { const val MANY = 20_000 }
}

/** What a row holds, in one number: two rows with the same one are the same (but their id, list and place). */
internal fun fingerprint(vararg parts: Any?): Long {
    var h = 17L
    for (p in parts) h = h * 1_000_003L + (p?.hashCode() ?: 0)
    return h
}
