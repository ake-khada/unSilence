package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip42RelayAuth.RelayAuthEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicReference

internal const val ROOM_PAGE_SIZE = 100

internal enum class RoomAccess {
    Open, Offered, WaitingForChallenge, Required, SignedIn, Denied;

    val canPost get() = this == Open || this == Offered || this == SignedIn
}

/**
 * One timeline, bounded profile reads and one outstanding OK on the same socket. No pooled taps, public
 * store, recipient routing or background authentication. Owned by the room worker.
 */
internal class PrivateRoomSession(
    private val connection: RelayConnection,
    private val processor: EventProcessor,
    private val onAccess: (RoomAccess) -> Unit = {},
) {
    private class Pending(val id: String, val json: String, val auth: Boolean) {
        val accepted = CompletableDeferred<Boolean>()
    }

    private val pending = AtomicReference<Pending?>()
    private val requestedAuthors = mutableSetOf<String>()
    private var profileBatch = 0
    private var newestNote = 0L
    private var refreshNumber = 0
    private var refreshing: CompletableDeferred<Boolean>? = null
    @Volatile private var subscribed = false
    private var authClosures = 0
    private var access = RoomAccess.Open
        set(value) {
            field = value
            onAccess(value)
        }

    // Identity, not token equality, ties a tap to this exact socket and challenge.
    class Challenge(val token: String)
    @Volatile var challenge: Challenge? = null
        private set
    var refusal: String? = null
        private set

    /** One lookup per missing note author, bounded to one page per socket. */
    fun requestProfiles(authors: Sequence<String>) {
        if (!subscribed || !access.canPost || requestedAuthors.size >= ROOM_PAGE_SIZE) return
        val keys = authors.filterNot { it in requestedAuthors }.take(ROOM_PAGE_SIZE - requestedAuthors.size).toList()
        if (keys.isEmpty()) return
        val sub = "$PROFILES${++profileBatch}"
        val request = """["REQ","$sub",{"kinds":[0],"authors":${NostrJson.encodeToString(keys)},"limit":${keys.size}}]"""
        if (connection.send(request)) requestedAuthors.addAll(keys)
    }

    /** A short catch-up on the authenticated socket. Leave the live read alone. */
    suspend fun refresh(timeoutMs: Long = 10_000): Boolean {
        if (!subscribed || !access.canPost || refreshing != null || pending.get() != null) return false
        val id = "room-refresh-${++refreshNumber}"
        val done = CompletableDeferred<Boolean>()
        refreshing = done
        try {
            if (!connection.send(request(id, (newestNote - 60).coerceAtLeast(0)))) return false
            return withTimeoutOrNull(timeoutMs) { done.await() } == true
        } finally {
            if (connection.requests.request(id) != null) connection.send("""["CLOSE","$id"]""")
            refreshing = null
        }
    }

    suspend fun read(onConnected: () -> Unit, onEvents: (List<NostrEvent>) -> Unit) {
        try {
            connection.connect()
            connection.awaitConnected(if (connection.usesTorTimeouts) RECONNECT_HANDSHAKE_TIMEOUT_MS else 10_000L)
            if (!connection.send(request(SUB))) return
            subscribed = true
            onConnected()
            for (raw in connection.messages) {
                currentCoroutineContext().ensureActive()
                val batch = mutableListOf<NostrEvent>()
                var frame = raw
                for (i in 1..32) {
                    when {
                        frame.startsWith("[\"EVENT\"") -> {
                            val own = pending.get()
                            if (own == null || own.id != extractEventIdFromRaw(frame)) {
                                processor.parseAndVerify(frame, connection)?.let { event ->
                                    if (event.kind == 1 && event.createdAt > newestNote &&
                                        event.createdAt <= System.currentTimeMillis() / 1000
                                    ) newestNote = event.createdAt
                                    batch.add(event)
                                }
                            }
                        }
                        frame.startsWith("[\"AUTH\"") -> offerSignIn(frame)
                        frame.startsWith("[\"OK\"") -> acknowledge(frame)?.let(batch::add)
                        frame.startsWith("[\"EOSE\"") || frame.startsWith("[\"CLOSED\"") -> {
                            val sub = extractSubscriptionIdFromRaw(frame)
                            if (sub != null && sub.startsWith(PROFILES)) {
                                connection.requests.request(sub)?.let {
                                    if (frame.startsWith("[\"EOSE\"")) connection.send("""["CLOSE","$sub"]""")
                                    else connection.requests.close(it)
                                }
                            } else if (refreshing != null && sub == "room-refresh-$refreshNumber") {
                                val complete = frame.startsWith("[\"EOSE\"")
                                if (!complete) connection.requests.request(sub)?.let(connection.requests::close)
                                refreshing?.complete(complete)
                            } else if (sub == SUB && frame.startsWith("[\"CLOSED\"")) {
                                connection.requests.request(SUB)?.let(connection.requests::close)
                                val reason = control(frame)?.stringAt(2).orEmpty()
                                if (reason.startsWith("auth-required:") && ++authClosures < 3) {
                                    requireSignIn()
                                } else {
                                    if (reason.startsWith("restricted:") || authClosures >= 3) access = RoomAccess.Denied
                                    if (batch.isNotEmpty()) onEvents(batch)
                                    return
                                }
                            }
                        }
                    }
                    if (i == 32) break
                    frame = connection.messages.tryReceive().getOrNull() ?: break
                }
                if (batch.isNotEmpty()) onEvents(batch)
            }
        } finally {
            close()
        }
    }

    private fun control(raw: String) = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
    private fun JsonArray.stringAt(index: Int) =
        (getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun requireSignIn() {
        access = if (challenge == null) RoomAccess.WaitingForChallenge else RoomAccess.Required
    }

    private fun offerSignIn(raw: String) {
        val next = if (raw.length <= 8_192) control(raw)?.takeIf { it.size == 2 }?.stringAt(1)
            ?.takeIf { it.isNotBlank() && it.length <= 1_024 } else null
        if (next != null && challenge?.token == next) return
        challenge = next?.let(::Challenge)
        pending.get()?.takeIf { it.auth }?.accepted?.complete(false)
        if (!access.canPost) requireSignIn()
        else access = if (next == null) RoomAccess.Open else RoomAccess.Offered
    }

    suspend fun signIn(
        prompt: Challenge,
        address: PrivateRelayAddress,
        owner: String,
        sign: suspend (EventTemplate<out Event>) -> Event?,
    ): Boolean {
        refusal = null
        if (!subscribed || challenge !== prompt || pending.get() != null) return false
        val url = address.url + if (address.uri.path.isEmpty()) "/" else ""
        val template = RelayAuthEvent.build(NormalizedRelayUrl(url), prompt.token)
        val proof = sign(template) ?: return false
        if (!subscribed || challenge !== prompt || proof.pubKey != owner || proof.kind != template.kind ||
            !proof.tags.contentDeepEquals(template.tags) || proof.content.isNotEmpty()
        ) return false
        return exchange(proof, true, 10_000)
    }

    private fun acknowledge(raw: String): NostrEvent? {
        val attempt = pending.get() ?: return null
        val message = control(raw) ?: return null
        if (message.size < 3 || message[1] != JsonPrimitive(attempt.id)) return null
        val accepted = when (message[2]) {
            JsonPrimitive(true) -> true
            JsonPrimitive(false) -> false
            else -> return null
        }
        val reason = message.stringAt(3).orEmpty()
        if (attempt.auth) {
            if (attempt.accepted.isCompleted) return null
            val ok = accepted && connection.send(request(SUB))
            if (ok) {
                requestedAuthors.clear()
                challenge = null
                access = RoomAccess.SignedIn
            } else if (!accepted) {
                refusal = reason.take(120).filter { !it.isISOControl() && it.category != CharCategory.FORMAT }
            }
            attempt.accepted.complete(ok)
            return null
        }
        if (!connection.requests.consumePublication(attempt.id)) return null
        if (!accepted && reason.startsWith("auth-required:")) requireSignIn()
        if (!attempt.accepted.complete(accepted)) return null
        // Some relays don't echo our own posts. Use the same verification path as a read.
        return if (accepted) processor.parseAndVerify("""["EVENT","$SUB",${attempt.json}]""", connection) else null
    }

    /** The caller keeps the signed event for explicit retry, bound to this room. */
    suspend fun send(event: Event, timeoutMs: Long = 10_000): Boolean {
        if (!subscribed || !access.canPost || event.kind == 22242) return false
        return exchange(event, false, timeoutMs)
    }

    private suspend fun exchange(event: Event, auth: Boolean, timeoutMs: Long): Boolean {
        val attempt = Pending(event.id, toEventJson(event), auth)
        if (!pending.compareAndSet(null, attempt)) return false
        try {
            val frame = if (auth) """["AUTH",${attempt.json}]""" else """["EVENT",${attempt.json}]"""
            if (frame.length > MAX_RELAY_MESSAGE_CHARS || !connection.send(frame)) return false
            return withTimeoutOrNull(timeoutMs) { attempt.accepted.await() } == true
        } finally {
            pending.compareAndSet(attempt, null)
        }
    }

    fun close() {
        subscribed = false
        challenge = null
        refreshing?.complete(false)
        pending.getAndSet(null)?.accepted?.complete(false)
        connection.close()
    }

    private companion object {
        const val SUB = "room"
        const val PROFILES = "room-profiles-"
        fun request(id: String, since: Long = 0): String {
            val cursor = if (since > 0) ""","since":$since""" else ""
            return """["REQ","$id",{"kinds":[1],"limit":$ROOM_PAGE_SIZE$cursor},{"kinds":[5,6,7,16],"limit":200$cursor}]"""
        }
    }
}
