package com.unsilence.app.ui.compose

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unsilence.app.MainActivity
import com.unsilence.app.data.blossom.ImageCompressor
import com.unsilence.app.data.drafts.DraftStore
import com.unsilence.app.ui.navigation.AppDestination
import com.unsilence.app.ui.navigation.AppEntry
import com.unsilence.app.ui.navigation.checkedForEditor
import com.unsilence.app.ui.navigation.readSharedItem
import com.unsilence.app.ui.theme.UnsilenceTheme
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class SharedMediaTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun isolatedOnly() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && ui.activity.packageName.endsWith(".dev"))
        check(!ui.activity.keyManager.hasKey())
    }

    private fun send(uri: Uri, type: String = "image/*", caption: String? = null) =
        Intent(Intent.ACTION_SEND).setType(type).apply {
            putExtra(Intent.EXTRA_STREAM, uri)
            if (caption != null) putExtra(Intent.EXTRA_TEXT, caption)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri("fixture", uri)
        }

    // The test APK is a separate Android provider. Only a genuine activity grant makes it readable.
    private suspend fun source(type: String, temporary: Boolean = true): Uri {
        val result = CompletableDeferred<Uri?>()
        val fixture = UUID.randomUUID().toString()
        ui.runOnUiThread {
            val intent = Intent().setClassName(InstrumentationRegistry.getInstrumentation().context.packageName,
                DraftGrantFixtureActivity::class.java.name)
                .putExtra("fixture", fixture).putExtra("type", type).putExtra("temporary", temporary)
            ui.activity.activityResultRegistry.register(fixture, ActivityResultContracts.StartActivityForResult()) {
                result.complete(it.data?.data)
            }.launch(intent)
        }
        return requireNotNull(withTimeout(10_000) { result.await() })
    }

    @Test fun ambiguousSensitiveLocalAndUngrantedSharesFailBeforeEditing() = runBlocking {
        val other = Uri.parse("content://example.org/a")
        val own = Uri.parse("content://${ui.activity.packageName}.androidx-startup/a")
        val ungranted = Uri.parse("content://${ui.activity.packageName}.test.draft-fixture/" + UUID.randomUUID())
        for (intent in listOf(
            send(Uri.parse("file:///private.jpg")), send(Uri.parse("content://0@example.org/a")),
            send(other).setFlags(0), send(other).setAction(Intent.ACTION_SEND_MULTIPLE),
            send(other).setDataAndType(other, "image/*"),
            send(other).apply { clipData = ClipData.newRawUri(null, own) },
            send(other).apply { clipData!!.addItem(ClipData.Item(other)) },
            send(other).apply { clipData = ClipData.newIntent(null, Intent(Intent.ACTION_VIEW)) },
            send(other).putExtra(Intent.EXTRA_TEXT, "nsec1secret"), send(other).putExtra(Intent.EXTRA_TEXT, "x".repeat(20_001)),
            send(other).putExtra(Intent.EXTRA_HTML_TEXT, "<b>html</b>"),
            send(other, "application/octet-stream"),
        )) {
            val item = readSharedItem(intent)
            assertNull(item.text)
            assertNull(item.media)
        }
        assertNull(readSharedItem(send(own)).checkedForEditor(ui.activity))
        assertNull(readSharedItem(send(ungranted)).checkedForEditor(ui.activity))
        for (type in listOf("invalid", "oversize", "fake-video")) {
            val stream = source(type)
            val mime = if (type == "fake-video") "video/mp4" else "image/png"
            assertNull(readSharedItem(send(stream, mime)).checkedForEditor(ui.activity))
        }
    }

    @Test fun realVideoHasAnIdleAttachmentAndCaptionDoesNotNavigate() = runBlocking {
        val stream = source("video/mp4")
        assertNull(readSharedItem(send(stream)).checkedForEditor(ui.activity))
        val caption = "nostr:note1fixture"
        val request = readSharedItem(send(stream, "video/*", caption))
        val share = requireNotNull(request.checkedForEditor(ui.activity))
        assertNull(share.link)
        assertEquals(caption, share.text)
        assertTrue(requireNotNull(share.media).video)
        assertFalse(share.toString().contains(stream.toString()))
        val encoded = Json.encodeToString(AppEntry("shared", AppDestination.Compose(share = share)))
        assertFalse(encoded.contains(stream.toString()))
        assertFalse(encoded.contains(caption))
        ui.runOnIdle {
            val vm = ViewModelProvider(ui.activity)[ComposeViewModel::class.java]
            vm.reset(share.text, share.media)
            val attachment = (vm.blocks.value.first() as ComposeBlock.Attachment).state
            assertTrue(attachment is AttachmentState.Idle)
            assertEquals(stream, attachment.uri)
            assertTrue(attachment.originalBytes > 0L)
            assertFalse(vm.canPublish.value)
        }
    }

    @Test fun photoUsesOriginalPrivacyChecksAndStaysEditableUntilRemoved() = runBlocking {
        val activity = ui.activity
        val stream = source("image/jpeg")
        val share = requireNotNull(readSharedItem(send(stream, "image/jpeg", "Caption")).checkedForEditor(activity))
        val vm = ui.runOnIdle { ViewModelProvider(activity)[ComposeViewModel::class.java] }
        ui.runOnUiThread {
            activity.setContent {
                UnsilenceTheme {
                    ComposeScreen(onDismiss = { error("Editor dismissed") }, viewModel = vm,
                        sharedText = share.text, sharedMedia = share.media)
                }
            }
        }
        ui.onNodeWithContentDescription("Upload").assertIsDisplayed()
        ui.onNodeWithText("Share as Highlight").assertDoesNotExist()
        ui.onNodeWithText("Post").assertIsNotEnabled()
        val state = (vm.blocks.value.first() as ComposeBlock.Attachment).state as AttachmentState.Idle
        assertEquals(stream, state.uri)
        activity.contentResolver.openInputStream(stream)!!.use { assertNotNull(ExifInterface(it).latLong) }
        val prepared = ImageCompressor(activity).prepareImage(state.uri, "image/jpeg", 0, 95)
        try {
            assertNull(ExifInterface(prepared.file).latLong)
        } finally {
            prepared.file.delete()
        }
        ui.onNode(hasSetTextAction() and hasText("Caption")).performTextReplacement("Edited")
        val saved = captureComposeEditor(vm.blocks.value, PollDraft(), false, emptyMap(), state.id)
        assertFalse(requireNotNull(encodeComposeEditor(saved)).contains(stream.toString()))
        val restored = saved.restoreBlocks()
        val missing = (restored.first() as ComposeBlock.Attachment).state as AttachmentState.Failed
        assertTrue(missing.needsReselection)
        assertEquals(Uri.EMPTY, missing.uri)
        assertEquals("Edited", (restored.last() as ComposeBlock.Text).content)
        ui.onNodeWithContentDescription("Remove").performClick()
        ui.runOnIdle {
            assertEquals("Edited", (vm.blocks.value.single() as ComposeBlock.Text).content)
            assertTrue(vm.sendState.value is SendState.Composing)
        }
    }

    @Test fun temporaryAccessNeverSavesAPartialDraftAndDurableAccessIsReleasedOnDeletion() = runBlocking {
        val activity = ui.activity
        val temporary = source("image/png")
        val durable = source("image/png", temporary = false)
        val owner = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val keys = activity.keyManager
        check(keys.saveAmberLogin(owner))
        try {
            val vm = ui.runOnIdle { ViewModelProvider(activity)[ComposeViewModel::class.java] }
            val store = ComposeViewModel::class.java.getDeclaredField("draftStore")
                .apply { isAccessible = true }.get(vm) as DraftStore
            for (stream in listOf(temporary, durable)) {
                val share = requireNotNull(readSharedItem(send(stream, caption = "Text")).checkedForEditor(activity))
                val result = withContext(Dispatchers.Main) {
                    vm.beginComposeSession("share")
                    vm.reset(share.text, share.media)
                    vm.saveCurrentDraft()
                }
                if (stream == temporary) {
                    assertEquals(DraftSaveResult.MEDIA_ACCESS, result)
                    assertTrue(store.draftsFor(owner).isEmpty())
                    assertEquals(2, vm.blocks.value.size)
                    assertEquals(temporary, (vm.blocks.value.first() as ComposeBlock.Attachment).state.uri)
                } else {
                    assertEquals(DraftSaveResult.SAVED, result)
                    val draft = store.draftsFor(owner).single()
                    withContext(Dispatchers.Main) {
                        vm.reset()
                        vm.restoreDraft(draft)
                    }
                    val state = (vm.blocks.value.first() as ComposeBlock.Attachment).state as AttachmentState.Idle
                    assertEquals(durable, state.uri)
                    assertEquals("Text", (vm.blocks.value.last() as ComposeBlock.Text).content)
                    store.delete(owner, draft.key).await().getOrThrow()
                }
                assertFalse(activity.contentResolver.persistedUriPermissions.any { it.uri == stream })
            }
        } finally {
            check(keys.clear())
        }
    }
}
