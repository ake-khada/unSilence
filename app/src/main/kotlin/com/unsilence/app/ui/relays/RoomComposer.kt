package com.unsilence.app.ui.relays

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.data.relay.RoomDraft
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.compose.*
import com.unsilence.app.ui.drafts.CloseDraftSheet
import com.unsilence.app.ui.drafts.DraftAuthorHeader
import com.unsilence.app.ui.theme.*
import kotlinx.coroutines.launch

/** Same text controls as a public post. Only this room owns its text, draft and signed retry. */
@Composable
internal fun RoomComposer(
    viewModel: PrivateRoomViewModel,
    url: String,
    photos: RoomPhotos,
    online: Boolean,
    connection: @Composable () -> Unit,
) {
    val profile = remember(viewModel) { viewModel.cachedAuthor() }
    val photo = remember(profile) { roomPhoto(profile?.picture) }
    val draft = viewModel.editor
    val pending = viewModel.pending
    val busy = viewModel.saving || pending != null && pending.retry == null
    val saved = viewModel.saved != null
    val notice = LocalShowSnackbar.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var confirming by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    fun dismiss() {
        focus.clearFocus()
        keyboard?.hide()
        viewModel.closeComposer()
    }

    fun save(value: RoomDraft?) {
        scope.launch {
            if (viewModel.saveDraft(value)) {
                dismiss()
                notice(if (value == null) "Draft deleted" else "Draft saved to this room")
            }
            leaving = false
            deleting = false
        }
    }

    fun back() {
        when {
            busy -> notice(if (viewModel.saving) "Saving draft…" else "Waiting for relay…")
            pending != null -> viewModel.cancelRetry()
            confirming -> confirming = false
            viewModel.dirty -> leaving = true
            else -> dismiss()
        }
    }

    BackHandler(onBack = ::back)
    val reviewing = confirming || pending != null
    Column(Modifier.fillMaxSize().background(Background).statusBarsPadding()) {
        ComposerTopBar(
            title = when {
                pending?.retry != null -> "Publish status"
                pending != null -> "Publishing"
                confirming -> "Confirm"
                draft.reference?.quote == true -> "Quote"
                draft.reference != null -> "Reply"
                else -> "New note"
            },
            onClose = if (busy) null else ::back,
            onDelete = if (saved && !reviewing) ({ deleting = true }) else null,
            saving = viewModel.saving, failed = pending?.retry != null,
        )
        HorizontalDivider(color = BorderFaint)
        ComposerBody(Modifier.fillMaxWidth().weight(1f)) {
            RoomDestination(url, reviewing)
            connection()
            draft.reference?.let { ref ->
                val row = viewModel.cards.value.firstOrNull { it.row.id == ref.id }?.row
                val name = row?.authorDisplayName ?: row?.authorName ?: ref.author.take(8)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (ref.quote) "Quoting $name" else "Replying to $name", Modifier.weight(1f),
                        color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppTextStyles.bodySmall)
                    if (!reviewing) IconButton(onClick = { viewModel.edit(draft.copy(reference = null)) }) {
                        Icon(Icons.Filled.Close, "Remove reference", tint = TextSecondary)
                    }
                }
            }
            DraftAuthorHeader(viewModel.owner, profile, saved, avatar = { modifier ->
                if (photo != null) RoomAvatar(viewModel.owner, photo, photos, modifier)
                else IdentIcon(viewModel.owner, modifier)
            })
            if (reviewing) {
                Text(draft.text, color = TextPrimary, style = AppTextStyles.bodyLarge)
            } else {
                RoomText(draft.text) { viewModel.edit(draft.copy(text = it)) }
            }
        }
        HorizontalDivider(color = BorderFaint)
        when {
            pending?.retry != null -> RoomRetry(viewModel, online)
            pending != null -> ComposerActions { Text("Sending…", color = TextSecondary) }
            confirming -> ConfirmActions(onCancel = { confirming = false }, onConfirm = {
                confirming = false
                viewModel.send()
            }, enabled = online)
            else -> ComposerActions {
                TextButton(enabled = !busy && viewModel.dirty && draft.text.isNotBlank(), onClick = { save(draft) }) {
                    Text("Save draft", style = AppTextStyles.bodySmall)
                }
                Spacer(Modifier.weight(1f))
                ComposerButton("Post", online && !busy && draft.text.isNotBlank()) {
                    keyboard?.hide()
                    confirming = true
                }
            }
        }
    }
    if (leaving) {
        CloseDraftSheet(
            busy = busy, hasDraftableContent = draft.text.isNotBlank(), hasUnsavedMedia = false,
            onSaveDraft = { save(draft) }, onContinueEditing = { leaving = false },
            hasSavedDraft = saved, onDiscard = { if (saved) save(null) else dismiss() },
        )
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false }, containerColor = Surface1,
            title = { Text("Delete saved draft?", color = TextPrimary) },
            confirmButton = { TextButton(enabled = !busy, onClick = { save(null) }) { Text("Delete", color = Like) } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel", color = TextSecondary) } },
        )
    }
}

@Composable
internal fun RoomDestination(url: String, reviewing: Boolean) {
    val label = remember(url, reviewing) { if (reviewing) url else roomLabel(url) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Lock, "Private room", Modifier.size(Sizing.actionIcon), tint = Brand)
        Spacer(Modifier.width(Spacing.small))
        Text("Only to $label", color = TextPrimary, style = AppTextStyles.bodySmall)
    }
}

@Composable
internal fun RoomText(text: String, onChange: (String) -> Unit) {
    val notice = LocalShowSnackbar.current
    TextBlock(
        blockId = "room", initialText = text, onTextChange = onChange, onFocused = {},
        pendingInsert = null, onInsertConsumed = {}, autoFocus = true,
        placeholder = "Write to this room", modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
        acceptText = {
            val fits = it.length <= ParseLimits.MAX_NOTE_PARSE_CHARS
            if (!fits) notice("This post is too long")
            fits
        },
    )
}

@Composable
internal fun RoomRetry(viewModel: PrivateRoomViewModel, online: Boolean) {
    ComposerActions {
        Text("Unconfirmed", Modifier.weight(1f), color = TextSecondary, style = AppTextStyles.bodySmall)
        TextButton(onClick = viewModel::cancelRetry) { Text("Cancel", color = TextSecondary) }
        TextButton(enabled = online, onClick = viewModel::retry) { Text("Retry") }
    }
}
