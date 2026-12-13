package com.unsilence.app.ui.compose

import androidx.compose.runtime.Immutable
import com.unsilence.app.ui.feed.previewHostLabel
import com.unsilence.app.ui.navigation.containsSensitiveShare

/** NIP-84 distinguishes the cited source from links and people mentioned in a comment. */
@Immutable
sealed interface HighlightSource {
    data class Event(val id: String, val author: String, val coordinate: String?) : HighlightSource
    data class Citation(val text: String) : HighlightSource
    data class Book(val isbn: String) : HighlightSource
    data object Unspecified : HighlightSource
}

internal const val MAX_CITATION_CHARS = 2048
private val isbnPrefix = Regex("""^isbn(?:-1[03])?(?:\s*:\s*|\s+|$)""", RegexOption.IGNORE_CASE)

internal fun externalHighlightSource(input: String): HighlightSource? {
    val text = input.trim()
    if (text.isEmpty()) return HighlightSource.Unspecified
    if (text.length > MAX_CITATION_CHARS || text.any(Char::isISOControl) || containsSensitiveShare(text)) return null

    val prefix = isbnPrefix.find(text)
    if (prefix != null || (text.length >= 10 && text.all { it in "0123456789-Xx " })) {
        val isbn = text.drop(prefix?.value?.length ?: 0).filterNot { it == '-' || it == ' ' }.uppercase()
        return if (validIsbn(isbn)) HighlightSource.Book(isbn) else null
    }
    if ("://" in text && (previewHostLabel(text) == null || '@' in text.substringAfter("://").substringBefore('/'))) {
        return null
    }
    return HighlightSource.Citation(text)
}

private fun validIsbn(isbn: String): Boolean {
    if (isbn.length == 10) {
        var sum = 0
        for ((i, c) in isbn.withIndex()) {
            val digit = if (i == 9 && c == 'X') 10 else c.digitToIntOrNull() ?: return false
            sum += digit * (10 - i)
        }
        return sum % 11 == 0
    }
    if (isbn.length != 13 || !(isbn.startsWith("978") || isbn.startsWith("979"))) return false
    var sum = 0
    for ((i, c) in isbn.withIndex()) {
        val digit = c.digitToIntOrNull() ?: return false
        sum += digit * if (i % 2 == 0) 1 else 3
    }
    return sum % 10 == 0
}
