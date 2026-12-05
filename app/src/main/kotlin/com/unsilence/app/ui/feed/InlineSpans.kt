package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.AppPalette
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import com.unsilence.app.ui.theme.BrandDeep

/**
 * Shared inline-span primitives for rich-text rendering. These are the single
 * source of truth for how a link / hashtag / mention looks and behaves so the
 * note path ([InlineText] over [com.unsilence.app.data.model.Segment]) and the
 * article path ([com.unsilence.app.ui.markdown.MarkdownContent] over
 * [com.unsilence.app.data.model.markdown.MdInline]) render identically — no
 * second inline renderer drifting out of sync.
 *
 * Each is an [AnnotatedString.Builder] extension so a block builder can append a
 * styled, tappable run mid-string.
 */

/**
 * Shared secondary-cyan URL span. Raw URL labels are compacted only for display;
 * authored address claims disclose a different destination origin. Rejected links
 * remain plain text; accepted [LinkAnnotation.Url] destinations stay untouched.
 */
internal fun AnnotatedString.Builder.appendLinkSpan(colors: AppPalette, url: String, text: String = url) {
    val label = contentLinkLabel(url, text) ?: run {
        append(text)
        return
    }
    withLink(
        LinkAnnotation.Url(
            url = url,
            styles = TextLinkStyles(
                style = SpanStyle(
                    color          = colors.brandDeep,
                    // Second, non-color affordance so links aren't color-only.
                    fontWeight     = FontWeight.Medium,
                    textDecoration = TextDecoration.None,
                ),
            ),
        ),
    ) {
        append(label)
    }
}

/** BrandDeep tappable `#tag`; [onTap] receives the bare tag (no `#`). */
internal fun AnnotatedString.Builder.appendHashtagSpan(colors: AppPalette, tag: String, onTap: (String) -> Unit) {
    withLink(
        LinkAnnotation.Clickable(
            tag = "hashtag:$tag",
            styles = TextLinkStyles(
                style = SpanStyle(
                    color          = colors.brandDeep,
                    // Second, non-color affordance so hashtags aren't color-only.
                    fontWeight     = FontWeight.Medium,
                    textDecoration = TextDecoration.None,
                ),
            ),
            linkInteractionListener = { onTap(tag) },
        ),
    ) {
        append("#$tag")
    }
}

/** Cyan medium-weight `@name` mention; [onTap] receives the pubkey hex. */
internal fun AnnotatedString.Builder.appendMentionSpan(
    colors: AppPalette,
    pubkeyHex: String,
    displayName: String,
    onTap: (String) -> Unit,
) {
    withLink(
        LinkAnnotation.Clickable(
            tag = pubkeyHex,
            styles = TextLinkStyles(
                style = SpanStyle(
                    color          = colors.brand,
                    fontWeight     = FontWeight.Medium,
                    textDecoration = TextDecoration.None,
                ),
            ),
            linkInteractionListener = { onTap(pubkeyHex) },
        ),
    ) {
        append("@$displayName")
    }
}
