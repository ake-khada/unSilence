package com.unsilence.app.ui.relays

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.annotation.ExperimentalCoilApi
import coil3.network.NetworkFetcher
import coil3.network.okhttp.asNetworkClient
import com.unsilence.app.data.media.DirectBufferAnimatedImageDecoderFactory
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.data.relay.ThreadRumor
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.network.transport.TransportClients
import com.unsilence.app.data.network.transport.roomMediaCalls
import com.unsilence.app.ui.common.AvatarLazyColumn
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.unsilence.app.ui.thread.PrivateReplyAvatar
import com.unsilence.app.ui.thread.PrivateReplyNotification
import com.unsilence.app.ui.thread.forModeration
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(DelicateCoilApi::class, ExperimentalCoilApi::class)
@SdkSuppress(minSdkVersion = 28)
class RoomAvatarTest {
    @get:Rule val ui = createComposeRule()
    private val author = "ab".repeat(32)
    private val original = "https://photos.example/participant.gif"
    private val photo = checkNotNull(RoomMedia.parse(original, null))
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val requests = CopyOnWriteArrayList<String>()
    private val errors = CopyOnWriteArrayList<String>()
    private val profilePhoto = "https://photos.example/profile.png"
    private val public = OkHttpClient.Builder().addInterceptor {
        val request = it.request()
        requests.add(request.url.toString())
        if (request.url.toString() != profilePhoto) throw IOException("Public transport disabled")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            .code(200).header("Content-Type", "image/png").header("Cache-Control", "no-store")
            .body(png(Color.BLUE).toResponseBody()).build()
    }.build()

    private fun png(color: Int): ByteArray = ByteArrayOutputStream().also { stream ->
        Bitmap.createBitmap(90, 90, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
            compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
    }.toByteArray()

    private fun withLoader(test: (ImageLoader) -> Unit) {
        val previous = SingletonImageLoader.get(context)
        val loader = ImageLoader.Builder(context).components {
            add(NetworkFetcher.Factory(networkClient = { public.asNetworkClient() }))
            add(DirectBufferAnimatedImageDecoderFactory())
        }.build()
        // Each cold-load test must start without the preceding test's synthetic profile photo.
        loader.diskCache?.remove(profilePhoto)
        SingletonImageLoader.setUnsafe(loader)
        try {
            test(loader)
        } finally {
            SingletonImageLoader.setUnsafe(previous)
            loader.shutdown()
        }
    }

    private fun center(tag: String) = ui.onNodeWithTag(tag).captureToImage().toPixelMap().let {
        it[it.width / 2, it.height / 2]
    }

    @Test fun ownCachedPhotoAppearsWithoutARequest() = cachedPhoto(false)

    @Test fun privateReplyUsesCachedPhotoAndFetchesOnlyTheMissingImage() = cachedPhoto(true)

    private fun cachedPhoto(privateReply: Boolean) = withLoader { loader ->
        val url = "https://photos.example/${"12".repeat(32)}.png"
        val ownerPhoto = checkNotNull(RoomMedia.parse(url, null))
        val disk = checkNotNull(loader.diskCache)
        val editor = checkNotNull(disk.openEditor(url))
        disk.fileSystem.write(editor.data) { write(png(Color.GREEN)) }
        editor.commit()
        try {
            val photos = RoomPhotos()
            ui.setContent {
                UnsilenceTheme {
                    val avatar = Modifier.size(44.dp)
                    if (privateReply) AvatarLazyColumn {
                        item {
                            PrivateReplyAvatar(author, url, avatar.testTag("mine"))
                            PrivateReplyAvatar(author, "https://photos.example/uncached.png", avatar.testTag("missing"))
                            IdentIcon(author, avatar.testTag("fallback"))
                        }
                    } else RoomAvatar(author, ownerPhoto, photos, avatar.testTag("mine"))
                }
            }
            ui.waitUntil(5_000) { center("mine").green > 0.95f }
            if (privateReply) {
                ui.waitUntil(5_000) { requests.isNotEmpty() && center("missing") == center("fallback") }
                assertEquals(listOf("https://photos.example/uncached.png"), requests.toList())
            } else assertTrue(requests.isEmpty())
        } finally {
            disk.remove(url)
        }
    }

    @Test fun privateReplyDefersProfileAndPhotoUntilVisible() = withLoader {
        val list = LazyListState()
        val profiles = CopyOnWriteArrayList<String>()
        var picture by mutableStateOf<String?>(null)
        val hidden = "https://photos.example/hidden.png"
        ui.setContent {
            UnsilenceTheme {
                AvatarLazyColumn(state = list, modifier = Modifier.size(200.dp, 80.dp)) {
                    item {
                        Column {
                            Spacer(Modifier.height(180.dp))
                            PrivateReplyAvatar(author, picture, Modifier.size(44.dp).testTag("sender")) { profiles.add(it) }
                            Spacer(Modifier.height(180.dp))
                            PrivateReplyAvatar(author, hidden, Modifier.size(44.dp).testTag("other"))
                        }
                    }
                    item { Spacer(Modifier.height(100.dp)) }
                }
            }
        }
        ui.onNodeWithTag("sender").assertExists().assertIsNotDisplayed()
        ui.runOnIdle {
            assertTrue(profiles.isEmpty())
            assertTrue(requests.isEmpty())
            runBlocking { list.scrollToItem(0, with(ui.density) { 180.dp.roundToPx() }) }
        }
        ui.waitUntil(5_000) { profiles.isNotEmpty() }
        ui.onNodeWithTag("sender").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf(author), profiles.toList())
            assertTrue(requests.isEmpty())
            picture = profilePhoto
        }
        ui.waitUntil(5_000) { requests.isNotEmpty() && center("sender").blue > 0.95f }
        ui.onNodeWithTag("other").assertIsNotDisplayed()
        assertEquals(listOf(profilePhoto), requests.toList())
        assertEquals(listOf(author), profiles.toList())
    }

    @Test fun privateNotificationSharesOneVisiblePhotoAcrossBothAvatars() = withLoader {
        val list = LazyListState()
        val profiles = CopyOnWriteArrayList<String>()
        val note = ThreadRumor("private", author, 50L, 1, listOf(listOf("e", "root")), "A reply").forModeration()
        var sender by mutableStateOf<UserEntity?>(null)
        ui.setContent {
            UnsilenceTheme {
                AvatarLazyColumn(state = list, modifier = Modifier.size(320.dp, 180.dp)) {
                    item {
                        Column {
                            Spacer(Modifier.height(220.dp))
                            Column(Modifier.testTag("pair")) {
                                PrivateReplyNotification(note, sender, null, FeedWotDisplayMode.OFF) { profiles.add(it) }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(180.dp)) }
                }
            }
        }
        val pair = ui.onNodeWithTag("pair").assertIsNotDisplayed()
        ui.runOnIdle {
            assertTrue(profiles.isEmpty() && requests.isEmpty())
            runBlocking { list.scrollToItem(0, with(ui.density) { 220.dp.roundToPx() }) }
        }
        ui.waitUntil(5_000) { profiles.isNotEmpty() }
        ui.runOnIdle {
            assertEquals(listOf(author), profiles.toList())
            assertTrue(requests.isEmpty())
            sender = UserEntity(author, displayName = "Mira", picture = profilePhoto)
        }
        val names = ui.onAllNodesWithText("Mira").assertCountEquals(2).fetchSemanticsNodes()
        val origin = pair.fetchSemanticsNode().boundsInRoot.topLeft
        ui.waitUntil(5_000) {
            val pixels = pair.captureToImage().toPixelMap()
            names.all {
                val point = it.boundsInRoot.centerLeft - origin
                val sample = pixels[point.x.toInt() - with(ui.density) { 20.dp.roundToPx() }, point.y.toInt()]
                sample.blue > 0.95f && sample.red < 0.05f && sample.green < 0.05f
            }
        }
        assertEquals(listOf(profilePhoto), requests.toList())
        assertEquals(listOf(author), profiles.toList())
    }

    @Test fun oneTapSharesAnimatedPhotoBetweenCardsWithoutPublicRecoveryOrDiskWrites() = exercise(false)

    @Test fun differentPhotoSiteNeedsASecondTap() = exercise(true)

    private fun exercise(redirect: Boolean) = withLoader { loader ->
        val target = "https://images.example/file"
        val hex = "47494638396101000100800000ff00000000ff21ff0b4e45545343415045322e300301000000" +
            "21f904000a0000002c000000000100010000020244010021f904000a0000002c00000000010001000002024c01003b"
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val clients = TransportClients(OkHttpClient()) { error("No shared HTTP cache") }
        val photos = RoomPhotos()
        var dialog by mutableStateOf(true)
        ui.setContent {
            UnsilenceTheme {
                CompositionLocalProvider(LocalShowSnackbar provides { errors.add(it) }) {
                    Column {
                        for (tag in listOf("first", "second")) {
                            RoomAvatar(author, photo, photos, Modifier.size(44.dp).testTag(tag))
                        }
                    }
                    if (dialog) RoomAuthorDialog(author, photo, photos, online = true, calls = { item ->
                        val client = clients.roomMediaCalls(item) { true } as OkHttpClient
                        client.newBuilder().addInterceptor { chain ->
                            val request = chain.request()
                            requests.add(request.url.toString())
                            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                                .apply {
                                    if (redirect && item === photo) code(302).header("Location", target)
                                    else code(200).header("Content-Type", "image/gif")
                                }.body(bytes.toResponseBody()).build()
                        }.build()
                    }) { dialog = false }
                }
            }
        }
        val button = "Load photo from photos.example"
        ui.waitUntil(5_000) { ui.onAllNodesWithText(button).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<String>(), requests)
        ui.onNodeWithText(button).performClick()
        if (redirect) {
            ui.waitUntil(5_000) { ui.onAllNodesWithText("Load").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("images.example", substring = true).assertIsDisplayed()
            assertEquals(listOf(original), requests)
            ui.onNodeWithText("Load").performClick()
        }
        ui.waitUntil(5_000) { !dialog }
        for (tag in listOf("first", "second")) {
            ui.waitUntil(5_000) { center(tag).red > 0.95f }
            ui.waitUntil(5_000) { center(tag).blue > 0.95f }
        }
        ui.runOnIdle { dialog = true }
        ui.onNodeWithText("Close").performClick()
        assertTrue(errors.isEmpty())
        assertEquals(if (redirect) listOf(original, target) else listOf(original), requests)
        assertNull(loader.diskCache?.openSnapshot(original))
        assertNull(loader.diskCache?.openSnapshot(target))
    }
}
