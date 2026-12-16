package com.unsilence.app.ui.thread

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.shared.FeedDivider
import com.unsilence.app.ui.shared.SensitiveContentVisibility
import com.unsilence.app.ui.shared.sensitiveContentVisibility
import com.unsilence.app.ui.theme.BrandDeep

/** Merge by time for display only. All public preview/viewport work still indexes
 * the original list. The additional index costs one integer per private row. */
internal class ReplyTimeline<T>(
    val publicRows: List<T>,
    val locked: List<InboxRow>,
    timestamp: (T) -> Long,
) {
    val positions = IntArray(locked.size)
    val empty get() = publicRows.isEmpty() && locked.isEmpty()

    init {
        var next = 0
        locked.forEachIndexed { index, reply ->
            while (next < publicRows.size && timestamp(publicRows[next]) >= reply.note.createdAt) next++
            positions[index] = next + index
        }
    }

    /** At a private slot, start after it and finish before it. All-private windows are empty. */
    fun publicIndex(index: Int, end: Boolean = false): Int {
        if (positions.isEmpty() || index < 0) return index
        val slot = positions.binarySearch(index)
        return if (slot < 0) index + slot + 1 else index - slot - if (end) 1 else 0
    }

    /** Use the anonymous list slot only. Never save a private event id or its contents. */
    fun scrollKeys(publicKey: (T) -> String): List<String> = object : AbstractList<String>() {
        override val size get() = publicRows.size + locked.size
        override fun get(index: Int): String {
            val slot = positions.binarySearch(index)
            return if (slot >= 0) "slot:${locked[slot].slot}" else publicKey(publicRows[index + slot + 1])
        }
    }

    fun publicAt(index: Int): T? {
        val slot = positions.binarySearch(index)
        return if (slot >= 0) null else publicRows.getOrNull(index + slot + 1)
    }
}

internal fun <T> LazyListScope.withPrivateReplies(
    timeline: ReplyTimeline<T>,
    sensitiveMode: SensitiveContentMode,
    scoreMode: FeedWotDisplayMode,
    onNoteClick: (String) -> Unit,
    notification: Boolean = false,
    onProfileClick: ((String) -> Unit)? = null,
    publicItems: LazyListScope.(List<T>) -> Unit,
) {
    if (timeline.locked.isEmpty()) return publicItems(timeline.publicRows)
    var start = 0
    timeline.locked.forEachIndexed { index, reply ->
        val end = timeline.positions[index] - index
        if (end > start) publicItems(timeline.publicRows.subList(start, end))
        item(key = reply.slot, contentType = "private-reply") {
            PrivateTimelineCard(reply, sensitiveMode, scoreMode, onNoteClick, notification, onProfileClick)
        }
        start = end
    }
    if (start < timeline.publicRows.size) publicItems(timeline.publicRows.subList(start, timeline.publicRows.size))
}

@Composable
private fun PrivateTimelineCard(
    entry: InboxRow,
    sensitiveMode: SensitiveContentMode,
    scoreMode: FeedWotDisplayMode,
    onNoteClick: (String) -> Unit,
    notification: Boolean,
    onProfileClick: ((String) -> Unit)?,
) {
    val inbox = LocalPrivateInbox.current ?: return
    val page = inbox.page ?: return
    if (entry !in page.rows) return
    val notice = LocalShowSnackbar.current
    val reply = LocalReplyToPrivate.current
    val row = entry.note
    var viewed by remember(entry, sensitiveMode) { mutableStateOf(false) }
    Column {
        when (sensitiveContentVisibility(sensitiveMode, row.hasContentWarning, viewed)) {
            SensitiveContentVisibility.HIDDEN -> return@Column
            SensitiveContentVisibility.REVEALABLE -> TextButton(onClick = { viewed = true }) {
                Text("Sensitive content · Show text", color = BrandDeep)
            }
            SensitiveContentVisibility.VISIBLE -> PrivateNoteCard(
                row, page.scores[row.pubkey], scoreMode, inbox::profile, notification, onProfileClick,
            ) {
                val root = inbox.knownRoot(row)
                when {
                    root != null -> onNoteClick(root)
                    notification && reply != null -> reply(row)
                    else -> notice("The public thread isn’t available on this device yet.")
                }
            }
        }
        FeedDivider()
    }
}
