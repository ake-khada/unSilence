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
import okhttp3.WebSocket
import java.io.IOException
import java.net.InetSocketAddress
import javax.inject.Inject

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
        val lane = routes.privateRelayLane(account) ?: throw IOException("Requires Direct")
        if (address.needsVpn != (vpn != null) || !store.isSaved(account, address)) throw IOException()
        val visit = currentCoroutineContext().job
        val active = { visit.isActive && lane.activeRoute == NetworkRoute.Direct }
        // Only the adapter receives the real address. Public diagnostics, URL normalization
        // and any warning from RelayConnection see this non-routable label.
        return RelayConnection("wss://private.invalid", WebSocket.Factory { request, listener ->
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
