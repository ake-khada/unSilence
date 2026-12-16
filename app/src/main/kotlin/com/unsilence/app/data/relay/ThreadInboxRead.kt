package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.NostrEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okio.utf8Size

private fun control(frame: String): JsonArray? {
    if (frame.length > 8_192) return null
    return try { Json.parseToJsonElement(frame) as? JsonArray } catch (_: IllegalArgumentException) { null }
}

private fun JsonArray.stringAt(index: Int) = (getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal enum class InboxWrite { Accepted, AmberUnavailable, AuthRequired, AuthFailed, Restricted, Rejected }

private fun JsonArray.writeResult(): InboxWrite? {
    // NIP-01 requires a message and permits an extra parameter, e.g. a rate limit duration.
    if (size !in 4..5 || stringAt(0) != "OK") return null
    val message = stringAt(3) ?: return null
    return when (this[2]) {
        JsonPrimitive(true) -> InboxWrite.Accepted
        JsonPrimitive(false) -> when {
            message.startsWith("auth-required:") -> InboxWrite.AuthRequired
            message.startsWith("restricted:") -> InboxWrite.Restricted
            else -> InboxWrite.Rejected
        }
        else -> null
    }
}

/** Snapshot before concurrent sends. A recipient's list alone can never authorize a proof. */
internal class InboxWriteAuth(copies: PendingCopies, selected: Set<String>, signer: ReplySigner?) {
    val relays = copies.authRelays.intersect(selected)
    val signer = signer?.takeIf { it.pubKey == copies.owner }
}

// A queued frame (including a replacement challenge) or a closed channel invalidates
// the pending proof. A relay cannot have acknowledged an AUTH we have not sent.
private fun RelayConnection.proofCurrent(signer: ReplySigner): Boolean {
    if (!signer.amber) return true
    val next = messages.tryReceive()
    return next.isFailure && !next.isClosed
}

/** One connection, one challenge, one proof. A failed opt-in never falls back to writing anonymously. */
private suspend fun RelayConnection.authenticateWrite(
    inbox: String, signer: ReplySigner, active: () -> Boolean,
): Boolean {
    var proofId: String? = null
    repeat(8) {
        if (!active()) return false
        val frame = messages.receiveCatching().getOrNull() ?: return false
        val reply = control(frame) ?: return@repeat
        val token = reply.stringAt(1) ?: return@repeat
        when (reply.stringAt(0)) {
            "AUTH" -> {
                if (proofId != null || reply.size != 2 || token.isBlank() || token.length > 1_024 || !active()) return false
                val proof = signer.authenticate(inbox, token)
                if (!active() || !proofCurrent(signer) || !send("""["AUTH",${toEventJson(proof)}]""")) return false
                proofId = proof.id
            }
            "OK" -> if (token == proofId) return reply.writeResult() == InboxWrite.Accepted
        }
    }
    return false
}

internal suspend fun RelayConnection.deliverWraps(
    inbox: String,
    wraps: List<Event>,
    active: () -> Boolean,
    auth: InboxWriteAuth? = null,
    onResult: (String, InboxWrite) -> Unit,
) {
    if (auth != null && inbox in auth.relays) {
        val signer = auth.signer
        val failure = try {
            if (signer != null && withTimeoutOrNull(4_000) { authenticateWrite(inbox, signer, active) } == true)
                null else InboxWrite.AuthFailed
        } catch (_: AmberReplyUnavailable) {
            // An unapproved proof must not cancel another socket's pending acknowledgement.
            InboxWrite.AmberUnavailable
        }
        if (failure != null) {
            if (active()) for (wrap in wraps) onResult(wrap.id, failure)
            return
        }
    }
    val sent = mutableSetOf<String>()
    for (wrap in wraps) {
        require(wrap.kind == 1059)
        if (active() && send("""["EVENT",${toEventJson(wrap)}]""")) sent.add(wrap.id)
    }
    if (sent.isEmpty()) return
    repeat(12) {
        val frame = messages.receiveCatching().getOrNull() ?: return
        if (!active()) return
        val reply = control(frame) ?: return@repeat
        val id = reply.stringAt(1) ?: return@repeat
        val result = reply.writeResult() ?: return@repeat
        if (sent.remove(id)) onResult(id, result)
        if (sent.isEmpty()) return
    }
}

private const val INBOX_PAGE_SIZE = 32
private const val DAY_SECONDS = 86_400L

internal data class InboxThread(val root: String, val createdAt: Long)
internal class InboxPage(val replies: List<ThreadRumor>, val complete: Boolean)

/** An opaque, account-local id is enough to skip a replay of an unrelated envelope
 * after pause. No decrypted content, sender, thread or ciphertext is retained. */
internal class SkippedWraps {
    private val ids = linkedSetOf<String>()

    @Synchronized operator fun contains(id: String) = id in ids

    @Synchronized fun remember(id: String) {
        ids.add(id)
        if (ids.size > 96) ids.remove(ids.first())
    }
}

/** The first page and ongoing traffic have separate limits. Only incoming frames
 * advance the live window. Idle subscriptions require no timers or polling. */
internal class InboxBudget(
    private val wrapLimit: Int = 48,
    private val now: () -> Long = System::nanoTime,
    private val skipped: SkippedWraps? = null,
    private val onReply: (suspend (ThreadRumor) -> Unit)? = null,
) {
    private class Window(var bytes: Long = 1_048_576L, var frames: Int = 100, var wraps: Int = 0)
    private val page = Window()
    private var tail = Window()
    private var started = now()
    private val seen = linkedSetOf<String>()
    private val matches = linkedMapOf<String, ThreadRumor>()
    private val decrypt = Mutex()
    @get:Synchronized val liveLimitReached get() = tail.wraps >= wrapLimit
    @get:Synchronized val exhausted get() = page.frames <= 0 || page.bytes <= 0 || page.wraps >= wrapLimit

    @Synchronized
    fun admit(frame: String, live: Boolean = false): Boolean {
        if (live && now() - started >= 60_000_000_000L) {
            tail = Window()
            started = now()
        }
        val window = if (live) tail else page
        if (window.frames <= 0 || window.bytes <= 0 || (onReply == null && exhausted)) return false
        window.frames--
        window.bytes -= frame.utf8Size()
        return window.bytes >= 0
    }

    @Synchronized
    fun first(id: String, live: Boolean = false): Boolean {
        val window = if (live) tail else page
        if (window.wraps >= wrapLimit || !seen.add(id)) return false
        window.wraps++
        if (seen.size > 96) seen.remove(seen.first())
        return true
    }

    suspend fun collect(signer: ReplySigner, wrap: NostrEvent, root: String?, live: Boolean = false) {
        if (skipped?.contains(wrap.id) == true || !first(wrap.id, live)) return
        decrypt.withLock {
            val reply = openVerifiedThreadReply(signer, wrap, root)
            if (reply == null) {
                if (root == null) skipped?.remember(wrap.id)
            } else if (onReply != null) onReply.invoke(reply) else matches.putIfAbsent(reply.id, reply)
        }
    }

    fun replies() = matches.values.toList()
}

/** Called only on an explicit read or opted-in foreground subscription to the viewer's signed inboxes.
 * Read directly from this socket so unrelated gift wraps never enter the event store. */
internal suspend fun RelayConnection.readWraps(
    processor: EventProcessor,
    signer: ReplySigner,
    thread: InboxThread?,
    budget: InboxBudget,
    inbox: String,
    onLive: (suspend (partial: Boolean) -> Unit)? = null,
    active: () -> Boolean,
): Boolean {
    if (!active()) return false
    // Never reveal a thread or its precise date. Live subscriptions use a recent week.
    val since = if (thread != null) thread.createdAt - WRAP_JITTER_SECONDS
        else System.currentTimeMillis() / 1000 - 7 * DAY_SECONDS
    val limit = if (signer.amber) 16 else INBOX_PAGE_SIZE
    val filter = NostrFilter(
        kinds = listOf(1059), tags = mapOf("p" to listOf(signer.pubKey)),
        since = since.coerceAtLeast(0L) / DAY_SECONDS * DAY_SECONDS, limit = limit,
    )
    var count = 0
    var id = UUID.randomUUID().toString()
    if (!send(threadRequest(id, filter))) return false
    var challenge: String? = null
    var closed = false
    var proofId: String? = null
    var live = false
    var partial = false
    val start = System.nanoTime()
    while (true) {
        val frame = if (onLive != null && !live) {
            val remaining = 15_000L - (System.nanoTime() - start) / 1_000_000
            withTimeoutOrNull(remaining) { messages.receiveCatching().getOrNull() }
        } else messages.receiveCatching().getOrNull()
        if (frame == null || !active() || !budget.admit(frame, live)) return false
        if (frame.startsWith("[\"EVENT\"")) {
            if (closed || extractSubscriptionIdFromRaw(frame) != id) continue
            count++
            if (frame.length > 90_000) continue
            val wrap = processor.parseAndVerify(frame, this) ?: continue
            budget.collect(signer, wrap, thread?.root, live)
            if (live && !partial && budget.liveLimitReached) {
                partial = true
                onLive?.invoke(true)
            }
            continue
        }
        val reply = control(frame) ?: continue
        val token = reply.stringAt(1) ?: continue
        when (reply.stringAt(0)) {
            "AUTH" -> {
                if (live) return false
                if (token == challenge) continue
                if (proofId != null || reply.size != 2 || token.isBlank() || token.length > 1_024) return false
                challenge = token
            }
            "CLOSED", "EOSE" -> {
                if (id != token || closed) continue
                if (live) {
                    if (reply.stringAt(0) == "CLOSED") return false
                    continue
                }
                if (reply.stringAt(0) == "EOSE" && (proofId != null || challenge == null)) {
                    val complete = count < limit && !budget.exhausted
                    if (onLive == null) return complete
                    live = true
                    partial = !complete
                    onLive(partial)
                    continue
                }
                if (proofId != null) return false
                if (reply.stringAt(0) == "CLOSED") {
                    if (reply.stringAt(2)?.startsWith("auth-required:") != true) return false
                    requests.request(id)?.let(requests::close)
                } else {
                    // EOSE leaves a subscription open. Retire it before the authenticated REQ.
                    if (!send("""["CLOSE","$id"]""")) return false
                }
                closed = true
            }
            "OK" -> if (closed && token == proofId) {
                if (reply.writeResult() != InboxWrite.Accepted) return false
                count = 0
                id = UUID.randomUUID().toString()
                if (!active() || !send(threadRequest(id, filter))) return false
                closed = false
            }
        }
        if (closed && challenge != null && proofId == null) {
            if (!active()) return false
            val proof = signer.authenticate(inbox, challenge)
            proofId = proof.id
            if (!active() || !proofCurrent(signer) || !send("""["AUTH",${toEventJson(proof)}]""")) return false
        }
    }
}
