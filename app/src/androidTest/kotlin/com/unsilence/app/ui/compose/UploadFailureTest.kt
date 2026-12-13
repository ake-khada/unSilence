package com.unsilence.app.ui.compose

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.data.blossom.AttachmentQuality
import com.unsilence.app.data.blossom.ImageCompressor
import com.unsilence.app.data.blossom.uploadFailureMessage
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.theme.UnsilenceTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class UploadFailureTest {
    @get:Rule val ui = createComposeRule()

    @Test fun undecodableImageKeepsItsLocalReason() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = File.createTempFile("incomplete", ".jpg", context.cacheDir)
        try {
            image.writeText("bad image")
            val failure = runCatching {
                ImageCompressor(context).prepareImage(Uri.fromFile(image), "image/jpeg", 512, 85)
            }.exceptionOrNull()
            assertEquals("Could not decode image", failure?.uploadFailureMessage())
        } finally {
            image.delete()
        }
    }

    @Test fun failureFitsAtLargeTextAndRetryRequiresATap() {
        val reason = "This server doesn’t support this file type."
        val state = AttachmentState.Failed(
            Uri.EMPTY, "local", "photo.jpg", 500L, AttachmentQuality.HIGH, reason,
        )
        var retries = 0
        val selected = mutableListOf<AttachmentQuality>()
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                UnsilenceTheme(AppTextSize.Larger, dark = false) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        AttachmentBlock(state, {}, { retries++ }, { error("Unexpected upload") }, { selected += it })
                    }
                }
            }
        }
        val layout = mutableListOf<TextLayoutResult>()
        ui.onNodeWithText(reason).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertFalse(layout.single().hasVisualOverflow)
        ui.onNodeWithText("High").assertIsSelected()
        for (quality in AttachmentQuality.entries) {
            val label = quality.displayLabel()
            val chip = ui.onNodeWithText(label).performScrollTo().assertIsDisplayed()
            val text = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(text) }
            val line = text.single()
            assertEquals(1, line.lineCount)
            assertEquals(label.length, line.getLineEnd(0, visibleEnd = true))
            assertTrue(line.getLineRight(0) <= line.size.width)
            chip.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        }
        ui.runOnIdle {
            assertEquals(AttachmentQuality.entries.toList(), selected)
            assertEquals(0, retries)
        }
        ui.onNodeWithText("Retry").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        ui.runOnIdle { assertEquals(1, retries) }
    }
}
