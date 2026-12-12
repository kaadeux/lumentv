package com.lumentv.desktop

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * A small HTTP relay on 127.0.0.1 between VLC and the provider. Every stream goes through it, so through the app's
 * private client (encrypted DNS, HTTPS when the server allows it) rather than VLC's own network code. For films and
 * episodes it also rides over stalls: VLC waits for ever on a
 * connection the server stops feeding; the relay notices after a few seconds without data and reopens it at the
 * same byte (Range), while VLC still plays from its buffer: nothing shows. The TV's player does the same by itself.
 * One upstream connection at a time per request (the subscription allows one screen); VLC's seeks are passed on.
 */
object StreamRelay {
    /** Without a byte for this long, the download is reopened where it stopped. */
    private const val SILENCE_MS = 6_000L
    private const val MAX_RESUMES = 20

    private val http = with(com.lumentv.core.PrivateNet) { OkHttpClient.Builder().private() }.connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(SILENCE_MS, TimeUnit.MILLISECONDS).retryOnConnectionFailure(true).build()
    /** Live channels: no byte to resume at; a longer silence is allowed before the player's own reconnection. */
    private val liveHttp = http.newBuilder().readTimeout(15, TimeUnit.SECONDS).build()
    private class Target(val url: String, val userAgent: String, val live: Boolean) {
        /** Films and episodes whose server gives any part of the file. */
        @Volatile var cache: FilmCache? = null
        /** Where the provider sent us the last time: asked directly, a jump saves its redirection. */
        @Volatile var direct: String? = null
        @Volatile var closed = false
        /** The server only gives the whole: nothing is kept. */
        @Volatile var plain = false
        /** The connection being opened, cut when the film is closed: closing the player never waits for the server. */
        @Volatile private var opening: okhttp3.Call? = null
        fun execute(call: okhttp3.Call): Response? {
            opening = call
            if (closed) call.cancel()
            return try { runCatching { call.execute() }.getOrNull() } finally { opening = null }
        }
        fun cut() { closed = true; opening?.cancel() }
    }
    private val targets = object : LinkedHashMap<String, Target>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Target>) = size > 8
    }
    private val server: ServerSocket by lazy {
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).also { s ->
            Thread({ while (true) { val c = runCatching { s.accept() }.getOrNull() ?: continue; Thread({ serve(c) }, "relay").apply { isDaemon = true }.start() } },
                "relay-accept").apply { isDaemon = true }.start()
        }
    }

    /** The address VLC should open instead of [url]. */
    fun wrap(url: String, userAgent: String, live: Boolean = false): String {
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        release() // one connection: the film watched before gives it back first
        synchronized(targets) { targets[token] = Target(url, userAgent, live) }
        // The file name is kept so VLC still recognises the container (.mkv, .mp4…).
        return "http://127.0.0.1:${server.localPort}/$token/${url.substringBefore('?').substringAfterLast('/')}"
    }

    /** Nothing plays any more: the provider's connection and the film kept on disk are let go. */
    fun release() {
        val all = synchronized(targets) { targets.values.toList() }
        for (t in all) { t.cut(); synchronized(t) { t.cache?.close(); t.cache = null } }
    }

    /** VLC's request answered from the film's cache. */
    private fun serveCached(cache: FilmCache, range: String?, out: OutputStream) {
        val m = range?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val first = m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val last = (m?.groupValues?.get(2)?.toLongOrNull() ?: (cache.length - 1)).coerceAtMost(cache.length - 1)
        if (first > last) return out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${cache.length}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        val status = if (m != null) "206 Partial Content" else "200 OK"
        out.write(("HTTP/1.1 $status\r\nContent-Type: ${cache.contentType}\r\nAccept-Ranges: bytes\r\nContent-Length: ${last - first + 1}\r\n" +
            (if (m != null) "Content-Range: bytes $first-$last/${cache.length}\r\n" else "") + "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        out.flush()
        val buf = ByteArray(64 * 1024)
        var pos = first
        val request = cache.enter()
        try {
            while (pos <= last) {
                val n = cache.read(request, pos, buf)
                if (n < 0) return
                val k = minOf(n.toLong(), last - pos + 1).toInt()
                try { out.write(buf, 0, k) } catch (e: java.io.IOException) { return } // VLC closed or seeks elsewhere
                pos += k
            }
        } finally { cache.leave() }
    }

    /** The film from byte [from] on; null when the server does not answer with that part. */
    private fun openAt(t: Target, from: Long): Pair<okhttp3.Call, Response>? {
        for (url in listOfNotNull(t.direct, t.url)) {
            val call = http.newCall(request(t, url, "GET", "bytes=$from-"))
            val r = t.execute(call)
            if (r?.code == 206) { t.direct = r.request.url.toString().takeIf { it != t.url }; return call to r }
            r?.close()
            if (url == t.direct) t.direct = null
        }
        return null
    }

    private fun serve(client: Socket) = client.use { c ->
        c.soTimeout = 30_000
        val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
        val method = requestLine.substringBefore(' ')
        val token = requestLine.split(' ').getOrNull(1)?.trim('/')?.substringBefore('/') ?: return
        val target = synchronized(targets) { targets[token] } ?: return c.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
        val range = headers.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
        val out = c.getOutputStream()
        var ready: Response? = null
        if (!target.live && method == "GET") {
            val cache = synchronized(target) {
                target.cache ?: if (target.closed || target.plain) null else {
                    val from = (range?.substringAfter("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0L) / FilmCache.BLOCK
                    val call = http.newCall(request(target, target.url, "GET", "bytes=${from * FilmCache.BLOCK}-"))
                    val r = target.execute(call)
                    val length = r?.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    if (r != null && r.code == 206 && length != null && length > 0) {
                        target.direct = r.request.url.toString().takeIf { it != target.url }
                        FilmCache(length, r.header("Content-Type") ?: "application/octet-stream", { openAt(target, it) })
                            .also { it.start(call to r, from); target.cache = it }
                    } else {
                        // No parts here (a programme watched again…): passed on as it comes. This answer serves if it starts at 0.
                        if (r != null && r.isSuccessful) { target.plain = true; if (from == 0L) ready = r else r.close() } else r?.close()
                        null
                    }
                }
            }
            if (cache != null) return serveCached(cache, range, out)
            if (target.closed) { ready?.close(); return }
        }
        var upstream = ready ?: open(target, method, range) ?: return out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
        try {
            // Status and the headers VLC needs, as the provider sent them.
            val head = StringBuilder("HTTP/1.1 ${upstream.code} ${upstream.message.ifBlank { "OK" }}\r\n")
            for (h in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified")) upstream.header(h)?.let { head.append("$h: $it\r\n") }
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1)); out.flush()
            if (method == "HEAD" || !upstream.isSuccessful) return
            // Where this answer starts and ends in the file, to resume at the right byte.
            val first = upstream.header("Content-Range")?.let { Regex("bytes (\\d+)-").find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
            val length = upstream.header("Content-Length")?.toLongOrNull()
            val last = length?.let { first + it - 1 }
            val canResume = !target.live && (upstream.code == 206 || upstream.header("Accept-Ranges")?.contains("bytes") == true)
            val at = longArrayOf(first) // next byte to send, kept even when the copy fails half-way
            var resumes = 0
            while (true) {
                val error = runCatching { copy(upstream, out, at) }.exceptionOrNull()
                if (error is DownstreamClosed) return // VLC closed or seeks elsewhere
                val pos = at[0]
                val complete = last != null && pos > last
                if (complete || (error == null && last == null)) return
                // The server went silent or cut early: reopen at the same byte.
                if (!canResume || ++resumes > MAX_RESUMES) return
                upstream.close()
                PlaybackLog.line("relais : reprise du téléchargement à ${pos / 1_048_576} Mo (${if (error == null) "coupure" else "silence du serveur"}, n°$resumes)")
                upstream = open(target, "GET", "bytes=$pos-${last ?: ""}")?.takeIf { it.code == 206 } ?: return
            }
        } finally {
            upstream.close()
        }
    }

    private class DownstreamClosed : Exception()

    /** Copies the body to VLC, advancing [at]; upstream silence (read timeout) or a cut ends it with an error / early. */
    private fun copy(upstream: Response, out: OutputStream, at: LongArray) {
        val input = upstream.body?.byteStream() ?: return
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return
            try { out.write(buf, 0, n) } catch (e: java.io.IOException) { throw DownstreamClosed() }
            at[0] += n
        }
    }

    private fun request(t: Target, url: String, method: String, range: String?): Request {
        val b = Request.Builder().url(url).method(if (method == "HEAD") "HEAD" else "GET", null)
        if (t.userAgent.isNotBlank()) b.header("User-Agent", t.userAgent)
        b.header("Accept-Encoding", "identity") // the bytes as they are: sizes and Range positions must match the file
        if (range != null) b.header("Range", range)
        return b.build()
    }

    private fun open(t: Target, method: String, range: String?): Response? =
        runCatching { (if (t.live) liveHttp else http).newCall(request(t, t.url, method, range)).execute() }.getOrNull()
}
