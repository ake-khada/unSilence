package com.unsilence.app.data.relay

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotScoreSnapshot
import com.unsilence.app.ui.feed.TrustedScoreSweep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WotHydrationCoalescerTest {
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())

    private fun author(n: Int) = n.toString(16).padStart(64, '0')

    @Test fun lateSubscriberCanIdentifyTheFailedWindow() = runTest {
        val queue = WotHydrationCoalescer(store, backgroundScope) { _, _, _, _ -> false }
        val result = queue.requestTrustedHydration(listOf(author(1)))!!
        advanceTimeBy(501)
        assertEquals(WotSyncIssue.Incomplete, withTimeoutOrNull(100) { result.await() })
    }

    @Test fun retryIsOneWindowAndSkipsAuthorsAlreadyConfirmed() = runTest {
        val requests = mutableListOf<Pair<WotRefresh, Set<String>>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, refresh, _, report ->
            requests.add(refresh to subjects.toSet())
            if (requests.size == 1) report(WotSyncIssue.NoRelayOverTor)
            requests.size != 1
        }
        val feed = TrustedScoreSweep(store, queue, backgroundScope) {}
        feed.update(listOf(author(1), author(2)))
        advanceTimeBy(501)
        assertEquals(WotSyncIssue.NoRelayOverTor, feed.issue.value)
        store.markWotSubjectsQueried(listOf(author(1)))
        feed.retry(explicit = true)
        feed.retry(explicit = true)
        queue.requestProfileHydration(author(3))
        assertNull(feed.issue.value)
        assertEquals(WotSyncIssue.NoRelayOverTor, feed.retrying.value)
        advanceTimeBy(501)
        assertNull(feed.retrying.value)
        queue.requestHydration(listOf(author(4)))
        advanceTimeBy(501)
        assertEquals(listOf(
            WotRefresh.Automatic to setOf(author(1), author(2)),
            WotRefresh.Manual to setOf(author(2), author(3)),
            WotRefresh.Automatic to setOf(author(4)),
        ), requests)
    }

    @Test fun onlyExplicitRetryHoldsTheFailureThroughQueueAndLookup() = runTest {
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val queue = WotHydrationCoalescer(store, backgroundScope) { _, refresh, _, report ->
            calls++
            if (refresh == WotRefresh.Rediscover) {
                finish.await()
                report(WotSyncIssue.NoRelayOverTor)
            } else {
                report(WotSyncIssue.Unconfirmed)
            }
            false
        }
        val feed = TrustedScoreSweep(store, queue, backgroundScope) {}
        feed.update(listOf(author(1)))
        advanceTimeBy(501)
        assertEquals(WotSyncIssue.Unconfirmed, feed.issue.value)
        feed.update(listOf(author(1), author(2)))
        assertNull(feed.retrying.value)
        advanceTimeBy(501)
        assertNull(feed.retrying.value)
        feed.retry(explicit = true)
        assertEquals(WotSyncIssue.Unconfirmed, feed.retrying.value)
        advanceTimeBy(1_000)
        assertEquals(WotSyncIssue.Unconfirmed, feed.retrying.value)
        feed.retry(explicit = true)
        finish.complete(Unit)
        runCurrent()
        assertNull(feed.retrying.value)
        assertEquals(WotSyncIssue.NoRelayOverTor, feed.issue.value)
        advanceTimeBy(501)
        assertEquals(3, calls)
        feed.retry(explicit = true)
        feed.reset()
        assertNull(feed.retrying.value)
        advanceTimeBy(501)
        assertNull(feed.issue.value)
    }

    @Test fun obsoleteRetryCannotPromotePassiveAuthorsOrCrossAccountProviderOrPin() = runTest {
        store.ownPubkey = author(10)
        val requests = mutableListOf<Pair<WotRefresh, List<String>>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, refresh, _, _ ->
            requests.add(refresh to subjects)
            true
        }
        fun retry(n: Int) = queue.requestTrustedHydration(listOf(author(n)), WotSyncIssue.Unconfirmed)!!
        retry(1)
        store.markWotSubjectsQueried(listOf(author(1)))
        queue.requestProfileHydration(author(2))
        advanceTimeBy(501)
        val account = retry(3)
        store.ownPubkey = author(11)
        val provider = retry(4)
        store.setActiveWotProvider(author(12), "wss://service.test")
        val discovery = retry(5)
        store.setActiveWotProvider(author(12), "wss://service.test", WotProviderSource.CUSTOM)
        queue.requestProfileHydration(author(6))
        advanceTimeBy(501)
        assertNull(account.await())
        assertNull(provider.await())
        assertNull(discovery.await())
        assertEquals(listOf(
            WotRefresh.Automatic to listOf(author(2)),
            WotRefresh.Automatic to listOf(author(6)),
        ), requests)
    }

    @Test fun delayedFailureDoesNotReachANewFeedOrQueueARetryByItself() = runTest {
        val finish = CompletableDeferred<Boolean>()
        val requests = mutableListOf<WotRefresh>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { _, refresh, _, _ ->
            requests.add(refresh)
            finish.await()
        }
        val feed = TrustedScoreSweep(store, queue, backgroundScope) {}
        feed.update(listOf(author(1)))
        advanceTimeBy(501)
        feed.reset()
        feed.update(listOf(author(1)))
        finish.complete(false)
        runCurrent()
        assertNull(feed.issue.value)
        advanceTimeBy(501)
        assertEquals(WotSyncIssue.Incomplete, feed.issue.value)
        repeat(5) { feed.update(listOf(author(1))) }
        advanceTimeBy(60_001)
        assertEquals(listOf(WotRefresh.Automatic, WotRefresh.Automatic), requests)
        feed.update(emptyList())
        assertNull(feed.issue.value)
    }

    @Test fun interruptedDelayDoesNotStrandTheWaitingFeed() = runTest {
        val requests = mutableListOf<List<String>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, _, _, _ ->
            requests.add(subjects)
            false
        }
        val result = queue.requestTrustedHydration(listOf(author(1)))!!
        runCurrent()
        backgroundScope.coroutineContext.job.children.single().cancel()
        runCurrent()
        queue.requestProfileHydration(author(2))
        advanceTimeBy(501)
        assertEquals(listOf(listOf(author(1), author(2))), requests)
        assertEquals(WotSyncIssue.Incomplete, result.await())
    }

    @Test fun incomingReplyBatchesDoNotPostponeTheFirstDispatch() = runTest {
        val dispatchTimes = mutableListOf<Long>()
        val batches = mutableListOf<Set<String>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, _, _, _ ->
            dispatchTimes.add(currentTime)
            batches.add(subjects.toSet())
            store.markWotSubjectsQueried(subjects)
            true
        }

        repeat(8) {
            queue.requestHydration(listOf(author(it)))
            advanceTimeBy(400)
        }
        advanceTimeBy(500)
        runCurrent()

        assertEquals(500L, dispatchTimes.first())
        assertEquals((0..7).map(::author).chunked(2).map { it.toSet() }, batches)
    }

    @Test fun requestingTheSamePendingAuthorFromAProfileKeepsTheOriginalDeadline() = runTest {
        val dispatchTimes = mutableListOf<Long>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, _, _, _ ->
            assertEquals(listOf(author(1)), subjects)
            dispatchTimes.add(currentTime)
            true
        }

        queue.requestHydration(listOf(author(1)))
        advanceTimeBy(400)
        queue.requestProfileHydration(author(1))
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf(500L), dispatchTimes)
    }

    @Test fun subjectsQueuedDuringAndAtTheEndOfAHeldFetchShareTheNextWindow() = runTest {
        val finishFirst = CompletableDeferred<Unit>()
        val batches = mutableListOf<Set<String>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, _, _, _ ->
            batches.add(subjects.toSet())
            if (batches.size == 1) finishFirst.await()
            store.markWotSubjectsQueried(subjects)
            true
        }

        queue.requestHydration(listOf(author(1)))
        advanceTimeBy(500)
        runCurrent()
        queue.requestHydration(listOf(author(1), author(2)))
        advanceTimeBy(1_000)
        assertEquals(listOf(setOf(author(1))), batches)

        finishFirst.complete(Unit)
        queue.requestProfileHydration(author(3))
        runCurrent()
        advanceTimeBy(499)
        runCurrent()
        assertEquals(1, batches.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(setOf(author(1)), setOf(author(2), author(3))), batches)
    }

    @Test fun aFailedFetchReportsItsSubjectsAndReleasesTheOnlyWorker() = runTest {
        val firstResult = CompletableDeferred<Boolean>()
        val batches = mutableListOf<List<String>>()
        var active = 0
        var peak = 0
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, _, _, _ ->
            active++
            peak = maxOf(peak, active)
            batches.add(subjects)
            try {
                firstResult.await()
            } finally {
                active--
            }
        }
        val failure = queue.requestTrustedHydration(listOf(author(1)))!!
        advanceTimeBy(500)
        runCurrent()
        queue.requestProfileHydration(author(2))
        advanceTimeBy(1_000)
        firstResult.complete(false)
        runCurrent()
        assertEquals(WotSyncIssue.Incomplete, failure.await())
        assertEquals(listOf(listOf(author(1))), batches)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(listOf(author(1)), listOf(author(2))), batches)
        assertEquals(1, peak)
    }

    @Test fun freshAndConfirmedAbsentAuthorsStayOutOfTheBatchWhileStaleScoresRefresh() = runTest {
        val owner = author(10)
        val provider = store.activeWotProvider().providerPubkey
        val now = System.currentTimeMillis()
        store.ownPubkey = owner
        store.restoreWotScores(WotScoreSnapshot(owner, provider, listOf(
            WotAssertionEntity(author(1), provider, 50, confirmedAt = now),
            WotAssertionEntity(author(2), provider, 50, confirmedAt = now - 13 * 3_600_000L),
        )))
        store.markWotSubjectsQueried(listOf(author(3)))
        val batches = mutableListOf<Set<String>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects, _, _, _ ->
            batches.add(subjects.toSet())
            true
        }

        queue.requestProfileHydration(author(1))
        advanceTimeBy(400)
        queue.requestHydration(listOf(author(1), author(2), author(3), author(4)))
        queue.requestProfileHydration(author(2))
        advanceTimeBy(499)
        runCurrent()
        assertEquals(emptyList<Set<String>>(), batches)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(setOf(author(2), author(4))), batches)
    }
}
