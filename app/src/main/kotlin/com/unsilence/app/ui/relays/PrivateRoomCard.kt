package com.unsilence.app.ui.relays

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.FeedWotDisplayMode
import com.unsilence.app.ui.feed.EventCard
import com.unsilence.app.ui.feed.EventCardActions
import com.unsilence.app.ui.feed.EventCardHost
import com.unsilence.app.ui.feed.EventCardServices
import com.unsilence.app.ui.feed.EventCardSurface
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.EventEngagementSnapshot
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.theme.AppType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Deliberately never receives the public feed's services, windows or author resolvers. */
internal fun privateRoomHost(
    sensitive: SensitiveContentMode,
    onReply: (String, Boolean) -> Unit,
    onAction: (String, Boolean) -> Unit,
    onAuthor: (String) -> Unit,
) = EventCardHost(
    actions = EventCardActions(
        onNoteClick = { onReply(it, false) },
        onComment = { row, _ -> onReply(row.id, false) },
        onQuote = { onReply(it, true) },
        onAuthorClick = onAuthor,
        onHashtagClick = {}, onArticleClick = {}, onReactLongPress = null, onLongPress = null,
    ),
    services = EventCardServices(
        react = { id, _, _, _ -> onAction(id, false) },
        repost = { id, _, _ -> onAction(id, true) },
        zap = { _, _, _, _ -> }, isNwcConfigured = { false }, saveNwcUri = {},
        lookupProfile = { _, _ -> null }, lookupEvent = { null }, lookupModel = { null },
        observeReference = { emptyFlow() }, articleRowFlow = { emptyFlow() },
        fetchOgMetadata = { null }, hasCachedOgMetadata = { false },
        ensureArticle = { _, _, _, _ -> }, hydrateEngagement = {},
        engagementRetryRevision = MutableStateFlow(0L), imageDimensionCache = null, thumbnailCache = null,
    ),
    surface = EventCardSurface(
        privateRoom = true,
        sensitiveMode = sensitive,
        profileFlow = null, statsFlow = null, zapDetailsForEvent = null, repostPubkeysForEvent = null,
        reactionsForEvent = null, pinnedEmojis = emptyList(), videoScope = null, pollActions = null,
        wotLookup = null, feedWotDisplayMode = FeedWotDisplayMode.OFF, onWotSubjectsVisible = {},
    ),
)

@Composable
internal fun PrivateRoomCard(
    card: RoomNote,
    host: EventCardHost,
    online: Boolean,
    update: RoomSend? = null,
    photos: RoomPhotos? = null,
    onLoad: (RoomMedia) -> Unit,
) {
    val photo = card.avatar
    EventCard(
        card.model, card.row, CardRole.Feed,
        EventEngagementSnapshot(hasReacted = card.reacted, hasReposted = card.boosted,
            reactionPending = update?.boost == false, repostPending = update?.boost == true),
        host,
        avatar = if (photo != null && photos != null) {
            { modifier -> RoomAvatar(card.row.pubkey, photo, photos, modifier) }
        } else null,
    ) {
        for (item in card.media) {
            TextButton(onClick = { onLoad(item) }, enabled = online,
                modifier = Modifier.padding(horizontal = AppType.card.side)) {
                val label = if (item.video) "Play video" else "Load image"
                Text("$label from ${item.url.host}", style = AppTextStyles.bodySmall)
            }
        }
    }
}
