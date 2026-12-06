package com.unsilence.app.data.network.transport

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/** An onion address must stay off both the platform resolver and any configured HTTP proxy. */
internal class RouteUnavailableException(message: String) : IOException(message)

private fun String.isOnion(): Boolean {
    val host = trimEnd('.')
    return host.equals("onion", ignoreCase = true) || host.endsWith(".onion", ignoreCase = true)
}

internal fun OkHttpClient.Builder.directDestinations(
    resolver: Dns = Dns.SYSTEM,
    systemProxy: ProxySelector? = ProxySelector.getDefault(),
): OkHttpClient.Builder = dns { host ->
    if (host.isOnion()) throw RouteUnavailableException("This address requires Tor")
    resolver.lookup(host)
}.proxySelector(object : ProxySelector() {
    override fun select(uri: URI): List<Proxy> {
        // Selecting the local DNS path lets OkHttp exhaust the route normally.
        // Throwing from select() leaves its route planner with an unconsumed attempt.
        if (uri.host?.isOnion() == true) return listOf(Proxy.NO_PROXY)
        return systemProxy?.select(uri) ?: listOf(Proxy.NO_PROXY)
    }

    override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {
        systemProxy?.connectFailed(uri, address, failure)
    }
})
