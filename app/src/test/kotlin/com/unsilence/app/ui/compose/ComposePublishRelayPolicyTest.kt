package com.unsilence.app.ui.compose

import com.unsilence.app.data.relay.GLOBAL_RELAY_URLS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposePublishRelayPolicyTest {

    @Test
    fun `confirmation uses cached recipient lists only after outbox readiness and applies current blocks`() {
        val author = "a".repeat(64)
        val recipient = "b".repeat(64)
        val tags = listOf(listOf("p", recipient), listOf("p", author), listOf("p", recipient))
        fun resolve(ready: Boolean, blocked: Set<String>) = resolveComposePublishRelays(
            configuredWriteRelays = emptyList(),
            relayListSettled = ready,
            fallbackRelays = listOf("own.example", "wss://blocked.example"),
            signedAuthor = author,
            signedTags = tags,
            cachedReadRelays = {
                assertEquals(recipient, it)
                listOf("wss://own.example/", "wss://blocked.example/", "ws://localhost:4869", "reader.example/inbox")
            },
            blocked = blocked,
        )
        val blocked = setOf("wss://blocked.example")
        assertTrue(resolve(false, blocked).isEmpty())
        val preview = resolve(true, blocked)
        assertEquals(listOf("wss://own.example", "wss://reader.example/inbox"), preview)
        assertEquals(listOf("wss://own.example"), resolve(true, blocked + "reader.example/inbox"))
    }

    @Test
    fun `settled relay list uses configured write relays`() {
        val configured = listOf("wss://nos.lol", "wss://nostr.mom")

        assertEquals(
            configured,
            resolveComposePublishRelays(
                configuredWriteRelays = configured,
                relayListSettled = true,
                fallbackRelays = GLOBAL_RELAY_URLS,
            ),
        )
    }

    @Test
    fun `settled empty relay list uses global fallback`() {
        assertEquals(
            GLOBAL_RELAY_URLS,
            resolveComposePublishRelays(
                configuredWriteRelays = emptyList(),
                relayListSettled = true,
                fallbackRelays = GLOBAL_RELAY_URLS,
            ),
        )
    }

    @Test
    fun `unsettled empty relay list never uses global fallback`() {
        assertTrue(
            resolveComposePublishRelays(
                configuredWriteRelays = emptyList(),
                relayListSettled = false,
                fallbackRelays = GLOBAL_RELAY_URLS,
            ).isEmpty(),
        )
    }

    @Test
    fun `unsettled relay list uses known configured relays after bounded wait`() {
        val configured = listOf("wss://nos.lol")

        assertEquals(
            configured,
            resolveComposePublishRelays(
                configuredWriteRelays = configured,
                relayListSettled = false,
                fallbackRelays = GLOBAL_RELAY_URLS,
            ),
        )
    }
}
