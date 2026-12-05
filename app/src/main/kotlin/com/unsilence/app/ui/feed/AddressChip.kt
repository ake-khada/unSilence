package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.model.Segment
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.TextSecondary
import kotlinx.coroutines.delay

private enum class AddressResolutionState { IDLE, RESOLVING, FAILED }

/** Stop pending navigation after nine seconds, independently of background recovery. */
private const val ADDRESS_RESOLUTION_TIMEOUT_MS = 9_000L
private const val ADDRESS_FAILURE_VISIBLE_MS = 1_800L

/**
 * Tappable fallback card for an addressable event (naddr: kind + pubkey + d-tag).
 *
 * Resolves the author profile eagerly as before, but resolves the event itself
 * only after an explicit tap. Rendered for [Segment.QuoteAddress] entries.
 */
@Composable
internal fun AddressChip(
    segment: Segment.QuoteAddress,
    host: EventCardHost,
    modifier: Modifier,
) {
    val lookupProfile: suspend (String) -> UserEntity? = { pubkey -> host.lookupProfile(pubkey) }
    val target = remember(segment.kind, segment.author, segment.dTag, segment.hints) {
        EventReferenceTarget(
            eventId = null,
            address = EventAddressReference(segment.kind, segment.author, segment.dTag),
            authorPubkey = segment.author,
            relayHints = segment.hints,
        )
    }
    var resolutionState by remember(target.lookupKey) {
        mutableStateOf(AddressResolutionState.IDLE)
    }
    var requestRevision by remember(target.lookupKey) { mutableIntStateOf(0) }
    var resolvedId by remember(target.lookupKey) { mutableStateOf<String?>(null) }
    LaunchedEffect(target, requestRevision, host.relayHints, host.services.observeReference) {
        if (requestRevision == 0) return@LaunchedEffect
        host.observeReference(target).collect { resolution ->
            resolvedId = resolution.event?.id
            if (resolution.event != null) {
                // Late recovery makes the next explicit tap ready; it must not
                // navigate after the pending UI has timed out or been dismissed.
                val open = resolutionState == AddressResolutionState.RESOLVING
                resolutionState = AddressResolutionState.IDLE
                if (open) host.actions.onNoteClick(resolution.event.id)
            } else if (!resolution.loading && resolutionState == AddressResolutionState.RESOLVING) {
                resolutionState = AddressResolutionState.FAILED
            }
        }
    }
    LaunchedEffect(resolutionState) {
        if (resolutionState == AddressResolutionState.RESOLVING) {
            delay(ADDRESS_RESOLUTION_TIMEOUT_MS)
            resolutionState = AddressResolutionState.FAILED
        }
        if (resolutionState == AddressResolutionState.FAILED) {
            delay(ADDRESS_FAILURE_VISIBLE_MS)
            if (resolutionState == AddressResolutionState.FAILED) {
                resolutionState = AddressResolutionState.IDLE
            }
        }
    }

    val lookedUpAuthor by produceState<UserEntity?>(null, segment.author) {
        value = lookupProfile(segment.author)
    }
    val liveAuthor = collectProfileAsState(segment.author, host.surface.profileFlow)
    val author = liveAuthor ?: lookedUpAuthor

    val kindLabel = when (segment.kind) {
        30023 -> "Article"
        30024 -> "Draft"
        30078 -> "App Data"
        30311 -> "Live Event"
        else  -> "Event (kind ${segment.kind})"
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .clickable {
                if (resolutionState == AddressResolutionState.RESOLVING) return@clickable
                resolvedId?.let {
                    host.actions.onNoteClick(it)
                    return@clickable
                }
                resolutionState = AddressResolutionState.RESOLVING
                requestRevision++
            }
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AvatarImage(
                    pubkey   = segment.author,
                    picture  = author?.picture,
                    modifier = Modifier.size(24.dp),
                    sizeDp   = 24.dp,
                    lookupProfile = lookupProfile,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text     = author?.displayName?.takeIf { it.isNotBlank() }
                        ?: author?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
                        ?: "${segment.author.take(6)}…${segment.author.takeLast(4)}",
                    color    = Color.White.copy(alpha = 0.7f),
                    fontWeight = FontWeight.SemiBold,
                    style = AppTextStyles.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text       = kindLabel,
                    color      = Brand,
                    style = AppTextStyles.footnote,
                    fontWeight = FontWeight.Medium,
                )
                if (resolutionState == AddressResolutionState.RESOLVING) {
                    Spacer(Modifier.width(Spacing.small))
                    CircularProgressIndicator(
                        color = Brand,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
            if (segment.dTag.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text       = segment.dTag.replace("-", " "),
                    color      = Color.White.copy(alpha = 0.7f),
                    style = AppTextStyles.body,
                    lineHeight = 18.appSp,
                    maxLines   = 2,
                    overflow   = TextOverflow.Ellipsis,
                )
            }
            when (resolutionState) {
                AddressResolutionState.RESOLVING -> {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Loading…",
                        color = TextSecondary,
                        style = AppTextStyles.footnote,
                    )
                }
                AddressResolutionState.FAILED -> {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Couldn't load",
                        color = TextSecondary,
                        style = AppTextStyles.footnote,
                        fontWeight = FontWeight.Medium,
                    )
                }
                AddressResolutionState.IDLE -> Unit
            }
        }
    }
}
