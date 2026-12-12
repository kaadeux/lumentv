package com.lumentv.desktop

import okhttp3.Call
import okhttp3.Response
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * What the relay keeps of the film being watched, so that a jump does not go back to the provider for bytes it has
 * just had. For one jump VLC asks up to nine times for parts of the file (index, then around the new place), and each
 * of these used to be a new connection to the provider: that was most of the wait.
 *
 * One connection at a time fills fixed blocks of a temporary file, up to [AHEAD] past the place VLC reads. The blocks
 * read longest ago give their room, so about [CAPACITY] - [AHEAD] stays behind for going back.
 *
 * [open] asks the provider for the file from a byte on; null when it refuses.
 */
internal class FilmCache(val length: Long, val contentType: String, private val open: (Long) -> Pair<Call, Response>?,
                         private val capacity: Int = (CAPACITY / BLOCK).toInt(), private val ahead: Long = AHEAD) {
    private val lock = Object()
    private val file: File = File.createTempFile("lumen-film", ".tmp").also { it.deleteOnExit() }
    private val disk = RandomAccessFile(file, "rw")
    /** Block number → its place in [file]; access order: the first is the one used longest ago. */
    private val slots = LinkedHashMap<Long, Int>(64, 0.75f, true)
    private val free = ArrayDeque<Int>().also { f -> repeat(capacity) { f.add(it) } }

    private var call: Call? = null
    private var input: InputStream? = null
    /** Next block the connection brings. */
    private var cursor = 0L
    /** Block VLC waits for or read last. */
    private var head = 0L
    private var clients = 0
    /** VLC reads at one place: a later request replaces the one it has left. */
    private var latest = 0
    private var idleSince = System.currentTimeMillis()
    private var failed = false
    private var closed = false
    private val lastBlock = (length - 1) / BLOCK
    private var thread: Thread? = null

    /** Starts with a connection already open at [block]. */
    fun start(first: Pair<Call, Response>, block: Long) {
        call = first.first; input = first.second.body!!.byteStream(); cursor = block; head = block
        thread = Thread({ fill() }, "relay-film").apply { isDaemon = true; start() }
    }

    /** A request of VLC begins; its number goes to [read]. */
    fun enter(): Int = synchronized(lock) { clients++; failed = false; lock.notifyAll(); ++latest }
    fun leave() = synchronized(lock) { clients--; idleSince = System.currentTimeMillis(); lock.notifyAll() }

    /** Copies what the file holds at [pos] into [out]; the number of bytes, -1 when the provider no longer gives them or VLC reads elsewhere. */
    fun read(request: Int, pos: Long, out: ByteArray): Int = synchronized(lock) {
        if (request != latest) return -1
        val block = pos / BLOCK
        if (head != block) { head = block; lock.notifyAll() }
        while (block !in slots) {
            if (closed || failed || request != latest) return -1
            lock.wait(1_000)
        }
        val inBlock = (pos % BLOCK).toInt()
        val n = minOf(out.size.toLong(), sizeOf(block) - inBlock).toInt()
        disk.seek(slots[block]!!.toLong() * BLOCK + inBlock)
        disk.readFully(out, 0, n)
        n
    }

    /** Frees the provider's connection at once (another film, the player closed) and forgets the film. */
    fun close() {
        synchronized(lock) { if (closed) return; closed = true; call?.cancel(); lock.notifyAll() }
        Thread({ thread?.join(5_000); synchronized(lock) { runCatching { disk.close() }; file.delete() } }, "relay-film-end").apply { isDaemon = true }.start()
    }

    /** Bytes per millisecond the provider has been sending lately. */
    private var speed = 0.0
    /** Blocks ahead better read through than reached by a new connection: 2.5 s of download. Going back later is free too. */
    private fun near() = (speed * 2_500 / BLOCK).toLong().coerceIn(4, NEAR_MAX)

    private fun sizeOf(block: Long) = minOf(BLOCK, length - block * BLOCK)

    private fun hangUp() { call?.cancel(); runCatching { input?.close() }; call = null; input = null }

    /** The first block missing from [head] on, when it is close enough to be fetched now. */
    private fun wanted(): Long? {
        var b = head
        val end = minOf(lastBlock, head + ahead / BLOCK)
        while (b <= end) { if (b !in slots) return b; b++ }
        return null
    }

    private fun fill() {
        val buf = ByteArray(BLOCK.toInt())
        var failures = 0
        while (true) {
            val target: Long = synchronized(lock) {
                var w: Long?
                while (true) {
                    if (closed) { hangUp(); return }
                    // VLC is gone for good, not between two requests: the subscription's only connection is given back.
                    if (clients == 0 && System.currentTimeMillis() - idleSince > IDLE_MS) { hangUp(); lock.wait(1_000); continue }
                    w = if (failed) null else wanted()
                    if (w != null) break
                    lock.wait(1_000)
                }
                w!!
            }
            // A block a little further on this connection comes sooner than through a new one.
            if (input != null && target !in cursor..cursor + near()) synchronized(lock) { hangUp() }
            if (input == null) {
                val c = open(target * BLOCK)
                if (c == null) {
                    // Often the former connection, still counted by the provider for a moment.
                    if (++failures > MAX_FAILURES) { synchronized(lock) { failed = true; lock.notifyAll() }; failures = 0 } else Thread.sleep(RETRY_MS)
                    continue
                }
                synchronized(lock) { call = c.first; input = c.second.body!!.byteStream(); cursor = target; if (closed) { hangUp(); return } }
            }
            val size = sizeOf(cursor).toInt()
            val since = System.nanoTime()
            val error = runCatching {
                var n = 0
                while (n < size) {
                    val r = input!!.read(buf, n, size - n)
                    if (r < 0) throw java.io.EOFException()
                    n += r
                    // VLC has jumped elsewhere meanwhile: no need to finish this block.
                    if (synchronized(lock) { head !in slots && head !in cursor..cursor + near() }) return@runCatching false
                }
                true
            }
            when {
                error.getOrNull() == true -> {
                    failures = 0
                    val now = size / ((System.nanoTime() - since) / 1e6).coerceAtLeast(1.0)
                    speed = if (speed == 0.0) now else speed * 0.95 + now * 0.05
                    synchronized(lock) { store(cursor, buf, size); cursor++; if (cursor > lastBlock) hangUp(); lock.notifyAll() }
                }
                error.getOrNull() == false -> synchronized(lock) { hangUp() }
                else -> {
                    synchronized(lock) { hangUp() }
                    if (synchronized(lock) { closed }) return
                    PlaybackLog.line("relais : reprise du téléchargement à ${cursor * BLOCK / 1_048_576} Mo (${if (error.exceptionOrNull() is java.io.EOFException) "coupure" else "silence du serveur"}, n°${failures + 1})")
                    if (++failures > MAX_FAILURES) { synchronized(lock) { failed = true; lock.notifyAll() }; failures = 0 } else if (failures > 1) Thread.sleep(RETRY_MS)
                }
            }
        }
    }

    private fun store(block: Long, data: ByteArray, size: Int) {
        if (closed || block in slots) return
        val slot = free.removeFirstOrNull() ?: slots.entries.first().let { old -> slots.remove(old.key); old.value }
        disk.seek(slot.toLong() * BLOCK)
        disk.write(data, 0, size)
        slots[block] = slot
    }

    companion object {
        const val BLOCK = 256L * 1024
        /** About 40 s of a 4K film at 20 Mbit/s, several minutes of an HD one: enough for "+30 s". */
        const val AHEAD = 96L * 1024 * 1024
        const val CAPACITY = 384L * 1024 * 1024
        private const val NEAR_MAX = 40L * 1024 * 1024 / BLOCK
        private const val RETRY_MS = 300L
        private const val IDLE_MS = 2_000L
        private const val MAX_FAILURES = 25
        // Left by a session that was cut short; one still in use by another window cannot be deleted.
        init { runCatching { File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith("lumen-film") && f.name.endsWith(".tmp") }?.forEach { it.delete() } } }
    }
}
