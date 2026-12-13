package com.unsilence.app.data.media

import coil3.network.NetworkClient
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.asNetworkClient
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import okhttp3.Call

/** Coil awaits the response headers, then copies the body to disk with blocking reads. */
internal fun Call.Factory.asImageNetworkClient(): NetworkClient = object : NetworkClient {
    override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
        // A child finishes immediately on cancellation, even when its parent is blocked in read().
        val transfer = Job(currentCoroutineContext().job)
        try {
            val client = Call.Factory { input ->
                newCall(input).also { call ->
                    transfer.invokeOnCompletion { cause -> if (cause != null) call.cancel() }
                }
            }.asNetworkClient()
            return client.executeRequest(request, block)
        } catch (error: IOException) {
            // A cancelled read must not be interpreted as a failed avatar origin.
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            transfer.complete()
        }
    }
}
