package com.unsilence.app.data.network.transport

import com.unsilence.app.data.relay.V3_ONION_HOST
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/** Only a manual private entry can be saved. Parsing never resolves a hostname. */
internal class PrivateRelayAddress private constructor(
    val uri: URI,
    val literal: InetAddress?,
    val route: NetworkRoute,
) {
    val url: String get() = uri.toASCIIString()
    val port: Int get() = uri.port.takeIf { it != -1 } ?: 80
    val needsVpn: Boolean get() = route == NetworkRoute.Direct && literal?.isLoopbackAddress != true

    companion object {
        private val name = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val ipv4 = Regex("""(?:0|[1-9][0-9]{0,2})(?:\.(?:0|[1-9][0-9]{0,2})){3}""")

        fun parse(input: String): PrivateRelayAddress? {
            val text = input.trim()
            if (text.isEmpty() || text.length > 512 || text.any { it !in '!'..'~' || it == '%' }) return null
            val uri = runCatching { URI(if ("://" in text) text else "ws://$text") }.getOrNull() ?: return null
            if (!uri.scheme.equals("ws", true) || uri.userInfo != null || uri.query != null ||
                uri.fragment != null || uri.rawAuthority?.endsWith(':') != false ||
                (uri.port != -1 && uri.port !in 1..65535)
            ) return null
            val host = uri.host?.lowercase() ?: return null
            val onion = V3_ONION_HOST.matches(host)
            val address = when {
                onion -> {
                    // OkHttp normalizes dot segments. Never dial a different room from the one signed.
                    if (!text.startsWith("ws://", ignoreCase = true) ||
                        uri.path.split('/').any { it == "." || it == ".." }
                    ) return null
                    null
                }
                host == "localhost" -> InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                ipv4.matches(host) -> {
                    val bytes = host.split('.').map { it.toInt().takeIf { n -> n <= 255 }?.toByte() ?: return null }
                    InetAddress.getByAddress(bytes.toByteArray())
                }
                // The URI parser has already validated a bracketed IPv6 literal.
                host.startsWith('[') && ':' in host ->
                    InetAddress.getByName(host.removeSurrounding("[", "]")) as? Inet6Address ?: return null
                host.any { it in 'a'..'z' } && name.matches(host) &&
                    host != "onion" && !host.startsWith("0x") -> null
                else -> return null
            }
            if (address != null && !address.isLoopbackAddress && !address.isTailnetAddress()) return null
            val port = if (uri.port == 80) -1 else uri.port
            // Only the root slash is optional. Paths may select different rooms.
            val canonical = URI("ws", null, host, port, uri.path.takeUnless { it == "/" }, null, null)
            return PrivateRelayAddress(canonical, address, if (onion) NetworkRoute.Tor else NetworkRoute.Direct)
        }
    }
}

internal fun InetAddress.isTailnetAddress(): Boolean {
    val b = address
    return when (b.size) {
        4 -> b[0].toInt() == 100 && b[1].toInt() in 64..127
        16 -> b[0] == 0xfd.toByte() && b[1] == 0x7a.toByte() && b[2] == 0x11.toByte() &&
            b[3] == 0x5c.toByte() && b[4] == 0xa1.toByte() && b[5] == 0xe0.toByte()
        else -> false
    }
}
