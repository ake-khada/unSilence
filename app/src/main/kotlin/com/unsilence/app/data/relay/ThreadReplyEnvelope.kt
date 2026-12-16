package com.unsilence.app.data.relay

import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.memory.MAX_FUTURE_DRIFT_SECONDS
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.model.ParseLimits
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val PRIVATE_REPLY_LIMIT = 4_000
internal const val WRAP_JITTER_SECONDS = 2 * 24 * 60 * 60
private val secureRandom = SecureRandom()
private val hexId = Regex("[0-9a-f]{64}")
private val inboxJson = Json { ignoreUnknownKeys = true }

/** Only the parent author is addressed. Never inherit participants or expand mentions. */
internal data class ReplyAudience(val root: String, val parent: String, val recipient: String) {
    fun tags(): List<List<String>> = buildList {
        if (root == parent) add(listOf("e", root, "", "root", recipient))
        else {
            add(listOf("e", root, "", "root"))
            add(listOf("e", parent, "", "reply", recipient))
        }
        add(listOf("p", recipient))
    }
}

internal fun privateReplyAudience(parent: NostrEvent): ReplyAudience? {
    if (parent.kind != 1) return null
    val root = parent.rootId ?: parent.replyToId ?: parent.id
    if (!hexId.matches(root)) return null
    return ReplyAudience(root, parent.id, parent.pubkey)
}

/** The inner note is unsigned. Some clients encode an empty signature. Never log the body. */
@Serializable
internal class ThreadRumor(
    val id: String,
    val pubkey: String,
    @SerialName("created_at") val createdAt: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val sig: String = "",
)

/** The retry state can only carry the two ciphertexts, with no public event to publish. */
internal class ThreadReplyPackets(val recipient: Event, val sender: Event)

private fun List<List<String>>.arrays() = map { it.toTypedArray() }.toTypedArray()

// Derive the NIP-44 v2 key for just this operation. In particular, do not keep a key
// for every ephemeral gift-wrap signer in a process-wide shared-secret cache.
private inline fun <T> NostrSignerSync.withKey(peer: String, block: (ByteArray) -> T): T {
    val key = Nip44.v2.computeConversationKey(requireNotNull(keyPair.privKey), peer.hexToByteArray())
    return try { block(key) } finally { key.fill(0) }
}

internal fun NostrSignerSync.encryptV2(text: String, peer: String) =
    withKey(peer) { Nip44.v2.encrypt(text, it).encodePayload() }

internal fun NostrSignerSync.decryptV2(content: String, peer: String): String? {
    if (!SigningManager.isValidNip44V2Ciphertext(content)) return null
    return withKey(peer) { Nip44.v2.decrypt(content, it) }
}

internal suspend fun sealThreadReply(
    signer: ReplySigner,
    audience: ReplyAudience,
    body: String,
    now: Long,
): ThreadReplyPackets {
    require(body.isNotBlank() && body.length <= PRIVATE_REPLY_LIMIT && audience.recipient != signer.pubKey)
    require(hexId.matches(audience.recipient) && hexId.matches(audience.parent) && hexId.matches(audience.root))
    val inner = audience.tags()
    val id = EventHasher.hashId(signer.pubKey, now, 1, inner.arrays(), body)
    val rumor = Json.encodeToString(ThreadRumor(id, signer.pubKey, now, 1, inner, body))
    fun jitter() = now - secureRandom.nextInt(WRAP_JITTER_SECONDS)
    suspend fun wrap(to: String): Event {
        val seal = signer.seal(rumor, to, jitter())
        val fresh = NostrSignerSync(KeyPair())
        return try {
            val cipher = fresh.encryptV2(toEventJson(seal), to)
            fresh.sign<Event>(jitter(), 1059, arrayOf(arrayOf("p", to)), cipher)
        } finally {
            fresh.keyPair.privKey?.fill(0)
        }
    }
    return ThreadReplyPackets(wrap(audience.recipient), wrap(signer.pubKey))
}

/** The relay reader verifies the outer id and signature. Trust the author only after verifying the seal. */
internal suspend fun openVerifiedThreadReply(signer: ReplySigner, wrap: NostrEvent, root: String?): ThreadRumor? {
    val owner = signer.pubKey
    if (wrap.kind != 1059 || wrap.tags.singleOrNull { it.firstOrNull() == "p" }?.getOrNull(1) != owner) return null
    return try {
        val seal = inboxJson.decodeFromString<EventDto>(signer.decrypt(wrap.content, wrap.pubkey) ?: return null)
        if (seal.kind != 13 || seal.tags.isNotEmpty() || !seal.hasValidSignedEventShape() ||
            !seal.hasValidCanonicalSignature()
        ) return null
        val rumor = inboxJson.decodeFromString<ThreadRumor>(signer.decrypt(seal.content, seal.pubkey) ?: return null)
        if (rumor.kind != 1 || rumor.pubkey != seal.pubkey || rumor.sig.isNotEmpty() ||
            rumor.content.length > ParseLimits.MAX_NOTE_PARSE_CHARS || rumor.content.isBlank() ||
            rumor.createdAt !in 0L..(System.currentTimeMillis() / 1000L + MAX_FUTURE_DRIFT_SECONDS) ||
            rumor.tags.size > MAX_SIGNED_EVENT_TAGS ||
            rumor.tags.any { it.isEmpty() || it.size > MAX_SIGNED_EVENT_TAG_PARTS }
        ) return null
        if (rumor.pubkey != owner && rumor.tags.none { it[0] == "p" && it.getOrNull(1) == owner }) return null
        val (parent, thread) = parseNip10Threading(rumor.tags)
        if (thread == null || !hexId.matches(thread) || parent == null || !hexId.matches(parent) ||
            (root != null && thread != root)
        ) return null
        val id = EventHasher.hashId(rumor.pubkey, rumor.createdAt, rumor.kind, rumor.tags.arrays(), rumor.content)
        rumor.takeIf { id == rumor.id }
    } catch (e: CancellationException) {
        throw e
    } catch (e: AmberReplyUnavailable) {
        throw e
    } catch (_: Exception) {
        // Other gift wraps (including ordinary chats) are expected. Never log a payload or parser error.
        null
    }
}
