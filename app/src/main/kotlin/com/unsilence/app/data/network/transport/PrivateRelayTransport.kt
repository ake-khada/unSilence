package com.unsilence.app.data.network.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.unsilence.app.data.relay.PrivateRelayStore
import com.unsilence.app.data.relay.RelayConnection
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.InetSocketAddress
import javax.inject.Inject

private const val ROOM_LABEL = "wss://private.invalid"

internal class PrivateRelayTransport internal constructor(
    private val connectivity: ConnectivityManager?,
    private val routes: NetworkRouteOwner,
    private val store: PrivateRelayStore,
) {
    @Inject constructor(
        @ApplicationContext context: Context, routes: NetworkRouteOwner, store: PrivateRelayStore,
    ) : this(context.getSystemService(ConnectivityManager::class.java), routes, store)

    fun networks(address: PrivateRelayAddress) = if (address.needsVpn) {
        checkNotNull(connectivity).privateRelayVpn()
    } else flowOf(null)

    suspend fun connection(account: String, address: PrivateRelayAddress, vpn: Network?): RelayConnection {
        val lane = routes.privateRelayLane(account, address.route) ?: throw IOException("Room route unavailable")
        if (address.needsVpn != (vpn != null) || !store.isSaved(account, address)) throw IOException()
        val visit = currentCoroutineContext().job
        val active = { visit.isActive && lane.activeRoute == address.route }
        if (address.route == NetworkRoute.Tor) {
            val clients = routes.torContentFor(lane) ?: throw IOException("Requires Tor")
            return clients.privateOnion(address, active)
        }
        // Only the adapter receives the real address. Public diagnostics, URL normalization
        // and any warning from RelayConnection see this non-routable label.
        return RelayConnection(ROOM_LABEL, WebSocket.Factory { request, listener ->
            val raw = lane.privateSocket()
            PrivateRelaySocket(request, listener, address, raw, active, routes::finishPrivateClose) {
                // Invoked on the dedicated socket reader. Creation can race with removal.
                if (!runBlocking { store.isSaved(account, address) } || !active()) throw IOException()
                if (vpn != null) checkNotNull(connectivity).requireTailnet(vpn)
                val target = address.destination { host -> lane.privateLookup { checkNotNull(vpn).getAllByName(host) } }
                if (vpn != null) {
                    checkNotNull(connectivity).requireTailnet(vpn)
                    if (address.literal == null && !runBlocking { store.isSaved(account, address) }) throw IOException()
                    vpn.bindSocket(raw)
                }
                if (!active()) throw IOException()
                raw.connect(InetSocketAddress(target, address.port), 5_000)
            }
        })
    }
}

/** Reuse the Tor transport, never a public subscription, relay history or alias. */
internal fun TransportClients.privateOnion(address: PrivateRelayAddress, active: () -> Boolean): RelayConnection {
    val route = lane ?: throw IOException("Requires Tor")
    if (!tor || address.route != NetworkRoute.Tor) throw IOException("Invalid room route")
    return route.privateConnection(onionRelay, address.url) { route.activeRoute == NetworkRoute.Tor && active() }
}

/** Keep addresses, server close text and transport errors out of shared relay diagnostics. */
internal fun RouteLane.privateConnection(
    sockets: WebSocket.Factory,
    url: String,
    active: () -> Boolean,
): RelayConnection {
    return RelayConnection(ROOM_LABEL, WebSocket.Factory { request, listener ->
        if (!active()) throw IOException("Private connection closed")
        socket(sockets, request.newBuilder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (active()) listener.onOpen(webSocket, response) else webSocket.cancel()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (active()) listener.onMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosed(webSocket, code, "")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(webSocket, IOException("Private relay disconnected"), null)
            }
        })
    })
}
