package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.NostrEvent
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Filters actually accepted by a single socket, not planned/queued requests.
 * Owned by RelayConnection: no global registry, timer, or second event decoder.
 * A same-ID replay replaces the filter only on successful send. Nostr supplies no
 * generation in EVENT/EOSE, so same-socket same-ID replies use the current filter.
 * After matching and verification, a frame is admitted once. Its callback may close
 * the request; that admitted frame still finishes ingestion. Cancellation revokes
 * later frames, not work already admitted. Remote termination drains the inbox
 * before clearing this table; explicit cancellation/replacement clears immediately.
 */
internal class RelayRequestAdmission(private val capacity: Int = 256, observeLiveReads: Boolean = false) {
    // Only pooled onion sockets need live-read state for the selected feed header.
    private val liveIds = if (observeLiveReads) HashSet<String>() else null
    val hasLiveRead = if (observeLiveReads) MutableStateFlow(false) else null

    private fun setLive(id: String, live: Boolean) {
        val tracked = liveIds ?: return
        val changed = if (live) tracked.add(id) else tracked.remove(id)
        if (changed) hasLiveRead?.value = tracked.isNotEmpty()
    }

    private val active = HashMap<String, Request>()
    private var counts: MutableSet<String>? = null
    private var publications: LinkedHashSet<String>? = null
    private var closed = false
    private var exchangedOtherFrames = false

    @Synchronized fun keepOrigin() { exchangedOtherFrames = true }

    private fun canMove(waitForCount: Boolean = false) =
        !closed && !exchangedOtherFrames && publications.isNullOrEmpty() && (waitForCount || counts.isNullOrEmpty())

    @Synchronized fun hasPendingCount() = !counts.isNullOrEmpty()

    @Synchronized fun canReplayAll(waitForCount: Boolean = false, owned: (String) -> Boolean) =
        canMove(waitForCount) && active.keys.all(owned)

    @Synchronized fun canRetire(): Boolean = canMove() && active.isEmpty()

    /** All reads must have a current replay owner. A failed transfer leaves this socket untouched. */
    @Synchronized fun retireAfterReplay(replay: (Set<String>) -> Boolean): Boolean {
        if (!canMove() || !replay(active.keys)) return false
        closed = true
        return true
    }

    @Synchronized fun retireIfIdle(): Boolean {
        if (!canRetire()) return false
        closed = true
        return true
    }

    internal class Request(val subId: String, private val filters: List<EventFilter>) {
        fun matches(event: NostrEvent): Boolean = filters.any { it.matches(event) }
    }

    /** Short send/registration transaction; never held across parsing incoming events or crypto. */
    @Synchronized
    fun send(text: String, liveRead: Boolean = false, send: () -> Boolean): Boolean {
        if (closed) return false
        if (text.startsWith("[\"REQ\"")) {
            val request = parseRequest(text) ?: return false
            // Fail the send rather than evict an active owner's admission contract.
            if (request.subId !in active && active.size >= capacity) return false
            if (!send()) return false
            active[request.subId] = request
            setLive(request.subId, liveRead)
            return true
        }
        if (text.startsWith("[\"CLOSE\"")) {
            // Local cancellation revokes admission even if the socket cannot send CLOSE.
            extractSubscriptionIdFromRaw(text)?.let { id ->
                active.remove(id)
                setLive(id, false)
            }
        } else if (text.startsWith("[\"COUNT\"")) {
            if (!send()) return false
            val id = extractSubscriptionIdFromRaw(text)
            val pending = counts ?: HashSet<String>().also { counts = it }
            if (id == null || pending.size >= 64) keepOrigin() else pending.add(id)
            return true
        } else if (!text.startsWith("[\"EVENT\"")) {
            keepOrigin()
        }
        if (text.startsWith("[\"EVENT\"")) {
            if (!send()) return false
            extractEventIdFromRaw(text)?.let { id ->
                val sent = publications ?: LinkedHashSet<String>().also { publications = it }
                sent.remove(id)
                sent.add(id)
                if (sent.size > 64) {
                    keepOrigin()
                    sent.remove(sent.first())
                }
            } ?: keepOrigin()
            return true
        }
        return send()
    }

    @Synchronized fun request(subId: String): Request? = active[subId]
    @Synchronized fun isCurrent(request: Request): Boolean = active[request.subId] === request
    @Synchronized fun close(request: Request) {
        if (active.remove(request.subId, request)) setLive(request.subId, false)
    }
    @Synchronized fun finishCount(id: String) { counts?.remove(id) }
    @Synchronized fun consumePublication(id: String): Boolean = publications?.remove(id) == true
    @Synchronized fun clear() {
        closed = true
        active.clear()
        publications = null
        counts = null
        liveIds?.clear()
        hasLiveRead?.value = false
    }

    private fun parseRequest(text: String): Request? = try {
        val array = NostrJson.parseToJsonElement(text).jsonArray
        require(array.size >= 3 && array[0].jsonPrimitive.content == "REQ")
        val id = array[1].jsonPrimitive.also { require(it.isString) }.content
        Request(id, array.drop(2).map { EventFilter(it.jsonObject) })
    } catch (_: IllegalArgumentException) { null }

    /** NIP-01 deterministic fields only. Search is relay-defined; limit is not a predicate. */
    internal class EventFilter(filter: JsonObject) {
        private val ids = strings(filter, "ids")
        private val authors = strings(filter, "authors")
        private val kinds = filter["kinds"]?.jsonArray?.map { it.jsonPrimitive.int }?.toHashSet()
        private val since = filter["since"]?.jsonPrimitive?.long
        private val until = filter["until"]?.jsonPrimitive?.long
        private val tags = filter.entries.filter { it.key.startsWith("#") }.associate {
            it.key.substring(1) to requireNotNull(strings(filter, it.key))
        }

        fun matches(event: NostrEvent): Boolean =
            (ids == null || event.id in ids) &&
                (authors == null || event.pubkey in authors) &&
                (kinds == null || event.kind in kinds) &&
                (since == null || event.createdAt >= since) &&
                (until == null || event.createdAt <= until) &&
                tags.all { (name, values) ->
                    event.tags.any { it.size >= 2 && it[0] == name && it[1] in values }
                }

        private fun strings(filter: JsonObject, key: String): Set<String>? =
            filter[key]?.jsonArray?.map {
                it.jsonPrimitive.also { value -> require(value.isString) }.content
            }?.toHashSet()
    }
}
