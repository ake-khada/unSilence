package com.unsilence.app.data.network.transport

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.IOException
import java.net.InetAddress

/** Observed only while viewing a saved tailnet room on Direct. Never select a carrier by IP. */
internal fun ConnectivityManager.privateRelayVpn(): Flow<Network?> = callbackFlow {
    val callback = object : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var vpn = false
        private var links: LinkProperties? = null

        private fun update() {
            trySend(current?.takeIf { vpn && links?.isTailnet() == true })
        }

        override fun onAvailable(network: Network) {
            current = network
            vpn = false
            links = null
            update()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != current) return
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            update()
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            if (network != current) return
            links = properties
            update()
        }

        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            update()
        }
    }
    trySend(null)
    registerDefaultNetworkCallback(callback)
    awaitClose { unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

private fun LinkProperties.isTailnet(): Boolean =
    linkAddresses.any { it.address.isTailnetAddress() } && dnsServers.isNotEmpty() &&
        dnsServers.all { it.hostAddress == "100.100.100.100" || it == MAGIC_DNS_V6 }

private val MAGIC_DNS_V6 by lazy { InetAddress.getByName("fd7a:115c:a1e0::53") }

/** Revalidate the selected VPN before lookup and before binding. No unbound fallback. */
internal fun ConnectivityManager.requireTailnet(network: Network) {
    if (activeNetwork != network ||
        getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true ||
        getLinkProperties(network)?.isTailnet() != true
    ) throw IOException("Tailscale unavailable")
}

internal fun PrivateRelayAddress.destination(resolve: (String) -> Array<InetAddress>): InetAddress {
    if (route != NetworkRoute.Direct) throw IOException("Requires Tor")
    literal?.let { return it }
    val answers = resolve(uri.host)
    if (answers.isEmpty() || answers.any { !it.isTailnetAddress() }) throw IOException("Invalid tailnet address")
    return answers.firstOrNull { it.address.size == 4 } ?: answers.first()
}
