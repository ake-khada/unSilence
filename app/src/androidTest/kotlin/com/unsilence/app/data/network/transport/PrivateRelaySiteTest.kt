package com.unsilence.app.data.network.transport

import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** OkHttp reads the Public Suffix List from the Android application's assets. */
@RunWith(AndroidJUnit4::class)
class PrivateRelaySiteTest {
    private val image = checkNotNull(RoomMedia.parse("https://images.example/file.jpg", null))

    private fun fetch(item: RoomMedia = image, answer: (Request) -> Response): String {
        val client = TransportClients(OkHttpClient()) { error("No shared cache") }.roomMediaCalls(item) { true }
        val local = (client as OkHttpClient).newBuilder().addInterceptor { answer(it.request()) }.build()
        return local.newCall(Request.Builder().url(item.url).build()).execute().use { checkNotNull(it.body).string() }
    }

    private fun Request.response(code: Int, location: String? = null) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { if (location != null) header("Location", location) }
            .body("body-$code".toResponseBody()).build()

    @Test fun oneTapCoversAServiceAndItsImageSubdomain() {
        val original = checkNotNull(RoomMedia.parse("https://example.org/i/file.jpg", null))
        val seen = mutableListOf<String>()
        val result = fetch(original) { request ->
            seen += request.url.toString()
            when (seen.size) {
                1 -> request.response(301, "https://image.example.org/file.jpg")
                2 -> request.response(307, "/resp/720p/file.jpg")
                else -> request.response(200)
            }
        }
        assertEquals("body-200", result)
        assertEquals(listOf(
            original.url.toString(), "https://image.example.org/file.jpg", "https://image.example.org/resp/720p/file.jpg",
        ), seen)
    }

    @Test fun newPortLookalikeAndSeparatePublicSuffixTenantsStillRequireConsent() {
        for ((start, destination) in listOf(
            "example.org" to "image.example.org:8443", "example.org" to "otherexample.org",
            "example.org" to "example.org.other.org", "one.github.io" to "two.github.io",
            "one.co.uk" to "two.co.uk", "1.1.1.1" to "8.8.8.8",
        )) {
            val original = checkNotNull(RoomMedia.parse("https://$start/file.jpg", null))
            var count = 0
            assertThrows(RoomMediaFailure.Confirm::class.java) {
                fetch(original) {
                    count++
                    it.response(301, "https://$destination/file.jpg")
                }
            }
            assertEquals(destination, 1, count)
        }
    }

    @Test fun aNewSiteRequiresConsentBeforeContactAndKeepsTheOriginalHopLimit() {
        val hosts = mutableListOf<String>()
        val confirmation = assertThrows(RoomMediaFailure.Confirm::class.java) {
            fetch { request ->
                hosts += request.url.host
                if (hosts.size == 1) request.response(301, "/resized")
                else request.response(302, "https://cdn.example/content")
            }
        }
        assertEquals(listOf("images.example", "images.example"), hosts)
        assertEquals("https://cdn.example/content", confirmation.target.url.toString())
        assertFalse(confirmation.target.video)
        assertThrows(RoomMediaFailure.Blocked::class.java) {
            fetch(confirmation.target) { request ->
                hosts += request.url.host
                request.response(307, "/file-${hosts.size}")
            }
        }
        assertEquals(listOf("images.example", "images.example", "cdn.example", "cdn.example"), hosts)
    }
}
