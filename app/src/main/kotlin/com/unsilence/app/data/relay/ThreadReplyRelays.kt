package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.MAX_FUTURE_DRIFT_SECONDS
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.vitorpamplona.quartz.nip01Core.core.Event
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray

internal const val INBOX_SUB_PREFIX = "thread-list-"

internal fun threadRequest(id: String, filter: NostrFilter) = buildJsonArray {
    add(JsonPrimitive("REQ"))
    add(JsonPrimitive(id))
    add(filter.toWireJsonObject())
}.toString()

/** One signed NIP-17 declaration, held only for this action. Never substitute public read relays. */
internal class InboxList(private val author: String) {
    private var newest: NostrEvent? = null

    @Synchronized
    fun accept(event: NostrEvent) {
        if (event.pubkey != author || event.kind != 10050 ||
            event.createdAt > System.currentTimeMillis() / 1000L + MAX_FUTURE_DRIFT_SECONDS
        ) return
        val old = newest
        if (shouldAcceptProfileRelayEvent(old?.createdAt, event.createdAt, old?.id, event.id)) newest = event
    }

    @Synchronized
    fun listed(): List<String> = parseNip51RelayTags(newest?.tags.orEmpty()).filterNot(::isOnionRelay)

    fun addresses(blocked: Set<String>): List<String> = listed().inboxTargets(blocked)
}

/** Display the signed list as published. Connections use the first three eligible addresses. */
internal fun List<String>.inboxTargets(blocked: Set<String>) = filterNot(blocked::contains).take(3)

internal sealed interface InboxUpdate {
    class Listening(val url: String, val partial: Boolean) : InboxUpdate
    class Stopped(val url: String) : InboxUpdate
    class Reply(val rumor: ThreadRumor) : InboxUpdate
}

/** Retained by the active editor for manual retry only. Never serialize this object. */
internal class PendingCopies(
    val owner: String,
    val packets: ThreadReplyPackets,
    private val recipientInbox: List<String>,
    private val senderInbox: List<String>,
) {
    private val accepted = mutableSetOf<String>()
    private val failures = mutableMapOf<String, InboxWrite>()
    val recipientAccepted get() = packets.recipient.id in accepted
    val senderAccepted get() = packets.sender.id in accepted
    val complete get() = recipientAccepted && senderAccepted
    val authRelays get() = senderInbox.filter { !senderAccepted || (!recipientAccepted && it in recipientInbox) }
    val failure get() = failures.values.minOrNull()

    fun beginAttempt() = failures.clear()

    fun acknowledge(id: String, result: InboxWrite = InboxWrite.Accepted) {
        if (id != packets.recipient.id && id != packets.sender.id || id in accepted) return
        if (result == InboxWrite.Accepted) {
            accepted.add(id)
            failures.remove(id)
        } else {
            // Prefer a specific authentication problem over a generic rejection elsewhere.
            failures[id] = minOf(failures[id] ?: result, result)
        }
    }

    /** At most one connection per distinct server, including shared inboxes. */
    fun remaining(): Map<String, List<Event>> = buildMap<String, MutableList<Event>> {
        if (!recipientAccepted) for (url in recipientInbox) getOrPut(url) { mutableListOf() }.add(packets.recipient)
        if (!senderAccepted) for (url in senderInbox) getOrPut(url) { mutableListOf() }.add(packets.sender)
    }
}

internal class ThreadReplyRelays @Inject constructor(
    private val routes: NetworkRouteOwner,
    private val pool: RelayPool,
    private val processor: EventProcessor,
    private val store: MemoryEventStore,
    private val preferences: RelayPreferencesStore,
) {
    /** Null means the lookup was inconclusive. Only a completed search can report no usable inbox. */
    internal suspend fun discover(author: String, active: () -> Boolean): List<String>? =
        listed(author, active)?.inboxTargets(pool.getBlockedUrls())

    internal suspend fun listed(author: String, active: () -> Boolean): List<String>? {
        val blocked = pool.getBlockedUrls()
        fun sources(urls: List<String>) = urls.mapNotNull(::normalizeRelayUrl).distinct()
            .filterNot(blocked::contains)
        val indexers = sources(preferences.indexerRelayUrlsSnapshot())
        val base = (indexers.take(2) + sources(store.writeRelaysFor(author)).take(2)).distinct()
        if (base.isEmpty() || !active()) return null
        // A signed self list may only be present on a later configured indexer. Keep the
        // recipient scope and socket budget unchanged, even if an extra connection drops.
        val reuseOnly = if (author == store.ownPubkey && indexers.size > 2) {
            val ready = pool.healthyReadRelayUrls()
            indexers.asSequence().drop(2).filter { it !in base && it in ready }.take(3).toSet()
        } else emptySet()
        val targets = if (reuseOnly.isEmpty()) base else base + reuseOnly
        val id = INBOX_SUB_PREFIX + UUID.randomUUID()
        val request = threadRequest(id, NostrFilter(kinds = listOf(10050), authors = listOf(author), limit = 1))
        val list = InboxList(author)
        val tap = RelayMessageTap { message ->
            if (message is RelayTapMessage.VerifiedEvent && message.subscriptionId == id &&
                message.event.relayUrl in targets
            ) list.accept(message.event)
        }
        processor.registerTap(tap)
        return try {
            val outcomes = pool.fetchOneShotOutcomes(id, targets, request, 5_000,
                includeActiveFeedRelay = true, reuseOnly = reuseOnly)
            if (!active()) return null
            list.listed().takeIf { addresses ->
                addresses.isNotEmpty() || targets.all { outcomes[it] == OneShotOutcome.EOSE }
            }
        } finally {
            processor.unregisterTap(tap)
        }
    }

    private suspend fun <T> open(
        owner: String,
        url: String,
        active: () -> Boolean,
        listening: Boolean = false,
        action: suspend (RelayConnection, () -> Boolean) -> T,
    ): T? {
        val job = currentCoroutineContext().job
        val allowed = { job.isActive && active() && url !in pool.getBlockedUrls() }
        if (normalizeRelayUrl(url) != url || isOnionRelay(url) || !allowed()) return null
        val connection = routes.inboxConnection(owner, url, allowed) ?: return null
        return pool.withInboxConnection(connection, allowed, if (listening) url else null) { action(connection, allowed) }
    }

    internal suspend fun deliver(copies: PendingCopies, active: () -> Boolean, auth: InboxWriteAuth?) {
        val owner = copies.owner
        copies.beginAttempt()
        withTimeoutOrNull(10_000) {
            channelFlow {
                for ((url, wraps) in copies.remaining()) launch {
                    open(owner, url, active) { connection, allowed ->
                        connection.deliverWraps(url, wraps, allowed, auth) { id, result -> trySend(id to result) }
                    }
                }
            }.firstOrNull { (id, result) ->
                copies.acknowledge(id, result)
                copies.complete
            }
        }
    }

    /** One foreground subscription per own inbox, with one shared decryption budget. */
    internal fun listen(
        signer: ReplySigner, listed: List<String>, skipped: SkippedWraps, active: () -> Boolean,
    ) = channelFlow<InboxUpdate> {
        val budget = InboxBudget(if (signer.amber) 16 else 48, skipped = skipped) { send(InboxUpdate.Reply(it)) }
        for (url in listed.inboxTargets(pool.getBlockedUrls())) launch {
            open(signer.pubKey, url, active, listening = true) { connection, allowed ->
                connection.readWraps(processor, signer, null, budget, url, onLive = { partial ->
                    send(InboxUpdate.Listening(url, partial))
                }, active = allowed)
            }
            send(InboxUpdate.Stopped(url))
        }
    }.buffer(0).flowOn(Dispatchers.IO)

    internal suspend fun read(
        signer: ReplySigner,
        thread: InboxThread,
        active: () -> Boolean,
    ): InboxPage? {
        val urls = discover(signer.pubKey, active)
        if (urls.isNullOrEmpty() || !active()) return null
        val budget = InboxBudget(if (signer.amber) 16 else 48)
        var completed = 0
        withTimeoutOrNull(15_000) {
            for (url in urls) {
                currentCoroutineContext().ensureActive()
                if (!active() || budget.exhausted) break
                val eose = withTimeoutOrNull(7_500) {
                    open(signer.pubKey, url, active) { connection, allowed ->
                        connection.readWraps(processor, signer, thread, budget, url, active = allowed)
                    }
                }
                if (eose == true) completed++
            }
        }
        return if (active()) InboxPage(budget.replies(), completed == urls.size) else null
    }
}
