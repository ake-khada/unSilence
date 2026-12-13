package com.unsilence.app.data.network.transport

import com.unsilence.app.data.network.UntrustedHttpNetworkGuard
import com.unsilence.app.data.network.isAllowedUntrustedHttpUrl
import okhttp3.*
import okio.ByteString
import java.io.IOException
import java.net.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.net.SocketFactory
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Carries the originating lane through asynchronous OkHttp callbacks. */
internal interface RoutedWebSocket : WebSocket {
    val lane: RouteLane
    val usesTorTimeouts: Boolean
}

internal class TorSocketFailure(cause: Throwable) : RouteUnavailableException("Tor connection failed") {
    init { initCause(cause) }
}

/** A pool, its raw sockets and in-flight work have the same route and account lifetime. */
internal class RouteLane(
    private val generation: Long,
    private val epoch: Long,
    private val wallet: Boolean,
    private val demand: () -> Unit,
    private val resolver: Dns = Dns.SYSTEM,
    private val platformProxy: ProxySelector? = ProxySelector.getDefault(),
    private val rotatingWallet: Boolean = false,
) {
    private val ready = CountDownLatch(1)
    private val lookups = ReentrantReadWriteLock()
    private val sockets = mutableSetOf<Socket>()
    private val upgrades = mutableSetOf<WebSocket>()
    private val dispatchers = mutableSetOf<Dispatcher>()
    private val proxyConnections = mutableMapOf<Call, Socket>()
    private val pool = ConnectionPool()
    @Volatile private var enabled = true
    @Volatile private var path: NetworkRoute? = null

    val activeRoute: NetworkRoute? get() = if (enabled) path else null
    val readyGeneration: Long? get() = generation.takeIf { enabled && path != null }

    @Synchronized fun open(route: NetworkRoute) {
        if (enabled) {
            path = route
            ready.countDown()
        }
    }

    /** Invalidate synchronously at selection. Drain blocking I/O separately. */
    @Synchronized fun invalidate() {
        enabled = false
        ready.countDown()
    }

    fun drain() {
        invalidate()
        val close = synchronized(this) {
            val owned = sockets.toList() + proxyConnections.values
            val ws = upgrades.toList()
            val active = dispatchers.toList()
            sockets.clear()
            upgrades.clear()
            proxyConnections.clear()
            dispatchers.clear()
            Triple(owned, ws, active)
        }
        close.third.forEach { it.cancelAll() }
        close.second.forEach { it.cancel() }
        close.first.forEach { runCatching { it.close() } }
        pool.evictAll()
        // A resolver submitted before the tap can still be running in Android.
        // Its result is fenced. Do not announce the next route until it returns.
    }

    fun awaitLookups() {
        lookups.write { }
    }

    private fun checkActive() {
        if (!enabled) throw RouteUnavailableException("Connection route retired")
    }

    private fun awaitPath(call: Call): NetworkRoute {
        checkActive()
        path?.let { return it }
        demand()
        if ((wallet && !rotatingWallet) || call.request().method !in READ_METHODS) {
            throw RouteUnavailableException("Connection route is not ready")
        }
        try {
            // Only a new wallet on an already-ready route waits briefly for its retired sockets.
            val waitSeconds = if (rotatingWallet) 5L else 30L
            if (!ready.await(waitSeconds, TimeUnit.SECONDS)) throw RouteUnavailableException("Connection route is not ready")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RouteUnavailableException("Connection wait interrupted")
        }
        checkActive()
        if (call.isCanceled()) throw RouteUnavailableException("Connection wait cancelled")
        return path ?: throw RouteUnavailableException("Connection route unavailable")
    }

    private fun socketFactory(guarded: Boolean) = object : SocketFactory() {
        override fun createSocket(): Socket = synchronized(this@RouteLane) {
            checkActive()
            val socket = when (path) {
                NetworkRoute.Tor -> ArtiSocketFactory(generation, epoch, wallet, guarded, ::forgetSocket).createSocket()
                NetworkRoute.Direct -> object : Socket(Proxy.NO_PROXY) {
                    override fun connect(endpoint: SocketAddress, timeout: Int) {
                        checkActive()
                        super.connect(endpoint, timeout)
                    }

                    override fun close() {
                        try { super.close() } finally { forgetSocket(this) }
                    }
                }
                null -> throw RouteUnavailableException("Connection route is not ready")
            }
            sockets.add(socket)
            socket
        }

        private fun unsupported(): Nothing = throw SocketException("Expected a deferred connect")
        override fun createSocket(host: String, port: Int): Socket = unsupported()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
        override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    }

    @Synchronized private fun forgetSocket(socket: Socket) { sockets.remove(socket) }

    /** A pending VPN lookup belongs to this account and must drain like ordinary DNS. */
    internal fun privateLookup(resolve: () -> Array<InetAddress>): Array<InetAddress> = lookups.read {
        if (activeRoute != NetworkRoute.Direct) throw RouteUnavailableException("Requires Direct")
        resolve().also { checkActive() }
    }

    @Synchronized internal fun privateSocket(): Socket {
        if (activeRoute != NetworkRoute.Direct) throw RouteUnavailableException("Requires Direct")
        return socketFactory(guarded = false).createSocket()
    }

    fun clients(torTimeouts: Boolean, cache: () -> Cache): TransportClients {
        val directResolver = directDns(resolver)
        val directProxy = directProxySelector(platformProxy)
        val proxy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = lookups.read {
                if (!enabled || path != NetworkRoute.Direct) listOf(Proxy.NO_PROXY)
                else directProxy.select(uri)
            }
            override fun connectFailed(uri: URI, address: SocketAddress, e: IOException) {
                if (enabled && path == NetworkRoute.Direct) directProxy.connectFailed(uri, address, e)
            }
        }
        val httpEvents = object : EventListener() {
            // The interceptor already returned when a retained response body fails.
            // Preserve the local cause for caches that receive that read's IOException.
            override fun responseFailed(call: Call, ioe: IOException) {
                if (!enabled && ioe.routeInterruption() == null) {
                    ioe.addSuppressed(RouteUnavailableException("Connection route retired"))
                }
            }

            override fun connectionAcquired(call: Call, connection: Connection) {
                if (connection.route().proxy.type() != Proxy.Type.SOCKS) return
                synchronized(this@RouteLane) {
                    if (enabled) proxyConnections[call] = connection.socket() else connection.socket().close()
                }
            }
            override fun connectionReleased(call: Call, connection: Connection) {
                if (connection.route().proxy.type() == Proxy.Type.SOCKS) synchronized(this@RouteLane) {
                    proxyConnections.remove(call)
                }
            }
        }
        val base = OkHttpClient.Builder()
            .dispatcher(track(Dispatcher())).connectionPool(pool)
            .connectTimeout(if (torTimeouts) 30 else 10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).pingInterval(25, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                if (awaitPath(chain.call()) == NetworkRoute.Direct && chain.request().url.host.isOnion()) {
                    throw RouteUnavailableException("This address requires Tor")
                }
                try {
                    val response = chain.proceed(chain.request())
                    if (!enabled) {
                        response.close()
                        checkActive()
                    }
                    response
                } catch (e: IOException) {
                    checkActive()
                    throw e
                }
            }
            .eventListener(httpEvents)
            .proxySelector(proxy)
            .dns { host ->
                lookups.read {
                    checkActive()
                    val provider = if (path == NetworkRoute.Tor) ArtiSocketFactory.DNS else directResolver
                    provider.lookup(host).also { checkActive() }
                }
            }
            .socketFactory(socketFactory(false)).build()
        val guarded = base.newBuilder().socketFactory(socketFactory(true)).build()
        val guard = Interceptor { chain ->
            if (path == NetworkRoute.Tor) {
                if (!isAllowedUntrustedHttpUrl(chain.request().url)) throw IOException("Blocked untrusted URL")
                chain.proceed(chain.request())
            } else UntrustedHttpNetworkGuard.intercept(chain)
        }
        return TransportClients(base, publicDestinations = guarded, guard = guard, tor = torTimeouts, lane = this, previewCache = cache)
    }

    @Synchronized fun track(dispatcher: Dispatcher): Dispatcher = dispatcher.also {
        if (enabled) dispatchers.add(it)
    }

    fun socket(
        factory: WebSocket.Factory, request: Request, listener: WebSocketListener,
        torTimeouts: Boolean = activeRoute == NetworkRoute.Tor,
    ): WebSocket {
        // OkHttp replaces the HTTP event listener for upgrades. Keep the actual
        // WebSocket through its terminal callback, including on platform SOCKS.
        val handle = object : RoutedWebSocket {
            override val lane = this@RouteLane
            override val usesTorTimeouts = torTimeouts
            @Volatile lateinit var upstream: WebSocket
            override fun request() = request
            override fun queueSize() = upstream.queueSize()
            override fun send(text: String) = enabled && upstream.send(text)
            override fun send(bytes: ByteString) = enabled && upstream.send(bytes)
            override fun close(code: Int, reason: String?) = enabled && upstream.close(code, reason)
            override fun cancel() = upstream.cancel()
        }
        val observer = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handle.upstream = webSocket
                if (enabled) listener.onOpen(handle, response) else webSocket.cancel()
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (enabled) listener.onMessage(handle, text)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (enabled) listener.onMessage(handle, bytes)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (enabled) listener.onClosing(handle, code, reason)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(this@RouteLane) { upgrades.remove(webSocket) }
                listener.onClosed(handle, code, reason)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(this@RouteLane) { upgrades.remove(webSocket) }
                val failure = when {
                    !enabled -> RouteUnavailableException("Connection route retired")
                    path == NetworkRoute.Tor && t.routeInterruption() == null ->
                        TorSocketFailure(t)
                    else -> t
                }
                listener.onFailure(handle, failure, response)
            }
        }
        return synchronized(this) {
            val upstream = factory.newWebSocket(request, observer)
            handle.upstream = upstream
            if (enabled) upgrades.add(upstream) else upstream.cancel()
            handle
        }
    }

    private companion object {
        val READ_METHODS = setOf("GET", "HEAD")
    }
}
