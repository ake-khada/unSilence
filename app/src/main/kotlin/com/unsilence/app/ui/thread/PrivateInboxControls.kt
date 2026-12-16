package com.unsilence.app.ui.thread

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.unsilence.app.ui.theme.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PrivateInboxRelays(blocked: List<String>) {
    val inbox = LocalPrivateInbox.current ?: return
    val listed = inbox.listed.orEmpty()
    val checked = inbox.checkedAt
    LazyColumn(contentPadding = PaddingValues(horizontal = Spacing.large, vertical = Spacing.small)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Private inbox", Modifier.weight(1f), color = TextPrimary, style = AppTextStyles.subheading)
                TextButton(onClick = inbox::refresh, enabled = !inbox.loading) {
                    Text("Refresh", color = TextSecondary)
                }
            }
            Text("Other apps call these DM relays. Your signed list is public. unSilence uses it for private replies only.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            Text("While the app is open, up to three listed relays can identify you. We check about a week of encrypted messages for replies. Replies clear when you leave.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            if (inbox.amber) Text("Amber can read decrypted messages and sign you in to your inbox relays.",
                color = TextSecondary, style = AppTextStyles.bodySmall)
            Text("Loading visible profiles and photos can reveal which authors you view to relays and image hosts.",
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
