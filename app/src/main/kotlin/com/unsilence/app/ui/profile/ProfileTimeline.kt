package com.unsilence.app.ui.profile

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.feed.NoteActionsViewModel
import com.unsilence.app.ui.shared.DisplayWindowReporter
import com.unsilence.app.ui.shared.ResumedEffect
import com.unsilence.app.ui.thread.LocalPrivateInbox
import com.unsilence.app.ui.thread.ReplyTimeline
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.sample

@Composable
internal fun rememberProfileTimeline(posts: List<FeedRow>, author: String?, tab: ProfileTab): ReplyTimeline<FeedRow> {
    val page = if (tab == ProfileTab.REPLIES) LocalPrivateInbox.current?.page else null
    val locked = remember(page, author) { page?.forAuthor(author).orEmpty() }
    if (locked.isNotEmpty()) SecureWindow()
    return remember(posts, locked) { ReplyTimeline(posts, locked) { it.createdAt } }
}

@OptIn(FlowPreview::class)
@Composable
internal fun ObserveProfileViewport(
    timeline: ReplyTimeline<FeedRow>,
    listState: LazyListState,
    reporter: DisplayWindowReporter,
    actionsViewModel: NoteActionsViewModel,
    onViewportChanged: (Int, Int, Boolean) -> Unit,
) {
    val posts = timeline.publicRows
    val cardWidthPx = LocalWindowInfo.current.containerSize.width
    val engagementRetryRevision by actionsViewModel.engagementRetryRevision.collectAsStateWithLifecycle()
    // Keep private slots out of the public viewport, warmers and engagement requests.
    val eventOffset = 3
    ResumedEffect(timeline) {
        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            Triple(first, last, listState.isScrollInProgress)
        }.sample(100).collect { (first, last, isScrolling) ->
            onViewportChanged(
                timeline.publicIndex(first - eventOffset) + eventOffset,
                timeline.publicIndex(last - eventOffset, end = true) + eventOffset,
                isScrolling,
            )
        }
    }

    ResumedEffect(timeline, cardWidthPx, engagementRetryRevision) {
        if (posts.isEmpty()) reporter.clear()
        fun warmVisibleRange(first: Int, last: Int) {
            val dataFirst = timeline.publicIndex(first - eventOffset).coerceAtLeast(0)
            val dataLast = timeline.publicIndex(last - eventOffset, end = true).coerceAtMost(posts.lastIndex)
            if (dataFirst <= dataLast) {
                actionsViewModel.warmCardWindow(
                    displayWindowReporter = reporter,
                    visibleIds = listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet(),
                    rows = posts,
                    first = dataFirst,
                    last = dataLast,
                    cardWidthPx = cardWidthPx,
                    hydrateEngagement = true,
                )
            } else {
                reporter.clear()
            }
        }

        if (posts.isNotEmpty() && cardWidthPx > 0) {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: eventOffset
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: (eventOffset + 8)
            warmVisibleRange(first, last)
        }

        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            first to last
        }.sample(100).collect { (first, last) ->
            warmVisibleRange(first, last)
        }
    }
}
