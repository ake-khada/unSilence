package com.unsilence.app.ui.thread

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.unsilence.app.ui.theme.*
import java.text.DateFormat
import java.util.Date

internal const val PROFILE_NOTICE = "Loading visible profiles and photos can reveal which authors you view to relays and image hosts."

@Composable
internal fun PrivateInboxButton(motionEnabled: Boolean = false) {
    val inbox = LocalPrivateInbox.current ?: return
    var asking by remember(inbox) { mutableStateOf(false) }
    var toggled by remember(inbox) { mutableStateOf(false) }
    val listening = inbox.connections.values.count { it == InboxStatus.Listening || it == InboxStatus.Partial }
    val problem = inbox.problem
    val enabled = inbox.enabled
    val status = when {
        !enabled -> "Live private replies are off."
        problem != null -> problem
        inbox.loading || InboxStatus.Connecting in inbox.connections.values -> "Checking your inboxes…"
        listening == 0 -> "Couldn’t connect to your inboxes."
        else -> "Listening on $listening of ${inbox.connections.size} inbox relays." +
            if (InboxStatus.Partial in inbox.connections.values) " Some replies may be missing." else ""
    }
    IconButton(
        onClick = { asking = true },
        modifier = Modifier.semantics {
            contentDescription = "Private replies"
            stateDescription = if (enabled) "Live replies on" else "Live replies off"
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Crossfade(
                targetState = enabled,
                animationSpec = tween(if (motionEnabled && toggled) 180 else 0),
                label = "livePrivateReplies",
            ) { on ->
                Icon(if (on) Icons.Outlined.Lock else Icons.Outlined.LockOpen, null,
                    modifier = Modifier.size(Sizing.navIcon), tint = TextSecondary)
            }
            if (enabled) Badge(
                modifier = Modifier.align(Alignment.TopEnd),
                containerColor = if (listening > 0) Mint else TextSecondary,
            )
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Private replies") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.medium)) {
                if (enabled || problem != null) Text(problem ?: status)
                Text("While unSilence is open, this account connects to up to three inbox relays. They may ask you to sign in and can identify you.")
                Text("We check recent encrypted messages to find replies. Only private replies appear. They clear when you leave the app.")
                Text(PROFILE_NOTICE)
                if (inbox.amber) Text("Amber decrypts messages and can read their contents. It may also sign you in to your inbox relays.")
                if (enabled) TextButton(onClick = { toggled = true; inbox.setListening(false); asking = false }, enabled = inbox.ready) {
                    Text("Turn off and hide replies", color = Like)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = inbox.ready && !inbox.loading,
                onClick = {
                    if (enabled) inbox.refresh() else {
                        toggled = true
                        inbox.setListening(true)
                    }
                },
            ) { Text(if (enabled) "Refresh" else "Enable") }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text(if (enabled) "Close" else "Cancel") } },
    )
}

@Composable
internal fun PrivateInboxRelays(visible: Boolean, blocked: List<String>) {
    val inbox = LocalPrivateInbox.current ?: return
    LaunchedEffect(visible, inbox.ready) {
        if (visible && inbox.ready) inbox.inspect()
    }
    val listed = inbox.listed.orEmpty()
    val checked = inbox.checkedAt
    LazyColumn(contentPadding = PaddingValues(horizontal = Spacing.large, vertical = Spacing.small)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Private inbox", Modifier.weight(1f), color = TextPrimary, style = AppTextStyles.subheading)
                TextButton(onClick = inbox::refresh, enabled = !inbox.loading && inbox.ready) {
                    Text("Refresh", color = TextSecondary)
                }
            }
            Text("Other apps call these DM relays. Your signed list is public. unSilence uses it for private replies only.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            if (checked != null) {
                val time = remember(checked) { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(checked * 1000)) }
                Text("Last checked · $time", color = Text3, style = AppTextStyles.footnote,
                    modifier = Modifier.padding(vertical = Spacing.small))
            }
            val problem = inbox.problem
            when {
                inbox.loading -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Brand)
                problem != null -> Text(problem, color = TextSecondary, style = AppTextStyles.bodySmall)
                inbox.listed != null && listed.isEmpty() ->
                    Text("No usable inbox relays found. Set your DM relays in another client, then refresh.",
                        color = TextSecondary, style = AppTextStyles.bodySmall)
                !inbox.enabled -> Text("Use the lock in Notifications to enable live private replies.",
                    color = TextSecondary, style = AppTextStyles.bodySmall)
            }
        }
        items(listed, key = { it }) { url ->
            val state = inbox.connections[url]
            val label = when {
                url in blocked -> "Blocked"
                state == InboxStatus.Listening -> "Listening"
                state == InboxStatus.Partial -> "Listening · Some replies may be missing"
                state == InboxStatus.Connecting -> "Connecting…"
                state == InboxStatus.Disconnected -> "Disconnected"
                else -> "Listed"
            }
            Column(Modifier.fillMaxWidth().padding(vertical = Spacing.medium)) {
                Text(url, color = TextPrimary, style = AppTextStyles.body)
                Text(label, color = TextSecondary, style = AppTextStyles.footnote)
            }
            HorizontalDivider(color = BorderFaint)
        }
    }
}
