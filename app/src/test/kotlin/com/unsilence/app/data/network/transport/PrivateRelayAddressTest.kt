package com.unsilence.app.data.network.transport

import com.unsilence.app.data.relay.normalizeMonitoredRelayUrl
import com.unsilence.app.data.relay.normalizeRelayUrl
import java.io.IOException
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class PrivateRelayAddressTest {
    @Test fun explicitOnionRoomsNeverUseTheVpnOrLocalResolver() {
        val host = "a".repeat(54) + "yd.onion"
        val target = requireNotNull(PrivateRelayAddress.parse("ws://${host.uppercase()}:8181/private/"))
        assertEquals("ws://$host:8181/private/", target.url)
        assertEquals(NetworkRoute.Tor, target.route)
        assertFalse(target.needsVpn)
        assertNull(target.literal)
        assertEquals("ws://$host", PrivateRelayAddress.parse("ws://$host:80/")?.url)
        assertThrows(IOException::class.java) { target.destination { error("Onion sent to device DNS") } }
        assertNull(normalizeRelayUrl(target.url))
        for (invalid in listOf(
            host, "wss://$host", "http://$host", "ws://$host.", "ws://x.$host", "ws://$host:0",
            "ws://$host:65536", "ws://u@$host", "ws://$host?x", "ws://$host/#f",
            "ws://$host/a/../b", "ws://$host/./a", "ws://$host/a/%2e%2e/b",
            "ws://${host.drop(1)}", "ws://${host.replace('y', 'b')}", "ws://${host.replace('a', '9')}",
        )) assertNull(invalid, PrivateRelayAddress.parse(invalid))
    }

    @Test fun noResolverForLiteralsAndNoMixedOrEmptyDnsAnswers() {
        for (text in listOf("localhost", "100.72.1.1", "[::1]")) {
            val address = requireNotNull(PrivateRelayAddress.parse(text))
            assertEquals(address.literal, address.destination { error("Unexpected DNS") })
        }
        val name = requireNotNull(PrivateRelayAddress.parse("server"))
        val peer = InetAddress.getByAddress(byteArrayOf(100, 91, 23, 1))
        val public = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        assertEquals(peer, name.destination { arrayOf(peer) })
        assertThrows(IOException::class.java) { name.destination { emptyArray() } }
        assertThrows(IOException::class.java) { name.destination { arrayOf(peer, public) } }
        assertThrows(IOException::class.java) { name.destination { arrayOf(InetAddress.getLoopbackAddress()) } }
    }

    @Test fun loopbackNeverRequiresVpnOrAResolver() {
        for (text in listOf("127.0.0.1:4869", "ws://LOCALHOST:4869/", "ws://[::1]:4869")) {
            val address = requireNotNull(PrivateRelayAddress.parse(text)) { text }
            assertTrue(address.literal!!.isLoopbackAddress)
            assertFalse(address.needsVpn)
            assertEquals(4869, address.port)
            assertEquals(address.url, PrivateRelayAddress.parse(address.url)?.url)
        }
    }

    @Test fun nonRootPathsKeepTheirExactRoomAndTrailingSlash() {
        assertEquals("ws://umbrel:4848", PrivateRelayAddress.parse("ws://Umbrel:4848/")?.url)
        for (path in listOf("/room", "/room/", "/room/other/")) {
            val url = "ws://relay:8080$path"
            assertEquals(url, PrivateRelayAddress.parse(url)?.url)
        }
    }

    @Test fun tailnetDestinationsAreExplicitAndPrivateOnly() {
        for (text in listOf("ws://100.64.0.1:3737", "100.127.255.254", "[fd7a:115c:a1e0::3]:8181",
            "room-server", "Room-Server:4000/nostr")) {
            val entry = requireNotNull(PrivateRelayAddress.parse(text)) { text }
            assertTrue(entry.needsVpn)
            assertEquals(entry.url, PrivateRelayAddress.parse(entry.url)?.url)
            assertNull(normalizeRelayUrl(entry.url))
            assertNull(normalizeMonitoredRelayUrl(entry.url))
        }
        assertEquals("ws://room-server", PrivateRelayAddress.parse("Room-Server:80/")?.url)
        assertNull(PrivateRelayAddress.parse("room-server")!!.literal)
    }

    @Test fun addressesCannotOptIntoOtherDestinations() {
        for (text in listOf("", "relay.example", "wss://room", "https://room", "ws://bad.local",
            "ws://127.0.0.1@room", "ws://room?token=1", "room#part", "room:0", "room:", "room:65536",
            "0x7f000001", "127.1", "127.00.0.1", "127.0.0.256", "2130706433", "100.63.255.255",
            "100.128.0.0", "192.168.0.1", "169.254.169.254", "0.0.0.0", "[::]", "[fe80::a%1]",
            "[fd7a:115c:a1e1::1]", "[::ffff:100.64.0.1]", "room.onion", "onion", "room%2fother",
            "room\nother", "x".repeat(513))) {
            assertNull(text, PrivateRelayAddress.parse(text))
        }
    }
}
