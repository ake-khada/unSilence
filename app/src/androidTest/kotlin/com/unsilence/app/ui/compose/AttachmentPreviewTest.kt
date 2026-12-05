package com.unsilence.app.ui.compose

import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.MainActivity
import com.unsilence.app.data.blossom.AttachmentQuality
import com.unsilence.app.data.blossom.BlossomBlob
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.UnsilenceTheme
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AttachmentPreviewTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @SdkSuppress(minSdkVersion = 29)
    @Test fun pickedPhotoAndVideoOpenFromTheEditorAndReturnToTheSameText() {
        val activity = ui.activity
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev"))
        val resolver = activity.contentResolver
        val picked = mutableListOf<Uri>()
        val name = UUID.randomUUID().toString()
        val vm = ui.runOnIdle { ViewModelProvider(activity)[ComposeViewModel::class.java] }
        try {
            for ((collection, mime) in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/png",
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4")) {
                val suffix = mime.substringAfter('/')
                val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.$suffix")
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                }))
                picked += uri
                requireNotNull(resolver.openOutputStream(uri)).use { output ->
                    if (suffix == "png") {
                        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                        try { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { image.recycle() }
                    } else {
                        InstrumentationRegistry.getInstrumentation().context.assets.open("thumbnail-4k.mp4").use { it.copyTo(output) }
                    }
                }
            }
            ui.runOnUiThread { activity.setContent { UnsilenceTheme { ComposeScreen(viewModel = vm, onDismiss = {}) } } }
            ui.onNode(hasSetTextAction()).performTextInput("BeforeAfter")
            ui.onNode(hasSetTextAction()).performTextInputSelection(TextRange(6))
            ui.runOnIdle { vm.addAttachments(picked) }
            val middle = ui.onNode(hasSetTextAction() and hasText("Add text…"))
            val after = ui.onNode(hasSetTextAction() and hasText("After"))
            after.assertIsFocused().performTextInput("Immediately ")
            middle.performScrollTo().performClick().performTextInput("Between")
            ui.onNodeWithContentDescription("Preview $name.png").performScrollTo().performClick()
            ui.onNodeWithText("1 / 1").assertIsDisplayed()
            ui.onNode(hasAnyAncestor(isDialog()) and hasContentDescription("Close")).performClick()
            val midway = vm.blocks.value
            ui.onNodeWithContentDescription("Preview $name.mp4").performScrollTo().performClick()
            val close = ui.onNode(hasAnyAncestor(isDialog()) and hasContentDescription("Close"))
            close.assertIsDisplayed()
            fun dialogPlayer(): ExoPlayer {
                lateinit var player: ExoPlayer
                onView(isAssignableFrom(PlayerView::class.java)).check { view, error ->
                    if (error != null) throw error
                    player = (view as PlayerView).player as ExoPlayer
                }
                return player
            }
            val player = dialogPlayer()
            ui.waitUntil(15_000) { ui.runOnUiThread { player.playbackState in setOf(Player.STATE_READY, Player.STATE_ENDED) } }
            ui.runOnIdle { player.pause(); player.seekTo(300) }
            val scenario = ui.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { assertTrue(player.isReleased) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            close.assertIsDisplayed()
            val resumed = dialogPlayer()
            ui.waitUntil(10_000) { ui.runOnUiThread { resumed.playbackState == Player.STATE_READY } }
            ui.runOnIdle {
                assertFalse(resumed.playWhenReady)
                assertEquals(300, resumed.currentPosition)
            }
            close.performClick()
            ui.runOnIdle { assertTrue(resumed.isReleased) }
            assertEquals(midway, vm.blocks.value)
            assertEquals(listOf("Before", "Between", "Immediately After"), vm.blocks.value.filterIsInstance<ComposeBlock.Text>().map { it.content })
            assertTrue(vm.blocks.value.filterIsInstance<ComposeBlock.Attachment>().all { it.state is AttachmentState.Idle })
        } finally {
            picked.forEach { resolver.delete(it, null, null) }
        }
    }

    @Test fun missingLocalSourceUsesOnlyTheUploadedUrlOrShowsTheUnavailableNotice() {
        val resolver = ui.activity.contentResolver
        val missing = Uri.parse("content://com.unsilence.fixture.missing/media")
        val idle = AttachmentState.Idle(missing, "missing", "image.png", 123, AttachmentQuality.ORIGINAL)
        val blob = BlossomBlob("https://example.org/photo", "a".repeat(64), 123, "image/png")
        val uploaded = AttachmentState.Uploaded(missing, idle.id, idle.displayName, 123, idle.quality, blob)
        assertEquals(AttachmentPreviewSource(Uri.parse(blob.url), false), uploaded.previewSource(resolver))
        val notices = mutableListOf<String>()
        ui.runOnUiThread { ui.activity.setContent { UnsilenceTheme {
            CompositionLocalProvider(LocalShowSnackbar provides { notices.add(it) }) {
                AttachmentBlock(idle, onRemove = {}, onRetry = {}, onUpload = {}, onQualityChange = {})
            }
        } } }
        ui.onNodeWithContentDescription("Preview image.png").performClick()
        ui.waitUntil(5_000) { ui.runOnUiThread { notices == listOf("Attachment unavailable") } }
        ui.onNode(isDialog()).assertDoesNotExist()
    }
}
