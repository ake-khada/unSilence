package com.unsilence.app.ui.relays

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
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
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.network.transport.TransportClients
import com.unsilence.app.data.network.transport.roomMediaCalls
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.theme.UnsilenceTheme
import com.unsilence.app.ui.thread.CachedReplyAvatar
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
    private val public = OkHttpClient.Builder().addInterceptor {
        requests.add("unexpected public request")
        throw IOException("Public transport disabled")
    }.build()

    private fun withLoader(test: (ImageLoader) -> Unit) {
        val previous = SingletonImageLoader.get(context)
        val loader = ImageLoader.Builder(context).components {
            add(NetworkFetcher.Factory(networkClient = { public.asNetworkClient() }))
            add(DirectBufferAnimatedImageDecoderFactory())
        }.build()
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

    @Test fun privateReplyUsesCachedPhotoOrIdenticonWithoutARequest() = cachedPhoto(true)

    private fun cachedPhoto(privateReply: Boolean) = withLoader { loader ->
        val url = "https://photos.example/${"12".repeat(32)}.png"
        val ownerPhoto = checkNotNull(RoomMedia.parse(url, null))
        val disk = checkNotNull(loader.diskCache)
        val editor = checkNotNull(disk.openEditor(url))
        val png = ByteArrayOutputStream()
        Bitmap.createBitmap(90, 90, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GREEN)
            compress(Bitmap.CompressFormat.PNG, 100, png)
        }
        disk.fileSystem.write(editor.data) { write(png.toByteArray()) }
        editor.commit()
        try {
            val photos = RoomPhotos()
            ui.setContent {
                UnsilenceTheme {
                    val avatar = Modifier.size(44.dp)
                    if (privateReply) Column {
                        CachedReplyAvatar(author, url, avatar.testTag("mine"))
                        CachedReplyAvatar(author, "https://photos.example/uncached.png", avatar.testTag("missing"))
                        IdentIcon(author, avatar.testTag("fallback"))
                    } else RoomAvatar(author, ownerPhoto, photos, avatar.testTag("mine"))
                }
            }
            ui.waitUntil(5_000) { center("mine").green > 0.95f }
            if (privateReply) ui.waitUntil(5_000) { center("missing") == center("fallback") }
            assertTrue(requests.isEmpty())
        } finally {
            disk.remove(url)
        }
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
