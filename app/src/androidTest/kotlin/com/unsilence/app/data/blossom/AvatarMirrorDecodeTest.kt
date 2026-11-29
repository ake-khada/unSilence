package com.unsilence.app.data.blossom

import android.content.Context
import android.graphics.drawable.Animatable
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.asDrawable
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.media.DirectBufferAnimatedImageDecoderFactory
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.NostrEvent
import dagger.Lazy
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
class AvatarMirrorDecodeTest {
    @Test fun failedPrimaryRecoversAnimatedGifFromProfileMirror() = runBlocking {
        val hex = "47494638396101000100800000ff00000000ff21ff0b4e45545343415045322e30030100000021f904000a0000002c000000000100010000020244010021f904000a0000002c00000000010001000002024c01003b"
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val url = "https://fixture.example/$hash.gif"
        val mirror = "https://mirror.example/avatar"
        val author = "ab".repeat(32)
        val store = MemoryEventStore(object : MuteKeyProvider {}, { error("No timeline in this fixture") })
        store.insert(NostrEvent("fixture", author, 0, """{"picture":"$url"}""", 1L,
            listOf(listOf("imeta", "url $url", "x $hash", "fallback $mirror")), "", "wss://relay.example",
            null, null, false, null, 1L, mutableSetOf()))
        val requests = mutableListOf<String>()
        val primary = object : NetworkClient {
            override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
                requests.add(request.url)
                return block(NetworkResponse(404))
            }
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.add(chain.request().url.toString())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody("image/gif".toMediaType())).build()
        }.build()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val recovery = AvatarRecovery(Lazy { store }, InitGate().apply { beginSession("fixture") }, client)
        val loader = ImageLoader.Builder(context).diskCache(null).components {
            add(NetworkFetcher.Factory(networkClient = { AvatarNetworkClient(primary, recover = recovery::recover) }))
            add(DirectBufferAnimatedImageDecoderFactory())
        }.build()
        try {
            val request = ImageRequest.Builder(context).data(url).size(40, 40)
                .apply { extras[AvatarRequestKey] = AvatarRequest(author, url) }.build()
            val result = loader.execute(request)
            assertTrue("Expected decoded GIF, got $result", result is SuccessResult)
            assertTrue((result as SuccessResult).image.asDrawable(context.resources) is Animatable)
            assertEquals(listOf(url, mirror), requests)
        } finally {
            loader.shutdown()
            recovery.clear()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
