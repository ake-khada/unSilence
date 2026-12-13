package com.unsilence.app.data.network.transport

import android.content.Context
import android.os.Build
import coil3.ImageLoader
import coil3.gif.GifDecoder
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.okhttp.asNetworkClient
import coil3.request.ErrorResult
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.unsilence.app.data.media.DirectBufferAnimatedImageDecoderFactory
import com.unsilence.app.data.network.isAllowedUntrustedHttpUrl
import com.unsilence.app.data.network.isPublicInternetAddress
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException

/** Only the signed link or an approved redirect can start a download. */
internal class RoomMedia private constructor(val url: HttpUrl, val video: Boolean, private val hops: Int = 0) {
    fun redirect(location: String?): RoomMedia {
        val next = location?.let(url::resolve)
        if (hops >= 3 || next == null || next == url || !next.allowed()) throw RoomMediaFailure.Blocked()
        return RoomMedia(next, video, hops + 1)
    }

    companion object {
        private val playlists = setOf("m3u8", "mpd")
        private fun HttpUrl.extension() = pathSegments.last().substringAfterLast('.', "").lowercase()

        private fun HttpUrl.allowed() = isHttps && isAllowedUntrustedHttpUrl(this) &&
            '.' in host && !host.endsWith('.') && !host.isOnion() &&
            username.isEmpty() && password.isEmpty() && extension() !in playlists

        fun parse(raw: String, mime: String?): RoomMedia? {
            val url = raw.toHttpUrlOrNull()?.takeIf { it.allowed() } ?: return null
            val video = when (url.extension()) {
                "jpg", "jpeg", "png", "webp", "gif", "avif" -> false
                "mp4", "m4v", "mov", "webm", "avi" -> true
                else -> when {
                    mime?.startsWith("image/") == true -> false
                    mime?.startsWith("video/") == true -> true
                    else -> return null
                }
            }
            return RoomMedia(url, video)
        }
    }
}

internal sealed class RoomMediaFailure(message: String) : IOException(message) {
    class Confirm(val target: RoomMedia) : RoomMediaFailure("Media host changed")
    class Blocked : RoomMediaFailure("Media redirect blocked")
    class Missing : RoomMediaFailure("Media missing")
    class TooLarge : RoomMediaFailure("Image too large")
}

/** Both URLs have already passed the HTTPS checks. An IP never inherits another host's consent. */
private fun HttpUrl.sameMediaSite(other: HttpUrl): Boolean {
    if (port != other.port) return false
    if (host == other.host) return true
    return try {
        val site = topPrivateDomain() ?: return false
        site == other.topPrivateDomain()
    } catch (_: IllegalStateException) {
        false // The public suffix list is unavailable. Ask before contacting the other host.
    }
}

/** Automatic redirects stay off. Check every hop before DNS, including after a new consent tap. */
private fun Interceptor.Chain.download(item: RoomMedia, active: () -> Boolean): Response {
    var request = request()
    if (request.url != item.url || request.method != "GET") throw RoomMediaFailure.Blocked()
    var current = item
    while (true) {
        if (!active() || call().isCanceled()) throw IOException("Room closed")
        val response = proceed(request)
        if (response.code == 404 || response.code == 410) {
            response.close()
            throw RoomMediaFailure.Missing()
        }
        if (!response.isRedirect) return response
        val next = response.use { current.redirect(it.header("Location")) }
        if (!current.url.sameMediaSite(next.url)) throw RoomMediaFailure.Confirm(next)
        // Carry only the headers needed for progressive video and range reads.
        val builder = Request.Builder().url(next.url)
        for (name in listOf("Range", "If-Range", "Accept-Encoding")) {
            request.header(name)?.let { builder.header(name, it) }
        }
        request = builder.build()
        current = next
    }
}

internal fun TransportClients.roomMediaCalls(item: RoomMedia, active: () -> Boolean): Call.Factory {
    val guarded = media
    return guarded.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .dns { host ->
            if (!active()) throw IOException("Room closed")
            guarded.dns.lookup(host).also { answers ->
                if (!active()) throw IOException("Room closed")
                // Arti uses synthetic addresses. The guarded Tor socket checks the destination host.
                if (!tor && answers.any { !it.isPublicInternetAddress() }) throw IOException("Non-public address")
            }
        }
        .addInterceptor { chain ->
            val response = chain.download(item, active)
            if (item.video || !response.isSuccessful) return@addInterceptor response
            // Without a disk cache Coil holds compressed bytes in memory.
            val body = response.body
            if (body.contentLength() > MAX_ROOM_IMAGE_BYTES) {
                response.close()
                throw RoomMediaFailure.TooLarge()
            }
            val source = object : ForwardingSource(body.source()) {
                var remaining = MAX_ROOM_IMAGE_BYTES
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val count = super.read(sink, minOf(byteCount, remaining + 1))
                    if (count > remaining) throw RoomMediaFailure.TooLarge()
                    if (count > 0) remaining -= count
                    return count
                }
            }
            response.newBuilder().body(source.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
        }
        .build()
}

internal const val MAX_ROOM_IMAGE_BYTES = 8L * 1024 * 1024

// A Coil cache miss can still enter the network client with an only-if-cached header.
// Never hand that call to the public avatar client, which can try alternative hosts.
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
private val cachedPhoto = NetworkFetcher.Factory(networkClient = { throw IOException("Uncached room photo") })

internal fun ImageRequest.cachedRoomPhoto(): ImageRequest = newBuilder()
    .fetcherFactory(cachedPhoto)
    .memoryCachePolicy(CachePolicy.READ_ONLY)
    .diskCachePolicy(CachePolicy.READ_ONLY)
    .networkCachePolicy(CachePolicy.DISABLED)
    .build()

/** Only called on a tap, using the same bounded download and host checks as other room images. */
internal suspend fun Call.Factory.fetchRoomPhoto(photo: RoomMedia): ByteArray {
    require(!photo.video)
    return asNetworkClient().executeRequest(NetworkRequest(photo.url.toString())) { response ->
        if (response.code !in 200..299) throw IOException("Room photo failed")
        val buffer = Buffer()
        val body = response.body ?: throw IOException("Empty room photo")
        body.writeTo(buffer)
        if (buffer.size == 0L) throw IOException("Empty room photo")
        buffer.readByteArray()
    }
}

/** No profile recovery, shared caches or media prefetch in this viewer. */
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
internal fun roomImageLoader(context: Context, calls: Call.Factory, onFailure: (Throwable) -> Unit): ImageLoader =
    ImageLoader.Builder(context)
        .memoryCache(null)
        .diskCache(null)
        .eventListener(object : coil3.EventListener() {
            override fun onError(request: ImageRequest, result: ErrorResult) = onFailure(result.throwable)
        })
        .components {
            add(NetworkFetcher.Factory(networkClient = { calls.asNetworkClient() }))
            if (Build.VERSION.SDK_INT >= 28) add(DirectBufferAnimatedImageDecoderFactory())
            else add(GifDecoder.Factory())
        }.build()
