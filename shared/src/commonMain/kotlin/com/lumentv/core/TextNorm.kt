package com.lumentv.core

/** Search key: lower case, accents removed, punctuation folded to single spaces. "Télé-Matin" -> "tele matin". */
fun normalize(text: String): String {
    // Unicode decomposition is the slow part: skip it for plain ASCII names, the usual case.
    val decomposed = if (text.all { it.code < 128 }) text else decomposeUnicode(text)
    val sb = StringBuilder(decomposed.length)
    var lastSpace = true
    for (c in decomposed) {
        when {
            c.category == CharCategory.NON_SPACING_MARK -> Unit
            c.isLetterOrDigit() -> { sb.append(c.lowercaseChar()); lastSpace = false }
            !lastSpace -> { sb.append(' '); lastSpace = true }
        }
    }
    return sb.toString().trim()
}

/** Removes the quality / region tags providers add, to compare channel names: "FR| TF1 HD" -> "tf1". */
fun channelKeyName(name: String): String {
    val n = normalize(plainLetters(name).replace(countryPrefix, ""))
    return n.split(' ')
        .filterNot { it in qualityTags }
        .joinToString(" ")
        .ifBlank { normalize(name) }
}

/** What stands for a channel without its logo: "FR| FRANCE 2 HD" -> "F2", "FR| ARTE" -> "ARTE", "FR| PARIS PREMIERE" -> "PP". */
fun logoLetters(name: String): String {
    val words = channelKeyName(name).split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return "?"
    if (words.size == 1) return words[0].take(4).uppercase()
    return words.take(3).joinToString("") { w -> if (w[0].isDigit()) w.take(2) else w.take(1) }.uppercase()
}

private val countryPrefix = Regex("^\\s*[A-Za-z]{2,3}\\s*[|:]\\s*")
private val qualityTags = setOf("hd", "fhd", "uhd", "sd", "4k", "hevc", "h265", "h264", "1080p", "720p", "hq", "lq", "backup", "vip", "raw")

/**
 * Small raised letters some lists write their tags in ("FR: LIGUE1+ 4 ⱽᴵᴾ ᴴᴰ", "ᴿᴬᵂ", "⁴ᴷ") as plain ones: kept as
 * they were, "LIGUE1+ 4 ⱽᴵᴾ ᴴᴰ" was not the guide's "Ligue 1+ 4" and the game on it could not be played.
 */
fun plainLetters(text: String): String {
    if (text.all { it.code < 128 }) return text
    val sb = StringBuilder(text.length)
    for (c in text) {
        val i = RAISED_FROM.indexOf(c)
        sb.append(if (i >= 0) RAISED_TO[i] else c)
    }
    return sb.toString()
}

private const val RAISED_FROM = "ᴬᴮᴰᴱᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾᴿᵀᵁⱽᵂᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖʳˢᵗᵘᵛʷˣʸᶻ⁰¹²³⁴⁵⁶⁷⁸⁹"
private const val RAISED_TO = "ABDEGHIJKLMNOPRTUVWabcdefghijklmnoprstuvwxyz0123456789"
