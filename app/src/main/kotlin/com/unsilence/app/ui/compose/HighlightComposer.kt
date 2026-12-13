package com.unsilence.app.ui.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.data.model.eventAddressableCoordinate
import com.unsilence.app.data.model.markdown.MdBlock
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.feed.articleForHighlight
import com.unsilence.app.ui.markdown.flattenMdInlines
import com.unsilence.app.ui.theme.*
import kotlinx.coroutines.CancellationException

internal val LocalOpenHighlight = staticCompositionLocalOf<((String) -> Unit)?> { null }
internal const val MAX_HIGHLIGHT_CHARS = 2_000

/** Passages are read-only and stay out of saved state and drafts. */
internal class HighlightEdit(
    private val event: HighlightSource.Event?,
    val passages: List<String>,
    val sensitive: Boolean,
) {
    constructor(eventId: String, author: String, coordinate: String?, passages: List<String>, sensitive: Boolean) :
        this(HighlightSource.Event(eventId, author, coordinate), passages, sensitive)

    val eventId get() = event?.id
    var citation by mutableStateOf("")
    var comment by mutableStateOf("")
    var passageIndex by mutableIntStateOf(if (passages.size == 1) 0 else -1)
    var excerpt by mutableStateOf<String?>(null)
        private set

    fun select(range: TextRange) {
        val text = passages[passageIndex]
        excerpt = if (range.collapsed) text else text.substring(range.min, range.max).trim().takeIf { it.isNotEmpty() }
    }

    fun changePassage() {
        excerpt = null
        if (passages.size > 1) passageIndex = -1
    }

    fun payloadState(now: Long): PublishPayloadState? {
        val quote = excerpt ?: return null
        val passage = passages.getOrNull(passageIndex) ?: return null
        if (quote !in passage || comment.length > ParseLimits.MAX_NOTE_PARSE_CHARS) return null
        return PublishPayloadState(
            now, listOf(PublishBlock.Text(comment)),
            PublishTarget.Highlight(event ?: externalHighlightSource(citation) ?: return null, passage, quote),
            extractPublishMentionPubkeys(comment), emptySet(), emptyMap(), sensitive,
        )
    }
}

private fun MutableList<String>.addPassage(text: String) {
    var start = 0
    while (start < text.length) {
        var end = (start + MAX_HIGHLIGHT_CHARS).coerceAtMost(text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        text.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(::add)
        start = end
    }
}

internal fun sharedHighlightEdit(text: String, sensitive: Boolean): HighlightEdit? {
    if (text.isBlank() || text.length > ParseLimits.MAX_NOTE_PARSE_CHARS) return null
    val passages = buildList<String> { addPassage(text) }
    return HighlightEdit(null, passages, sensitive)
}

/** Called only when the user asks to highlight, on the same dispatcher as the reader. */
internal fun highlightEdit(source: NostrEvent): HighlightEdit? {
    val passages = mutableListOf<String>()
    fun add(text: String) = passages.addPassage(text)
    fun visit(blocks: List<MdBlock>) {
        for (block in blocks) when (block) {
            is MdBlock.Heading -> add(flattenMdInlines(block.inlines))
            is MdBlock.Paragraph -> add(flattenMdInlines(block.inlines))
            is MdBlock.BlockQuote -> visit(block.blocks)
            is MdBlock.ListBlock -> block.items.forEach(::visit)
            is MdBlock.CodeBlock -> add(block.code)
            is MdBlock.Table -> {
                block.table.columns.forEach { add(flattenMdInlines(it.header)) }
                block.table.rows.forEach { row -> row.cells.forEach { add(flattenMdInlines(it)) } }
            }
            MdBlock.HorizontalRule, is MdBlock.Image -> Unit
        }
    }
    when (source.kind) {
        1 -> source.content.take(ParseLimits.MAX_NOTE_PARSE_CHARS).lineSequence().forEach(::add)
        30023 -> {
            val article = try {
                articleForHighlight(source.id, source.content)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return null
            }
            if (article.truncated) return null
            visit(article.blocks)
        }
        else -> return null
    }
    if (passages.isEmpty()) return null
    val d = source.tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1)
    return HighlightEdit(
        source.id, source.pubkey, eventAddressableCoordinate(source.kind, source.pubkey, d),
        passages, source.hasContentWarning,
    )
}

@Composable
internal fun ColumnScope.HighlightEditor(
    edit: HighlightEdit?,
    initialized: Boolean,
    onPost: () -> Unit,
    author: @Composable () -> Unit,
) {
    if (edit == null) {
        if (initialized) Text("No text available to highlight", Modifier.padding(Spacing.medium), color = TextSecondary)
        return
    }
    val body = Modifier.fillMaxWidth().weight(1f)
    var revealed by remember(edit) { mutableStateOf(!edit.sensitive) }
    val passage = edit.passages.getOrNull(edit.passageIndex)
    val excerpt = edit.excerpt
    when {
        !revealed -> TextButton(onClick = { revealed = true }) { Text("Sensitive content · Show text") }
        passage == null -> {
            Text("Choose a passage", Modifier.padding(Spacing.medium), style = AppTextStyles.bodySmall, color = TextSecondary)
            LazyColumn(body) {
                itemsIndexed(edit.passages) { index, text ->
                    Text(
                        text, Modifier.fillMaxWidth().clickable { edit.passageIndex = index }
                            .heightIn(min = 48.dp).padding(AppType.card.side),
                        style = AppTextStyles.body, color = TextPrimary, maxLines = 5, overflow = TextOverflow.Ellipsis,
                    )
                    HorizontalDivider(color = TextSecondary.copy(alpha = 0.2f))
                }
            }
        }
        excerpt == null -> {
            var range by remember(passage) { mutableStateOf(TextRange.Zero) }
            ComposerBody(body) {
                Text("Select text or use the whole passage", style = AppTextStyles.bodySmall, color = TextSecondary)
                BasicTextField(
                    value = TextFieldValue(passage, range),
                    onValueChange = { range = it.selection },
                    modifier = Modifier.fillMaxWidth(),
                    readOnly = true,
                    textStyle = AppTextStyles.body.copy(color = TextPrimary),
                )
            }
            ComposerActions {
                if (edit.passages.size > 1) {
                    TextButton(onClick = edit::changePassage) { Text("Back") }
                }
                Spacer(Modifier.weight(1f))
                ComposerButton(
                    if (range.collapsed) "Use whole passage" else "Use selection",
                    enabled = range.collapsed || passage.substring(range.min, range.max).isNotBlank(),
                ) { edit.select(range) }
            }
        }
        else -> {
            val validSource = remember(edit, edit.citation) { externalHighlightSource(edit.citation) != null }
            ComposerBody(body) {
                author()
                if (edit.eventId == null) {
                    val notice = LocalShowSnackbar.current
                    OutlinedTextField(
                        value = edit.citation,
                        onValueChange = {
                            if (it.length <= MAX_CITATION_CHARS) edit.citation = it else notice("Source is too long.")
                        },
                        label = { Text("Source (optional)") },
                        placeholder = { Text("Title and author, link or ISBN") },
                        singleLine = true,
                        isError = !validSource,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!validSource) Text("Check the source or ISBN.", style = AppTextStyles.bodySmall, color = Like)
                }
                PlainComposerText("comment", edit.comment, "Add a comment (optional)", autoFocus = false) {
                    edit.comment = it
                }
                Text(excerpt, style = AppTextStyles.body, color = TextSecondary)
            }
            ComposerActions {
                TextButton(onClick = edit::changePassage) { Text("Change selection") }
                Spacer(Modifier.weight(1f))
                ComposerButton("Post", validSource, onPost)
            }
        }
    }
}
