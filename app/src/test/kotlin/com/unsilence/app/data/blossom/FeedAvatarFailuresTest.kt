package com.unsilence.app.data.blossom

import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class FeedAvatarFailuresTest {
    @Test fun unchangedMetadataAndNewDeadUrlsShareOneHourlySlotPerAuthor() {
        var time = 0L
        val state = FeedAvatarFailures.Window { time }
        state.recordGone("author", "first")
        assertFalse(state.reserve("author", "different"))
        assertTrue(state.reserve("author", "first"))
        state.recordAvailable("author", "first")
        state.recordGone("author", "next")
        time = TimeUnit.HOURS.toNanos(1) - 1
        assertNull(state.eligiblePicture("author"))
        time++
        assertTrue(state.reserve("author", "next"))
        assertFalse(state.reserve("author", "next"))
    }

    @Test fun pressureDoesNotEvictLiveReservationsOrMixAuthors() {
        var time = 0L
        val state = FeedAvatarFailures.Window(capacity = 2) { time }
        for (author in listOf("a", "b", "c")) state.recordGone(author, "shared")
        assertNull(state.eligiblePicture("a"))
        assertTrue(state.reserve("b", "shared"))
        assertTrue(state.reserve("c", "shared"))
        state.recordGone("a", "shared")
        state.recordGone("b", "changed")
        assertFalse(state.reserve("a", "shared"))
        assertFalse(state.reserve("b", "changed"))
        time = TimeUnit.HOURS.toNanos(1)
        assertTrue(state.reserve("a", "shared"))
    }

    @Test fun lateCompletionCannotRestoreEvidenceAfterTeardown() {
        val failures = FeedAvatarFailures()
        val previous = failures.session
        previous.recordGone("author", "old")
        failures.clear()
        previous.recordGone("author", "late")
        assertNull(failures.session.eligiblePicture("author"))
    }
}
