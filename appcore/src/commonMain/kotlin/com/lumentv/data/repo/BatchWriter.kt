package com.lumentv.data.repo

import com.lumentv.core.IoDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Rows written a batch at a time while a list or a guide is still being read: the reader and the database work side by
 * side, and only two or three batches are ever in memory. Held whole, twice (as received, then as rows), a list of
 * 316 000 titles took the app to 550 MB and the parents' TV closed it (December 2026).
 *
 * To use inside a coroutineScope: a failure of either side stops the other. [playing]: true while a stream plays; the
 * writes then leave the TV time to breathe.
 */
internal class BatchWriter<T>(private val scope: CoroutineScope, private val playing: () -> Boolean, private val insert: suspend (List<T>) -> Unit) {
    var count = 0
        private set
    private var batch = ArrayList<T>(BATCH)
    private val queue = Channel<List<T>>(1)
    private val job = scope.launch(IoDispatcher) {
        // A write that fails closes the queue: the reader, waiting to hand over its next batch, would wait for ever.
        try { for (rows in queue) { insert(rows); if (playing()) delay(PLAYING_PAUSE_MS) } } finally { queue.cancel() }
    }

    /** Called from the reader, which is no coroutine: it waits when the database is behind. */
    fun add(row: T) {
        batch.add(row); count++
        if (batch.size >= BATCH) flush()
    }

    private fun flush() {
        if (batch.isEmpty()) return
        scope.ensureActive()
        val rows = batch
        batch = ArrayList(BATCH)
        runBlocking { queue.send(rows) }
    }

    /** Everything written, or the failure thrown. */
    suspend fun finish() { flush(); queue.close(); job.join(); scope.ensureActive() }

    private companion object {
        const val BATCH = 1000
        /** Between two batches while a stream plays, for the picture to stay smooth. */
        const val PLAYING_PAUSE_MS = 150L
    }
}
