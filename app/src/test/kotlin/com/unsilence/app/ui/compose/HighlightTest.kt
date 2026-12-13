package com.unsilence.app.ui.compose

import androidx.compose.ui.text.TextRange
import com.unsilence.app.data.memory.*
import com.unsilence.app.data.model.*
import com.unsilence.app.data.relay.*
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import org.junit.Assert.*
import org.junit.Test

class HighlightTest {
    private val keys = ZapCryptoTestFixture()

    private suspend fun event(
        content: String,
        tags: List<List<String>> = emptyList(),
        kind: Int = 9802,
    ): NostrEvent {
        val dto = keys.signedEvent(keys.sender, kind, tags, content)
        assertTrue(dto.hasValidCanonicalSignature())
        return dto.toNostrEvent("wss://source.invalid")
    }

    private fun NostrEvent.render() = ContentParser.parse(
        id, pubkey, kind, content, tags, createdAt, relayUrl, replyToId, rootId,
        hasContentWarning, contentWarningReason,
    )

    @Test fun signedQuoteHighlightKeepsRolesAndNeverBecomesAReply() = runBlocking {
        val source = event("The last ferry leaves at sunset.", listOf(listOf("content-warning", "story")), 1)
        val edit = requireNotNull(highlightEdit(source))
        assertNull(edit.payloadState(100))
        edit.select(TextRange(14, 4))
        edit.comment = "See nostr:" + NPub.create(keys.zapper.pubkey) + " https://example.org/a.jpg #Travel"
        val payload = buildPublishPayload(requireNotNull(edit.payloadState(1_675_000_100L)))
        assertNull(payload.threadedReplyTargetId())
        val wire = toEventJson(keys.recipient.signer.sign(payload.toEventTemplate()))
        val dto = NostrJson.decodeFromString<EventDto>(wire)
        assertTrue(dto.hasValidCanonicalSignature())
        assertEquals(9802, dto.kind)
        assertEquals("last ferry", dto.content)
        assertEquals(payload.tags, dto.tags)
        assertTrue(listOf("p", source.pubkey, "", "author") in dto.tags)
        assertTrue(listOf("p", keys.zapper.pubkey, "", "mention") in dto.tags)
        assertTrue(listOf("r", "https://example.org/a.jpg", "mention") in dto.tags)
        assertTrue(listOf("comment", edit.comment) in dto.tags)
        assertTrue(listOf("t", "travel") in dto.tags)
        val received = dto.toNostrEvent("wss://public.invalid")
        assertNull(received.rootId)
        assertNull(received.replyToId)
        val card = received.render()
        val info = requireNotNull(card.highlight)
        assertTrue(card.warnings.hasContentWarning)
        assertEquals(source.id, info.eventId)
        assertEquals(source.content, info.context)
        assertEquals(source.pubkey, info.contributors.single().pubkey)
        assertNull(info.external)
        assertTrue(card.segments.any { it is Segment.MentionPubkey && it.pubkeyHex == keys.zapper.pubkey })
        assertEquals(listOf(Segment.Text(dto.content)), (card.segments.last() as Segment.BlockQuote).segments)
        assertEquals(MediaManifest(emptyList(), emptyList(), null, emptyList()), card.media)
    }

    @Test fun articleUsesRenderedTextWithExactRevisionAndCoordinate() = runBlocking {
        val source = event(
            "# Chapter\n\nThe **old** [pier](https://example.org)\n\n> In the harbour.",
            listOf(listOf("d", "ferry")), 30023,
        )
        val edit = requireNotNull(highlightEdit(source))
        assertEquals(listOf("Chapter", "The old pier", "In the harbour."), edit.passages)
        edit.passageIndex = 1
        edit.select(TextRange.Zero)
        val payload = buildPublishPayload(requireNotNull(edit.payloadState(1)))
        assertEquals("The old pier", payload.content)
        assertEquals(listOf(
            listOf("e", source.id), listOf("a", "30023:" + source.pubkey + ":ferry"),
            listOf("p", source.pubkey, "", "author"),
        ), payload.tags)
        assertEquals(payload.tags[1][1], event(payload.content, payload.tags).render().highlight!!.address)
    }

    @Test fun sourceAndMentionAreDistinctAndEmptyMediaHighlightsAreReadable() = runBlocking {
        val tags = listOf(
            listOf("p", keys.sender.pubkey, "", "author"),
            listOf("p", keys.recipient.pubkey, "", "editor"),
            listOf("p", keys.attacker.pubkey, "", "mention"),
            listOf("r", "https://example.org/mention", "mention"),
            listOf("r", "https://example.org/src", "source"),
            listOf("i", "isbn:123"),
            listOf("context", "cannot be trusted"),
        )
        val model = event("", tags).render()
        val info = requireNotNull(model.highlight)
        assertEquals(listOf(false, true), info.contributors.map { it.editor })
        assertEquals("https://example.org/src", info.external)
        assertEquals("isbn:123", info.structured)
        assertNull(info.context)
        assertTrue(model.segments.isEmpty())
        val onlySource = event("excerpt", listOf(listOf("r", "https://example.org"))).render()
        assertEquals("https://example.org", onlySource.highlight!!.external)
        val noSource = event("excerpt", listOf(listOf("e", "x"), listOf("r", "fake", "mention"))).render()
        assertNull(noSource.highlight!!.eventId)
        assertNull(noSource.highlight.external)
    }

    @Test fun moderationCoversAllVisibleWords() = runBlocking {
        val incoming = event("excerpt", listOf(
            listOf("comment", "blue comment #first #second"),
            listOf("context", "green excerpt"),
        ))
        fun muted(word: String) = isMuted(incoming, MuteList(emptySet(), emptySet(), setOf(word), emptySet()))
        assertTrue(muted("excerpt"))
        assertTrue(muted("blue"))
        assertTrue(muted("green"))
        assertFalse(muted("yellow"))
        assertTrue(exceedsHashtagCap(incoming, 1))
        assertNull(event("excerpt", listOf(listOf("context", "unrelated"))).render().highlight!!.context)
    }

    @Test fun onlyTheCommentOptsIntoPublicHashtags() = runBlocking {
        val edit = requireNotNull(highlightEdit(event("A #source topic", kind = 1)))
        edit.select(TextRange.Zero)
        edit.comment = "My #comment topic"
        val payload = buildPublishPayload(requireNotNull(edit.payloadState(100)))
        assertEquals(listOf(listOf("t", "comment")), payload.tags.filter { it.first() == "t" })
    }

    @Test fun cannotSignSubstitutedOrOversizedText() = runBlocking {
        val edit = requireNotNull(highlightEdit(event("abc\ndef", kind = 1)))
        edit.passageIndex = 0
        edit.select(TextRange.Zero)
        val state = requireNotNull(edit.payloadState(10))
        val target = state.target as PublishTarget.Highlight
        assertThrows(IllegalArgumentException::class.java) {
            buildPublishPayload(state.copy(target = target.copy(excerpt = "xyz")))
        }
        edit.passageIndex = 1
        assertNull(edit.payloadState(10))
        edit.select(TextRange.Zero)
        edit.comment = "x".repeat(ParseLimits.MAX_NOTE_PARSE_CHARS + 1)
        assertNull(edit.payloadState(10))
        assertNull(highlightEdit(event("   ", kind = 1)))
        assertNull(highlightEdit(event("no nested highlights")))
    }

    @Test fun longPassageSplitsBetweenCharactersAndImagesRemainLinks() = runBlocking {
        val long = "x".repeat(MAX_HIGHLIGHT_CHARS - 1) + "🚢tail"
        val edit = requireNotNull(highlightEdit(event(long, kind = 1)))
        assertEquals(listOf("x".repeat(MAX_HIGHLIGHT_CHARS - 1), "🚢tail"), edit.passages)
        val card = event("https://example.org/poster.jpg").render()
        val quote = card.segments.single() as Segment.BlockQuote
        assertEquals(Segment.Link("https://example.org/poster.jpg"), quote.segments.single())
    }
}
