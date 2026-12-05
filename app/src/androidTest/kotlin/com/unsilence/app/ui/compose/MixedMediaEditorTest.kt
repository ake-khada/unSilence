package com.unsilence.app.ui.compose

import android.net.Uri
import android.os.Build
import androidx.compose.ui.text.TextRange
import com.unsilence.app.data.blossom.AttachmentQuality
import com.unsilence.app.data.drafts.DraftStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.UUID
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.unsilence.app.MainActivity
import com.unsilence.app.data.drafts.Draft
import com.unsilence.app.data.drafts.DraftBlock
import com.unsilence.app.data.drafts.DraftContext
import com.unsilence.app.ui.theme.UnsilenceTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MixedMediaEditorTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun continueTypingDirectlyUnderThePhotoInAReopenedDraft() {
        val photo = DraftBlock.Attachment("https://example.org/photo.jpg", "a".repeat(64), 100, "image/jpeg")
        val draft = Draft("new", listOf(DraftBlock.Text("Above"), photo), false, 1, DraftContext.New)
        lateinit var vm: ComposeViewModel
        ui.runOnUiThread {
            val activity = ui.activity
            vm = ViewModelProvider(activity)[ComposeViewModel::class.java]
            activity.setContent { UnsilenceTheme { ComposeScreen(initialDraft = draft, viewModel = vm, onDismiss = {}) } }
        }
        val tail = ui.onNode(hasSetTextAction() and hasText("Add text…"))
        tail.performScrollTo().assertHeightIsAtLeast(48.dp).performClick().assertIsFocused().performTextInput("Below")
        ui.runOnIdle {
            assertEquals(listOf(DraftBlock.Text("Above"), photo, DraftBlock.Text("Below")), vm.blocks.value.map { it.toDraftBlock() })
        }
    }

    @Test fun legacyDraftWithoutACursorKeepsItsOriginalTypingPosition() {
        val activity = ui.activity
        val vm = ui.runOnIdle { ViewModelProvider(activity)[ComposeViewModel::class.java] }
        val photo = DraftBlock.Attachment("https://example.org/a.jpg", "a".repeat(64), 100, "image/jpeg")
        val gif = photo.copy(url = "https://example.org/b.gif", mimeType = "image/gif")
        for (original in listOf(listOf(photo, gif), listOf(photo, gif, DraftBlock.Text("After")))) {
            val draft = Draft("new", original, false, 1, DraftContext.New)
            runBlocking { withContext(Dispatchers.Main) { vm.restoreDraft(draft) } }
            val fields = vm.blocks.value.filterIsInstance<ComposeBlock.Text>()
            assertEquals(2, fields.size)
            val last = fields.last()
            assertEquals(last.id, vm.editorFocusId)
            assertEquals(TextRange(last.content.length), vm.selectionFor(last.id))
        }
    }

    @Test fun pickerSplitsAtSelectionAndRemovingMediaPreservesTextAndCaret() {
        val original = ComposeBlock.Text("BeforeAfter")
        val media = listOf("photo", "gif").map { id ->
            ComposeBlock.Attachment(AttachmentState.Idle(Uri.parse("content://fixture/$id"), id, id, 42, AttachmentQuality.ORIGINAL))
        }
        val added = insertEditorMedia(listOf(original), media, original.id to TextRange(9, 6))
        val before = added.blocks.first() as ComposeBlock.Text
        val after = added.blocks.last() as ComposeBlock.Text
        assertEquals("Before", before.content)
        assertEquals("After", after.content)
        assertEquals(media, added.blocks.filterIsInstance<ComposeBlock.Attachment>())
        assertEquals("", (added.blocks[2] as ComposeBlock.Text).content)
        assertEquals(after.id to TextRange.Zero, added.cursor)
        val oneLeft = removeEditorMedia(added.blocks, media.first().id, after.id to TextRange(2))
        val removed = removeEditorMedia(oneLeft.blocks, media.last().id, after.id to TextRange(2))
        val joined = removed.blocks.single() as ComposeBlock.Text
        assertEquals("Before\n\nAfter", joined.content)
        assertEquals(joined.id to TextRange(10), removed.cursor)
    }

    @Test fun savedMixedPostReopensAndConfirmsWithTheSameUrlsInTheSamePositions() {
        val activity = ui.activity
        val keys = activity.keyManager
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && activity.packageName.endsWith(".dev") && keys.getPublicKeyHex() == null)
        val owner = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val first = DraftBlock.Attachment("https://example.org/a.jpg", "a".repeat(64), 100, "image/jpeg")
        val second = DraftBlock.Attachment("https://example.org/b.gif", "b".repeat(64), 150, "image/gif")
        val draft = Draft(UUID.randomUUID().toString(), listOf(DraftBlock.Text("First"), first,
            DraftBlock.Text("Between"), second), false, 1, DraftContext.New)
        val tail = "More at https://example.org/story"
        var store: DraftStore? = null
        try {
            keys.saveAmberLogin(owner)
            val vm = ui.runOnIdle { ViewModelProvider(activity)[ComposeViewModel::class.java] }
            store = ComposeViewModel::class.java.getDeclaredField("draftStore").apply { isAccessible = true }.get(vm) as DraftStore
            ui.runOnUiThread { activity.setContent { UnsilenceTheme {
                ComposeScreen(initialDraft = draft, viewModel = vm, onDismiss = {})
            } } }
            ui.onNode(hasSetTextAction() and hasText("Add text…")).performScrollTo().performClick().performTextInput(tail)
            runBlocking {
                withContext(Dispatchers.Main) { assertEquals(DraftSaveResult.SAVED, vm.saveCurrentDraft()) }
            }
            val saved = requireNotNull(store.draft(owner, draft.key))
            assertEquals(draft.blocks + DraftBlock.Text(tail), saved.blocks)
            runBlocking { withContext(Dispatchers.Main) { vm.restoreDraft(saved) } }
            ui.runOnIdle {
                vm.requestPublish(isReply = false)
                val payload = (vm.sendState.value as SendState.Confirming).payload
                assertEquals(listOf("First", first.url, "Between", second.url, tail).joinToString("\n\n"), payload.content)
                assertEquals(listOf("url " + first.url, "url " + second.url), payload.tags.filter { it.first() == "imeta" }.map { it[1] })
            }
        } finally {
            runBlocking { store?.delete(owner, draft.key)?.await()?.getOrThrow() }
            if (keys.getPublicKeyHex() == owner) keys.clear()
        }
    }
}
