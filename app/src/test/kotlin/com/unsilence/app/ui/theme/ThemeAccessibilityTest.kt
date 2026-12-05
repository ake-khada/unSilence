package com.unsilence.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeAccessibilityTest {
    private fun contrastRatio(foreground: Color, background: Color): Float {
        val lighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    @Test
    fun `lowest emphasis text clears AA contrast on app surfaces`() {
        for (palette in listOf(DarkPalette, LightPalette)) {
            val textColors = listOf(palette.textPrimary, palette.textSecondary, palette.text3, palette.text4,
                palette.brand, palette.brandDeep, palette.zap, palette.mint, palette.like, palette.warn, palette.error)
            for (background in listOf(palette.background, palette.surface1, palette.surface2)) {
                for (text in textColors) assertTrue("$text on $background", contrastRatio(text, background) >= 4.5f)
            }
            if (palette === LightPalette) {
                for (muted in listOf(palette.mutedLabel, palette.mutedHint)) {
                    assertTrue(contrastRatio(muted, palette.surface2) >= 4.5f)
                }
            }
            for (accent in listOf(palette.brand, palette.brandDeep, palette.zap, palette.like)) {
                assertTrue("Button label on $accent", contrastRatio(palette.onAccent, accent) >= 4.5f)
            }
        }
    }

    @Test fun uiColorsAreDefinedInThePalette() {
        val ui = java.io.File("src/main/kotlin/com/unsilence/app/ui")
        assertTrue(ui.isDirectory)
        val literals = Regex("""\bColor\.(White|Black)\b|\bColor\(0x""")
        val outside = ui.walkTopDown().filter { it.extension == "kt" && it.name != "Color.kt" }
            .filter { literals.containsMatchIn(it.readText()) }.map { it.relativeTo(ui).path }.toList()
        assertTrue("Use the palette or a named fixed media color in $outside", outside.isEmpty())
    }

    @Test
    fun `material typography uses app scale`() {
        assertEquals(DefaultType.body, DefaultType.material.bodyMedium.fontSize)
        assertEquals(DefaultType.subheading, DefaultType.material.titleMedium.fontSize)
        assertEquals(DefaultType.caption, DefaultType.material.labelSmall.fontSize)
    }
}
