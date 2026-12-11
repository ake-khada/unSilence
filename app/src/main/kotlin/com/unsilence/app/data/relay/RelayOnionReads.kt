package com.unsilence.app.data.relay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal fun requiresOriginAuth(raw: String): Boolean {
    if (raw.startsWith("[\"AUTH\"")) return true
    if (!raw.startsWith("[\"CLOSED\"")) return false
    return runCatching { NostrJson.parseToJsonElement(raw).jsonArray[2].jsonPrimitive.content.startsWith("auth-required") }
        .getOrDefault(false)
}

/** The original subscription runs normally. Limit the parallel service check to one history event. */
internal class RelayOnionReads(
    private val lock: Any,
    private val scope: CoroutineScope,
    private val verifyEvent: (String, RelayConnection) -> Boolean,
    private val stillAllowed: (RelayConnection, String) -> Boolean,
    private val discovery: RelayOnionDiscovery,
    private val trialMs: Long = 30_000,
    private val isSelected: (String) -> Boolean = { false },
    private val canTryVerified: (RelayConnection) -> Boolean = { false },
    private val hasOutstandingReads: (RelayConnection) -> Boolean = { false },
    private val resumeQueued: (String) -> Unit = {},
    private val promote: (RelayConnection, RelayConnection) -> Boolean = { _, _ -> false },
) {
    private class Trial(val origin: RelayConnection, val onion: RelayConnection, val id: String) {
        var drained: CompletableDeferred<Unit>? = null
    }
    private val trials = mutableMapOf<String, Trial>()

    private class Waiting(
        val origin: RelayConnection, val request: RelayRequestAdmission.Request,
        val alias: String, val start: () -> Unit,
    )
    @Volatile private var waiting: Waiting? = null

    fun ownerFinished(origin: RelayConnection) {
        if (waiting?.origin === origin) synchronized(lock) { reconsider(origin) }
    }

    /** Completion of work pinned to the old socket can unblock the one selected read. */
    fun reconsider(origin: RelayConnection) {
        val next = waiting ?: return
        if (next.origin !== origin || origin.url in trials) return
        if (!isSelected(origin.url) || !stillAllowed(origin, next.alias) || !origin.requests.isCurrent(next.request)) {
            waiting = null
        } else if (canTryVerified(origin)) {
            waiting = null
            next.start()
        }
    }

    /** Called under the same lifecycle lock as cancellation and new pooled connections. */
    fun start(origin: RelayConnection, alias: String, req: String, create: () -> RelayConnection?) {
        if (origin.url in trials || !stillAllowed(origin, alias)) return
        val id = extractSubscriptionIdFromRaw(req) ?: return
        val contract = origin.requests.request(id) ?: return
        fun waitForOwner() {
            waiting = Waiting(origin, contract, alias) { start(origin, alias, req, create) }
        }
        if (discovery.verified(origin.url) != null) {
            if (!isSelected(origin.url)) return
            if (!canTryVerified(origin)) { waitForOwner(); return }
        }
        if (waiting?.origin === origin) waiting = null
        val read = NostrJson.parseToJsonElement(req).jsonArray
        val bounded = buildJsonArray {
            add(read[0])
            add(JsonPrimitive(PROOF_ID))
            for (filter in read.drop(2)) {
                val fields = filter.jsonObject
                val limit = if (fields["limit"]?.jsonPrimitive?.intOrNull == 0) 0 else 1
                add(JsonObject(fields + ("limit" to JsonPrimitive(limit))))
            }
        }.toString()
        val onion = create() ?: return
        onion.connect()
        if (!onion.send(bounded)) {
            onion.close()
            return
        }
        val trial = Trial(origin, onion, id)
        trials[origin.url] = trial
        scope.launch {
            var promoted = false
            try {
                val confirmed = withTimeoutOrNull(trialMs) {
                    for (raw in onion.messages) {
                        if (!stillAllowed(origin, alias) || !origin.requests.isCurrent(contract)) break
                        if (raw.startsWith("[\"AUTH\"")) return@withTimeoutOrNull false
                        if (extractSubscriptionIdFromRaw(raw) != PROOF_ID) continue
                        if (isCompleteEose(raw, PROOF_ID) || (raw.startsWith("[\"EVENT\"") && verifyEvent(raw, onion))) {
                            return@withTimeoutOrNull true
                        }
                        if (raw.startsWith("[\"CLOSED\"")) return@withTimeoutOrNull if (requiresOriginAuth(raw)) false else null
                    }
                    if (onion.onionUpgradeRefused) false else null
                }
                fun current() = trials[origin.url] === trial && stillAllowed(origin, alias) && origin.requests.isCurrent(contract)
                fun handoff() {
                    promoted = promote(origin, onion)
                    if (promoted) trials.remove(origin.url, trial)
                }
                synchronized(lock) {
                    if (current()) {
                        if (confirmed == true) {
                            discovery.confirm(origin.url, alias)
                            if (isSelected(origin.url) && onion.send("""["CLOSE","$PROOF_ID"]""")) {
                                handoff()
                                if (!promoted && hasOutstandingReads(origin) && canTryVerified(origin)) {
                                    trial.drained = CompletableDeferred()
                                } else if (!promoted && !canTryVerified(origin)) {
                                    waitForOwner()
                                }
                            }
                        } else {
                            discovery.failed(origin.url, alias, transient = confirmed == null)
                        }
                    }
                }
                // Busy feed cards keep issuing one-shots. Let the outstanding replies settle on
                // their exact socket; new one-shots use the pool's existing queue meanwhile.
                trial.drained?.let { drained ->
                    if (withTimeoutOrNull(DRAIN_MS) { drained.await() } != null) synchronized(lock) {
                        if (current() && isSelected(origin.url)) handoff()
                    }
                }
            } finally {
                synchronized(lock) {
                    trials.remove(origin.url, trial)
                    if (!promoted && trial.drained != null) resumeQueued(origin.url)
                    reconsider(origin)
                }
                if (!promoted) onion.close()
            }
        }
    }

    private companion object {
        // This subscription is private to the trial socket. Its late EOSE cannot finish a feed page.
        const val PROOF_ID = "onion-check"
        const val DRAIN_MS = 5_000L
    }

    /** Called under the pool lifecycle lock, only for this exact socket and verified trial. */
    fun holdsNewOneShots(origin: RelayConnection): Boolean {
        val trial = trials[origin.url] ?: return false
        return trial.origin === origin && trial.drained != null
    }

    fun drained(origin: RelayConnection) {
        trials[origin.url]?.takeIf { it.origin === origin }?.drained?.complete(Unit)
    }

    fun cancel(url: String, id: String? = null) {
        waiting?.let { if (it.origin.url == url && (id == null || it.request.subId == id)) waiting = null }
        val trial = trials[url] ?: return
        if (id == null || id == trial.id) {
            trials.remove(url)
            trial.drained?.complete(Unit)
            trial.onion.close()
        }
    }

    fun blocked(urls: Set<String>) {
        waiting?.let { if (it.origin.url in urls || it.alias in urls) waiting = null }
        trials.filter { it.key in urls || it.value.onion.dialUrl in urls }.keys.forEach { cancel(it) }
    }
}
