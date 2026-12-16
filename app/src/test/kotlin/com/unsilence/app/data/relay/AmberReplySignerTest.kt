package com.unsilence.app.data.relay

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

internal class DisposableAmber(val key: NostrSignerSync = NostrSignerSync(KeyPair())) {
    val calls = mutableListOf<CommandType>()
    var active = true
    var transform: suspend (String) -> String? = { it }
    val signer = AmberReplySigner(key.pubKey, { active }) { method, payload, peer ->
        calls += method
        val answer = when (method) {
            NIP44_ENCRYPT -> key.nip44Encrypt(payload, peer)
            NIP44_DECRYPT -> key.nip44Decrypt(payload, peer)
            SIGN_EVENT -> {
                val event = Json.decodeFromString<EventDto>(payload)
                assertEquals(key.pubKey, event.pubkey)
                assertEquals("", event.sig)
                assertTrue(event.kind == 13 || event.kind == 22242)
                val signed = key.sign<Event>(event.createdAt, event.kind, event.tags.map { it.toTypedArray() }.toTypedArray(), event.content)
                assertEquals(signed.id, event.id)
                toEventJson(signed)
            }
            else -> error("No legacy encryption")
        }
        transform(answer)
    }
}

class AmberReplySignerTest {
    private val author = DisposableAmber()
    private val viewer = DisposableAmber()
    private val now = System.currentTimeMillis() / 1000
    private val target = ReplyAudience("ab".repeat(32), "cd".repeat(32), viewer.key.pubKey)
    private fun Event.verified() = Json.decodeFromString<EventDto>(toEventJson(this)).also {
        assertTrue(it.hasValidCanonicalSignature())
    }.toNostrEvent("wss://inbox.invalid")

    @Test fun bothCopiesOpenWithEitherSignerAndOnlyTheSealsUseTheAccountKey() = runTest {
        val packets = sealThreadReply(author.signer, target, "private text", now)
        assertEquals(listOf(NIP44_ENCRYPT, SIGN_EVENT, NIP44_ENCRYPT, SIGN_EVENT), author.calls)
        assertNotEquals(packets.sender.pubKey, packets.recipient.pubKey)
        for ((key, wrap) in listOf(author to packets.sender, viewer to packets.recipient)) {
            key.calls.clear()
            assertNotEquals(key.key.pubKey, wrap.pubKey)
            val event = wrap.verified()
            val opened = requireNotNull(openVerifiedThreadReply(key.signer, event, null))
            assertEquals("private text", opened.content)
            assertEquals(target.tags(), opened.tags)
            assertEquals(listOf(NIP44_DECRYPT, NIP44_DECRYPT), key.calls)
            assertEquals(opened.id, openVerifiedThreadReply(key.key, event, target.root)?.id)
        }
        val fromLocal = sealThreadReply(author.key, target, "from local", now)
        assertEquals("from local", openVerifiedThreadReply(viewer.signer, fromLocal.recipient.verified(), target.root)?.content)
    }

    @Test fun wrongRecipientAndLegacyCiphertextDoNotReachTheSigner() = runTest {
        val packets = sealThreadReply(author.key, target, "private", now)
        assertNull(openVerifiedThreadReply(viewer.signer, packets.sender.verified(), null))
        assertNull(viewer.signer.decrypt("YQ==?iv=Yg==", author.key.pubKey))
        assertTrue(viewer.calls.isEmpty())
    }

    @Test fun missingPermissionMalformedCipherTimeoutOrAccountChangeStopsAfterOneCall() = runTest {
        for (case in listOf("denied", "old", "late", "changed", "error")) {
            val signer = DisposableAmber()
            signer.transform = {
                when (case) {
                    "denied" -> null
                    "old" -> "YQ==?iv=Yg=="
                    "late" -> { delay(10_000); it }
                    "changed" -> { signer.active = false; it }
                    else -> throw IllegalStateException("private text")
                }
            }
            val result = runCatching { sealThreadReply(signer.signer, target, "private text", now) }
            assertTrue(case, result.exceptionOrNull() is AmberReplyUnavailable)
            assertEquals(listOf(NIP44_ENCRYPT), signer.calls)
        }
    }

    @Test fun cancellationPropagatesFromEitherDecrypt() = runTest {
        val wrap = sealThreadReply(author.key, target, "private text", now).recipient.verified()
        for (n in 1..2) {
            viewer.calls.clear()
            viewer.transform = { if (viewer.calls.size == n) throw CancellationException() else it }
            val result = runCatching { openVerifiedThreadReply(viewer.signer, wrap, null) }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(n, viewer.calls.size)
        }
    }

    @Test fun changedFieldsEvenWithValidSignatureNeverAuthorizeAnEvent() = runTest {
        for (change in listOf("id", "signature", "tags", "kind", "cipher", "time", "account", "malformed")) {
            author.calls.clear()
            author.transform = transform@{ response ->
                if (author.calls.last() != SIGN_EVENT) return@transform response
                val dto = Json.decodeFromString<EventDto>(response)
                when (change) {
                    "id" -> response.replace(dto.id, "00".repeat(32))
                    "signature" -> response.replace(dto.sig, "00".repeat(64))
                    "malformed" -> "{}"
                    else -> {
                        val key = if (change == "account") viewer.key else author.key
                        val time = if (change == "time") dto.createdAt + 1 else dto.createdAt
                        val kind = if (change == "kind") 1 else dto.kind
                        val content = if (change == "cipher") "other" else dto.content
                        val tags = if (change == "tags") arrayOf(arrayOf("challenge", "changed"))
                            else dto.tags.map { it.toTypedArray() }.toTypedArray()
                        toEventJson(key.sign<Event>(time, kind, tags, content))
                    }
                }
            }
            val seal = runCatching { sealThreadReply(author.signer, target, "body", now) }
            assertTrue(change, seal.exceptionOrNull() is AmberReplyUnavailable)
            assertEquals(listOf(NIP44_ENCRYPT, SIGN_EVENT), author.calls)
            val auth = runCatching { author.signer.authenticate("wss://inbox.invalid", "one") }
            assertTrue(change, auth.exceptionOrNull() is AmberReplyUnavailable)
        }
    }
}
