package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.PaginatedFetchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionsPolicyTest {
    @Test
    fun `follower discovery retains count relay redundancy`() {
        assertTrue(FOLLOWER_INDEX_RELAY_URLS.containsAll(FOLLOWER_COUNT_RELAY_URLS))
        assertTrue("wss://purplepag.es" in FOLLOWER_INDEX_RELAY_URLS)
        assertTrue("wss://user.kindpag.es" in FOLLOWER_INDEX_RELAY_URLS)
    }

    @Test
    fun `latest contact list wins and removes stale follower after unfollow`() {
        val subject = "subject"
        val events = listOf(
            ContactListSnapshot("alice", "a1", 10L, setOf(subject)),
            ContactListSnapshot("alice", "a2", 20L, setOf("someone-else")),
            ContactListSnapshot("bob", "b1", 15L, setOf(subject)),
        )

        assertEquals(setOf("bob"), followersFromLatestContactLists(events, subject))
    }

    @Test
    fun `equal timestamp contact lists use deterministic event id tiebreak`() {
        val subject = "subject"
        val events = listOf(
            ContactListSnapshot("alice", "ffff", 20L, setOf(subject)),
            ContactListSnapshot("alice", "0000", 20L, emptySet()),
        )

        assertEquals(emptySet<String>(), followersFromLatestContactLists(events, subject))
    }

    @Test
    fun `follows viewer derives only from materialized contact list`() {
        assertTrue(followsViewer(setOf("me", "other"), "me"))
        assertFalse(followsViewer(setOf("other"), "me"))
        assertFalse(followsViewer(null, "me"))
        assertFalse(followsViewer(setOf("me"), null))
    }

    @Test
    fun `pagination cursor is exclusive and saturates at zero`() {
        assertEquals(99L, nextFollowersCursor(100L))
        assertEquals(0L, nextFollowersCursor(1L))
        assertNull(nextFollowersCursor(0L))
    }

    private fun page(relay: String, oldest: Long, size: Int = FOLLOWERS_PAGE_SIZE, complete: Boolean = true) =
        PaginatedFetchResult(size, 1, oldest, relay, if (complete) 1 else 0, reachedEnd = complete)

    @Test
    fun `only completed indexes leave a partial follower retry including an empty success`() {
        val indexes = listOf("a", "b", "c", "d")
        val pages = listOf(page("a", 900, 7), page("b", 0, 0), page("c", 750, 3, complete = false))
        val partial = FollowerPage(pages, indexes, retrying = false)
        assertEquals(FollowerPageAction.Retry(setOf("c", "d"), unavailable = false), partial.next)
        val retry = (partial.next as FollowerPageAction.Retry).indexes
        val recovered = FollowerPage(listOf(page("d", 720, 1)), retry, retrying = true)
        assertEquals(FollowerPageAction.Retry(setOf("c"), unavailable = false), recovered.next)
        val last = (recovered.next as FollowerPageAction.Retry).indexes
        assertEquals(FollowerPageAction.End, FollowerPage(listOf(page("c", 0, 0)), last, retrying = true).next)
        assertEquals(FollowerPageAction.End, FollowerPage(pages.take(2), indexes.take(2), retrying = false).next)
    }

    @Test
    fun `follower retries keep unavailable sources and a full page restores ordinary paging`() {
        val targets = setOf("b")
        fun retry(vararg pages: PaginatedFetchResult) = FollowerPage(pages.toList(), targets, retrying = true).next
        assertEquals(FollowerPageAction.LoadMore, FollowerPage(emptyList(), targets, retrying = false).next)
        assertEquals(FollowerPageAction.Retry(targets, unavailable = true), retry())
        assertEquals(FollowerPageAction.Retry(targets, unavailable = false), retry(page("b", 0, 0, complete = false)))
        assertEquals(FollowerPageAction.LoadMore, retry(page("b", 450)))
        assertEquals(FollowerPageAction.LoadMore, retry(page("b", 450, complete = false)))
        assertEquals(FollowerPageAction.End, FollowerPage(emptyList(), emptyList(), retrying = true).next)
    }

    @Test
    fun `a deeper boundary includes tied followers once and still makes progress`() {
        val pages = listOf(page("a", 900), page("b", 701))
        val first = nextFollowerCursors(emptyMap(), pages)
        assertEquals(mapOf("a" to 899L, "b" to 701L), first)
        val next = nextFollowerCursors(first, listOf(page("b", 701), page("a", 780)))
        assertEquals(mapOf("a" to 779L, "b" to 700L), next)
    }

    @Test
    fun `short completed indexes advance independently without retiring the index`() {
        val first = nextFollowerCursors(emptyMap(), listOf(page("a", 1_000), page("b", 800)))
        val next = nextFollowerCursors(first, listOf(page("a", 900), page("b", 710, size = 88)))
        assertEquals(mapOf("a" to 899L, "b" to 710L), next)
    }

    @Test
    fun `missing empty and interrupted short indexes retain their own last window`() {
        val first = mapOf("a" to 900L, "b" to 810L, "c" to 700L, "d" to 660L)
        val pages = listOf(page("a", 790), page("b", 780, 20, complete = false), page("c", 0, 0))
        assertEquals(first + ("a" to 789L), nextFollowerCursors(first, pages))
        assertEquals(first, nextFollowerCursors(first, emptyList()))
        assertEquals(emptyMap<String, Long>(), nextFollowerCursors(emptyMap(), listOf(page("a", 0))))
    }

    @Test
    fun `an interrupted full index cannot reopen an older window on a deeper peer`() {
        val first = mapOf("a" to 999L, "b" to 699L)
        val pages = listOf(page("a", 900, complete = false), page("b", 655, 22))
        assertEquals(mapOf("a" to 899L, "b" to 699L), nextFollowerCursors(first, pages))
    }

    @Test
    fun `partial follower refresh only surfaces failure without usable rows`() {
        assertTrue(shouldSurfaceFollowerLoadFailure(fetchCompleted = false, hasFollowers = false))
        assertFalse(shouldSurfaceFollowerLoadFailure(fetchCompleted = false, hasFollowers = true))
        assertFalse(shouldSurfaceFollowerLoadFailure(fetchCompleted = true, hasFollowers = false))
    }

    @Test
    fun `no index and no known followers is unknown`() {
        assertEquals(
            FollowerCount.Unknown,
            reconciledFollowerCount(null, 0, trustedFollowerEstimate = null),
        )
    }

    @Test
    fun `known followers without an index are a lower bound`() {
        assertEquals(
            FollowerCount.AtLeast(3L),
            reconciledFollowerCount(null, 3, trustedFollowerEstimate = null),
        )
    }

    @Test
    fun `index consistent with known followers remains indexed`() {
        assertEquals(
            FollowerCount.Indexed(5L),
            reconciledFollowerCount(5L, 3, trustedFollowerEstimate = null),
        )
        assertEquals(
            FollowerCount.Indexed(3L),
            reconciledFollowerCount(3L, 3, trustedFollowerEstimate = null),
        )
    }

    @Test
    fun `known followers above the index expose the proven lower bound`() {
        assertEquals(
            FollowerCount.AtLeast(3L),
            reconciledFollowerCount(1L, 3, trustedFollowerEstimate = null),
        )
    }

    @Test
    fun `trusted provider count joins the index estimate without claiming local proof`() {
        assertEquals(
            FollowerCount.Indexed(25L),
            reconciledFollowerCount(null, 13, trustedFollowerEstimate = 25L),
        )
        assertEquals(
            FollowerCount.Indexed(25L),
            reconciledFollowerCount(13L, 13, trustedFollowerEstimate = 25L),
        )
    }

    @Test
    fun `strongest third party follower estimate wins`() {
        assertEquals(
            FollowerCount.Indexed(25L),
            reconciledFollowerCount(25L, 13, trustedFollowerEstimate = 20L),
        )
        assertEquals(
            FollowerCount.Indexed(30L),
            reconciledFollowerCount(25L, 13, trustedFollowerEstimate = 30L),
        )
        val largeEstimate = reconciledFollowerCount(
            indexedCount = 1_200L,
            knownFollowers = 13,
            trustedFollowerEstimate = 5_000L,
        )
        assertEquals(FollowerCount.Indexed(5_000L), largeEstimate)
        assertEquals("~5k", formatFollowerCount(largeEstimate))
    }

    @Test
    fun `local proof above every estimate remains a lower bound`() {
        assertEquals(
            FollowerCount.AtLeast(30L),
            reconciledFollowerCount(13L, 30, trustedFollowerEstimate = 25L),
        )
    }

    @Test
    fun `zero trusted estimate is indexed while negative estimates are ignored`() {
        assertEquals(
            FollowerCount.Indexed(0L),
            reconciledFollowerCount(null, 0, trustedFollowerEstimate = 0L),
        )
        assertEquals(
            FollowerCount.Unknown,
            reconciledFollowerCount(-1L, 0, trustedFollowerEstimate = -2L),
        )
    }

    @Test
    fun `lower bound formatting uses raw digits without approximate rounding`() {
        assertEquals("340+", formatFollowerCount(FollowerCount.AtLeast(340L)))
        assertFalse(formatFollowerCount(FollowerCount.AtLeast(340L)).contains("~"))
    }

    @Test
    fun `follower count takes maximum honest relay response`() {
        assertEquals(
            120L,
            maxFollowerCount(
                listOf(
                    Nip45CountResult(100L, limited = false),
                    Nip45CountResult(10_000L, limited = true),
                    null,
                    Nip45CountResult(120L, limited = false),
                ),
            ),
        )
        assertNull(maxFollowerCount(listOf(Nip45CountResult(500L, limited = true))))
        assertNull(maxFollowerCount(listOf(null, null)))
    }

    @Test
    fun `follower count formatting rounds before selecting the unit`() {
        val cases = mapOf(
            0L to "0",
            42L to "42",
            99L to "99",
            100L to "~100",
            286L to "~300",
            365L to "~350",
            975L to "~1k",
            990L to "~1k",
            25_870L to "~25.9k",
            199_068L to "~199.1k",
            10_000L to "~10k",
            999_949L to "~999.9k",
            1_234_567L to "~1.23M",
        )

        cases.forEach { (count, expected) ->
            assertEquals("count=$count", expected, formatFollowerCount(count))
        }
    }
}
