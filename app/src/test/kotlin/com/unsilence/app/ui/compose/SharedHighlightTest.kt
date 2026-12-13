package com.unsilence.app.ui.compose

import androidx.compose.ui.text.TextRange
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.data.model.parseHighlight
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.hasValidCanonicalSignature
import com.unsilence.app.data.relay.toEventJson
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SharedHighlightTest {
    @Test fun signedBookContainsOnlyTheSelectionWithStandardReferences() = runBlocking {
        val edit = requireNotNull(sharedHighlightEdit("Hidden before\nOnly this\nHidden after", true))
        assertNull(edit.payloadState(100))
        edit.select(TextRange(23, 14))
        edit.citation = "ISBN: 978-0-7653-8203-0"
        edit.comment = "See https://example.org/review"
        val payload = buildPublishPayload(requireNotNull(edit.payloadState(1_675_000_100L)))
        val fixture = ZapCryptoTestFixture()
        val wire = toEventJson(fixture.sender.signer.sign(payload.toEventTemplate()))
        val event = NostrJson.decodeFromString<EventDto>(wire)
        assertTrue(event.hasValidCanonicalSignature())
        assertEquals(9802, event.kind)
        assertEquals("Only this", event.content)
        assertEquals(listOf(
            listOf("i", "isbn:9780765382030"), listOf("k", "isbn"),
            listOf("comment", edit.comment), listOf("r", "https://example.org/review", "mention"),
            listOf("content-warning", ""),
        ), event.tags)
        assertFalse(wire.contains("Hidden"))
        assertNull(payload.threadedReplyTargetId())
        val received = parseHighlight(event.tags, event.content)
        assertEquals("isbn:9780765382030", received.structured)
        assertNull(received.external)
        assertNull(received.context)
    }

    @Test fun titleOrLinkIsASourceAndTheCommentIsIndependent() {
        val edit = requireNotNull(sharedHighlightEdit("Book passage", false))
        edit.select(TextRange.Zero)
        assertTrue(buildPublishPayload(requireNotNull(edit.payloadState(100))).tags.isEmpty())
        edit.comment = "My thoughts https://example.org/a"
        for (reference in listOf("Book title — A. Writer", "https://example.org/b")) {
            edit.citation = reference
            val payload = buildPublishPayload(requireNotNull(edit.payloadState(100)))
            assertTrue(listOf("r", reference, "source") in payload.tags)
            assertTrue(listOf("r", "https://example.org/a", "mention") in payload.tags)
            assertEquals(reference, parseHighlight(payload.tags, payload.content).external)
        }
    }

    @Test fun invalidSourcesCannotProceedToConfirmation() {
        val edit = requireNotNull(sharedHighlightEdit("Book passage", false))
        edit.select(TextRange.Zero)
        for (bad in listOf(
            "ISBN: 9780765382031", "ISBN: 12345", "978-0-7653-8203-1", "0-8044-2957-1",
            "file:///sdcard/book", "https://user:pass@example.org", "https://", "NSEC1secret",
            "content://example/book", "x".repeat(2049), "bad\u0000source",
        )) {
            edit.citation = bad
            assertNull(edit.payloadState(100))
        }
        assertEquals(HighlightSource.Book("080442957X"), externalHighlightSource("ISBN-10 0-8044-2957-x"))
        assertEquals(HighlightSource.Book("9780765382030"), externalHighlightSource("9780765382030"))
        assertEquals(HighlightSource.Citation("1984"), externalHighlightSource("1984"))
    }

    @Test fun longSharesUseBoundedPassagesWithoutSplittingEmojiOrLosingTheTail() {
        assertNull(sharedHighlightEdit("  ", false))
        assertNull(sharedHighlightEdit("z".repeat(ParseLimits.MAX_NOTE_PARSE_CHARS + 1), false))
        val text = "a".repeat(MAX_HIGHLIGHT_CHARS - 1) + "📖The last line"
        val edit = requireNotNull(sharedHighlightEdit(text, false))
        assertEquals(text, edit.passages.joinToString(""))
        assertEquals("📖The last line", edit.passages.last())
        assertTrue(edit.passages.all { it.length <= MAX_HIGHLIGHT_CHARS })
        assertNull(edit.payloadState(100))
        edit.passageIndex = 1
        edit.select(TextRange.Zero)
        assertEquals("📖The last line", buildPublishPayload(requireNotNull(edit.payloadState(100))).content)
    }
}
