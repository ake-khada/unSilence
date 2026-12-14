package com.unsilence.app.ui.thread

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.hilt.navigation.compose.hiltViewModel
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.relay.PRIVATE_REPLY_LIMIT
import com.unsilence.app.ui.common.IdentIcon
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.compose.*
import com.unsilence.app.ui.drafts.DraftAuthorHeader
import com.unsilence.app.ui.theme.*
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub

@Composable
internal fun PrivateReplyScreen(
    parentId: String,
    onDismiss: () -> Unit,
    model: PrivateReplyViewModel = hiltViewModel(key = "private-reply-${LocalAppSessionKey.current}-$parentId"),
) {
    val delivery = model.delivery
    val owner = delivery.owner
    val target = remember(parentId, model) { delivery.audience(parentId) }
    val notice = LocalShowSnackbar.current
    if (model.sent || target == null || owner == null || !delivery.local(owner)) {
        LaunchedEffect(model) {
            when {
                model.sent -> notice("Private reply sent")
                target == null -> notice(REPLY_UNAVAILABLE)
                else -> notice(LOCAL_SIGNER_REQUIRED)
            }
            onDismiss()
        }
        return
    }

    val profile = remember(target) { delivery.recipientProfile(target.recipient) }
    PrivateReplyEditor(
        recipient = target.recipient, profile = profile, text = model.text,
        reviewing = model.plan != null, pending = model.copies != null,
        busy = model.busy, error = model.error,
        onChange = { model.text = it }, onReview = { model.prepare(target) },
        onEdit = model::edit, onConfirm = model::confirm, onDismiss = onDismiss,
    )
}

@Composable
internal fun PrivateReplyEditor(
    recipient: String, profile: UserEntity?, text: String,
    reviewing: Boolean, pending: Boolean, busy: Boolean, error: String?,
    onChange: (String) -> Unit, onReview: () -> Unit, onEdit: () -> Unit,
    onConfirm: () -> Unit, onDismiss: () -> Unit,
) {
    SecureWindow()
    val keyboard = LocalSoftwareKeyboardController.current
    val notice = LocalShowSnackbar.current
    var leaving by remember { mutableStateOf(false) }
    fun close() {
        when {
            busy -> notice("Waiting for relay…")
            pending -> leaving = true
            reviewing -> onEdit()
            text.isNotBlank() -> leaving = true
            else -> onDismiss()
        }
    }

    BackHandler(onBack = ::close)
    Column(Modifier.fillMaxSize().background(Background).statusBarsPadding()) {
        ComposerTopBar(
            title = when {
                pending -> "Publish status"
                reviewing -> "Confirm"
                else -> "Private reply"
            },
            onClose = if (busy) null else ::close,
        )
        HorizontalDivider(color = BorderFaint)
        ComposerBody(Modifier.fillMaxWidth().weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AppType.card.gap)) {
                Icon(Icons.Filled.Lock, null, tint = BrandDeep)
                Text("Only you and", color = TextSecondary, style = AppTextStyles.bodySmall)
            }
            DraftAuthorHeader(recipient, profile, false, avatar = { IdentIcon(recipient, it) })
            if (reviewing) {
                val npub = remember(recipient) { recipient.hexToByteArray().toNpub() }
                Text(npub, color = TextSecondary, style = AppTextStyles.footnote)
            }
            Text("This reply will only appear in the thread for the two of you.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            if (reviewing) {
                Text("Encrypted copies go to both private inboxes. Relays can see the addressed accounts. Some apps don’t show private replies.",
                    color = TextSecondary, style = AppTextStyles.bodySmall)
            }
            if (error != null) Text(error, color = Like, style = AppTextStyles.body)
            if (reviewing || busy) Text(text, color = TextPrimary, style = AppTextStyles.bodyLarge)
            else PlainComposerText(
                "private", text, "Write a private reply", maxLength = PRIVATE_REPLY_LIMIT, onChange = onChange,
            )
        }
        HorizontalDivider(color = BorderFaint)
        when {
            busy -> ComposerActions {
                Text(if (reviewing) "Sending…" else "Checking inboxes…", color = TextSecondary)
            }
            pending -> ComposerActions {
                TextButton(onClick = ::close) { Text("Close", color = TextSecondary) }
                Spacer(Modifier.weight(1f))
                ComposerButton("Retry", true, onConfirm)
            }
            reviewing -> ConfirmActions(onCancel = onEdit, onConfirm = onConfirm)
            else -> ComposerActions {
                Spacer(Modifier.weight(1f))
                ComposerButton(if (error == null) "Post" else "Retry", text.isNotBlank()) { keyboard?.hide(); onReview() }
            }
        }
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text(if (pending) "Close without retrying?" else "Discard private reply?") },
        text = { Text(if (pending) "Copies may have arrived. Closing removes the retry option."
            else "Private replies aren’t saved as drafts.") },
        confirmButton = { TextButton(onClick = onDismiss) { Text(if (pending) "Close" else "Discard") } },
        dismissButton = { TextButton(onClick = { leaving = false }) { Text("Cancel") } },
    )
}
