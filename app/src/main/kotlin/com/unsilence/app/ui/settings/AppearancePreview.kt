package com.unsilence.app.ui.settings

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import com.unsilence.app.data.memory.EventEntity
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.model.Segment
import com.unsilence.app.ui.common.LocalMinuteClock
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.common.NoOpNip05VerificationController
import com.unsilence.app.ui.feed.EventCard
import com.unsilence.app.ui.feed.EventCardServices
import com.unsilence.app.ui.feed.ReferenceState
import com.unsilence.app.ui.feed.previewEventCardHost
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.EventEngagementSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/** Only these two local notes are available to the preview's card and quote resolvers. */
private object PreviewConversation {
    val mira = UserEntity("a".repeat(64), displayName = "Mira", nip05 = "mira@example.org")
    val alex = UserEntity("b".repeat(64), displayName = "Alex", nip05 = "alex@example.org")
    val quote = EventEntity("c".repeat(64), alex.pubkey, 1, "Meet you by the old pier.", 60L, "[]")
    val row = FeedRow(
        id = "d".repeat(64), pubkey = mira.pubkey, kind = 1, content = "The last ferry leaves just after sunset.",
        createdAt = 120L, tags = "[]", relayUrl = "", replyToId = null, rootId = null,
        hasContentWarning = false, contentWarningReason = null, zapTotalSats = 0, authorName = null,
        authorDisplayName = mira.displayName, authorNip05 = mira.nip05, authorPicture = null,
        reactionCount = 0, replyCount = 0, repostCount = 0, zapCount = 0,
    )
    val clock = mutableLongStateOf(240_000L)
    val model = row.toEventModel().let { it.copy(segments = it.segments + Segment.QuoteEvent(quote.id, emptyList())) }

    val host = previewEventCardHost(EventCardServices(
        react = { _, _, _, _ -> }, repost = { _, _, _ -> }, zap = { _, _, _, _ -> },
        saveNwcUri = {}, isNwcConfigured = { false },
        lookupProfile = { key, _ ->
            when (key) {
                mira.pubkey -> mira
                alex.pubkey -> alex
                else -> null
            }
        },
        lookupEvent = { quote.takeIf { note -> note.id == it.eventId } },
        observeReference = { flowOf(ReferenceState(quote.takeIf { note -> note.id == it.eventId }, loading = false)) },
        lookupModel = { null }, fetchOgMetadata = { null }, hasCachedOgMetadata = { false },
        articleRowFlow = { flowOf(null) }, ensureArticle = { _, _, _, _ -> }, hydrateEngagement = {},
        engagementRetryRevision = MutableStateFlow(0L), imageDimensionCache = null, thumbnailCache = null,
    ))
}

@Composable
internal fun AppearancePreview(modifier: Modifier = Modifier) {
    val preview = PreviewConversation
    Box(modifier.clearAndSetSemantics {
        contentDescription = "Mira, example.org. ${preview.row.content} Alex, example.org. ${preview.quote.content}"
    }.focusProperties { onEnter = { cancelFocusChange() } }.focusGroup()) {
        CompositionLocalProvider(
            LocalNip05VerificationController provides NoOpNip05VerificationController,
            LocalMinuteClock provides preview.clock,
        ) {
            EventCard(preview.model, preview.row, CardRole.Feed, EventEngagementSnapshot(), preview.host)
        }
        // Hit-test this sibling in front of the sample. The parent still receives vertical scroll gestures.
        Box(Modifier.matchParentSize().pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } })
    }
}
