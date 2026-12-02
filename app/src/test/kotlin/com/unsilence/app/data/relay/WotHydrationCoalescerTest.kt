package com.unsilence.app.data.relay

import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotScoreSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WotHydrationCoalescerTest {
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())

    private fun author(n: Int) = n.toString(16).padStart(64, '0')

    @Test fun incomingReplyBatchesDoNotPostponeTheFirstDispatch() = runTest {
        val dispatchTimes = mutableListOf<Long>()
        val batches = mutableListOf<Set<String>>()
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects ->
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
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects ->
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
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects ->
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
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects ->
            active++
            peak = maxOf(peak, active)
            batches.add(subjects)
            try {
                firstResult.await()
            } finally {
                active--
            }
        }
        val failure = async(start = CoroutineStart.UNDISPATCHED) { queue.failedSubjects.first() }
        queue.requestHydration(listOf(author(1)))
        advanceTimeBy(500)
        runCurrent()
        queue.requestProfileHydration(author(2))
        advanceTimeBy(1_000)
        firstResult.complete(false)
        runCurrent()
        assertEquals(setOf(author(1)), failure.await())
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
        val queue = WotHydrationCoalescer(store, backgroundScope) { subjects ->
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
