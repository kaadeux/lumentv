package com.lumentv.desktop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The relay between VLC and the provider, against a small server on this PC. */
class StreamRelayTest {
    private val film = ByteArray(20 * 1024 * 1024).also { java.util.Random(1).nextBytes(it) }

    /** [cutAfter]: each connection ends after that many bytes. [ranges] false: always the whole. One connection at a time, as the subscription. */
    private inner class Provider(val ranges: Boolean = true, val cutAfter: Int = Int.MAX_VALUE) {
        val requests = AtomicInteger(); val refused = AtomicInteger(); val open = AtomicInteger()
        private val s = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val url get() = "http://127.0.0.1:${s.localPort}/film.mkv"
        init { thread(isDaemon = true) { while (true) { val c = s.accept(); thread(isDaemon = true) { c.use { runCatching { answer(it) } } } } } }
        private fun answer(c: Socket) {
            val r = BufferedReader(InputStreamReader(c.getInputStream())); r.readLine() ?: return
            val h = generateSequence { r.readLine()?.takeIf { it.isNotEmpty() } }.toList()
            val o = c.getOutputStream()
            if (open.incrementAndGet() > 1) { open.decrementAndGet(); refused.incrementAndGet(); o.write("HTTP/1.1 513 Busy\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
            try {
                requests.incrementAndGet()
                val from = if (ranges) h.first { it.startsWith("Range") }.substringAfter("bytes=").substringBefore("-").toInt() else 0
                o.write(((if (ranges) "HTTP/1.1 206 Partial\r\nContent-Range: bytes $from-${film.size - 1}/${film.size}" else "HTTP/1.1 200 OK") + "\r\nContent-Length: ${film.size - from}\r\nConnection: close\r\n\r\n").toByteArray())
                var p = from; val end = minOf(film.size.toLong(), from.toLong() + cutAfter).toInt()
                while (p < end) { val n = minOf(65536, end - p); o.write(film, p, n); p += n }
                o.flush()
            } finally { open.decrementAndGet() }
        }
    }

    private fun get(url: String, from: Int, size: Int): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("Range", "bytes=$from-"); c.readTimeout = 15_000
        val out = c.inputStream.readNBytes(size)
        c.disconnect()
        return out
    }
    private fun part(from: Int, size: Int) = film.copyOfRange(from, from + size)

    @Test fun aJumpWithinWhatWasReadAsksNothing() {
        val p = Provider(); val u = StreamRelay.wrap(p.url, "")
        assertArrayEquals(part(0, 5_000_000), get(u, 0, 5_000_000))
        Thread.sleep(800) // the rest is read ahead
        val before = p.requests.get()
        for (from in listOf(1_234_567, 12_000_001, 3, 19_000_000)) assertArrayEquals(part(from, 900_000), get(u, from, 900_000))
        assertEquals(before, p.requests.get())
        assertTrue("one connection at a time", p.refused.get() == 0)
        StreamRelay.release()
    }

    @Test fun aCutConnectionIsTakenUpWhereItStopped() {
        val p = Provider(cutAfter = 3_000_000); val u = StreamRelay.wrap(p.url, "")
        assertArrayEquals(film, get(u, 0, film.size))
        StreamRelay.release()
    }

    @Test fun aServerWithoutPartsIsPassedOn() {
        val p = Provider(ranges = false); val u = StreamRelay.wrap(p.url, "")
        assertArrayEquals(film, get(u, 0, film.size))
        assertEquals(1, p.requests.get())
    }

    @Test fun closingGivesTheConnectionBack() {
        val slow = ServerSocket(0, 4, InetAddress.getLoopbackAddress()) // accepts and never answers
        val u = StreamRelay.wrap("http://127.0.0.1:${slow.localPort}/a.mkv", "")
        thread(isDaemon = true) { runCatching { get(u, 0, 10) } }
        Thread.sleep(500)
        val t = System.currentTimeMillis()
        StreamRelay.release()
        assertTrue(System.currentTimeMillis() - t < 1_000)
    }
}
