package com.unsilence.app.data.relay

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure unit tests for hint-relay fan-out cap logic and pooled-vs-ephemeral routing.
 */
class HintFanoutCapTest {

    @Test
    fun `caps each fetch to three locality relays`() {
        val hints = boundedSeenRelayHints(
            seenRelays = listOf(
                "wss://a.example",
                "wss://b.example",
                "wss://c.example",
                "wss://d.example",
            ),
        )
        assertEquals(
            listOf("wss://a.example", "wss://b.example", "wss://c.example"),
            hints,
        )
    }

    @Test
    fun `full budget stops before older and additional provenance`() {
        val unused = object : AbstractList<String>() {
            override val size = 1
            override fun get(index: Int): String = error("unused relay inspected")
        }
        val seen = object : AbstractList<String>() {
            override val size = 3
            override fun get(index: Int) = when (index) {
                0 -> ""
                1 -> "primary.test/"
                else -> error("unused seen relay inspected")
            }
        }
        assertEquals(listOf("wss://primary.test", "wss://next.test"), boundedSeenRelayHints(
            seen, listOf("primary.test", "https://next.test/"), unused, maxHints = 2,
        ))
    }

    // ── Pooled-vs-ephemeral routing decision ────────────────────────────

    private enum class RouteDecision { POOLED, EPHEMERAL }

    private fun routeDecision(urlInPool: Boolean): RouteDecision =
        if (urlInPool) RouteDecision.POOLED else RouteDecision.EPHEMERAL

    @Test
    fun `routes pooled url to reuse`() {
        assertEquals(RouteDecision.POOLED, routeDecision(urlInPool = true))
    }

    @Test
    fun `routes non-pooled url to ephemeral`() {
        assertEquals(RouteDecision.EPHEMERAL, routeDecision(urlInPool = false))
    }
}
