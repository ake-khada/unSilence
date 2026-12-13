package com.unsilence.app.ui.shared

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.Background
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.ReportType
import com.unsilence.app.data.model.resolveDisplayModel
import com.unsilence.app.data.repository.MuteResult
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.common.LocalOpenRelayDetail
import com.unsilence.app.ui.compose.LocalOpenHighlight
import com.unsilence.app.ui.feed.PostActionsBottomSheet
import com.unsilence.app.ui.feed.ReportTypeSheet
import com.unsilence.app.ui.feed.collectProfileAsState
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Zap
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip19Bech32.entities.NEvent

/**
 * Text exposed by the action sheet. Repost envelopes are never copyable:
 * verified embedded content or an independently verified referenced model is
 * required. Native events may use their signed FeedRow body as a fallback.
 */
internal fun copyablePostText(
    row: FeedRow,
    eventModelProvider: ((String) -> EventModel?)?,
): String? {
    val displayModel = eventModelProvider?.let { provider ->
        provider(row.id)?.resolveDisplayModel(modelProvider = provider)
    }
    return when {
        displayModel != null -> displayModel.displayContent
        row.kind != 6 && row.kind != 16 -> row.content
        else -> null
    }?.takeIf { it.isNotBlank() }
}

@Composable
fun PostActionsHost(
    row: FeedRow?,
    profileFlow: (String) -> CardDataFlow<UserEntity?>,
    canDelete: (FeedRow) -> Boolean,
    onMuteUser: suspend (String) -> MuteResult,
    onReport: (FeedRow, ReportType) -> Unit,
    onDelete: (FeedRow) -> Unit,
    pendingDeletions: StateFlow<Map<String, Unit>>,
    eventModelProvider: ((String) -> EventModel?)? = null,
    relayProvenance: (String) -> List<RelayProvenanceItem> = { emptyList() },
    onDismiss: () -> Unit,
    showModerationActions: Boolean = true,
    onPrivateReply: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val showSnackbar = LocalShowSnackbar.current
    val openRelayDetail = LocalOpenRelayDetail.current
    val openHighlight = LocalOpenHighlight.current
    var reportRow by remember { mutableStateOf<FeedRow?>(null) }
    var deleteRow by remember { mutableStateOf<FeedRow?>(null) }

    row?.let { activeRow ->
        val ownPost = canDelete(activeRow)
        val deletionPending = ownPost && activeRow.id in pendingDeletions.collectAsStateWithLifecycle().value
        if (ownPost) {
            // A reopened menu may outlive its original post when a relay accepts.
            LaunchedEffect(activeRow.id, pendingDeletions) {
                if (activeRow.id in pendingDeletions.value) {
                    pendingDeletions.first { activeRow.id !in it }
                    onDismiss()
                }
            }
        }
        val authorProfile = collectProfileAsState(activeRow.pubkey, profileFlow)
        // Never copy a kind-6/16 wire envelope. Prefer the authenticated inner
        // model, then follow a reference to an independently verified target.
        // Native events can safely fall back to their signed outer content.
        val copyText = remember(activeRow.id, activeRow.kind, activeRow.content, eventModelProvider) {
            copyablePostText(activeRow, eventModelProvider)
        }
        key(activeRow.id) { PostActionsBottomSheet(
            authorPubkey = activeRow.pubkey,
            authorProfile = authorProfile,
            onDismiss = onDismiss,
            onCopyText = copyText?.let { trustedText ->
                {
                    clipboard.setText(AnnotatedString(trustedText))
                    showSnackbar("Text copied")
                }
            },
            onCopyLink = {
                val nevent = NEvent.create(activeRow.id, null, null, null as NormalizedRelayUrl?)
                clipboard.setText(AnnotatedString("nostr:$nevent"))
                showSnackbar("Link copied")
            },
            onShare = { shareNostrLink(context, activeRow.id) },
            onPrivateReply = onPrivateReply,
            onHighlight = if (openHighlight != null && activeRow.kind == 1 && copyText != null) {
                { openHighlight(activeRow.id) }
            } else null,
            relayItemsProvider = { relayProvenance(activeRow.id) },
            onRelayClick = openRelayDetail,
            onMuteUser = {
                scope.launch {
                    when (onMuteUser(activeRow.pubkey)) {
                        MuteResult.Queued -> showSnackbar("Muted")
                        MuteResult.PendingSync ->
                            showSnackbar("Muted locally — will sync when the mute list is ready")
                        MuteResult.Unavailable ->
                            showSnackbar("Mute unavailable — try again")
                    }
                }
            },
            onReport = {
                reportRow = activeRow
                onDismiss()
            },
            canDelete = ownPost,
            deletionPending = deletionPending,
            onDelete = {
                deleteRow = activeRow
                onDismiss()
            },
            showModerationActions = showModerationActions,
        ) }
    }

    deleteRow?.let { activeRow ->
        var submitted by remember(activeRow.id) { mutableStateOf(false) }
        val pending = submitted || activeRow.id in pendingDeletions.collectAsStateWithLifecycle().value
        if (pending) {
            LaunchedEffect(activeRow.id, pendingDeletions) {
                pendingDeletions.first { activeRow.id !in it }
                deleteRow = null
            }
        }
        AlertDialog(
            onDismissRequest = { deleteRow = null },
            title = { Text(if (pending) "Delete post" else "Delete post?", color = TextPrimary) },
            text = {
                Text(
                    if (pending) "Waiting for a relay to accept the request."
                    else "This will publish a deletion request for this event.",
                    color = TextSecondary,
                )
            },
            confirmButton = {
                TextButton(enabled = !pending, onClick = {
                    submitted = true
                    onDelete(activeRow)
                }) {
                    Text(if (pending) "Deletion pending" else "Delete", color = if (pending) TextSecondary else Zap)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteRow = null }) {
                    Text(if (pending) "Close" else "Cancel", color = TextSecondary)
                }
            },
            containerColor = Background,
        )
    }

    reportRow?.let { activeRow ->
        ReportTypeSheet(
            onDismiss = { reportRow = null },
            onTypeSelected = { type ->
                onReport(activeRow, type)
                showSnackbar("Report queued")
            },
        )
    }
}
