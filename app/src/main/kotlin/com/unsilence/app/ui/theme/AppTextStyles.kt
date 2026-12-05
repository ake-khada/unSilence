package com.unsilence.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

/** Shared geometry; surface-specific color/emphasis stays at the call site. */
@Immutable
internal class TextStyles(type: TypeScale) {
    val caption = TextStyle(fontSize = type.caption, lineHeight = type.scaledSp(16f))
    val footnote = TextStyle(fontSize = type.footnote, lineHeight = type.scaledSp(16f))
    val bodySmall = TextStyle(fontSize = type.bodySmall, lineHeight = type.scaledSp(18f))
    val body = TextStyle(fontSize = type.body, lineHeight = type.scaledSp(20f))
    val bodyLarge = TextStyle(fontSize = type.bodyLarge, lineHeight = type.scaledSp(22f))
    val subheading = TextStyle(fontSize = type.subheading, lineHeight = type.scaledSp(24f))
    val heading = TextStyle(fontSize = type.heading, lineHeight = type.scaledSp(26f))
    val title = TextStyle(fontSize = type.title, lineHeight = type.scaledSp(30f))

    internal val author = body.copy(fontWeight = FontWeight.SemiBold)
    internal val metadata = caption.copy(fontSize = type.scaledSp(10.5f), fontFamily = FontFamily.Monospace)
}
