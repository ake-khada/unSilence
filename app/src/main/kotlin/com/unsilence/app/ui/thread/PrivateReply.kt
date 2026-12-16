package com.unsilence.app.ui.thread

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.relay.PRIVATE_REPLY_LIMIT
import com.unsilence.app.ui.common.LocalNip05VerificationController
import com.unsilence.app.ui.common.NoOpNip05VerificationController
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.SecureWindow
import com.unsilence.app.ui.compose.*
import com.unsilence.app.ui.drafts.DraftAuthorHeader
import com.unsilence.app.ui.theme.*
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub

@Composable
internal fun privateReplyModel(): PrivateReplyViewModel =
    hiltViewModel(key = "private-reply-${LocalAppSessionKey.current}")

@Composable
internal fun PrivateReplyScreen(
    parentId: String?,
    onDismiss: () -> Unit,
    onUnlock: (() -> Unit)? = null,
    model: PrivateReplyViewModel = privateReplyModel(),
) {
    val delivery = model.delivery
    val owner = delivery.owner
    val inbox = LocalPrivateInbox.current
    val target = remember(parentId, model, inbox) {
        if (parentId == null) inbox?.let(delivery::incoming) else delivery.audience(parentId)
    }
    val notice = LocalShowSnackbar.current
    if (model.sent || target == null || owner == null || !delivery.active(owner)) {
        LaunchedEffect(model) {
            when {
                model.sent -> notice("Private reply sent")
                else -> notice(REPLY_UNAVAILABLE)
            }
            onDismiss()
        }
        return
    }

    val profile = remember(target) { delivery.recipientProfile(target.recipient) }
    PrivateReplyEditor(
        recipient = target.recipient, profile = profile, text = model.text, amber = delivery.amber,
        onUnlock = if (parentId == null || onUnlock == null) null else {
            {
                model.text = ""
                model.edit()
                onUnlock()
            }
        },
        reviewing = model.plan != null, pending = model.copies != null,
        busy = model.busy, error = model.error,
        onChange = { model.text = it }, onReview = { model.prepare(target) },
        onEdit = model::edit, onConfirm = model::confirm, onDismiss = onDismiss,
        authRelays = if (model.busy) emptyList() else model.copies?.authRelays ?: model.plan?.senderInbox.orEmpty(),
    )
}

@Composable
internal fun PrivateReplyEditor(
    recipient: String, profile: UserEntity?, text: String,
    reviewing: Boolean, pending: Boolean, busy: Boolean, error: String?,
    onChange: (String) -> Unit, onReview: () -> Unit, onEdit: () -> Unit,
    onConfirm: (Set<String>) -> Unit, onDismiss: () -> Unit,
    authRelays: List<String> = emptyList(),
    amber: Boolean = false,
    onUnlock: (() -> Unit)? = null,
) {
    SecureWindow()
    val keyboard = LocalSoftwareKeyboardController.current
    val notice = LocalShowSnackbar.current
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    var selected by remember(recipient, reviewing, pending, authRelays) { mutableStateOf(emptySet<String>()) }
    fun confirm() {
        val once = selected
        selected = emptySet()
        onConfirm(once)
    }
    fun close() {
        selected = emptySet()
        when {
            busy -> notice("Waiting for relay…")
            pending -> leaving = onDismiss
            reviewing -> onEdit()
            text.isNotBlank() -> leaving = onDismiss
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
            locked = true,
            onTogglePrivacy = if (onUnlock == null || busy || reviewing) null else {
                { if (text.isEmpty()) onUnlock() else leaving = onUnlock }
            },
        )
        HorizontalDivider(color = BorderFaint)
        ComposerBody(Modifier.fillMaxWidth().weight(1f)) {
            Text("Only you and", color = TextSecondary, style = AppTextStyles.bodySmall)
            CompositionLocalProvider(LocalNip05VerificationController provides NoOpNip05VerificationController) {
                DraftAuthorHeader(recipient, profile, false, avatar = { PrivateReplyAvatar(recipient, profile?.picture, it) })
            }
            if (reviewing) {
                val npub = remember(recipient) { recipient.hexToByteArray().toNpub() }
                Text(npub, color = TextSecondary, style = AppTextStyles.footnote)
            }
            Text("This reply will only appear for the two of you.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            if (amber) Text("Amber encrypts and signs your reply. It can read the text and see any relay authentication request.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            if (reviewing) {
                Text("Encrypted copies go to both private inboxes. Relays can see the addressed accounts. Some apps don’t show private replies.",
                    color = TextSecondary, style = AppTextStyles.bodySmall)
            }
            if (error != null) Text(error, color = Like, style = AppTextStyles.body)
            if (reviewing && !busy && authRelays.isNotEmpty()) {
                Text("Authenticate for this attempt (optional)", color = TextPrimary, style = AppTextStyles.body)
                Text("Selected inbox relays can identify you and may link you to the recipient. Your reply stays encrypted.",
                    color = TextSecondary, style = AppTextStyles.bodySmall)
                for (url in authRelays) {
                    val checked = url in selected
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) selected + url else selected - url
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AppType.card.gap),
                    ) {
                        Checkbox(checked, onCheckedChange = null)
                        Text(url, color = TextPrimary, style = AppTextStyles.bodySmall)
                    }
                }
            }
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
                ComposerButton("Retry", true, ::confirm)
            }
            reviewing -> ConfirmActions(onCancel = ::close, onConfirm = ::confirm)
            else -> ComposerActions {
                Spacer(Modifier.weight(1f))
                ComposerButton(if (error == null) "Review" else "Retry", text.isNotBlank()) { keyboard?.hide(); onReview() }
            }
        }
    }
    leaving?.let { discard ->
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text(if (pending) "Close without retrying?" else "Discard private reply?") },
            text = { Text(if (pending) "Copies may have arrived. Closing removes the retry option."
                else "Private replies aren’t saved as drafts.") },
            confirmButton = { TextButton(onClick = discard) { Text(if (pending) "Close" else "Discard") } },
            dismissButton = { TextButton(onClick = { leaving = null }) { Text("Cancel") } },
        )
    }
}
