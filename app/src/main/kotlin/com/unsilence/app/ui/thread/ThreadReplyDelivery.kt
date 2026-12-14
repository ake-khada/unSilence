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

    internal fun local(account: String) = owner == account && init.isCurrent(session, account) &&
        keys.getPublicKeyHex() == account && !keys.isAmberMode

    internal fun audience(parentId: String): ReplyAudience? =
        store.getNostrEvent(parentId)?.let(::privateReplyAudience)?.takeIf { it.recipient != owner }

    internal fun recipientProfile(recipient: String) = store.getUserEntity(recipient)

    internal fun thread(note: String): InboxThread? {
        val parent = store.getNostrEvent(note) ?: return null
        val root = privateReplyAudience(parent)?.root ?: return null
        return InboxThread(root, store.getNostrEvent(root)?.createdAt ?: 0L)
    }

    internal suspend fun prepare(account: String, target: ReplyAudience): ReplyPlan? = withContext(Dispatchers.IO) {
        val active = { local(account) && audience(target.parent) == target }
        if (!active()) return@withContext null
        val recipient = async { inbox.discover(target.recipient, active) }
        val me = inbox.discover(account, active)
        ReplyPlan(target, recipient.await(), me).takeIf { active() }
    }

    internal suspend fun seal(account: String, plan: ReplyPlan, body: String): PendingCopies? =
        withContext(Dispatchers.Default) {
            if (plan.problem != null || !local(account) || audience(plan.audience.parent) != plan.audience) {
                return@withContext null
            }
            val signer = signing.getSignerSync()?.takeIf { it.pubKey == account } ?: return@withContext null
            val packets = sealThreadReply(signer, plan.audience, body, System.currentTimeMillis() / 1000)
            PendingCopies(account, packets, plan.recipientInbox, plan.senderInbox).takeIf { local(account) }
        }

    internal suspend fun send(copies: PendingCopies, selected: Set<String>): Boolean = withContext(Dispatchers.IO) {
        val sending = currentCoroutineContext().job
        sendConfirmedReply(copies, { sending.isActive && local(copies.owner) }) { pending, active ->
            val auth = if (selected.isEmpty()) null else InboxWriteAuth(pending, selected, signing.getSignerSync())
            inbox.deliver(pending, active, auth)
        }
    }

    internal suspend fun read(account: String, thread: InboxThread): InboxPage? = withContext(Dispatchers.IO) {
        if (!local(account)) return@withContext null
        val signer = signing.getSignerSync()?.takeIf { it.pubKey == account } ?: return@withContext null
        inbox.read(signer, thread) { local(account) }?.takeIf { local(account) }
    }
}
