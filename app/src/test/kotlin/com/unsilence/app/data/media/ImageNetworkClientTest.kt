package com.unsilence.app.data.media

import coil3.Extras
import coil3.network.NetworkRequest
import com.unsilence.app.data.blossom.AvatarNetworkClient
import com.unsilence.app.data.blossom.AvatarRequest
import com.unsilence.app.data.blossom.AvatarRequestKey
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageNetworkClientTest {
    @Test fun leavingAnAvatarStopsItsBodyRead() = cancelDuringRead(avatar = true)
    @Test fun leavingAPhotoStopsItsBodyRead() = cancelDuringRead(avatar = false)

    private fun cancelDuringRead(avatar: Boolean) {
        MockWebServer().use { origin ->
            origin.start(InetAddress.getLoopbackAddress(), 0)
            origin.enqueue(MockResponse().setBody("x".repeat(65536)).throttleBody(1024, 100, TimeUnit.MILLISECONDS))
            origin.enqueue(MockResponse().setBody("next"))
            val reading = CompletableDeferred<Call>()
            val calls = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun responseBodyStart(call: Call) {
                    reading.complete(call)
                }
            }).build()
            val client = AvatarNetworkClient(calls.asImageNetworkClient()) { _, _, _ ->
                error("Cancelled calls must not trigger avatar recovery")
            }
            val url = origin.url("/photo").toString()
            val request = NetworkRequest(url, extras = Extras.Builder().apply {
                if (avatar) set(AvatarRequestKey, AvatarRequest("ab".repeat(32), url))
            }.build())
            try {
                runBlocking {
                    withTimeout(8_000) {
                        supervisorScope {
                            val transfer = async(Dispatchers.IO) {
                                client.executeRequest(request) { it.body!!.writeTo(Buffer()) }
                            }
                            val call = reading.await()
                            try {
                                assertFalse(call.isCanceled())
                                transfer.cancel()
                                assertTrue("The socket must stop even after headers arrived", call.isCanceled())
                            } finally {
                                call.cancel()
                                transfer.join()
                            }
                        }
                        val output = Buffer()
                        client.executeRequest(request) { it.body!!.writeTo(output) }
                        assertEquals("next", output.readUtf8())
                        assertEquals(2, origin.requestCount)
                    }
                }
            } finally {
                calls.dispatcher.cancelAll()
                calls.connectionPool.evictAll()
                calls.dispatcher.executorService.shutdown()
            }
        }
    }
}
