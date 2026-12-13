package com.unsilence.app.data.blossom

import android.content.ContentResolver
import android.content.ContextWrapper
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.storage.FakeSecretRecordStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BlossomUploadTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = object : ContextWrapper(null) {}
    private val keys = KeyManager(FakeSecretRecordStore()).apply { check(savePrivateKey("11".repeat(32))) }
    private val signer = BlossomAuthSigner(SigningManager(keys, object : ContentResolver(context) {}))
    private val target = BlossomUploadTarget("https://upload.example", requireNotNull(keys.getPublicKeyHex()))
    private val url = "https://cdn.example/image.png"
    private val descriptor = """{"url":"$url","size":12,"nip94":[["dim","80x60"]]}"""

    private fun upload(code: Int, body: ResponseBody): Result<BlossomBlob> = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("fixture").header("X-Reason", "untrusted diagnostic").body(body).build()
        }.build()
        BlossomClient(client, signer).upload(folder.newFile(), "image/png", target)
    }

    @Test fun rejectedUploadDoesNotConsumeOrExposeServerText() {
        val bytes = Buffer().writeUtf8("sensitive server response")
        val size = bytes.size
        val error = upload(403, bytes.asResponseBody()).exceptionOrNull()
        assertNotNull(error)
        assertEquals(size, bytes.size)
        assertEquals("This server doesn’t allow the upload.", error?.message)
    }

    @Test fun serverFailuresHaveShortDistinctReasonsWithoutDiagnostics() {
        val errors = mapOf(
            401 to "Upload authorization failed.",
            402 to "This server requires payment.",
            413 to "File too large for this server.",
            415 to "This server doesn’t support this file type.",
            429 to "Upload limit reached. Try later.",
            507 to "This server is out of space.",
            400 to "Server rejected the upload.",
            503 to "Upload server unavailable. Try later.",
        )
        for ((code, expected) in errors) {
            assertEquals("HTTP $code", expected, upload(code, "diagnostic".toResponseBody()).exceptionOrNull()?.message)
        }
    }

    @Test fun missingOrUnusableUrlIsNeverAnUploadedAttachment() {
        val invalidUrls = listOf(
            "  ", "file:///local", "$url extra words", "https:invalid",
            "https://name:password@cdn.example/img", "https://cdn.example/one\\ntwo",
        )
        val invalidDescriptors = listOf("{}", "not JSON", """{"url":null}""") +
            invalidUrls.map { """{"url":"$it"}""" }
        for (invalid in invalidDescriptors) {
            val result = upload(200, invalid.toResponseBody())
            assertEquals(invalid, "Invalid upload response.", result.exceptionOrNull()?.message)
        }
    }

    @Test fun metadataBudgetIncludesTheBoundaryAndStopsOnTheFirstExtraByte() {
        val limit = 1024 * 1024
        val exact = descriptor.padEnd(limit)
        assertEquals(url, upload(200, exact.toResponseBody()).getOrThrow().url)
        val oversized = Buffer().writeUtf8(exact).writeUtf8("  ")
        val result = upload(201, oversized.asResponseBody(null, -1))
        assertEquals("Invalid upload response.", result.exceptionOrNull()?.message)
        assertEquals(1L, oversized.size)
        val declared = Buffer().writeUtf8(descriptor)
        assertTrue(upload(200, declared.asResponseBody(null, limit + 1L)).isFailure)
        assertTrue(declared.size > 0)
    }

    @Test fun successfulUploadKeepsCdnAddressAndDimensions() {
        val blob = upload(201, descriptor.toResponseBody()).getOrThrow()
        assertEquals(url, blob.url)
        assertEquals(80 to 60, blob.dimensions)
        assertEquals(12L, blob.sizeBytes)
        assertEquals("image/png", blob.mimeType)
    }

    @Test fun transportMessageIsNeverShown() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("private address") }.build()
        val failure = BlossomClient(client, signer)
            .upload(folder.newFile(), "image/png", target).exceptionOrNull()
        assertEquals("Couldn’t reach the upload server.", failure?.message)
    }

    @Test fun onlyAppGuidanceCanReachAnEditor() {
        val local = IOException("private address")
        val known = listOf(
            ImageSourceTooLargeException(),
            OriginalImagePrivacyException(local),
            OriginalVideoPrivacyException("Choose High quality to remove metadata.", local),
            UploadFailure("No Blossom server configured"),
        )
        known.forEach { assertEquals(it.message, it.uploadFailureMessage()) }
        for (error in listOf(FileNotFoundException("local URI"), SecurityException("local URI"))) {
            assertEquals("File unavailable. Remove it and choose it again.", error.uploadFailureMessage())
        }
        assertEquals("Upload failed. Try again.", local.uploadFailureMessage())
        assertEquals("Upload failed. Try again.", IllegalStateException("private address").uploadFailureMessage())
    }

    private fun offlineClient() = BlossomClient(object : Call.Factory {
        override fun newCall(request: Request): Call = error("Unexpected network call")
    }, signer)

    @Test fun missingAuthorizationDoesNotStartANetworkCall() = runBlocking {
        val result = offlineClient().upload(folder.newFile(), "image/png", target.copy(owner = "22".repeat(32)))
        assertEquals("Couldn’t sign upload.", result.exceptionOrNull()?.uploadFailureMessage())
    }

    @Test fun changingAccountsAfterSelectionCannotAuthorizeTheOldUpload() = runBlocking {
        check(keys.clear() && keys.savePrivateKey("22".repeat(32)))
        assertNotEquals(target.owner, keys.getPublicKeyHex())
        val result = offlineClient().upload(folder.newFile(), "image/png", target)
        assertEquals("Couldn’t sign upload.", result.exceptionOrNull()?.uploadFailureMessage())
    }

    @Test fun cancellationAbortsTheInFlightCallWithoutReturningAnErrorToTheEditor() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.await(5, TimeUnit.SECONDS)
            throw IOException("cancelled")
        }.build()
        val request = launch {
            BlossomClient(client, signer).upload(folder.newFile(), "image/png", target)
            fail("Cancellation must propagate")
        }
        try {
            val call = withTimeout(5_000) { started.await() }
            request.cancelAndJoin()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
        }
    }
}
