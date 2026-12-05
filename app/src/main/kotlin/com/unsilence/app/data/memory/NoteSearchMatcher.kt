package com.unsilence.app.data.memory

import java.lang.Character.UnicodeScript

/** Literal case-insensitive matching on the original bodies, without normalization or token copies. */
internal fun containsNoteSearchText(content: String, query: String): Boolean {
    if (query.isEmpty()) return true
    var start = content.indexOf(query, ignoreCase = true)
    if (start < 0) return false
    val left = needsWordBoundary(query.codePointAt(0))
    val right = needsWordBoundary(query.codePointBefore(query.length))
    while (start >= 0) {
        val end = start + query.length
        if ((!left || start == 0 || !isWordPart(content.codePointBefore(start))) &&
            (!right || end == content.length || !isWordPart(content.codePointAt(end)))) return true
        start = content.indexOf(query, start + 1, ignoreCase = true)
    }
    return false
}

private fun isWordPart(point: Int): Boolean = Character.isLetterOrDigit(point) ||
    when (Character.getType(point)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(), Character.CONNECTOR_PUNCTUATION.toInt() -> true
        else -> false
    }

private fun needsWordBoundary(point: Int): Boolean {
    if (!isWordPart(point)) return false
    if (point < 128) return true
    // Keep text searchable in scripts that commonly run words together.
    return when (UnicodeScript.of(point)) {
        UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL,
        UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER, UnicodeScript.MYANMAR -> false
        else -> true
    }
}
