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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.RoomAccess
import com.unsilence.app.data.relay.RoomDraft
import com.unsilence.app.ui.common.AvatarLazyColumn
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.*
import kotlinx.coroutines.launch

@Composable
internal fun PrivateRoomScreen(
    url: String,
    onBack: () -> Unit,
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
    val focus = remember { FocusRequester() }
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
                    focus.requestFocus()
                }
            },
            onAction = viewModel::send,
            onAuthor = { author = it },
        )
    }

    Column(Modifier.fillMaxSize().background(Background).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = AppType.card.side, vertical = Spacing.small),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Lock, "Private room", Modifier.size(Sizing.actionIcon), tint = Brand)
            Spacer(Modifier.width(Spacing.small))
            Column(
                Modifier.weight(1f).heightIn(min = 48.dp)
                    .clickable(onClickLabel = "Show full address") { showAddress = true },
                verticalArrangement = Arrangement.Center,
            ) {
                Text(remember(url) { url.removePrefix("ws://") },
                    Modifier.semantics { heading(); contentDescription = url }, color = TextPrimary, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis, style = AppTextStyles.subheading, fontWeight = FontWeight.SemiBold)
                val label = when {
                    status == RoomStatus.Offline && access == RoomAccess.Denied -> "Relay denied access"
                    status != RoomStatus.Online -> status.label
                    access == RoomAccess.SignedIn -> "Signed in · ${viewModel.routeLabel}"
                    access == RoomAccess.Required -> "Sign-in required"
                    access == RoomAccess.WaitingForChallenge -> "Waiting for relay sign-in"
                    else -> "${status.label} · ${viewModel.routeLabel}"
                }
                Text(label, color = TextSecondary, style = AppTextStyles.bodySmall)
            }
            if (status == RoomStatus.Offline || status == RoomStatus.Online && access == RoomAccess.WaitingForChallenge) {
                TextButton(onClick = { reconnect++ }) {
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
        AvatarLazyColumn(Modifier.weight(1f).fillMaxWidth()) {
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
        HorizontalDivider(color = BorderFaint)
        RoomEditor(viewModel, status, access.canPost && !viewModel.signingIn, focus, onBack)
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
private fun RoomEditor(
    viewModel: PrivateRoomViewModel,
    status: RoomStatus,
    canPost: Boolean,
    focus: FocusRequester,
    onBack: () -> Unit,
) {
    val draft = viewModel.editor
    val pending = viewModel.pending
    val dirty = viewModel.dirty
    val busy = viewModel.saving || pending != null && pending.retry == null
    val enabled = !busy && pending == null && status != RoomStatus.Unavailable
    val online = status == RoomStatus.Online && canPost
    val notice = LocalShowSnackbar.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var leaving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    fun save(value: RoomDraft?) {
        scope.launch {
            if (viewModel.saveDraft(value)) {
                focusManager.clearFocus()
                notice(if (value == null) "Draft deleted" else "Draft saved to this room")
                if (leaving) onBack()
            }
            leaving = false
            deleting = false
        }
    }

    BackHandler(enabled = dirty || busy || pending != null) {
        when {
            busy -> notice(if (viewModel.saving) "Saving draft…" else "Waiting for relay…")
            pending != null -> viewModel.cancelRetry()
            else -> leaving = true
        }
    }

    Column(Modifier.padding(horizontal = AppType.card.side, vertical = Spacing.micro)) {
        draft.reference?.let { ref ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val target = viewModel.cards.collectAsStateWithLifecycle().value.firstOrNull { it.row.id == ref.id }?.row
                val name = target?.authorDisplayName ?: target?.authorName ?: ref.author.take(8)
                Text(if (ref.quote) "Quoting $name" else "Replying to $name", Modifier.weight(1f),
                    color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppTextStyles.bodySmall)
                IconButton(enabled = enabled, onClick = { viewModel.edit(draft.copy(reference = null)) }) {
                    Icon(Icons.Filled.Close, "Remove reference", tint = TextSecondary)
                }
            }
        }
        OutlinedTextField(
            value = draft.text, readOnly = !enabled, maxLines = 4,
            onValueChange = {
                if (it.length <= ParseLimits.MAX_NOTE_PARSE_CHARS) viewModel.edit(draft.copy(text = it))
                else notice("This post is too long")
            },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            textStyle = AppTextStyles.body.copy(color = TextPrimary),
            placeholder = { Text("Write to this room", color = TextSecondary, style = AppTextStyles.body) },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (pending?.retry != null) {
                Text("Unconfirmed", Modifier.weight(1f), color = TextSecondary, style = AppTextStyles.bodySmall)
                TextButton(onClick = viewModel::cancelRetry) { Text("Cancel", color = TextSecondary) }
                TextButton(enabled = online, onClick = viewModel::retry) { Text("Retry") }
            } else {
                if (viewModel.saved != null && (!dirty || draft.text.isBlank())) {
                    TextButton(enabled = enabled, onClick = { deleting = true }) { Text("Delete draft", color = Like) }
                } else {
                    TextButton(enabled = enabled && dirty && draft.text.isNotBlank(), onClick = { save(draft) }) {
                        Text("Save draft", style = AppTextStyles.bodySmall)
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(enabled = enabled && online && draft.text.isNotBlank(), onClick = { viewModel.send() }) {
                    Text(if (pending != null && pending.id == null) "Sending…" else "Send", style = AppTextStyles.body)
                }
            }
        }
    }

    if (leaving || deleting) {
        val delete = deleting || draft.text.isBlank() && viewModel.saved != null
        AlertDialog(
            onDismissRequest = { leaving = false; deleting = false }, containerColor = Surface1,
            title = { Text(if (delete) "Delete saved draft?" else "Save draft in this room?", color = TextPrimary) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { save(if (delete) null else draft) }) {
                    Text(if (delete) "Delete" else "Save", color = if (delete) Like else Brand)
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    if (leaving) onBack()
                    deleting = false
                    leaving = false
                }) {
                    Text(when {
                        deleting -> "Cancel"
                        delete -> "Keep draft"
                        else -> "Discard changes"
                    }, color = TextSecondary)
                }
            },
        )
    }
}
