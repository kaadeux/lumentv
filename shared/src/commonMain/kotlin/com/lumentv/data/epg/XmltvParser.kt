package com.lumentv.data.epg

import com.lumentv.core.FormatException
import com.lumentv.core.XmlReader

data class XmltvChannel(val id: String, val names: List<String>)
data class XmltvProgram(val channel: String, val start: Long, val stop: Long, val title: String, val description: String?)

/**
 * Streaming XMLTV reader. The caller supplies the reader already set to the input (Android's parser on the TV,
 * kxml2 on the PC, [com.lumentv.core.KotlinXmlReader] on the iPhone). Nothing is kept in memory: channels and
 * programmes go to the callbacks.
 */
object XmltvParser {

    fun parse(parser: XmlReader, onChannel: (XmltvChannel) -> Unit, onProgram: (XmltvProgram) -> Unit): Int =
        parse(parser, onChannel, { true }, onProgram)

    /** [wants]: the programmes of the other channels are skipped unread (their text is most of a big guide). */
    fun parse(
        parser: XmlReader,
        onChannel: (XmltvChannel) -> Unit,
        wants: (channel: String) -> Boolean,
        onProgram: (XmltvProgram) -> Unit,
    ): Int {
        var programs = 0
        var sawTv = false
        var event = parser.eventType
        while (event != XmlReader.END_DOCUMENT) {
            if (event == XmlReader.START_TAG) {
                when (parser.name) {
                    "tv" -> sawTv = true
                    "channel" -> readChannel(parser)?.let(onChannel)
                    "programme" -> readProgramme(parser, wants)?.let { onProgram(it); programs++ }
                    "html", "HTML" -> throw FormatException("Le serveur a renvoyé une page web au lieu d'un guide XMLTV.")
                }
            }
            event = parser.next()
        }
        if (!sawTv) throw FormatException("Ce fichier n'est pas un guide XMLTV (balise <tv> absente).")
        return programs
    }

    private fun readChannel(p: XmlReader): XmltvChannel? {
        val id = p.getAttributeValue(null, "id")?.trim()
        val names = ArrayList<String>(2)
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlReader.END_DOCUMENT) break
            if (ev == XmlReader.END_TAG && p.depth == depth) break
            if (ev == XmlReader.START_TAG && p.name == "display-name") readText(p).trim().takeIf { it.isNotEmpty() }?.let(names::add)
        }
        return if (id.isNullOrEmpty()) null else XmltvChannel(id, names)
    }

    private fun readProgramme(p: XmlReader, wants: (String) -> Boolean): XmltvProgram? {
        val channel = p.getAttributeValue(null, "channel")?.trim()
        if (channel.isNullOrEmpty() || !wants(channel)) { skip(p); return null }
        val start = parseTime(p.getAttributeValue(null, "start"))
        val stop = parseTime(p.getAttributeValue(null, "stop"))
        var title: String? = null
        var desc: String? = null
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlReader.END_DOCUMENT) break
            if (ev == XmlReader.END_TAG && p.depth == depth) break
            if (ev == XmlReader.START_TAG) when (p.name) {
                "title" -> { val t = readText(p); if (title == null) title = t }
                "desc" -> { val d = readText(p); if (desc == null) desc = d }
            }
        }
        if (channel.isNullOrEmpty() || start == null) return null
        val end = stop?.takeIf { it > start } ?: (start + 30 * 60_000L)
        return XmltvProgram(channel, start, end, title?.trim().orEmpty().ifEmpty { "Sans titre" }, desc?.trim()?.takeIf { it.isNotEmpty() })
    }

    /** Leaves the parser on the END_TAG of the current element. */
    private fun skip(p: XmlReader) {
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlReader.END_DOCUMENT || (ev == XmlReader.END_TAG && p.depth == depth)) return
        }
    }

    /** Reads the text of the current element and leaves the parser on its END_TAG. */
    private fun readText(p: XmlReader): String {
        val sb = StringBuilder()
        val depth = p.depth
        while (true) {
            val ev = p.next()
            if (ev == XmlReader.TEXT || ev == XmlReader.CDSECT || ev == XmlReader.ENTITY_REF) sb.append(p.text ?: "")
            if (ev == XmlReader.END_DOCUMENT) break
            if (ev == XmlReader.END_TAG && p.depth == depth) break
        }
        return sb.toString()
    }

    /**
     * "20261027203000 +0100" -> epoch ms. Without offset the time is UTC, as XMLTV says. Read by hand: twice per
     * programme, half a million times for a big guide, where a regular expression and a calendar made it slow on a TV.
     */
    fun parseTime(value: String?): Long? {
        val v = value?.trim() ?: return null
        if (v.length < 12) return null
        for (i in 0 until 12) if (v[i] !in '0'..'9') return null
        fun num(from: Int, to: Int): Int { var n = 0; for (i in from until to) n = n * 10 + (v[i] - '0'); return n }
        // Lenient, as java.util.Calendar was: "240000" is midnight the next day, day 32 the 1st of the next month
        // (some providers write them so).
        val sec = if (v.length >= 14 && v[12] in '0'..'9' && v[13] in '0'..'9') num(12, 14) else 0
        val months = num(4, 6) - 1
        val year = num(0, 4) + months.floorDiv(12)
        val day = daysFromCivil(year, months.mod(12) + 1) + num(6, 8) - 1
        var ms = day * 86_400_000L + (num(8, 10) * 3600L + num(10, 12) * 60L + sec) * 1000
        // The offset at the end: "+0100" or "+01:00".
        var end = v.length
        val colon = end >= 6 && v[end - 3] == ':'
        val signAt = end - if (colon) 6 else 5
        if (signAt >= 12 && (v[signAt] == '+' || v[signAt] == '-')) {
            val h = signAt + 1
            val m = if (colon) end - 2 else h + 2
            if (v[h] in '0'..'9' && v[h + 1] in '0'..'9' && v[m] in '0'..'9' && v[m + 1] in '0'..'9') {
                val offset = (num(h, h + 2) * 60 + num(m, m + 2)) * 60_000L
                ms -= if (v[signAt] == '-') -offset else offset
            }
        }
        return ms
    }

    /** Days from 1970-01-01 to the first of the month (Howard Hinnant's algorithm). */
    private fun daysFromCivil(year: Int, month: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = y.floorDiv(400)
        val yoe = y - era * 400
        val doy = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }
}
