package com.unsilence.app.ui.navigation

import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.ui.shared.publicNostrLink
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class IncomingShareTest {
    private val author = "ab".repeat(32)
    private val npub = NPub.create(author)

    @Test fun `a lone identifier scheme or shared web target uses the public router`() {
        for (text in listOf(npub, "NOSTR:$npub", publicNostrLink(npub), "  $npub\n", npub.uppercase())) {
            val item = resolveSharedText(text)
            assertEquals(DeepLinkTarget.Profile(author), item.link)
            assertNull(item.text)
        }
    }

    @Test fun `ordinary text and web links stay exactly editable`() {
        for (text in listOf("Bunker: a story", "  café\n🚆 ", "Look at $npub", "https://example.org/a?b=1", "https://njump.me.example.org/$npub")) {
            val item = resolveSharedText(text)
            assertNull(item.link)
            assertEquals(text, item.text)
            assertFalse(item.toString().contains(text))
        }
    }

    @Test fun `malformed public targets never become posts`() {
        val corrupt = npub.dropLast(1) + if (npub.last() == 'q') 'p' else 'q'
        for (text in listOf("nostr:", npub + ".", publicNostrLink("$npub/else"), corrupt, "Npub" + npub.drop(4), "nostr:unsupported")) {
            rejected(text)
        }
    }

    @Test fun `private data and non text inputs never enter a route`() {
        for (token in listOf("NSEC1...", "ncryptsec1...", "nostr+walletconnect:secret", "bunker://service",
            "nostrconnect:sign", "nostrsigner:key", "nwc:secret", "content://file", "file:///local",
            "lightning:invoice", "LNURL1aaa", "lnbc1000n1", "bitcoin:address", author, "a\u0000b",
        )) {
            rejected("Other words $token more text")
            rejected(token)
        }
    }

    @Test fun `shares are bounded before classification`() {
        rejected("  \n")
        val maximum = "Z".repeat(ParseLimits.MAX_NOTE_PARSE_CHARS)
        assertEquals(maximum, resolveSharedText(maximum).text)
        rejected(maximum + "Z")
    }

    @Test fun `single slot latest wins and no text survives stack serialization`() {
        val router = DeepLinkRouter()
        val item = resolveSharedText("Transient words")
        router.submit(item)
        assertSame(item, router.pendingTarget.value)
        router.submit("nostr:$author")
        assertFalse(router.consume(item))
        router.submit(item)
        router.clear()
        assertNull(router.pendingTarget.value)
        val route = AppEntry("test", AppDestination.Compose(share = item))
        val encoded = Json.encodeToString(route)
        assertFalse(encoded.contains("Transient words"))
        assertFalse(route.toString().contains("Transient words"))
        assertNull((Json.decodeFromString<AppEntry>(encoded).destination as AppDestination.Compose).share)
    }

    private fun rejected(text: String) {
        val result = resolveSharedText(text)
        assertNull(result.link)
        assertNull(result.text)
    }
}
