package com.unsilence.app.ui.feed

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import com.unsilence.app.data.model.HighlightInfo
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Attribution is supplied by the highlighter. Resolve a source only after a tap. */
@Composable
internal fun HighlightSourceRow(info: HighlightInfo, host: EventCardHost, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val notice = LocalShowSnackbar.current
    val uriHandler = LocalUriHandler.current
    val address = remember(info.address) {
        parseEventAddressReference(info.address)?.takeIf { a ->
            a.authorPubkey.length == 64 && a.authorPubkey.all { it in 'a'..'f' || it in '0'..'9' }
        }
    }
    var resolving by remember(info) { mutableStateOf(false) }
    var expanded by remember(info) { mutableStateOf(false) }
    Column(modifier) {
        for (person in info.contributors) {
            val profile = collectProfileAsState(person.pubkey, host.surface.profileFlow)
            val label = profile?.displayName?.takeIf(String::isNotBlank) ?: profile?.name?.takeIf(String::isNotBlank)
                ?: "${person.pubkey.take(6)}…${person.pubkey.takeLast(4)}"
            Text(
                if (person.editor) "Editor · $label" else "Author · $label",
                Modifier.clickable { host.actions.onAuthorClick(person.pubkey) },
                style = AppTextStyles.bodySmall, color = TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        val url = info.external
        when {
            info.eventId != null || address != null -> {
                Text(
                    if (resolving) "Opening source…" else "View source",
                    Modifier.clickable(enabled = !resolving) {
                        if (info.eventId != null) {
                            host.actions.onNoteClick(info.eventId)
                        } else if (address != null) {
                            resolving = true
                            scope.launch {
                                try {
                                    val target = EventReferenceTarget(null, address, address.authorPubkey, emptyList())
                                    val event = host.lookupEvent(target)
                                    if (event != null) host.actions.onNoteClick(event.id) else notice("Source unavailable")
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    notice("Source unavailable")
                                } finally {
                                    resolving = false
                                }
                            }
                        }
                    }.padding(vertical = Spacing.small),
                    style = AppTextStyles.bodySmall, color = Brand,
                )
            }
            url != null -> {
                val label = remember(url) { contentLinkLabel(url) }
                Text(
                    label ?: url,
                    if (label == null) Modifier else Modifier.clickable { runCatching { uriHandler.openUri(url) } },
                    style = AppTextStyles.bodySmall, color = if (label == null) TextSecondary else Brand,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            info.structured == null -> Text("Source unavailable", style = AppTextStyles.bodySmall, color = TextSecondary)
        }
        info.structured?.let {
            Text(it, color = TextSecondary, style = AppTextStyles.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        info.context?.let {
            Text(if (expanded) "Hide context" else "Show context",
                Modifier.clickable { expanded = !expanded }.padding(vertical = Spacing.small),
                style = AppTextStyles.bodySmall, color = Brand)
            if (expanded) Text(it, style = AppTextStyles.body, color = TextSecondary)
        }
    }
}
