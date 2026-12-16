package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.NostrEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealedRumorEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ThreadReplyEnvelopeTest {
    private val author = NostrSignerSync(KeyPair())
    private val reader = NostrSignerSync(KeyPair())
    private val other = NostrSignerSync(KeyPair())
    private val now = 1_790_000_000L
    private val text = "Private only ⛵ https://example.org/a.jpg"
    private val root = "ab".repeat(32)
    private val parent = reader.sign<Event>(
        now - 60, 1, arrayOf(arrayOf("e", root, "", "root"), arrayOf("p", other.pubKey)), "Public",
    ).verified()
    private val target = requireNotNull(privateReplyAudience(parent))
    private val packets = sealThreadReply(author, target, text, now)


    private fun Event.verified(): NostrEvent {
        val dto = NostrJson.decodeFromString<EventDto>(toEventJson(this))
        check(dto.hasValidSignedEventShape() && dto.hasValidCanonicalSignature())
        return dto.toNostrEvent("wss://public.invalid")
    }

    @Test fun onlyTwoCopiesCanOpenAndNoThreadIdentityIsPublic() {
        assertEquals(2, setOf(packets.recipient.pubKey, packets.sender.pubKey).size)
        for ((key, wrap) in listOf(reader to packets.recipient, author to packets.sender)) {
            val event = wrap.verified()
            assertEquals(1059, event.kind)
            assertTrue(event.createdAt in (now - WRAP_JITTER_SECONDS)..now)
            assertEquals(listOf(listOf("p", key.pubKey)), event.tags)
            assertNotEquals(key.pubKey, event.pubkey)
            val note = requireNotNull(openVerifiedThreadReply(key, event, root))
            assertEquals(text, note.content)
            assertEquals(author.pubKey, note.pubkey)
            assertEquals(now, note.createdAt)
            assertEquals(listOf(
                listOf("e", root, "", "root"),
                listOf("e", parent.id, "", "reply", reader.pubKey),
                listOf("p", reader.pubKey),
            ), note.tags)
            assertEquals("", note.sig)
            assertNull(openVerifiedThreadReply(other, event, root))
            assertNull(openVerifiedThreadReply(if (key === reader) author else reader, event, root))
            for (secret in listOf(text, root, parent.id, note.id)) assertFalse(toEventJson(wrap).contains(secret))
        }
    }

    @Test fun answerToAnIncomingReplyKeepsThePrivateParentInsideBothEncryptedCopies() {
        val incoming = requireNotNull(openVerifiedThreadReply(reader, packets.recipient.verified(), root))
        val answer = ReplyAudience(root, incoming.id, incoming.pubkey)
        val copies = sealThreadReply(reader, answer, "Answer", now + 1)
        for ((key, wrap) in listOf(author to copies.recipient, reader to copies.sender)) {
            val event = wrap.verified()
            assertEquals(listOf(listOf("p", key.pubKey)), event.tags)
            for (secret in listOf(root, parent.id, incoming.id, "Answer")) assertFalse(toEventJson(wrap).contains(secret))
            val opened = requireNotNull(openVerifiedThreadReply(key, event, root))
            assertEquals(reader.pubKey, opened.pubkey)
            assertEquals(listOf(
                listOf("e", root, "", "root"),
                listOf("e", incoming.id, "", "reply", author.pubKey),
                listOf("p", author.pubKey),
            ), opened.tags)
            assertEquals("Answer", opened.content)
            assertNull(openVerifiedThreadReply(other, event, root))
        }
    }

    @Test fun independentQuartzReaderOpensTaglessSealAndSameUnsignedKindOneRumor() = runBlocking {
        fun received(wrap: Event) = wrap as GiftWrapEvent
        val ids = mutableListOf<String>()
        for ((key, wrap) in listOf(reader to packets.recipient, author to packets.sender)) {
            val signer = NostrSignerInternal(key.keyPair)
            val seal = received(wrap).unwrapThrowing(signer) as SealedRumorEvent
            assertEquals(author.pubKey, seal.pubKey)
            assertTrue(seal.tags.isEmpty())
            assertTrue(seal.createdAt in (now - WRAP_JITTER_SECONDS)..now)
            val raw = Json.parseToJsonElement(requireNotNull(key.nip44Decrypt(seal.content, seal.pubKey))).jsonObject
            assertFalse("sig" in raw)
            val note = seal.unsealThrowing(signer)
            assertTrue(note.sig.isEmpty())
            assertEquals(1, note.kind)
            assertEquals(text, note.content)
            assertEquals(target.tags(), note.tags.map { it.toList() })
            assertEquals(author.pubKey, note.pubKey)
            ids.add(note.id)
        }
        assertEquals(ids.first(), ids.last())
    }

    @Test fun opensQuartzPrivateReplyWithHintsAdditionalRecipientsAndOptionalMetadata() = runBlocking {
        suspend fun deliver(vararg tags: Array<String>, kind: Int = 1): ThreadRumor? {
            val original = author.sign<Event>(now, kind, arrayOf(*tags), text)
            val seal = SealedRumorEvent.create(original, reader.pubKey, NostrSignerInternal(author.keyPair))
            val envelope = GiftWrapEvent.create(seal, reader.pubKey)
            return openVerifiedThreadReply(reader, envelope.verified(), root)
        }
        val rootTag = arrayOf("e", root, "wss://source.invalid", "root", other.pubKey)
        val p = arrayOf("p", reader.pubKey, "wss://hint.invalid")
        val reply = requireNotNull(deliver(
            rootTag, arrayOf("p", other.pubKey), arrayOf("client", "app"),
            arrayOf("e", parent.id, "", "reply", reader.pubKey), p,
        ))
        assertEquals(text, reply.content)
        assertEquals(parent.id to root, parseNip10Threading(reply.tags))
        assertEquals(text, deliver(rootTag, p)?.content)
        assertEquals(text, deliver(arrayOf("e", root), p)?.content)
        assertNull(deliver(rootTag, arrayOf("p", other.pubKey)))
        assertNull(deliver(arrayOf("e", parent.id, "", "root"), p))
        assertNull(deliver(arrayOf("e", root, "", "mention"), p))
        assertNull(deliver(p))
        assertNull(deliver(rootTag, p, kind = 14))
    }

    @Test fun neverRouteACopyIntoADifferentThread() {
        val copy = packets.recipient.verified()
        assertNull(openVerifiedThreadReply(reader, copy, parent.id))
        assertNull(openVerifiedThreadReply(reader, copy, other.pubKey))
        assertNotEquals(copy.id, sealThreadReply(author, target, text, now).recipient.id)
    }

    @Test fun signedOuterCannotAuthorizeTamperedSealOrMalformedRumor() {
        val envelope = packets.recipient
        val sealed = requireNotNull(reader.nip44Decrypt(envelope.content, envelope.pubKey))
        val seal = Json.decodeFromString<EventDto>(sealed)
        val raw = requireNotNull(reader.nip44Decrypt(seal.content, author.pubKey))
        val rumor = Json.parseToJsonElement(raw).jsonObject
        fun open(inner: String): String? {
            val cipher = other.nip44Encrypt(inner, reader.pubKey)
            val newWrap = other.sign<Event>(now, 1059, arrayOf(arrayOf("p", reader.pubKey)), cipher)
            return openVerifiedThreadReply(reader, newWrap.verified(), root)?.content
        }
        fun sign(body: String, tags: Array<Array<String>> = emptyArray(), signer: NostrSignerSync = author) =
            toEventJson(signer.sign<Event>(now, 13, tags, signer.nip44Encrypt(body, reader.pubKey)))

        assertEquals(text, open(sealed))
        val extended = JsonObject(rumor + mapOf("sig" to JsonPrimitive(""), "extra" to JsonPrimitive(true)))
        assertEquals(text, open(sign(extended.toString())))
        assertNull(open(sealed.replace(seal.sig, "00".repeat(64))))
        assertNull(open(sealed.replace(seal.id, "00".repeat(32))))
        assertNull(open(sign(raw, arrayOf(arrayOf("p", reader.pubKey)))))
        assertNull(open(sign(raw, signer = other)))
        for (field in listOf("sig", "pubkey", "id", "content", "kind", "created_at")) {
            assertNull(field, open(sign(JsonObject(rumor + (field to JsonPrimitive(other.pubKey))).toString())))
        }
        assertNull(open("garbage"))
        val badMac = envelope.content.toCharArray().also { it[52] = if (it[52] == 'A') 'B' else 'A' }
        assertNull(openVerifiedThreadReply(reader, other.sign<Event>(
            now, 1059, envelope.tags, String(badMac),
        ).verified(), root))
    }

    @Test fun directRootAndBounds() {
        val direct = parent.copy(rootId = null, replyToId = null)
        val audience = requireNotNull(privateReplyAudience(direct))
        val long = "🚢".repeat(PRIVATE_REPLY_LIMIT / 2)
        val packets = sealThreadReply(author, audience, long, now)
        val note = requireNotNull(openVerifiedThreadReply(reader, packets.recipient.verified(), direct.id))
        assertEquals(listOf(listOf("e", parent.id, "", "root", reader.pubKey)), note.tags.filter { it[0] == "e" })
        assertEquals(long, note.content)
        assertNull(privateReplyAudience(parent.copy(kind = 6)))
        for (invalid in listOf("", " ", long + "a")) {
            assertThrows(IllegalArgumentException::class.java) { sealThreadReply(author, target, invalid, now) }
        }
        assertThrows(IllegalArgumentException::class.java) { sealThreadReply(reader, target, text, now) }
    }
}

// Exercise the same suspend port in the existing synchronous local-key fixtures.
internal fun sealThreadReply(signer: NostrSignerSync, audience: ReplyAudience, body: String, now: Long) =
    runBlocking { sealThreadReply(LocalReplySigner(signer), audience, body, now) }

internal fun openVerifiedThreadReply(signer: NostrSignerSync, wrap: NostrEvent, root: String) =
    runBlocking { openVerifiedThreadReply(LocalReplySigner(signer), wrap, root) }
