package com.unsilence.app.ui.thread

import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.auth.SigningManager
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.relay.*
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

internal class ReplyPlan(
    val audience: ReplyAudience,
    recipientInbox: List<String>?,
    senderInbox: List<String>?,
) {
    val problem: String? = when {
        recipientInbox == null -> "Couldn’t check this person’s private inbox. Try again."
        recipientInbox.isEmpty() -> "Couldn’t find this person’s private inbox."
        senderInbox == null -> "Couldn’t check your private inbox. Try again."
        senderInbox.isEmpty() -> "Couldn’t find your private inbox."
        else -> null
    }
    val recipientInbox = recipientInbox.orEmpty()
    val senderInbox = senderInbox.orEmpty()
}

internal suspend fun sendConfirmedReply(
    copies: PendingCopies,
    active: () -> Boolean,
    deliver: suspend (PendingCopies, () -> Boolean) -> Unit,
): Boolean {
    if (!active()) return false
    if (!copies.complete) deliver(copies, active)
    return copies.complete && active()
}

class ThreadReplyDelivery @Inject internal constructor(
    private val keys: KeyManager,
    private val signing: SigningManager,
    private val store: MemoryEventStore,
    private val inbox: ThreadReplyRelays,
    private val init: InitGate,
) {
    private val session = init.currentSession
    internal val owner = keys.getPublicKeyHex()

    private val amberSigner = keys.amberSigner
    internal val amber = amberSigner != null
    internal fun active(account: String) = owner == account && init.isCurrent(session, account) &&
        keys.getPublicKeyHex() == account && keys.amberSigner == amberSigner

    internal fun audience(parentId: String): ReplyAudience? =
        store.getNostrEvent(parentId)?.let(::privateReplyAudience)?.takeIf { it.recipient != owner }

    internal fun recipientProfile(recipient: String) = store.getUserEntity(recipient)

    internal fun knownRoot(id: String) = store.getNostrEvent(id)?.let(::privateReplyAudience)?.root == id

    // Each editor owns its delivery instance. Pin the verified private parent for its lifetime.
    // A private ID must never go through the public parent lookup, even on Retry.
    private var incoming: ReplyAudience? = null

    internal fun incoming(inbox: PrivateInbox): ReplyAudience? {
        val account = owner ?: return null
        if (incoming == null && active(account)) incoming = inbox.takeReply(account)
        return incoming
    }

    private fun matches(target: ReplyAudience) = incoming?.let { it === target } ?: (audience(target.parent) == target)

    internal suspend fun prepare(account: String, target: ReplyAudience): ReplyPlan? = withContext(Dispatchers.IO) {
        val active = { this@ThreadReplyDelivery.active(account) && matches(target) }
        if (!active()) return@withContext null
        val recipient = async { inbox.discover(target.recipient, active) }
        val me = inbox.discover(account, active)
        ReplyPlan(target, recipient.await(), me).takeIf { active() }
    }

    internal suspend fun seal(account: String, plan: ReplyPlan, body: String): PendingCopies? =
        withContext(Dispatchers.Default) {
            if (plan.problem != null || !active(account) || !matches(plan.audience)) {
                return@withContext null
            }
            val signer = signing.replySigner(account, amberSigner) { active(account) } ?: return@withContext null
            val packets = sealThreadReply(signer, plan.audience, body, System.currentTimeMillis() / 1000)
            PendingCopies(account, packets, plan.recipientInbox, plan.senderInbox).takeIf { active(account) }
        }

    internal suspend fun send(copies: PendingCopies, selected: Set<String>): Boolean = withContext(Dispatchers.IO) {
        val sending = currentCoroutineContext().job
        sendConfirmedReply(copies, { sending.isActive && active(copies.owner) }) { pending, active ->
            val auth = if (selected.isEmpty()) null else InboxWriteAuth(pending, selected, signing.replySigner(copies.owner, amberSigner, active))
            inbox.deliver(pending, active, auth)
        }
    }

    internal suspend fun listed(account: String): List<String>? = withContext(Dispatchers.IO) {
        inbox.listed(account) { active(account) }?.takeIf { active(account) }
    }

    internal fun listen(account: String, listed: List<String>, skipped: SkippedWraps): Flow<InboxUpdate>? {
        val signer = signing.replySigner(account, amberSigner) { active(account) } ?: return null
        return inbox.listen(signer, listed, skipped) { active(account) }
    }
}
