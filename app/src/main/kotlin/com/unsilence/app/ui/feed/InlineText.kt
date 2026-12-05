package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.AppColors
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.unsilence.app.ui.theme.AppType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.Constraints
import coil3.compose.AsyncImage
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.model.Segment
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Bound background profile hydration for mention-heavy/spam notes. Every
 *  mention still renders and remains tappable; unresolved names use npub. */
private const val MAX_INLINE_MENTION_PREFETCH = 8

/** Exact preflight result, shared by every text block in a collapsed card. */
internal data class InlineTextLayout(val lineCount: Int = 0, val hasOverflow: Boolean = false)

/**
 * Renders pre-parsed segments as rich text with inline @mention links,
 * clickable URLs, and tappable #hashtag pills.
 *
 * Walks [Segment.Text], [Segment.MentionPubkey], [Segment.Link], and
 * [Segment.Hashtag] in order, building an AnnotatedString. Links render as
 * cyan clickable text. Hashtags render as BrandDeep tappable text.
 * [kind] is the trusted effective kind; notes/comments receive bounded light
 * formatting, including inside blockquotes and compact embedded surfaces.
 *
 * Non-text segments (Image, Video, YouTube, QuoteEvent, QuoteAddress)
 * are silently skipped — they render in their own composables.
 */
@Composable
internal fun InlineText(
    segments: List<Segment>,
    kind: Int,
    lookupProfile: (suspend (String) -> UserEntity?)?,
    onAuthorClick: (String) -> Unit,
    onHashtagClick: (String) -> Unit,
    onTextClick: () -> Unit,
    customEmojis: Map<String, String> = emptyMap(),
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign? = null,
    overflowWidthPx: Int? = null,
    textColor: Color? = null, // null = default onSurface; blockquotes pass TextSecondary
): InlineTextLayout {
    val type = AppType
    // Extract text-renderable segments only
    val textSegments = remember(segments) {
        segments.filter { it is Segment.Text || it is Segment.MentionPubkey || it is Segment.Link || it is Segment.Hashtag }
    }

    // No text content at all — skip rendering
    if (textSegments.isEmpty()) return InlineTextLayout()

    // Extract unique mention pubkeys for batch resolution
    val mentionPubkeys = remember(textSegments) {
        textSegments.filterIsInstance<Segment.MentionPubkey>().map { it.pubkeyHex }.distinct()
    }

    val hasLinks = remember(textSegments) {
        textSegments.any { it is Segment.Link }
    }

    val hasHashtags = remember(textSegments) {
        textSegments.any { it is Segment.Hashtag }
    }

    // No mentions AND no links AND no hashtags AND no custom emoji — plain Text (fast path)
    if (mentionPubkeys.isEmpty() && !hasLinks && !hasHashtags && customEmojis.isEmpty()) {
        val plainText = remember(textSegments, type, kind) {
            formatNoteText(AnnotatedString(textSegments.joinToString("") { (it as Segment.Text).text }), kind, type)
        }
        return MeasuredInlineText(
            text      = plainText,
            color     = textColor ?: MaterialTheme.colorScheme.onSurface,
            maxLines  = maxLines,
            overflow  = overflow,
            textAlign = textAlign,
            overflowWidthPx = overflowWidthPx,
            modifier  = modifier.clickable { onTextClick() },
        )
    }

    // Resolve display names reactively
    var profileMap by remember(mentionPubkeys) {
        mutableStateOf(emptyMap<String, UserEntity?>())
    }
    LaunchedEffect(mentionPubkeys) {
        if (lookupProfile != null && mentionPubkeys.isNotEmpty()) {
            profileMap = coroutineScope {
                mentionPubkeys.take(MAX_INLINE_MENTION_PREFETCH).map { hex ->
                    async { hex to lookupProfile(hex) }
                }.awaitAll().toMap()
            }
        }
    }

    val colors = AppColors
    val annotatedText = remember(colors, textSegments, type, kind, profileMap, onAuthorClick, onHashtagClick, customEmojis) {
        buildAnnotatedString {
            for (segment in textSegments) {
                when (segment) {
                    is Segment.Text -> {
                        if (customEmojis.isEmpty()) {
                            append(segment.text)
                        } else {
                            appendTextWithEmoji(segment.text, customEmojis)
                        }
                    }
                    is Segment.MentionPubkey -> {
                        val profile = profileMap[segment.pubkeyHex]
                        val npubFallback = runCatching {
                            NPub.create(segment.pubkeyHex).take(16) + "…"
                        }.getOrDefault("${segment.pubkeyHex.take(8)}…")
                        val displayName = profile?.displayName?.takeIf { it.isNotBlank() }
                            ?: profile?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
                            ?: npubFallback

                        appendMentionSpan(colors, segment.pubkeyHex, displayName, onAuthorClick)
                    }
                    is Segment.Link -> {
                        appendLinkSpan(colors, segment.url)
                    }
                    is Segment.Hashtag -> {
                        appendHashtagSpan(colors, segment.tag, onHashtagClick)
                    }
                    else -> { /* skip non-text segments */ }
                }
            }
        }.let { formatNoteText(it, kind, type) }
    }

    val emojiInlineContent = remember(customEmojis) {
        if (customEmojis.isEmpty()) emptyMap()
        else customEmojis.mapValues { (_, url) ->
            InlineTextContent(
                placeholder = Placeholder(
                    width = 1.2.em,
                    height = 1.2.em,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.Center,
                ),
            ) {
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    return MeasuredInlineText(
        text         = annotatedText,
        inlineContent = emojiInlineContent,
        color        = textColor ?: MaterialTheme.colorScheme.onSurface,
        maxLines     = maxLines,
        overflow     = overflow,
        textAlign    = textAlign,
        overflowWidthPx = overflowWidthPx,
        modifier     = modifier.clickable { onTextClick() },
    )
}

/** One rich-text build feeds both preflight and rendering, including emoji dimensions. */
@Composable
private fun MeasuredInlineText(
    text: AnnotatedString,
    color: Color,
    maxLines: Int,
    overflow: TextOverflow,
    textAlign: TextAlign?,
    overflowWidthPx: Int?,
    modifier: Modifier,
    inlineContent: Map<String, InlineTextContent> = emptyMap(),
): InlineTextLayout {
    val baseStyle = MaterialTheme.typography.bodyLarge
    val style = remember(baseStyle, textAlign) {
        baseStyle.copy(textAlign = textAlign ?: TextAlign.Unspecified)
    }
    val measured = if (overflowWidthPx != null && maxLines != Int.MAX_VALUE) {
        val measurer = rememberTextMeasurer(cacheSize = 1)
        val placeholders = remember(text, inlineContent) {
            inlineEmojiPlaceholders(text, inlineContent.mapValues { it.value.placeholder })
        }
        measurer.measure(
            text = text,
            style = style,
            maxLines = maxLines,
            overflow = overflow,
            placeholders = placeholders,
            constraints = Constraints(maxWidth = overflowWidthPx.coerceAtLeast(0)),
        )
    } else null
    Text(
        text = text,
        inlineContent = inlineContent,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier,
    )
    return InlineTextLayout(measured?.lineCount ?: 0, measured?.hasVisualOverflow ?: false)
}

private const val INLINE_EMOJI_MEASURE_TAG = "unsilence.inlineEmoji"

internal fun inlineEmojiPlaceholders(
    text: AnnotatedString,
    placeholders: Map<String, Placeholder>,
): List<AnnotatedString.Range<Placeholder>> = text
    .getStringAnnotations(INLINE_EMOJI_MEASURE_TAG, 0, text.length)
    .mapNotNull { range ->
        placeholders[range.item]?.let { AnnotatedString.Range(it, range.start, range.end) }
    }

/**
 * Appends [text] to the receiver, substituting `:shortcode:` substrings with
 * inline content placeholders when the shortcode exists in [emojis].
 * Scans structurally for `:` pairs and checks against the emoji map directly —
 * no regex charset restrictions, handles spaces/hyphens/dots in shortcodes.
 * Unmatched colon patterns pass through as plain text.
 */
internal fun androidx.compose.ui.text.AnnotatedString.Builder.appendTextWithEmoji(
    text: String,
    emojis: Map<String, String>,
) {
    var cursor = 0
    while (cursor < text.length) {
        val openColon = text.indexOf(':', cursor)
        if (openColon == -1 || openColon + 2 >= text.length) break
        val closeColon = text.indexOf(':', openColon + 1)
        if (closeColon == -1) break
        val shortcode = text.substring(openColon + 1, closeColon)
        if (shortcode.isNotEmpty() && shortcode in emojis) {
            if (openColon > cursor) append(text.substring(cursor, openColon))
            // Own measurement annotation avoids depending on Foundation's internal tag.
            pushStringAnnotation(INLINE_EMOJI_MEASURE_TAG, shortcode)
            appendInlineContent(shortcode, ":$shortcode:")
            pop()
            cursor = closeColon + 1
        } else {
            // Not a known emoji — emit up to and including the opening colon, keep scanning
            append(text.substring(cursor, openColon + 1))
            cursor = openColon + 1
        }
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}
