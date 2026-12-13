package com.unsilence.app.ui.relays

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.RoomAccess
import com.unsilence.app.ui.compose.NewNoteButton
import com.unsilence.app.ui.navigation.FeedSourcePill
import com.unsilence.app.ui.navigation.HeaderFrame
import com.unsilence.app.ui.common.AvatarLazyColumn
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.LogoMark
import com.unsilence.app.ui.theme.*

internal fun roomLabel(url: String): String {
    val address = PrivateRelayAddress.parse(url) ?: return "Private room"
    return when {
        address.route == NetworkRoute.Tor -> "Onion"
        !address.needsVpn -> "Local"
        else -> address.uri.host
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PrivateRoomScreen(
    url: String,
    sourceExpanded: Boolean,
    onSourceClick: () -> Unit,
    motionEnabled: Boolean,
    viewModel: PrivateRoomViewModel = hiltViewModel(key = "private-room-${LocalAppSessionKey.current}"),
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val notice = LocalShowSnackbar.current
    val status by viewModel.status.collectAsStateWithLifecycle()
    val access by viewModel.access.collectAsStateWithLifecycle()
    val cards by viewModel.cards.collectAsStateWithLifecycle()
    val sensitive by viewModel.sensitiveMode.collectAsStateWithLifecycle()
    val currentCards by rememberUpdatedState(cards)
    var reconnect by remember { mutableIntStateOf(0) }
    var author by remember { mutableStateOf<String?>(null) }
    var showAddress by remember(url) { mutableStateOf(false) }
    val photos = remember(viewModel, url) { RoomPhotos() }
    var selected by remember { mutableStateOf<RoomMedia?>(null) }
    val scroll = rememberLazyListState()
    val label = remember(url) { roomLabel(url) }
    val pending = viewModel.pending
    LaunchedEffect(lifecycle, url, reconnect) {
        viewModel.followLifecycle(url, lifecycle.currentStateFlow)
    }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { selected = null; author = null } }
    LaunchedEffect(status) { if (status != RoomStatus.Online) selected = null }
    LaunchedEffect(viewModel) {
        for (message in viewModel.notices) notice(message)
    }
    val host = remember(viewModel, sensitive) {
        privateRoomHost(
            sensitive,
            onReply = { id, quote ->
                val row = currentCards.firstOrNull { it.row.id == id }?.row
                if (row != null && viewModel.pending == null && !viewModel.saving) {
                    viewModel.reply(row, quote)
                }
            },
            onAction = viewModel::send,
            onAuthor = { author = it },
        )
    }

    val online = status == RoomStatus.Online && access.canPost && !viewModel.signingIn
    val connection = @Composable {
        RoomConnection(viewModel, status, access) { reconnect++ }
    }
    if (viewModel.composing) {
        RoomComposer(viewModel, url, photos, online, connection)
    } else {
        BackHandler(enabled = pending != null) {
            if (pending?.retry != null) viewModel.cancelRetry() else notice("Waiting for relay…")
        }
        Column(Modifier.fillMaxSize().background(Background).statusBarsPadding().navigationBarsPadding()) {
            HeaderFrame(
                accent = Brand, isRefreshing = viewModel.refreshing, motionEnabled = motionEnabled,
                start = {
                    LogoMark(
                        sizeDp = Spacing.xxl,
                        static = !motionEnabled,
                        modifier = Modifier
                            .semantics { contentDescription = "Scroll feed to top" }
                            .clickable { scroll.requestScrollToItem(0) },
                    )
                },
                center = {
                    FeedSourcePill(
                        label, { if (pending == null) onSourceClick() }, expanded = sourceExpanded,
                        motionEnabled = motionEnabled, privateRoom = true,
                    )
                },
                end = {
                    IconButton(onClick = { showAddress = true }) {
                        Icon(Icons.Outlined.Info, "Show full address", tint = TextPrimary)
                    }
                },
            )
            connection()
            PullToRefreshBox(
                isRefreshing = viewModel.refreshing,
                onRefresh = { if (online) viewModel.refresh() },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                AvatarLazyColumn(Modifier.fillMaxSize(), scroll, contentPadding = PaddingValues(bottom = 84.dp)) {
                    if (cards.isEmpty()) item {
                        val hint = when (status) {
                            RoomStatus.WaitingForVpn -> "Connect to Tailscale with MagicDNS to open this room."
                            RoomStatus.Offline -> if (access != RoomAccess.Denied) "Check the address and whether the relay is running." else null
                            RoomStatus.Online -> if (access.canPost) "Text posts appear here. Anyone with read access can see them." else null
                            else -> null
                        }
                        if (hint != null) Text(hint, Modifier.padding(AppType.card.side),
                            color = TextSecondary, style = AppTextStyles.body)
                    }
                    items(cards, key = { it.row.id }) { card ->
                        card.context?.let {
                            Text(it, Modifier.padding(horizontal = AppType.card.side, vertical = Spacing.micro),
                                maxLines = 2, overflow = TextOverflow.Ellipsis, color = TextSecondary, style = AppTextStyles.bodySmall)
                        }
                        val update = pending?.takeIf { it.retry == null && it.id == card.row.id }
                        PrivateRoomCard(card, host, status == RoomStatus.Online, update, photos) { selected = it }
                        HorizontalDivider(color = BorderFaint)
                    }
                }
                if (pending == null && status != RoomStatus.Unavailable) {
                    NewNoteButton(Modifier.align(Alignment.BottomEnd).padding(Spacing.large), viewModel::openComposer)
                }
            }
            if (pending?.retry != null) RoomRetry(viewModel, online)
        }
    }
    if (showAddress) {
        AlertDialog(
            onDismissRequest = { showAddress = false }, containerColor = Surface1,
            title = { Text("Private relay address", color = TextPrimary) },
            text = {
                SelectionContainer {
                    Text(url, Modifier.verticalScroll(rememberScrollState()), color = TextSecondary)
                }
            },
            confirmButton = { TextButton(onClick = { showAddress = false }) { Text("Close", color = Brand) } },
        )
    }
    selected?.takeIf { status == RoomStatus.Online }?.let { item ->
        val calls = remember(item) { viewModel.mediaCalls(item) }
        if (calls != null) RoomMediaViewer(item, calls) { selected = it }
    }
    author?.let { key ->
        val photo = cards.firstOrNull { it.row.pubkey == key }?.avatar
        RoomAuthorDialog(key, photo, photos, status == RoomStatus.Online, viewModel::mediaCalls) { author = null }
    }
}

@Composable
private fun RoomConnection(
    viewModel: PrivateRoomViewModel,
    status: RoomStatus,
    access: RoomAccess,
    reconnect: () -> Unit,
) {
    val pending = viewModel.pending
    Row(Modifier.fillMaxWidth().padding(horizontal = AppType.card.side, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically) {
        val label = when {
            status == RoomStatus.Offline && access == RoomAccess.Denied -> "Relay denied access"
            status != RoomStatus.Online -> status.label
            access == RoomAccess.SignedIn -> "Signed in · ${viewModel.routeLabel}"
            access == RoomAccess.Required -> "Sign-in required"
            access == RoomAccess.WaitingForChallenge -> "Waiting for relay sign-in"
            else -> "${status.label} · ${viewModel.routeLabel}"
        }
        Text(label, Modifier.weight(1f), color = TextSecondary, style = AppTextStyles.bodySmall)
        if (status == RoomStatus.Offline || status == RoomStatus.Online && access == RoomAccess.WaitingForChallenge) {
            TextButton(onClick = reconnect) {
                Text("Reconnect", color = Brand, style = AppTextStyles.bodySmall)
            }
        }
    }
    if (status == RoomStatus.Online && (access == RoomAccess.Offered || access == RoomAccess.Required)) {
        Column(Modifier.padding(horizontal = AppType.card.side)) {
            Text("The relay will see your account. An external signer will see the relay address.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            TextButton(enabled = !viewModel.signingIn && (pending == null || pending.retry != null),
                onClick = viewModel::signIn) {
                Text(if (viewModel.signingIn) "Signing in…" else "Sign in to this relay", style = AppTextStyles.body)
            }
        }
    }
    HorizontalDivider(color = BorderFaint)
}
