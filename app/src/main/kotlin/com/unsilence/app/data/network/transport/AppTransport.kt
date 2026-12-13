package com.unsilence.app.data.network.transport

import com.unsilence.app.data.BROWSER_USER_AGENT
import com.unsilence.app.data.network.Nip05HttpClient
import com.unsilence.app.data.network.UntrustedHttpNetworkGuard
import com.unsilence.app.data.network.isPublicInternetAddress
import com.unsilence.app.data.relay.RECONNECT_HANDSHAKE_TIMEOUT_MS
import com.unsilence.app.data.wallet.ZAP_NETWORK_LEG_TIMEOUT_MS
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS

internal const val TOR_EPHEMERAL_HANDSHAKE_MS = 4_000L

private class RoutedCalls(
    val clients: () -> TransportClients,
    val select: TransportClients.() -> Call.Factory,
) : Call.Factory {
    override fun newCall(request: okhttp3.Request): Call = clients().select().newCall(request)
}

/** Remote thumbnail extraction crosses Android's media framework, which can swallow IOExceptions. */
internal fun Call.Factory.readyRouteGeneration(): Long? {
    val lane = (this as? RoutedCalls)?.clients?.invoke()?.lane ?: return 0L
    return lane.readyGeneration
}

/** Long-lived consumers select their transport when creating each request or socket. */
internal class AppTransport(
    private val wallet: (() -> TransportClients)? = null,
    private val current: () -> TransportClients,
) {
    fun calls(funds: Boolean = false, select: TransportClients.() -> Call.Factory): Call.Factory =
        RoutedCalls(if (funds && wallet != null) wallet else current, select)

    fun sockets(funds: Boolean = false, select: TransportClients.() -> WebSocket.Factory): WebSocket.Factory =
        WebSocket.Factory { request, listener ->
            val clients = if (funds && wallet != null) wallet() else current()
            val factory = clients.select()
            clients.lane?.socket(factory, request, listener, clients.tor) ?: factory.newWebSocket(request, listener)
        }
}

internal fun directClient(): OkHttpClient = OkHttpClient.Builder()
    .directDestinations()
    .connectTimeout(10, SECONDS)
    .readTimeout(0, SECONDS)
    .writeTimeout(30, SECONDS)
    .pingInterval(25, SECONDS)
    .build()

/** One set per route. Derivatives share the base pool and retain each operation's limits. */
internal class TransportClients(
    val base: OkHttpClient,
    private val publicDestinations: OkHttpClient = base,
    private val guard: okhttp3.Interceptor = UntrustedHttpNetworkGuard,
    val tor: Boolean = false,
    val lane: RouteLane? = null,
    previewCache: () -> Cache,
) {
    val relay by lazy {
        base.newBuilder().callTimeout(RECONNECT_HANDSHAKE_TIMEOUT_MS, MILLISECONDS).build()
    }
    val media by lazy {
        publicDestinations.newBuilder()
            .dispatcher(limitedDispatcher(8, 4))
            .readTimeout(30, SECONDS)
            .pingInterval(0, SECONDS)
            .addNetworkInterceptor(guard)
            .build()
    }
    val image by lazy {
        publicDestinations.newBuilder()
            .dispatcher(limitedDispatcher(12, 6))
            .readTimeout(15, SECONDS)
            .pingInterval(0, SECONDS)
            .addNetworkInterceptor(guard)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("User-Agent", BROWSER_USER_AGENT).build())
            }
            .build()
    }
    val avatar by lazy {
        image.newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(if (tor) 45 else 5, SECONDS).build()
    }
    val dimensions by lazy {
        image.newBuilder().connectTimeout(if (tor) 30 else 5, SECONDS).readTimeout(5, SECONDS).build()
    }
    val preview by lazy {
        publicDestinations.newBuilder()
            .cache(previewCache())
            .connectTimeout(if (tor) 30 else 5, SECONDS)
            .readTimeout(5, SECONDS)
            .followRedirects(true)
            .addNetworkInterceptor(guard)
            .build()
    }
    val nip05 by lazy {
        val limit = Nip05HttpClient.MAX_CONCURRENT_RESOLUTIONS
        publicDestinations.newBuilder()
            .dispatcher(limitedDispatcher(limit, limit))
            .connectTimeout(if (tor) 30 else 4, SECONDS)
            .readTimeout(4, SECONDS)
            .callTimeout(if (tor) 45 else 6, SECONDS)
            .pingInterval(0, SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor(guard)
            .build()
    }
    val onionDiscovery by lazy {
        publicDestinations.newBuilder()
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(15, SECONDS).addNetworkInterceptor(guard).build()
    }
    // A signed inbox list can name another operator's service. Use the guarded Tor
    // socket or public DNS answers on Direct, and never redirect an inbox handshake.
    val inbox by lazy {
        publicDestinations.newBuilder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .dns { host ->
                publicDestinations.dns.lookup(host).also { answers ->
                    if (!tor && answers.any { !it.isPublicInternetAddress() }) throw java.io.IOException("Non-public address")
                }
            }.build()
    }
    val onionRelay by lazy {
        relay.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }
    val nip11 by lazy {
        base.newBuilder().connectTimeout(if (tor) 30 else 8, SECONDS).readTimeout(8, SECONDS).build()
    }
    val primal by lazy {
        base.newBuilder().connectTimeout(if (tor) 30 else 5, SECONDS).pingInterval(0, SECONDS).build()
    }
    val trending by lazy { base.newBuilder().pingInterval(0, SECONDS).build() }
    val blossom by lazy {
        base.newBuilder()
            .connectTimeout(if (tor) 30 else 15, SECONDS)
            .readTimeout(60, SECONDS)
            .writeTimeout(60, SECONDS)
            .pingInterval(0, SECONDS)
            .build()
    }
    val lnurl by lazy {
        publicDestinations.newBuilder()
            .callTimeout(if (tor) 45000L else ZAP_NETWORK_LEG_TIMEOUT_MS, MILLISECONDS)
            .readTimeout(10, SECONDS)
            .pingInterval(0, SECONDS)
            .addNetworkInterceptor(guard)
            .build()
    }
    // The persistent payment socket uses the base ping interval. Balance is a short one-shot read.
    val balance by lazy { base.newBuilder().pingInterval(0, SECONDS).build() }

    private fun limitedDispatcher(total: Int, perHost: Int) = Dispatcher().apply {
        lane?.track(this)
        maxRequests = total
        maxRequestsPerHost = perHost
    }
}
