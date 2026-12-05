package com.unsilence.app.ui.theme

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unsilence.app.domain.model.AppTextSize
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSizeTest {
    @Test fun allTypeRolesPreserveTheirNominalGeometryAtDefaultAndScaleTogether() {
        for (choice in AppTextSize.entries) {
            val type = TypeScale(choice)
            val sizes = listOf(type.zapBadge, type.caption, type.footnote, type.bodySmall, type.body,
                type.bodyLarge, type.subheading, type.heading, type.title, type.display)
            assertEquals(listOf(8, 11, 12, 13, 14, 15, 16, 18, 22, 24).map { (it * choice.factor).sp }, sizes)
            val styles = with(type.styles) {
                listOf(caption, footnote, bodySmall, body, bodyLarge, subheading, heading, title, author, metadata)
            }
            val material = with(type.material) {
                listOf(displayLarge, displayMedium, displaySmall, headlineLarge, headlineMedium, headlineSmall,
                    titleLarge, titleMedium, titleSmall, bodyLarge, bodyMedium, bodySmall, labelLarge, labelMedium, labelSmall)
            }
            val fonts = listOf(11f, 12f, 13f, 14f, 15f, 16f, 18f, 22f, 14f, 10.5f,
                24f, 24f, 22f, 22f, 18f, 16f, 22f, 16f, 14f, 15f, 14f, 13f, 14f, 12f, 11f)
            val lines = listOf(16, 16, 18, 20, 22, 24, 26, 30, 20, 16,
                32, 32, 30, 30, 26, 24, 30, 24, 20, 22, 20, 18, 20, 16, 16)
            assertEquals(fonts.map { (it * choice.factor).sp }, (styles + material).map { it.fontSize })
            assertEquals(lines.map { (it * choice.factor).sp }, (styles + material).map { it.lineHeight })
        }
    }

    @Test fun cardProportionsAtEveryStop() {
        val expected = listOf(
            listOf(28, 17, 11, 7, 4), listOf(32, 20, 12, 8, 5), listOf(36, 22, 14, 9, 6),
        )
        for (size in AppTextSize.entries) {
            val card = TypeScale(size).card
            assertEquals(size.name, expected[size.ordinal].map { it.dp },
                listOf(card.avatar, card.actionIcon, card.side, card.gap, card.inlineGap))
        }
    }

    @Test fun appTextUsesTheSharedFontScale() {
        val sources = File("src/main/kotlin")
        assertTrue("Expected Android module source directory", sources.isDirectory)
        // The theme converts nominal values into Android sp once, before platform font scaling.
        val scaleFile = File(sources, "com/unsilence/app/ui/theme/Theme.kt")
        val rawSp = Regex("""\.sp\b""")
        val outsideScale = sources.walkTopDown().filter { it.extension == "kt" && it != scaleFile }
            .filter { rawSp.containsMatchIn(it.readText()) }.map { it.relativeTo(sources).path }.toList()
        assertTrue("Use AppType, AppTextStyles or appSp in $outsideScale", outsideScale.isEmpty())
    }
}
