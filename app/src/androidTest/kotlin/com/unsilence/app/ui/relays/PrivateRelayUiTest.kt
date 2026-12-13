package com.unsilence.app.ui.relays

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.network.transport.TransportClients
import com.unsilence.app.data.network.transport.roomMediaCalls
import com.unsilence.app.data.relay.PrivateRelayEntry
import com.unsilence.app.data.relay.RoomDraft
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.UnsilenceTheme
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class PrivateRelayUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun roomHeaderAndSelectionKeepPrivateNamesOutOfPublicTypes() {
        val onion = "ws://" + "a".repeat(54) + "yd.onion:8080/room"
        val local = "ws://127.0.0.1:8080"
        assertEquals("Onion", roomLabel(onion))
        assertEquals("Local", roomLabel(local))
        assertEquals("umbrel", roomLabel("ws://umbrel:4848/read"))
        val entries = listOf(PrivateRelayEntry(onion), PrivateRelayEntry(local))
        val opened = mutableListOf<String>()
        ui.setContent {
            UnsilenceTheme {
                Column {
                    PrivateRelayShortcutRows(entries, NetworkRoute.Direct, opened::add, local) {}
                }
            }
        }
        ui.onNodeWithText(local).assert(hasContentDescription("Selected"))
        ui.onNodeWithText(onion).assertIsNotEnabled()
        ui.onNodeWithText(local).performClick()
        ui.runOnIdle { assertEquals(listOf(local), opened) }
    }

    @Test fun roomTextRemainsEditableAndOnlyConfirmationShowsTheFullAddress() {
        val url = "ws://127.0.0.1:8080/private"
        var reviewing by mutableStateOf(false)
        var body by mutableStateOf("")
        val notices = mutableListOf<String>()
        ui.setContent {
            UnsilenceTheme {
                CompositionLocalProvider(LocalShowSnackbar provides { notices.add(it) }) {
                    Column {
                        RoomDestination(url, reviewing)
                        if (!reviewing) RoomText(body) { body = it }
                    }
                }
            }
        }
        ui.onNodeWithText("Only to Local").assertIsDisplayed()
        ui.onNodeWithText("Only to $url").assertDoesNotExist()
        val editor = ui.onNode(hasSetTextAction())
        editor.performTextInput("https://example.org/a.jpg")
        editor.performTextInput(" stays as text")
        editor.performTextReplacement("x".repeat(20_001))
        ui.runOnIdle {
            assertEquals(listOf("This post is too long"), notices)
            assertEquals("https://example.org/a.jpg stays as text", body)
            reviewing = true
        }
        ui.onNodeWithText("Only to $url").assertIsDisplayed()
        ui.runOnIdle { reviewing = false }
        editor.assertTextEquals(body)
    }

    @Test fun androidParsesOnlySupportedAddresses() {
        for (text in listOf("localhost:4869", "127.0.0.1:4869", "[::1]:4869", "room-server", "100.72.0.1:8080",
            "[fd7a:115c:a1e0::3]:8181")) {
            val value = requireNotNull(PrivateRelayAddress.parse(text)) { text }
            assertEquals(value.url, PrivateRelayAddress.parse(value.url)?.url)
        }
        for (text in listOf("https://public.example", "room.onion", "room:0", "127.1", "room:65536",
            "127.0.0.1@room", "100.55.6.1", "10.0.0.1", "room#part", "[fe80::a%1]")) {
            assertNull(text, PrivateRelayAddress.parse(text))
        }
    }

    @Test fun privateOnionOnlyOpensOnTorAndNeverSelectsARoute() {
        val onion = "ws://" + "a".repeat(54) + "yd.onion:8080/room"
        val local = "ws://127.0.0.1:8080"
        val entries = listOf(PrivateRelayEntry(onion), PrivateRelayEntry(local))
        var route by mutableStateOf<NetworkRoute?>(NetworkRoute.Direct)
        val opened = mutableListOf<String>()
        ui.setContent {
            UnsilenceTheme {
                PrivateRelayList(entries, route, opened::add, add = { error("Unsaved") }, remove = { error("Removed") })
            }
        }
        ui.onNodeWithText("Requires Tor").assertIsNotEnabled()
        ui.onNodeWithText(onion).assertIsNotEnabled()
        ui.onNodeWithText(local).performScrollTo().assertIsEnabled()
        ui.runOnIdle { route = null }
        ui.onNodeWithText(onion).assertIsNotEnabled()
        ui.onNodeWithText(local).assertIsNotEnabled()
        ui.runOnIdle { route = NetworkRoute.Tor }
        ui.onNodeWithText("Requires Direct").assertIsNotEnabled()
        ui.onNodeWithText(local).assertIsNotEnabled()
        ui.onNodeWithText(onion).performScrollTo().assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf(onion), opened) }
    }

    @Test fun addressEditorKeepsFocusOnErrorAndReleasesItAfterSaving() {
        var fail = true
        val saved = mutableListOf<String>()
        ui.setContent {
            UnsilenceTheme {
                PrivateRelayList(emptyList(), NetworkRoute.Direct, {}, add = { address ->
                    if (fail) throw IOException()
                    saved += address.url
                }, remove = {})
            }
        }
        val field = ui.onNode(hasSetTextAction())
        val submit = ui.onNodeWithText("Add relay")
        field.performTouchInput { click() }.performTextInput("localhost:4869")
        submit.performScrollTo().performClick()
        field.assertIsFocused().assertTextContains("localhost:4869")
        ui.runOnIdle {
            assertTrue(saved.isEmpty())
            fail = false
        }
        submit.performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("ws://localhost:4869"), saved) }
        field.assertIsNotFocused().performTouchInput { click() }.assertIsFocused()
    }

    @Test fun savedRelayIsDisabledOnTorAndRemovedDraftOnlyResumesAfterRestore() {
        val url = "ws://localhost:4869"
        var direct by mutableStateOf(false)
        var entries by mutableStateOf(listOf(PrivateRelayEntry(url, draft = RoomDraft("local"))))
        val opened = mutableListOf<String>()
        ui.setContent {
            UnsilenceTheme {
                PrivateRelayList(entries, if (direct) NetworkRoute.Direct else NetworkRoute.Tor, opened::add,
                    add = { entries = listOf(entries.single().copy(saved = true)) },
                    remove = { entries = listOf(it.copy(saved = false)) })
            }
        }
        ui.onNodeWithText(url).assertIsNotEnabled()
        ui.runOnIdle { direct = true }
        ui.onNodeWithText("Resume draft").assertIsEnabled()
        ui.onNodeWithContentDescription("Remove relay").performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.onNodeWithText("Relay removed · Draft saved").assertIsNotEnabled()
        ui.onNodeWithText("Restore").performClick()
        ui.onNodeWithText("Resume draft").performClick()
        ui.runOnIdle { assertEquals(listOf(url), opened) }
    }

    @Test fun mediaAndAuthorsRemainLocalUntilOneImageIsSelected() = renderMedia(video = false)
    @Test fun videoUsesOnlyTheSelectedStream() = renderMedia(video = true)

    @Test fun redirectedVideoWaitsForConsentWithoutRetryingTheOriginalHost() {
        val original = "https://files.example/movie.mp4"
        val selected = checkNotNull(RoomMedia.parse(original, null))
        val requests = CopyOnWriteArrayList<String>()
        val guarded = TransportClients(OkHttpClient()) { error("No shared cache") }.roomMediaCalls(selected) { true }
        val client = (guarded as OkHttpClient).newBuilder().addInterceptor { chain ->
            requests.add(chain.request().url.toString())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(301).message("Moved")
                .header("Location", "https://cdn.example/clip").body("".toResponseBody()).build()
        }.build()
        var current by mutableStateOf<RoomMedia?>(selected)
        ui.setContent {
            UnsilenceTheme {
                current?.let { RoomMediaViewer(it, client) { next -> current = next } }
            }
        }
        ui.waitUntil(5_000) { requests.size > 1 || ui.onAllNodesWithText("Load").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(original), requests)
        ui.onNodeWithText("cdn.example", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertNull(current) }
        assertEquals(listOf(original), requests)
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    private fun renderMedia(video: Boolean) {
        val app = InstrumentationRegistry.getInstrumentation()
        val context = app.targetContext
        val imageUrl = "https://image.example/a.png"
        val videoUrl = "https://video.example/b.mp4"
        val requests = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<String>()
        val expected = if (video) videoUrl else imageUrl
        val bytes = if (video) app.context.assets.open("thumbnail-4k.mp4").use { it.readBytes() }
            else ByteArrayOutputStream().apply {
                Bitmap.createBitmap(60, 60, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
            }.toByteArray()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request.url.toString())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", if (video) "video/mp4" else "image/png").body(bytes.toResponseBody()).build()
        }.build()
        val previous = SingletonImageLoader.get(context)
        val public = ImageLoader.Builder(context).components {
            add(object : Interceptor {
                override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                    requests.add("unexpected public image")
                    return ErrorResult(null, chain.request, IOException("Offline fixture"))
                }
            })
        }.build()
        SingletonImageLoader.setUnsafe(public)
        try {
            val notes = PrivateRoomNotes("me") { UserEntity(it, name = "Mira", picture = "https://avatars.example/a.jpg") }
            notes.add(listOf(NostrEvent("ee".repeat(32), "ab".repeat(32), 1,
                "Photo $imageUrl and clip $videoUrl", 100, emptyList(), "", "", null, null,
                true, null, 0, mutableSetOf())), null)
            val card = notes.cards().single()
            val host = privateRoomHost(SensitiveContentMode.BLUR, { _, _ -> }, { _, _ -> }, {})
            var selected by mutableStateOf<RoomMedia?>(null)
            val button = if (video) "Play video from video.example" else "Load image from image.example"
            ui.setContent {
                UnsilenceTheme {
                    CompositionLocalProvider(LocalShowSnackbar provides { errors.add(it) }) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            PrivateRoomCard(card, host, online = true) { selected = it }
                        }
                        selected?.let { RoomMediaViewer(it, client) { selected = null } }
                    }
                }
            }
            ui.onNodeWithText(button).assertDoesNotExist()
            ui.onNodeWithText("Tap to reveal").performClick()
            ui.onNodeWithText(button).performScrollTo().assertIsDisplayed()
            ui.onNodeWithContentDescription("Show engagement").assertDoesNotExist()
            ui.onNodeWithContentDescription("Zap").assertDoesNotExist()
            ui.mainClock.advanceTimeBy(1_500)
            ui.runOnIdle { assertTrue(requests.isEmpty()) }
            ui.onNodeWithText(button).performClick()
            ui.waitUntil(5_000) { requests.isNotEmpty() }
            ui.onNodeWithContentDescription("Close").assertIsDisplayed()
            ui.onNodeWithContentDescription("Save media").assertDoesNotExist()
            ui.onNodeWithContentDescription("Close").performClick()
            ui.onNodeWithText(button).assertIsDisplayed()
            assertEquals(emptyList<String>(), errors)
            assertEquals(listOf(expected), requests)
        } finally {
            SingletonImageLoader.setUnsafe(previous)
            public.shutdown()
        }
    }
}
