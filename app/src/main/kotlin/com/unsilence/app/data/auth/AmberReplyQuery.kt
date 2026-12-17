package com.unsilence.app.data.auth

import android.content.ContentResolver
import android.os.CancellationSignal
import androidx.core.net.toUri
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine

// A slow or non-cooperative provider cannot accumulate parallel Binder calls.
private val inboxIpc = Dispatchers.IO.limitedParallelism(1)

/** NIP-55 remembered permissions only. Keep payloads out of intents, exceptions and logs. */
internal suspend fun amberReplyQuery(
    resolver: ContentResolver,
    signer: AmberSigner,
    account: String,
    method: CommandType,
    payload: String,
    peer: String,
    active: () -> Boolean,
    providerOwner: (String) -> String?,
): String? = suspendCancellableCoroutine { continuation ->
    val cancellation = CancellationSignal()
    continuation.invokeOnCancellation { cancellation.cancel() }
    inboxIpc.dispatch(continuation.context) {
        if (!continuation.isActive) return@dispatch
        val authority = "${signer.packageName}.${method.name}"
        val value = try {
            if (providerOwner(authority) != signer.packageName ||
                !active() || cancellation.isCanceled
            ) null else resolver.query(
                "content://$authority".toUri(), arrayOf(payload, peer, account), null, null, null, cancellation,
            )?.use { cursor ->
                if (cursor.getColumnIndex("rejected") >= 0 || !cursor.moveToFirst()) return@use null
                fun read(name: String) = cursor.getColumnIndex(name).takeIf { it >= 0 }?.let(cursor::getString)
                if (method == CommandType.SIGN_EVENT) read("event")?.takeIf { it.isNotBlank() } ?: read("result")
                else read("result")
            }
        } catch (_: Exception) {
            null
        }
        continuation.resume(value)
    }
}
