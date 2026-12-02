package com.unsilence.app.ui.feed

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.isMuted
import com.unsilence.app.data.model.RepostInfo
import com.unsilence.app.data.model.RepostPayload
import com.unsilence.app.data.relay.stubTimelineServiceProvider
import com.unsilence.app.domain.model.GlobalFeedLens
import com.unsilence.app.domain.model.FeedFilter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FeedStoreReadsTest {
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
    private val author = "a".repeat(64)
    private fun note(n: Int) = NostrEvent(n.toString(16).padStart(64, '0'), author, 1, "post",
        1000L, emptyList(), "", "wss://relay.test", null, null, false, null, 1000L, mutableSetOf())
    private fun repost(n: Int, target: NostrEvent) = note(n).copy(kind = 6, content = "",
        tags = listOf(listOf("e", target.id)), rootId = target.id,
        repostInfo = RepostInfo(target.id, null, null, null, null, null, RepostPayload.ReferenceOnly))

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `unchanged timeline skips unrelated arrivals and tracks nested targets and tombstones`() = runTest {
        val retained = note(1)
        val missing = note(2)
        val blocked = note(3).copy(content = "blocked")
        val nested = repost(4, blocked)
        val wrapper = repost(5, nested)
        val timeline = List(96) { note(100 + it) } + listOf(retained, missing, wrapper)
        val mutes = MuteList(emptySet(), emptySet(), setOf("blocked"), emptySet())
        store.insert(retained)
        var calls = 0
        var rows = emptyList<String>()
        val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            store.projectFeedOnChange(FeedFilter()) { reads ->
                calls++
                timeline.filterNot { store.isDeleted(it) || isMuted(it, mutes, reads::target) }.map { it.id }
            }.collect { rows = it }
        }
        fun checkRows() = assertEquals(timeline.filterNot {
            store.isDeleted(it) || isMuted(it, mutes, store::getNostrEvent)
        }.map { it.id }, rows)
        fun arrived(event: NostrEvent) {
            assertTrue(store.insert(event))
            checkRows()
        }
        fun delete(n: Int, target: NostrEvent) = note(n).copy(kind = 5, tags = listOf(listOf("e", target.id)))
        checkRows()
        var unrelatedPasses = 0
        for (i in 0 until 96) {
            val before = calls
            arrived(note(1000 + i))
            arrived(note(2000 + i).copy(kind = 7, tags = listOf(listOf("e", note(1000 + i).id)), content = "+"))
            unrelatedPasses += calls - before
            when (i) {
                12 -> arrived(nested)
                24 -> arrived(blocked)
                36 -> arrived(delete(5000, missing))
                48 -> arrived(delete(5001, retained))
            }
        }
        assertFalse(wrapper.id in rows)
        assertFalse(missing.id in rows)
        assertFalse(retained.id in rows)
        assertEquals("unrelated arrivals must not rebuild the timeline", 0, unrelatedPasses)
        observer.cancel()
    }

    @Test fun `batched changes eviction and restore match the ungated feed policies`() = runTest {
        val inner = note(1).copy(content = "blocked")
        val wrapper = repost(2, inner)
        val article = note(3).copy(kind = 30023, tags = listOf(listOf("d", "article")))
        val newer = article.copy(id = note(4).id, createdAt = article.createdAt + 1)
        val timeline = listOf(wrapper, article, newer, note(5).copy(pubkey = "b".repeat(64)))
        val mutes = MuteList(emptySet(), emptySet(), setOf("blocked"), emptySet())
        val policy = GlobalFeedPolicy()
        val modes = listOf(FeedType.Following to GlobalFeedLens.TRUSTED,
            FeedType.Global to GlobalFeedLens.RAW, FeedType.Global to GlobalFeedLens.TRUSTED)
        fun project(cache: FeedModerationCache, resolve: (String) -> NostrEvent?): List<List<String>> {
            val candidates = timeline.filterNot { store.isDeleted(it) || cache.forPolicy(mutes, null).excludes(it, resolve) }
            return modes.map { (type, lens) ->
                val mode = feedPolicyMode(type, lens)
                val trust: ((String) -> WotLookup)? = if (mode == FeedPolicyMode.TRUSTED) {
                    { pk -> if (pk == author) WotLookup.Scored(WotAssertionEntity(pk, "provider", 90)) else WotLookup.Absent }
                } else null
                policy.project(candidates, mode != FeedPolicyMode.NONE, trustLookup = trust).accepted.map { it.id }
            }
        }
        val ungatedCache = FeedModerationCache()
        val gatedCache = FeedModerationCache()
        val reads = FeedStoreReads(store, FeedFilter())
        var rows = emptyList<List<String>>()
        fun compare(): Boolean {
            val changed = reads.beginIfChanged(1000)
            if (changed) rows = project(gatedCache, reads::target)
            assertEquals(project(ungatedCache, store::getNostrEvent), rows)
            return changed
        }
        assertTrue(compare())
        val deletion = note(6).copy(kind = 5, tags = listOf(listOf("a", "30023:$author:article")))
        assertEquals(2, store.insertBatch(listOf(inner, deletion)))
        assertTrue(compare())
        assertTrue(rows.all { inner.id !in it && wrapper.id !in it && article.id !in it && newer.id in it })
        store.evictOldContentEventsForTest(mapOf(1 to 0))
        assertNull(store.getNostrEvent(inner.id))
        compare()
        assertTrue(rows.all { wrapper.id !in it })
        assertTrue(store.restoreSnapshotFrom("SNAPSHOT_V2\n---EVENTS---\n".reader().buffered()))
        assertTrue(compare())
        store.clearUserState()
        assertTrue(compare())
        assertTrue(rows.all { article.id in it })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `an active reaction threshold wakes only when the watched post qualifies`() = runTest {
        val event = note(1)
        store.insert(event)
        var calls = 0
        var passes = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            store.projectFeedOnChange(FeedFilter(minReactions = 1)) { reads ->
                calls++
                reads.matchesActivity(event.id)
            }.collect { passes = it }
        }
        testScheduler.runCurrent()
        fun reaction(n: Int, id: String) = note(n).copy(kind = 7, content = "+", tags = listOf(listOf("e", id)))
        store.insert(reaction(2, note(10).id))
        testScheduler.runCurrent()
        assertFalse(passes)
        assertEquals(1, calls)
        store.insert(reaction(3, event.id))
        testScheduler.runCurrent()
        assertTrue(passes)
        assertEquals(2, calls)
    }

    @Test fun `time window crosses after the inclusive limit and reopens when clock moves back`() {
        val reads = FeedStoreReads(store, FeedFilter(sinceHours = 1))
        assertTrue(reads.beginIfChanged(4600))
        assertTrue(reads.matchesSince(1000))
        assertFalse(reads.beginIfChanged(4600))
        assertTrue(reads.beginIfChanged(4601))
        assertFalse(reads.matchesSince(1000))
        assertFalse(reads.beginIfChanged(4602))
        assertTrue(reads.beginIfChanged(4599))
        assertTrue(reads.matchesSince(1000))
    }

    @Test fun `a reference excluded by the other collector stays hidden after its payload is evicted`() {
        val inner = note(1).copy(content = "blocked")
        val wrapper = repost(2, inner)
        val moderation = FeedModerationCache().forPolicy(MuteList(emptySet(), emptySet(), setOf("blocked"), emptySet()), null)
        val feed = FeedStoreReads(store, FeedFilter())
        assertTrue(feed.beginIfChanged(1000))
        feed.observeReferenceExclusions(moderation)
        var excluded = moderation.excludes(wrapper, feed::target)
        assertFalse(excluded)
        store.insert(inner)
        // The pending collector sees the target while the presentation collector is busy.
        assertTrue(moderation.excludes(wrapper, store::getNostrEvent))
        store.evictOldContentEventsForTest(mapOf(1 to 0))
        assertNull(store.getNostrEvent(inner.id))
        if (feed.beginIfChanged(1000)) excluded = moderation.excludes(wrapper, feed::target)
        assertTrue(excluded)
    }

    @Test fun `media filter resolves a reference wrapper from its raw event`() {
        val image = note(1).copy(content = "https://example.test/a.jpg")
        val wrapper = repost(2, image)
        val filter = FeedFilter(showTypes = setOf(com.unsilence.app.domain.model.ShowType.IMAGES))
        val reads = FeedStoreReads(store, filter)
        fun matches(): Boolean {
            val model = reads.model(wrapper.id)
            val target = reads.target(image.id)
            val targetModel = reads.model(image.id)
            val resolved = if (target != null && targetModel != null) ResolvedRepostTarget(target.content, targetModel) else null
            return matchesShowTypes(wrapper.kind, wrapper.content, model, filter, resolved)
        }
        assertTrue(reads.beginIfChanged(1000))
        assertFalse(matches())
        store.insertBatch(listOf(wrapper, image))
        assertNull(store.getEventModel(wrapper.id))
        assertTrue(reads.beginIfChanged(1000))
        assertTrue(matches())
        store.insert(note(3))
        assertFalse(reads.beginIfChanged(1000))
    }

    @Test fun `model and activity changes only require another pass when relevant`() {
        val event = note(1)
        val reads = FeedStoreReads(store, FeedFilter(minReactions = 1))
        assertTrue(reads.beginIfChanged(1000))
        assertNull(reads.model(event.id))
        assertFalse(reads.matchesActivity(event.id))
        store.insert(note(2))
        assertFalse(reads.beginIfChanged(1000))
        store.insert(event)
        assertTrue(reads.beginIfChanged(1000))
        assertNotNull(reads.model(event.id))
        assertFalse(reads.matchesActivity(event.id))
        store.insert(note(3).copy(kind = 7, content = "+", tags = listOf(listOf("e", event.id))))
        assertTrue(reads.beginIfChanged(1000))
        assertTrue(reads.matchesActivity(event.id))
    }
}
