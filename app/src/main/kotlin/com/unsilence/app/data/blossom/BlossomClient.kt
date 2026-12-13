package com.unsilence.app.data.blossom

import android.util.Log
import com.unsilence.app.data.network.readBoundedUtf8
import com.unsilence.app.data.network.transport.ForNetwork
import com.unsilence.app.data.network.transport.Purpose
import com.unsilence.app.data.relay.NostrJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "BlossomClient"
private const val MAX_DESCRIPTOR_BYTES = 1024L * 1024
private const val INVALID_RESPONSE = "Invalid upload response."

data class BlossomBlob(
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    val mimeType: String,
    val dimensions: Pair<Int, Int>? = null,
    val blurhash: String? = null,
    val thumbnailUrl: String? = null,
    val durationMs: Long? = null,
)

// Only fixed app text can reach an editor or be retained in its saved state.
internal class UploadFailure(message: String) : IOException(message)

internal fun Throwable.uploadFailureMessage(): String = when (this) {
    is UploadFailure, is ImageSourceTooLargeException, is OriginalImagePrivacyException,
    is OriginalVideoPrivacyException -> message ?: "Upload failed"
    is SecurityException, is FileNotFoundException -> "File unavailable. Remove it and choose it again."
    else -> "Upload failed. Try again."
}

private fun rejection(code: Int): UploadFailure = UploadFailure(when (code) {
    401 -> "Upload authorization failed."
    402 -> "This server requires payment."
    403 -> "This server doesn’t allow the upload."
    413 -> "File too large for this server."
    415 -> "This server doesn’t support this file type."
    429 -> "Upload limit reached. Try later."
    507 -> "This server is out of space."
    in 500..599 -> "Upload server unavailable. Try later."
    else -> "Server rejected the upload."
})

@Singleton
class BlossomClient @Inject constructor(
    @param:ForNetwork(Purpose.Blossom) private val client: Call.Factory,
    private val authSigner: BlossomAuthSigner,
) {
    /**
     * Upload a file to a Blossom server — streams content without loading into memory.
     * Used for large files (video).
     */
    suspend fun upload(
        file: File,
        mimeType: String,
        serverUrl: String,
        expectedPubkey: String? = null,
    ): Result<BlossomBlob> = withContext(Dispatchers.IO) {
        try {
            val sha256hex = sha256Streaming(file)
            val body = object : RequestBody() {
                override fun contentType() = mimeType.toMediaType()
                override fun contentLength() = file.length()
                override fun writeTo(sink: BufferedSink) {
                    file.inputStream().use { input ->
                        val buf = ByteArray(8192)
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            sink.write(buf, 0, read)
                        }
                    }
                }
            }
            Result.success(executeUpload(body, sha256hex, mimeType, file.length(), serverUrl, expectedPubkey))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun executeUpload(
        body: RequestBody,
        sha256hex: String,
        mimeType: String,
        sizeBytes: Long,
        serverUrl: String,
        expectedPubkey: String?,
    ): BlossomBlob {
        val uploadUrl = serverUrl.trimEnd('/') + "/upload"

        val authHeader = authSigner.authHeader(sha256Hex = sha256hex, expectedPubkey = expectedPubkey)
            ?: throw UploadFailure("Couldn’t sign upload.")

        val request = Request.Builder()
            .url(uploadUrl)
            .put(body)
            .header("Authorization", authHeader)
            .build()

        val responseBody = try {
            client.newCall(request).uploadResponse()
        } catch (e: IOException) {
            if (e is UploadFailure || e is FileNotFoundException) throw e
            Log.w(TAG, "Upload transport failed")
            throw UploadFailure("Couldn’t reach the upload server.")
        }
        return try {
            parseDescriptor(responseBody, sha256hex, mimeType, sizeBytes)
        } catch (_: IllegalArgumentException) {
            throw UploadFailure(INVALID_RESPONSE)
        }
    }

    private fun parseDescriptor(responseBody: String, sha256hex: String, mimeType: String, sizeBytes: Long): BlossomBlob {
        val json = NostrJson.parseToJsonElement(responseBody).jsonObject
        val blobUrl = requireNotNull(json["url"]?.jsonPrimitive?.content)
        val parsed = requireNotNull(blobUrl.toHttpUrlOrNull())
        require(blobUrl.startsWith("${parsed.scheme}://", ignoreCase = true))
        require(parsed.username.isEmpty() && parsed.password.isEmpty())
        require(blobUrl.none { it.isWhitespace() || it.isISOControl() })
        val blobSha256 = json["sha256"]?.jsonPrimitive?.content ?: ""
        val blobSize = json["size"]?.jsonPrimitive?.long ?: sizeBytes
        val blobType = json["type"]?.jsonPrimitive?.content ?: mimeType

        if (blobSha256.isNotEmpty() && blobSha256 != sha256hex) {
            Log.w(TAG, "Upload server returned a different file hash")
        }

        // Extract NIP-94 metadata from response (nested under "nip94" array)
        val nip94 = json["nip94"]?.jsonArray
            ?.associate { entry ->
                val arr = entry.jsonArray
                val key = arr.getOrNull(0)?.jsonPrimitive?.content ?: ""
                val value = arr.getOrNull(1)?.jsonPrimitive?.content ?: ""
                key to value
            } ?: emptyMap()

        val dimensions = parseDimensions(nip94["dim"])
        val blurhash = nip94["blurhash"]
        val thumbnailUrl = nip94["thumb"]

        return BlossomBlob(
            url = blobUrl,
            sha256 = blobSha256.ifEmpty { sha256hex },
            sizeBytes = blobSize,
            mimeType = blobType,
            dimensions = dimensions,
            blurhash = blurhash,
            thumbnailUrl = thumbnailUrl,
        )
    }

    /** Parse "WxH" dimension string (e.g. "100x100") to Pair(width, height). */
    private fun parseDimensions(dim: String?): Pair<Int, Int>? {
        if (dim == null) return null
        val parts = dim.split("x", ignoreCase = true)
        if (parts.size != 2) return null
        val w = parts[0].toIntOrNull() ?: return null
        val h = parts[1].toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }

    private fun sha256Streaming(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(8192)
            var read: Int
            while (input.read(buf).also { read = it } != -1) {
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Cancelling an editor upload also closes the in-flight network call. */
private suspend fun Call.uploadResponse(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use {
                    if (!it.isSuccessful) {
                        Log.w(TAG, "Upload rejected with HTTP ${it.code}")
                        throw rejection(it.code)
                    }
                    val body = it.body
                    if (body.contentLength() > MAX_DESCRIPTOR_BYTES) throw UploadFailure(INVALID_RESPONSE)
                    readBoundedUtf8(body.source(), MAX_DESCRIPTOR_BYTES) ?: throw UploadFailure(INVALID_RESPONSE)
                }
            } catch (error: IOException) {
                continuation.resumeWithException(error)
                return
            }
            continuation.resume(result)
        }
    })
}
