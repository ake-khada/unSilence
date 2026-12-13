package com.unsilence.app.data.media

import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.decode.DataSource
import coil3.network.NetworkFetcher
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.data.blossom.AvatarNetworkClient
import com.unsilence.app.ui.common.AvatarAsyncImage
import com.unsilence.app.ui.common.rememberAvatarImageRequest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
class CancelFeedImageTest {
    @get:Rule val compose = createComposeRule()

    @Test fun leavingACardCancelsItsAvatarAndReopeningLoadsTheWholePhoto() {
        val app = ApplicationProvider.getApplicationContext<UnsilenceApp>()
        val visible = mutableStateOf(true)
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = AtomicInteger()
        val mirrors = AtomicInteger()
        val result = AtomicReference<DataSource>()
        val url = "https://avatar.invalid/${System.nanoTime()}/${"ab".repeat(32)}.png"
        val bytes = ByteArrayOutputStream().also {
            val bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            bitmap.recycle()
        }.toByteArray()
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) = cancelled.countDown()
        }).addInterceptor { chain ->
            val number = calls.incrementAndGet()
            val source = object : ForwardingSource(Buffer().write(bytes)) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (number == 1) {
                        entered.countDown()
                        check(cancelled.await(12, TimeUnit.SECONDS))
                        throw IOException("Fixture transfer cancelled")
                    }
                    return super.read(sink, byteCount)
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(source.buffer().asResponseBody("image/png".toMediaType())).build()
        }.build()
        val factory = NetworkFetcher.Factory(networkClient = {
            AvatarNetworkClient(http.asImageNetworkClient()) { _, _, _ ->
                mirrors.incrementAndGet()
                null
            }
        })
        val loader = app.newImageLoader(app)
        try {
            compose.setContent {
                if (visible.value) {
                    val request = rememberAvatarImageRequest(url, 36.dp, "cd".repeat(32))
                    AvatarAsyncImage(
                        request.newBuilder().fetcherFactory(factory).build(), null, Modifier.size(36.dp),
                        imageLoader = loader, onSuccess = { result.set(it.result.dataSource) },
                    )
                }
            }
            assertTrue(entered.await(8, TimeUnit.SECONDS))
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            assertTrue("Disposal must close the original request", cancelled.await(5, TimeUnit.SECONDS))
            compose.runOnIdle { visible.value = true }
            compose.waitUntil(8_000) { result.get() != null }
            assertEquals(DataSource.NETWORK, result.get())
            assertEquals(2, calls.get())
            assertEquals(0, mirrors.get())
        } finally {
            cancelled.countDown()
            loader.shutdown()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }
}
