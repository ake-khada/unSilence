package com.unsilence.app.data.network.transport

import com.unsilence.app.data.relay.MAX_RELAY_MESSAGE_CHARS
import okhttp3.*
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.java_websocket.WebSocketImpl
import org.java_websocket.client.WebSocketClient
import org.java_websocket.exceptions.InvalidHandshakeException
import org.java_websocket.exceptions.LimitExceededException
import org.java_websocket.framing.BinaryFrame
import org.java_websocket.framing.ContinuousFrame
import org.java_websocket.handshake.ServerHandshake
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.nio.ByteBuffer

class PrivateRelayMediaTest {
    private val image = checkNotNull(RoomMedia.parse("https://images.example/file.jpg", null))

    @Test fun onlyDirectPublicHttpsMedia() {
        for (invalid in listOf(
            "http://images.example/a.png", "https://127.0.0.1/a.png", "https://100.64.1.2/a.jpg",
            "https://host/a.jpg", "https://host.local/a.png", "https://host.onion/a.jpg",
            "https://person@images.example/a.png", "https://images.example/index.m3u8", "file:///a.jpg",
        )) assertNull(invalid, RoomMedia.parse(invalid, "image/png"))
        assertNull(RoomMedia.parse("https://images.example/page", null))
        assertTrue(checkNotNull(RoomMedia.parse("https://images.example/clip.mp4?signed=1", null)).video)
        assertFalse(checkNotNull(RoomMedia.parse("https://images.example/blob", "image/gif")).video)
    }

    @Test fun oneConsentCannotFetchAnotherUrlFollowRedirectsOrSurviveTheVisit() {
        val clients = TransportClients(OkHttpClient()) { error("No shared cache") }
        var active = true
        var fetched = 0
        val factory = clients.roomMediaCalls(image) { active } as OkHttpClient
        assertFalse(factory.followRedirects)
        assertFalse(factory.followSslRedirects)
        assertNull(factory.cache)
        val local = factory.newBuilder().addInterceptor { chain ->
            fetched++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("fixture".toResponseBody()).build()
        }.build()
        fun get(url: HttpUrl) = local.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
        assertEquals(0, fetched)
        assertEquals("fixture", get(image.url))
        assertThrows(IOException::class.java) { get(image.url.newBuilder().addPathSegment("other").build()) }
        active = false
        assertThrows(IOException::class.java) { get(image.url) }
        assertEquals(1, fetched)
    }

    @Test fun localOrMixedAnswersAreRefusedBeforeAConnection() {
        val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns {
            listOf(InetAddress.getByAddress(byteArrayOf(100, 91, 23, 1)), InetAddress.getLoopbackAddress())
        }.build()
        val factory = TransportClients(base) { error("unused") }.roomMediaCalls(image) { true }
        val error = assertThrows(IOException::class.java) {
            factory.newCall(Request.Builder().url(image.url).build()).execute().close()
        }
        assertEquals("Non-public address", error.message)
    }

    private fun fetch(
        item: RoomMedia = image,
        active: () -> Boolean = { true },
        answer: (Request) -> Response,
    ): String {
        val client = TransportClients(OkHttpClient()) { error("No shared cache") }.roomMediaCalls(item, active)
        val local = (client as OkHttpClient).newBuilder().addInterceptor { answer(it.request()) }.build()
        val initial = Request.Builder().url(item.url).header("Range", "bytes=0-")
            .header("Cookie", "room=local").header("Authorization", "test").build()
        return local.newCall(initial).execute().use { it.body.string() }
    }

    private fun Request.response(code: Int, location: String? = null) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { if (location != null) header("Location", location) }
            .body("body-$code".toResponseBody()).build()

    @Test fun redirectedDownloadFollowsRelativePathsPreservingRangeOnly() {
        val seen = mutableListOf<String>()
        val result = fetch { request ->
            seen += request.url.encodedPath
            if (seen.size > 1) {
                assertEquals("bytes=0-", request.header("Range"))
                assertNull(request.header("Cookie"))
                assertNull(request.header("Authorization"))
            }
            when (seen.size) {
                1 -> request.response(301, "/resize/one")
                2 -> request.response(307, "two")
                3 -> request.response(308, "/blob")
                else -> request.response(206)
            }
        }
        assertEquals("body-206", result)
        assertEquals(listOf("/file.jpg", "/resize/one", "/resize/two", "/blob"), seen)
    }

    @Test fun redirectsCannotEscapePublicHttpsOrRequestPlaylists() {
        for (next in listOf(
            "http://images.example/file.jpg", "//127.0.0.1/p", "https://[::1]/p", "//100.74.5.2/p",
            "https://name:secret@images.example/p", "//room/p", "//room.onion/p", "//room.local/p",
            "/movie.M3U8", "/stream.mpd", "file:///data/p", "https://", null,
        )) {
            var count = 0
            assertThrows(IOException::class.java) {
                fetch { request ->
                    count++
                    request.response(302, next)
                }
            }
            assertEquals(next, 1, count)
        }
    }

    @Test fun fourthRedirectAndClosedVisitStopBeforeNextRequest() {
        var count = 0
        assertThrows(IOException::class.java) {
            fetch { request -> request.response(302, "/next-${++count}") }
        }
        assertEquals(4, count)
        count = 0
        assertThrows(IOException::class.java) {
            fetch(active = { count == 0 }) { request ->
                count++
                request.response(307, "/other")
            }
        }
        assertEquals(1, count)
    }

    @Test fun missingFileAndOversizeAfterRedirectHaveDistinctErrors() {
        for (code in listOf(404, 410)) {
            assertThrows(RoomMediaFailure.Missing::class.java) { fetch { it.response(code) } }
        }
        assertThrows(RoomMediaFailure.TooLarge::class.java) {
            fetch {
                if (it.url == image.url) it.response(301, "/full")
                else it.response(200).newBuilder().body(Buffer().asResponseBody(null, 12L * 1024 * 1024)).build()
            }
        }
    }

    @Test fun declaredAndStreamedImageLengthsAreBounded() {
        for (size in listOf(10L * 1024 * 1024, -1L)) {
            val client = TransportClients(OkHttpClient()) { error("unused") }.roomMediaCalls(image) { true }
            val local = (client as OkHttpClient).newBuilder().addInterceptor { chain ->
                val data = Buffer().apply {
                    if (size == -1L) repeat(129) { write(ByteArray(64 * 1024)) }
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(data.asResponseBody(null, size)).build()
            }.build()
            val error = assertThrows(IOException::class.java) {
                local.newCall(Request.Builder().url(image.url).build()).execute().use { it.body.bytes() }
            }
            assertEquals("Image too large", error.message)
        }
    }
}

class PrivateRelayFramesTest {
    private val socket = WebSocketImpl(object : WebSocketClient(URI("ws://localhost")) {
        override fun onOpen(handshake: ServerHandshake) = Unit
        override fun onMessage(text: String) = Unit
        override fun onClose(code: Int, reason: String?, remote: Boolean) = Unit
        override fun onError(error: Exception) = Unit
    }, RoomFrames())

    @Test fun cumulativeFragmentBytesAndCountAreBoundedAcrossCopies() {
        val draft = RoomFrames().copyInstance()
        draft.processFrame(socket, BinaryFrame().apply {
            isFin = false
            setPayload(ByteBuffer.allocate(MAX_RELAY_MESSAGE_CHARS))
        })
        assertThrows(LimitExceededException::class.java) {
            draft.processFrame(socket, ContinuousFrame().apply { setPayload(ByteBuffer.allocate(1)) })
        }
        val empty = RoomFrames()
        empty.processFrame(socket, BinaryFrame().apply { isFin = false })
        repeat(1023) { empty.processFrame(socket, ContinuousFrame().apply { isFin = false }) }
        assertThrows(LimitExceededException::class.java) {
            empty.processFrame(socket, ContinuousFrame().apply { isFin = false })
        }
        assertThrows(InvalidHandshakeException::class.java) {
            RoomFrames().translateHandshake(ByteBuffer.allocate(32 * 1024 + 1))
        }
    }
}
