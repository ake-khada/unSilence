package com.unsilence.app.data.media

import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.decode.DataSource
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.unsilence.app.UnsilenceApp
import com.unsilence.app.ui.common.rememberFullWidthImageRequest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
class FeedImageLoadTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nearbyPhotoScrollsIntoViewBeforeItsDownloadEnds() = replay()
    @Test fun cardStartsBeforeItsPreviewWarmer() = replay(cardFirst = true)
    @Test fun nearbyPhotoOnlyWarmsDisk() = replay(completed = true)
    @Test fun cancelledWarmerDoesNotStrandCard() = replay(cancel = true)
    @Test fun failedWarmerDoesNotPoisonCard() = replay(fail = true)
    @Test fun differentQueryDoesNotWaitOrShare() = replay(different = true)

    private fun replay(
        cardFirst: Boolean = false,
        completed: Boolean = false,
        cancel: Boolean = false,
        fail: Boolean = false,
        different: Boolean = false,
    ) {
        val app = ApplicationProvider.getApplicationContext<UnsilenceApp>()
        val url = "https://feed.invalid/${System.nanoTime()}.png"
        lateinit var card: ImageRequest
        compose.setContent {
            card = rememberFullWidthImageRequest(if (different) "$url?v=2" else url, 1.5f, true)
        }
        compose.waitForIdle()
        val warm = feedImagePrefetch(app, url)
        val bytes = ByteArrayOutputStream().also {
            val bitmap = Bitmap.createBitmap(72, 48, Bitmap.Config.ARGB_8888)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            bitmap.recycle()
        }.toByteArray()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var gets = 0
        val origin = object : NetworkClient {
            override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
                if (++gets == 1) {
                    entered.complete(Unit)
                    release.await()
                    if (fail) throw IOException("fixture offline")
                }
                return block(NetworkResponse(200, body = NetworkResponseBody(Buffer().write(bytes))))
            }
        }
        val factory = NetworkFetcher.Factory(networkClient = { origin })
        fun ImageRequest.offline() = newBuilder().fetcherFactory(factory).build()

        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val loader = app.newImageLoader(app).newBuilder()
                .mainCoroutineContext(worker).coroutineContext(worker).build()
            try {
                runBlocking {
                    withTimeout(8_000) {
                        withContext(worker) {
                            val first = async { loader.execute((if (cardFirst) card else warm).offline()) }
                            entered.await()
                            if (completed) {
                                release.complete(Unit)
                                val warmed = first.await() as SuccessResult
                                assertNull("Only the card should put a bitmap in memory", warmed.memoryCacheKey)
                            }
                            val second = async { loader.execute((if (cardFirst) warm else card).offline()) }
                            // The origin is held open. Let the second request enter the same serial dispatcher.
                            yield()
                            if (different) second.await()
                            if (cancel) first.cancelAndJoin()
                            release.complete(Unit)
                            val result = (if (cardFirst) first.await() else second.await()) as SuccessResult
                            if (!cancel) first.await()
                            second.await()
                            assertTrue("Card needs the real decoded photo", result.image.width > 0)
                            assertEquals(if (different || cancel || fail) 2 else 1, gets)
                            if (completed) assertEquals(DataSource.DISK, result.dataSource)
                        }
                    }
                }
            } finally {
                loader.shutdown()
            }
        }
    }
}
