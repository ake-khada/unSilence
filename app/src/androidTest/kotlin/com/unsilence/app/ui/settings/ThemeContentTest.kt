package com.unsilence.app.ui.settings

import android.view.WindowInsetsController
import android.view.inspector.WindowInspector
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.unsilence.app.data.model.Segment
import com.unsilence.app.data.model.markdown.MarkdownDocument
import com.unsilence.app.data.model.markdown.MdBlock
import com.unsilence.app.data.model.markdown.MdInline
import androidx.test.filters.SdkSuppress
import com.unsilence.app.ui.feed.EventMediaGrid
import com.unsilence.app.ui.feed.InlineText
import com.unsilence.app.ui.markdown.MarkdownContent
import com.unsilence.app.ui.theme.DarkPalette
import com.unsilence.app.ui.theme.LightPalette
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ThemeContentTest {
    @get:Rule val ui = createComposeRule()

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun fullScreenPhotoUsesLightSystemIconsOverItsDarkWindow() {
        val image = Segment.Image("android.resource://android/drawable/ic_menu_gallery", 1f)
        ui.setContent { UnsilenceTheme(dark = false) { EventMediaGrid(listOf(image)) } }
        val host = ui.runOnIdle { WindowInspector.getGlobalWindowViews().single { it.hasWindowFocus() } }
        val hostAppearance = ui.runOnIdle { host.windowInsetsController!!.systemBarsAppearance }
        ui.onNode(hasClickAction()).performClick()
        ui.onNodeWithContentDescription("Close").assertIsDisplayed()
        val darkIcons = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        ui.waitUntil(5_000) {
            ui.runOnUiThread {
                WindowInspector.getGlobalWindowViews().any {
                    it !== host && it.hasWindowFocus() && it.windowInsetsController?.systemBarsAppearance?.and(darkIcons) == 0
                }
            }
        }
        ui.onNodeWithContentDescription("Close").performClick()
        ui.waitUntil(5_000) { ui.runOnUiThread { host.hasWindowFocus() } }
        ui.runOnIdle { assertEquals(hostAppearance, host.windowInsetsController!!.systemBarsAppearance) }
    }

    @Test fun visibleFeedAndArticleLinksRecolorWithoutReplacingTheirContent() {
        val dark = mutableStateOf(true)
        val note = listOf(Segment.Hashtag("ferry"))
        val url = "https://example.org/ferry"
        val article = MarkdownDocument(listOf(MdBlock.Paragraph(listOf(MdInline.Link(url, listOf(MdInline.Text("Timetable")))))))
        ui.setContent {
            UnsilenceTheme(dark = dark.value) {
                Column {
                    InlineText(note, 1, null, {}, {}, {})
                    MarkdownContent(article, {})
                }
            }
        }
        for (isDark in listOf(true, false, true)) {
            ui.runOnIdle { dark.value = isDark }
            for (label in listOf("#ferry", "Timetable")) {
                val text = ui.onNodeWithText(label, useUnmergedTree = true)
                    .fetchSemanticsNode().config[SemanticsProperties.Text].single()
                val link = text.getLinkAnnotations(0, text.length).single().item
                assertEquals((if (isDark) DarkPalette else LightPalette).brandDeep, link.styles?.style?.color)
            }
        }
    }
}
