package com.unsilence.app.data.model

import androidx.compose.runtime.Immutable

/** The subject of a NIP-84 highlight is attribution, never a reply parent. */
@Immutable
data class HighlightInfo(
    val eventId: String?,
    val address: String?,
    val external: String?,
    val structured: String?,
    val contributors: List<Contributor>,
    val context: String?,
) {
    @Immutable
    data class Contributor(val pubkey: String, val editor: Boolean)
}

private val highlightId = Regex("[0-9a-f]{64}")

internal fun highlightComment(tags: List<List<String>>): String? =
    tags.firstOrNull { it.firstOrNull() == "comment" }?.getOrNull(1)?.take(ParseLimits.MAX_NOTE_PARSE_CHARS)

internal fun highlightContext(tags: List<List<String>>, excerpt: String): String? {
    if (excerpt.length >= 2048 || excerpt.isBlank()) return null
    return tags.firstOrNull { it.firstOrNull() == "context" }?.getOrNull(1)
        ?.takeIf { it.length in (excerpt.length + 1)..2048 && excerpt in it }
}

internal fun parseHighlight(tags: List<List<String>>, excerpt: String): HighlightInfo {
    var id: String? = null
    var address: String? = null
    var source: String? = null
    var fallback: String? = null
    var structured: String? = null
    val contributors = linkedSetOf<HighlightInfo.Contributor>()
    for (tag in tags) {
        val value = tag.getOrNull(1) ?: continue
        if (value.isBlank() || tag.last() == "mention") continue
        when (tag[0]) {
            "e" -> if (id == null && highlightId.matches(value)) id = value
            "a" -> if (address == null && value.length <= 2048) address = value
            "r" -> if (value.length <= 2048) {
                if (tag.last() == "source" && source == null) source = value
                else if (tag.size == 2 && fallback == null) fallback = value
            }
            "i" -> if (structured == null && value.length <= 2048) structured = value
            "p" -> if (contributors.size < 4 && highlightId.matches(value)) {
                contributors += HighlightInfo.Contributor(value, tag.last() == "editor")
            }
        }
    }
    return HighlightInfo(id, address, source ?: fallback, structured, contributors.toList(), highlightContext(tags, excerpt))
}
