package com.unsilence.app.data.media

import android.content.Context
import coil3.Extras
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.ImageResult
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

internal val FeedImageKey = Extras.Key(false)

/** Let the card choose the final pixel size and colour precision when it appears. */
@OptIn(ExperimentalCoilApi::class)
internal fun feedImagePrefetch(context: Context, url: String): ImageRequest =
    ImageRequest.Builder(context)
        .data(url)
        .apply { extras[FeedImageKey] = true }
        .memoryCachePolicy(CachePolicy.DISABLED)
        .decoderFactory(BlackholeDecoder.Factory())
        .build()

/**
 * A nearby photo can enter the viewport during a download, in either request order.
 * Wait before Coil checks its caches. Each caller still gets its own decode policy,
 * cancellation and error handling. Never hand a prefetch result to a painter.
 */
internal class FeedImageInterceptor : Interceptor {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String
        if (url == null || request.extras[FeedImageKey] != true || request.diskCachePolicy != CachePolicy.ENABLED) {
            return chain.proceed()
        }

        val done = CompletableDeferred<Unit>()
        while (true) {
            val previous = pending.putIfAbsent(url, done) ?: break
            previous.await()
        }
        try {
            return chain.proceed()
        } finally {
            pending.remove(url, done)
            done.complete(Unit)
        }
    }
}
