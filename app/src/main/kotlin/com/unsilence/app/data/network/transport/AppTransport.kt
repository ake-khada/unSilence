package com.unsilence.app.data.network.transport

import com.unsilence.app.data.BROWSER_USER_AGENT
import com.unsilence.app.data.network.Nip05HttpClient
import com.unsilence.app.data.network.UntrustedHttpNetworkGuard
import com.unsilence.app.data.relay.RECONNECT_HANDSHAKE_TIMEOUT_MS
import com.unsilence.app.data.wallet.ZAP_NETWORK_LEG_TIMEOUT_MS
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS

/** Long-lived consumers select their transport when creating each request or socket. */
internal class AppTransport(private val current: () -> TransportClients) {
    fun calls(select: TransportClients.() -> Call.Factory): Call.Factory =
        Call.Factory { request -> current().select().newCall(request) }

    fun sockets(select: TransportClients.() -> WebSocket.Factory): WebSocket.Factory =
        WebSocket.Factory { request, listener -> current().select().newWebSocket(request, listener) }
}

internal fun directClient(): OkHttpClient = OkHttpClient.Builder()
    .directDestinations()
    .connectTimeout(10, SECONDS)
    .readTimeout(0, SECONDS)
    .writeTimeout(30, SECONDS)
    .pingInterval(25, SECONDS)
    .build()

/** One set per route. Derivatives share the base pool and retain each operation's limits. */
internal class TransportClients(val base: OkHttpClient, previewCache: () -> Cache) {
    val relay by lazy {
        base.newBuilder().callTimeout(RECONNECT_HANDSHAKE_TIMEOUT_MS, MILLISECONDS).build()
    }
    val media by lazy {
        base.newBuilder()
            .dispatcher(limitedDispatcher(8, 4))
            .readTimeout(30, SECONDS)
            .pingInterval(0, SECONDS)
            .addNetworkInterceptor(UntrustedHttpNetworkGuard)
            .build()
    }
    val image by lazy {
        base.newBuilder()
            .dispatcher(limitedDispatcher(12, 6))
            .readTimeout(15, SECONDS)
            .pingInterval(0, SECONDS)
            .addNetworkInterceptor(UntrustedHttpNetworkGuard)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("User-Agent", BROWSER_USER_AGENT).build())
            }
            .build()
    }
    val avatar by lazy {
        image.newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(5, SECONDS).build()
    }
    val dimensions by lazy {
        image.newBuilder().connectTimeout(5, SECONDS).readTimeout(5, SECONDS).build()
    }
    val preview by lazy {
        base.newBuilder()
            .cache(previewCache())
            .connectTimeout(5, SECONDS)
            .readTimeout(5, SECONDS)
            .followRedirects(true)
            .addNetworkInterceptor(UntrustedHttpNetworkGuard)
            .build()
    }
    val nip05 by lazy {
        val limit = Nip05HttpClient.MAX_CONCURRENT_RESOLUTIONS
        base.newBuilder()
            .dispatcher(limitedDispatcher(limit, limit))
            .connectTimeout(4, SECONDS)
            .readTimeout(4, SECONDS)
            .callTimeout(6, SECONDS)
            .pingInterval(0, SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor(UntrustedHttpNetworkGuard)
            .build()
    }
    val nip11 by lazy {
        base.newBuilder().connectTimeout(8, SECONDS).readTimeout(8, SECONDS).build()
    }
    val primal by lazy {
        base.newBuilder().connectTimeout(5, SECONDS).pingInterval(0, SECONDS).build()
    }
    val trending by lazy { base.newBuilder().pingInterval(0, SECONDS).build() }
    val blossom by lazy {
        base.newBuilder()
            .connectTimeout(15, SECONDS)
            .readTimeout(60, SECONDS)
            .writeTimeout(60, SECONDS)
            .pingInterval(0, SECONDS)
            .build()
    }
    val lnurl by lazy {
        base.newBuilder()
            .callTimeout(ZAP_NETWORK_LEG_TIMEOUT_MS, MILLISECONDS)
            .readTimeout(10, SECONDS)
            .pingInterval(0, SECONDS)
            .addNetworkInterceptor(UntrustedHttpNetworkGuard)
            .build()
    }
    // The persistent payment socket uses the base ping interval. Balance is a short one-shot read.
    val balance by lazy { base.newBuilder().pingInterval(0, SECONDS).build() }

    private fun limitedDispatcher(total: Int, perHost: Int) = Dispatcher().apply {
        maxRequests = total
        maxRequestsPerHost = perHost
    }
}
