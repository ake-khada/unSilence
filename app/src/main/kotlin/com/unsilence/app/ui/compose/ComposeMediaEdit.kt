package com.unsilence.app.ui.compose

import androidx.compose.ui.text.TextRange

internal data class ComposeMediaEdit(
    val blocks: List<ComposeBlock>,
    val cursor: Pair<String, TextRange>?,
)

/** Older drafts and a multiple-file picker selection can contain adjacent media. */
internal fun List<ComposeBlock>.withMediaTextFields(): List<ComposeBlock> = buildList {
    for (block in this@withMediaTextFields) {
        if (block is ComposeBlock.Attachment && lastOrNull() is ComposeBlock.Attachment) add(ComposeBlock.Text(""))
        add(block)
    }
    if (lastOrNull() !is ComposeBlock.Text) add(ComposeBlock.Text(""))
}

internal fun insertEditorMedia(
    blocks: List<ComposeBlock>,
    media: List<ComposeBlock.Attachment>,
    cursor: Pair<String, TextRange>?,
): ComposeMediaEdit {
    val index = blocks.indexOfFirst { it is ComposeBlock.Text && it.id == cursor?.first }
        .takeIf { it >= 0 } ?: blocks.lastIndex
    val current = blocks.getOrNull(index) as? ComposeBlock.Text
    val text = current?.content.orEmpty()
    val offset = if (current != null && current.id == cursor?.first) {
        cursor.second.min.coerceIn(0, text.length)
    } else text.length
    // Keep selected text after the attachment. A new field takes focus at the start of the suffix.
    val tail = ComposeBlock.Text(text.substring(offset))
    val updated = buildList {
        if (current == null) addAll(blocks) else {
            addAll(blocks.subList(0, index))
            if (offset > 0) add(if (offset == text.length) current else ComposeBlock.Text(text.substring(0, offset)))
        }
        addAll(media)
        add(tail)
        if (current != null) addAll(blocks.subList(index + 1, blocks.size))
    }
    return ComposeMediaEdit(updated.withMediaTextFields(), tail.id to TextRange.Zero)
}

internal fun removeEditorMedia(
    blocks: List<ComposeBlock>,
    id: String,
    cursor: Pair<String, TextRange>?,
): ComposeMediaEdit {
    val index = blocks.indexOfFirst { it is ComposeBlock.Attachment && it.id == id }
    if (index < 0) return ComposeMediaEdit(blocks, null)
    val left = blocks.getOrNull(index - 1) as? ComposeBlock.Text
    val right = blocks.getOrNull(index + 1) as? ComposeBlock.Text
    if (left == null || right == null) return ComposeMediaEdit(blocks.filterNot { it.id == id }, null)
    val separator = if (left.content.isNotEmpty() && right.content.isNotEmpty()) "\n\n" else ""
    val merged = ComposeBlock.Text(left.content + separator + right.content)
    val mergedCursor = when (cursor?.first) {
        left.id -> cursor.second
        right.id -> {
            val offset = left.content.length + separator.length
            TextRange(offset + cursor.second.start, offset + cursor.second.end)
        }
        else -> null
    }
    return ComposeMediaEdit(
        blocks.take(index - 1) + merged + blocks.drop(index + 2),
        mergedCursor?.let { merged.id to it },
    )
}
