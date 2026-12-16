package com.unsilence.app.ui.thread

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.relay.AmberReplyUnavailable
import com.unsilence.app.data.relay.PendingCopies
import com.unsilence.app.data.relay.ReplyAudience
import com.unsilence.app.data.memory.*
import com.unsilence.app.data.relay.InboxPage
import com.unsilence.app.data.relay.InboxThread
import com.unsilence.app.data.relay.InboxWrite
import com.unsilence.app.data.relay.ThreadRumor
import com.unsilence.app.data.relay.parseContentWarning
import com.unsilence.app.data.relay.parseNip10Threading
import com.unsilence.app.ui.shared.markLikelyCoordinatedSpam
import com.unsilence.app.ui.shared.replyAuthorScores
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val AMBER_REQUIRED = "Check Amber permissions in Settings → Keys → Re-authorize, then try again."
internal const val REPLY_UNAVAILABLE = "Private reply unavailable."

internal fun PendingCopies.unconfirmedMessage(): String {
    val reason = when (failure) {
        InboxWrite.AmberUnavailable -> AMBER_REQUIRED
        InboxWrite.AuthRequired -> "An inbox relay refused a copy. It requires authentication."
        InboxWrite.AuthFailed -> "Couldn’t authenticate with a selected inbox relay."
        InboxWrite.Restricted -> "An inbox relay denied permission to post."
        InboxWrite.Rejected -> "An inbox relay rejected a copy."
        else -> null
    }
    return when {
        recipientAccepted -> "Recipient’s copy accepted. " + (reason ?: "Your copy is unconfirmed.")
        senderAccepted -> "Your copy was accepted. " + (reason ?: "Recipient’s copy unconfirmed.")
        else -> reason ?: "Delivery unconfirmed. The copies may have arrived."
    }
}

/** The editor owns the only draft and retry packets. Neither enters saved state. */
@HiltViewModel
internal class PrivateReplyViewModel @Inject constructor(
    val delivery: ThreadReplyDelivery,
) : ViewModel() {
    var text by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var plan by mutableStateOf<ReplyPlan?>(null)
        private set
    var sent by mutableStateOf(false)
        private set
    var copies by mutableStateOf<PendingCopies?>(null)
        private set

    fun prepare(target: ReplyAudience) {
        val owner = delivery.owner ?: return
        if (busy || plan != null || text.isBlank()) return
        perform {
            val result = delivery.prepare(owner, target)
            if (result == null) error = REPLY_UNAVAILABLE
            else if (result.problem != null) error = result.problem
            else plan = result
        }
    }

    fun edit() {
        if (busy || copies != null) return
        plan = null
        error = null
    }

    fun confirm(selected: Set<String>) {
        val ready = plan ?: return
        val owner = delivery.owner ?: return
        if (busy || sent) return
        perform {
            val pending = copies ?: delivery.seal(owner, ready, text)
            if (pending == null) {
                error = "Couldn’t encrypt private reply."
                return@perform
            }
            copies = pending
            if (delivery.send(pending, selected)) sent = true
            else error = pending.unconfirmedMessage()
        }
    }

    private fun perform(action: suspend () -> Unit) {
        busy = true
        error = null
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: AmberReplyUnavailable) {
                error = if (copies == null) AMBER_REQUIRED else copies!!.unconfirmedMessage() + " " + AMBER_REQUIRED
            } catch (_: Exception) {
                error = copies?.unconfirmedMessage() ?: REPLY_UNAVAILABLE
            } finally {
                busy = false
            }
        }
    }

    override fun onCleared() {
        text = ""
        copies = null
        plan = null
        super.onCleared()
    }
}

/** A thread read is entirely transient. No state survives Hide, leaving the thread or a pause. */
internal class PrivateReplyReader(private val scope: CoroutineScope) {
    var thread by mutableStateOf<InboxThread?>(null)
        private set
    var replies by mutableStateOf<PrivateReplies?>(null)
        private set
    var amberUnavailable by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    private var request: Job? = null

    fun load(target: InboxThread, read: suspend () -> PrivateReplies?) {
        hide()
        thread = target
        loading = true
        request = scope.launch {
            val result = try {
                read()
            } catch (_: AmberReplyUnavailable) {
                if (isActive && thread == target) amberUnavailable = true
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (isActive && thread == target) {
                replies = result
                loading = false
            }
        }
    }

    fun hide() {
        request?.cancel()
        request = null
        amberUnavailable = false
        replies = null
        thread = null
        loading = false
    }
}

/** A temporary projection for the private slots only. No public card, cache, hydration or saved state. */
internal class PrivateReplies(
    val children: Map<String, List<DepthRow>>,
    val scores: Map<String, WotLookup>,
    val complete: Boolean,
    val followed: Set<String>,
)

internal fun InboxPage.forThread(
    root: String,
    publicRows: List<DepthRow>,
    owner: String,
    mutes: MuteList?,
    follows: Set<String>,
    lookup: (String) -> WotLookup,
): PrivateReplies {
    val rows = replies.map { it.forModeration() }
    val muted = rows.filter { isMuted(it, mutes) }.mapTo(mutableSetOf()) { it.id }
    return projectPrivateThread(root, publicRows, rows, owner, muted, follows, complete, lookup = lookup)
}

internal fun projectPrivateThread(
    root: String,
    publicRows: List<DepthRow>,
    rows: List<FeedRow>,
    owner: String,
    muted: Set<String>,
    follows: Set<String>,
    complete: Boolean,
    lookup: (String) -> WotLookup,
): PrivateReplies {
    val ordered = flattenThreadReplies(root, rows, coordinateScoped = false, mutedIds = muted)
    val scores = replyAuthorScores(ordered, lookup = lookup)
    val followed = scores.keys.filterTo(mutableSetOf()) { it in follows }
    val moderated = markLikelyCoordinatedSpam(ordered) { it == owner || it in followed || scores[it] is WotLookup.Scored }
    // The existing flattener places missing parents at the root and walks private descendants together.
    // Reattach each such branch to its public parent if that parent is present.
    val parents = publicRows.mapTo(mutableSetOf()) { it.row.id }
    var branch = root
    val slots = moderated.groupBy {
        if (it.depth == 1) branch = it.row.replyToId?.takeIf(parents::contains) ?: root
        branch
    }
    return PrivateReplies(slots, scores, complete, followed)
}

internal fun ThreadRumor.forModeration(): FeedRow {
    val (parent, root) = parseNip10Threading(tags)
    val (warning, reason) = parseContentWarning(tags)
    return FeedRow(
        id = id, pubkey = pubkey, kind = kind, content = content, createdAt = createdAt,
        tags = tagsToJson(tags), relayUrl = "", replyToId = parent, rootId = root,
        hasContentWarning = warning, contentWarningReason = reason,
        authorName = null, authorDisplayName = null, authorPicture = null, authorNip05 = null,
        reactionCount = 0, replyCount = 0, repostCount = 0, zapCount = 0, zapTotalSats = 0L,
    )
}
