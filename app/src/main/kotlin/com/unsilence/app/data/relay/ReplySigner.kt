package com.unsilence.app.data.relay

import com.unsilence.app.data.auth.SigningManager
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip42RelayAuth.RelayAuthEvent
import com.vitorpamplona.quartz.nip55AndroidSigner.api.CommandType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

/** The account signs only a tagless seal of our ciphertext or an inbox challenge. */
internal interface ReplySigner {
    val pubKey: String
    val amber: Boolean
    suspend fun seal(rumor: String, to: String, time: Long): Event
    suspend fun decrypt(content: String, peer: String): String?
    suspend fun authenticate(inbox: String, challenge: String): Event
}

internal class LocalReplySigner(private val signer: NostrSignerSync) : ReplySigner {
    override val pubKey get() = signer.pubKey
    override val amber = false
    override suspend fun seal(rumor: String, to: String, time: Long) =
        signer.sign<Event>(time, 13, emptyArray(), signer.encryptV2(rumor, to))

    override suspend fun decrypt(content: String, peer: String) = signer.decryptV2(content, peer)

    override suspend fun authenticate(inbox: String, challenge: String) =
        signer.sign(RelayAuthEvent.build(RelayUrlNormalizer.normalize(inbox), challenge))
}

internal class AmberReplyUnavailable : Exception()

internal class AmberReplySigner(
    override val pubKey: String,
    private val active: () -> Boolean,
    private val query: suspend (CommandType, String, String) -> String?,
) : ReplySigner {
    override val amber = true

    // One instance per read or send. Stop queued work across its sockets on refusal.
    private val serial = Mutex()
    private var unavailable = false

    private suspend fun request(method: CommandType, payload: String, peer: String): String = serial.withLock {
        currentCoroutineContext().ensureActive()
        if (unavailable || !active()) throw AmberReplyUnavailable()
        val result = try {
            withTimeoutOrNull(3_000) { query(method, payload, peer) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (!active() || result.isNullOrBlank() || result.length > 90_000) {
            unavailable = true
            throw AmberReplyUnavailable()
        }
        result
    }

    override suspend fun seal(rumor: String, to: String, time: Long): Event {
        val cipher = request(CommandType.NIP44_ENCRYPT, rumor, to)
        if (!SigningManager.isValidNip44V2Ciphertext(cipher)) throw AmberReplyUnavailable()
        return sign(EventTemplate<Event>(time, 13, emptyArray(), cipher))
    }

    override suspend fun decrypt(content: String, peer: String): String? {
        if (!SigningManager.isValidNip44V2Ciphertext(content)) return null
        val plain = request(CommandType.NIP44_DECRYPT, content, peer)
        return plain.takeIf { it.trimStart().startsWith('{') }
    }

    override suspend fun authenticate(inbox: String, challenge: String): Event =
        sign(RelayAuthEvent.build(RelayUrlNormalizer.normalize(inbox), challenge))

    private suspend fun sign(template: EventTemplate<out Event>): Event = with(template) {
        val id = EventHasher.hashId(pubKey, createdAt, kind, tags, content)
        val unsigned = Event(id, pubKey, createdAt, kind, tags, content, "")
        val result = request(CommandType.SIGN_EVENT, toEventJson(unsigned), "")
        val expected = EventDto(id, pubKey, kind, content, createdAt, tags.map { it.toList() }, "")
        val signed = if (result.length == 128) expected.copy(sig = result) else try {
            Json.decodeFromString<EventDto>(result)
        } catch (_: IllegalArgumentException) {
            throw AmberReplyUnavailable()
        }
        if (signed.copy(sig = "") != expected || !signed.hasValidSignedEventShape() ||
            !signed.hasValidCanonicalSignature()
        ) throw AmberReplyUnavailable()
        Event(id, pubKey, createdAt, kind, tags, content, signed.sig)
    }
}
