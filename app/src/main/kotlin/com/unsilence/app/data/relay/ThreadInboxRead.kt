package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.NostrEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip42RelayAuth.RelayAuthEvent
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okio.utf8Size

private fun control(frame: String): JsonArray? {
    if (frame.length > 8_192) return null
    return try { Json.parseToJsonElement(frame) as? JsonArray } catch (_: IllegalArgumentException) { null }
}

private fun JsonArray.stringAt(index: Int) = (getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal suspend fun RelayConnection.deliverWraps(
    wraps: List<Event>,
    active: () -> Boolean,
    onAccepted: (String) -> Unit,
) {
    val sent = mutableSetOf<String>()
    for (wrap in wraps) {
        require(wrap.kind == 1059)
        if (active() && send("""["EVENT",${toEventJson(wrap)}]""")) sent.add(wrap.id)
    }
    if (sent.isEmpty()) return
    var remaining = 12
    for (frame in messages) {
        if (!active() || remaining-- <= 0) return
        val reply = control(frame) ?: continue
        if (reply.stringAt(0) != "OK") continue // Never sign a challenge while delivering.
        val id = reply.stringAt(1) ?: continue
        if (id in sent && reply.getOrNull(2) == JsonPrimitive(true)) onAccepted(id)
        sent.remove(id)
        if (sent.isEmpty()) return
    }
}

private const val INBOX_PAGE_SIZE = 32
private const val DAY_SECONDS = 86_400L

internal data class InboxThread(val root: String, val createdAt: Long)
internal class InboxPage(val replies: List<ThreadRumor>, val complete: Boolean)

/** Per tap, shared by all inboxes. Even malformed frames consume the time and traffic budget. */
internal class InboxBudget {
    private var bytesLeft = 1_048_576L
    private var framesLeft = 100
    private val seen = mutableSetOf<String>()
    private val matches = linkedMapOf<String, ThreadRumor>()
    val exhausted get() = framesLeft <= 0 || bytesLeft <= 0 || seen.size >= 48

    fun admit(frame: String): Boolean {
        if (exhausted) return false
        framesLeft--
        bytesLeft -= frame.utf8Size()
        return bytesLeft >= 0
    }

    fun first(id: String): Boolean = seen.add(id)

    fun collect(signer: NostrSignerSync, wrap: NostrEvent, root: String) {
        if (!first(wrap.id)) return
        val reply = openVerifiedThreadReply(signer, wrap, root) ?: return
        matches.putIfAbsent(reply.id, reply)
    }

    fun replies() = matches.values.toList()
}

/** Called only on an explicit read, against the viewer's own signed inbox list.
 * Read directly from this socket so unrelated gift wraps never enter the event store. */
internal suspend fun RelayConnection.readWraps(
    processor: EventProcessor,
    signer: NostrSignerSync,
    thread: InboxThread,
    budget: InboxBudget,
    inbox: String,
    active: () -> Boolean,
): Boolean {
    if (!active()) return false
    // Do not hand the relay a reversible, second-precise timestamp of the public thread.
    val sinceDay = (thread.createdAt - WRAP_JITTER_SECONDS).coerceAtLeast(0L) / DAY_SECONDS
    val filter = NostrFilter(
        kinds = listOf(1059), tags = mapOf("p" to listOf(signer.pubKey)),
        since = sinceDay * DAY_SECONDS, limit = INBOX_PAGE_SIZE,
    )
    var count = 0
    var id = UUID.randomUUID().toString()
    if (!send(threadRequest(id, filter))) return false
    var challenge: String? = null
    var closed = false
    var proofId: String? = null
    for (frame in messages) {
        if (!active() || !budget.admit(frame)) return false
        if (frame.startsWith("[\"EVENT\"")) {
            if (closed || extractSubscriptionIdFromRaw(frame) != id) continue
            count++
            if (frame.length > 90_000) continue
            val wrap = processor.parseAndVerify(frame, this) ?: continue
            budget.collect(signer, wrap, thread.root)
            continue
        }
        val reply = control(frame) ?: continue
        val token = reply.stringAt(1) ?: continue
        when (reply.stringAt(0)) {
            "AUTH" -> {
                if (token == challenge) continue
                if (proofId != null || reply.size != 2 || token.isBlank() || token.length > 1_024) return false
                challenge = token
            }
            "CLOSED", "EOSE" -> {
                if (id != token || closed) continue
                if (reply.stringAt(0) == "EOSE" && (proofId != null || challenge == null)) {
                    return count < INBOX_PAGE_SIZE && !budget.exhausted
                }
                if (proofId != null) return false
                if (reply.stringAt(0) == "CLOSED") {
                    if (reply.stringAt(2)?.startsWith("auth-required:") != true) return false
                }
                requests.request(id)?.let(requests::close)
                closed = true
            }
            "OK" -> if (closed && token == proofId) {
                if (reply.getOrNull(2) != JsonPrimitive(true)) return false
                count = 0
                id = UUID.randomUUID().toString()
                if (!active() || !send(threadRequest(id, filter))) return false
                closed = false
            }
        }
        if (closed && challenge != null && proofId == null) {
            if (!active()) return false
            val proof = signer.sign(RelayAuthEvent.build(RelayUrlNormalizer.normalize(inbox), challenge))
            proofId = proof.id
            if (!active() || !send("""["AUTH",${toEventJson(proof)}]""")) return false
        }
    }
    return false
}
