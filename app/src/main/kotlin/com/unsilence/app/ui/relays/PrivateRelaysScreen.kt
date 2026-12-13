package com.unsilence.app.ui.relays

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.PrivateRelayAddress
import com.unsilence.app.data.network.transport.RoutePhase
import com.unsilence.app.data.relay.PrivateRelayEntry
import com.unsilence.app.data.relay.PrivateRelayStore
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class PrivateRelaysViewModel @Inject constructor(
    private val store: PrivateRelayStore, keys: KeyManager, routes: NetworkRouteOwner,
) : ViewModel() {
    private val owner = keys.getPublicKeyHex().orEmpty()
    val route = routes.state
    val entries = store.entries(owner).catch { emit(emptyList()) }

    suspend fun add(address: PrivateRelayAddress) = store.add(owner, address)
    suspend fun remove(entry: PrivateRelayEntry) {
        if (entry.saved) store.remove(owner, entry.url) else store.discardDraft(owner, entry.url)
    }
}

@Composable
private fun privateRelaysViewModel(): PrivateRelaysViewModel =
    hiltViewModel(key = "private-relays-${LocalAppSessionKey.current}")

@Composable
private fun PrivateRelaysViewModel.readyRoute(): NetworkRoute? {
    val state by route.collectAsStateWithLifecycle()
    return state.route.takeIf { state.phase == RoutePhase.Ready }
}

@Composable
internal fun MyRelaysPage(
    onOpen: (String) -> Unit,
    viewModel: PrivateRelaysViewModel = privateRelaysViewModel(),
    publicRelays: LazyListScope.() -> Unit,
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle(initialValue = emptyList())
    PrivateRelayList(entries, viewModel.readyRoute(), onOpen, viewModel::add, viewModel::remove, publicRelays)
}

/** The feed picker opens rooms directly. Private addresses never become public feed sources. */
@Composable
internal fun PrivateRelayShortcuts(
    onOpen: (String) -> Unit,
    viewModel: PrivateRelaysViewModel = privateRelaysViewModel(),
    selectedRoom: String? = null,
    heading: @Composable () -> Unit,
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle(initialValue = emptyList())
    PrivateRelayShortcutRows(entries, viewModel.readyRoute(), onOpen, selectedRoom, heading)
}

@Composable
internal fun PrivateRelayShortcutRows(
    entries: List<PrivateRelayEntry>,
    route: NetworkRoute?,
    onOpen: (String) -> Unit,
    selectedRoom: String? = null,
    heading: @Composable () -> Unit,
) {
    if (entries.none { it.saved }) return
    heading()
    for (entry in entries) {
        if (entry.saved) {
            PrivateRelayLink(
                entry, route, onOpen,
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(12.dp)),
                shortcut = true, selected = selectedRoom == entry.url,
            )
        }
    }
}

@Composable
private fun PrivateRelayLink(
    entry: PrivateRelayEntry,
    route: NetworkRoute?,
    onOpen: (String) -> Unit,
    modifier: Modifier,
    shortcut: Boolean = false,
    selected: Boolean = false,
) {
    val required = remember(entry.url) { PrivateRelayAddress.parse(entry.url)?.route }
    val enabled = entry.saved && route != null && route == required
    val status = when {
        !entry.saved -> "Relay removed · Draft saved"
        required == null -> RoomStatus.Unavailable.label
        route == null -> RoomStatus.Connecting.label
        route != required -> if (required == NetworkRoute.Tor) RoomStatus.RequiresTor.label else RoomStatus.RequiresDirect.label
        entry.draft != null -> "Resume draft"
        else -> "Open room"
    }
    Row(
        modifier.background(if (selected) Brand.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(enabled = enabled, onClickLabel = "Open private room") { onOpen(entry.url) }
            .heightIn(min = 48.dp)
            .padding(horizontal = if (shortcut) 16.dp else 0.dp, vertical = Spacing.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (shortcut) {
            Icon(Icons.Filled.Lock, null, Modifier.size(18.dp), tint = Text3)
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(entry.url, color = if (selected) Brand else TextPrimary, style = AppTextStyles.body)
            Text(status, style = AppTextStyles.bodySmall, color = if (enabled) Brand else TextSecondary)
        }
        if (selected) Icon(Icons.Filled.Check, "Selected", Modifier.size(18.dp), tint = Brand)
    }
}

@Composable
internal fun Modifier.focusAfterSave(container: FocusRequester): Modifier {
    // Older Android versions can refocus the first field immediately after clearFocus().
    // Give touch input somewhere to move focus without adding a stop to Tab navigation.
    val input = LocalInputModeManager.current
    return focusRequester(container)
        .focusProperties { canFocus = input.inputMode == InputMode.Touch }
        .focusTarget()
}

@Composable
internal fun PrivateRelayList(
    entries: List<PrivateRelayEntry>,
    route: NetworkRoute?,
    onOpen: (String) -> Unit,
    add: suspend (PrivateRelayAddress) -> Unit,
    remove: suspend (PrivateRelayEntry) -> Unit,
    publicRelays: LazyListScope.() -> Unit = {},
) {
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<PrivateRelayEntry?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val notice = LocalShowSnackbar.current
    val listFocus = remember { FocusRequester() }
    fun edit(block: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice("Couldn’t update private relays")
            } finally {
                saving = false
            }
        }
    }

    val side = AppType.card.side
    LazyColumn(
        Modifier.fillMaxSize().background(Background).navigationBarsPadding().imePadding().focusAfterSave(listFocus),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        publicRelays()
        item(key = "private-heading") {
            HorizontalDivider(Modifier.padding(vertical = Spacing.medium), color = BorderFaint)
            Column(Modifier.padding(horizontal = side)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(16.dp), tint = Text3)
                    Spacer(Modifier.width(Spacing.small))
                    Text("PRIVATE RELAYS", Modifier.semantics { heading() }, color = Text3,
                        style = AppTextStyles.caption, fontWeight = FontWeight.SemiBold)
                }
                Text("On this phone, a mesh VPN or Tor", Modifier.padding(vertical = Spacing.small),
                    color = TextPrimary, style = AppTextStyles.body)
                Text("Open a relay to read and post there. Addresses and drafts are saved on this device for this account.",
                    color = TextSecondary, style = AppTextStyles.body)
                Text("The operator and anyone with read access can see your signed posts. The relay can forward them elsewhere.",
                    Modifier.padding(vertical = Spacing.medium), color = TextSecondary, style = AppTextStyles.bodySmall)
            }
        }
        item(key = "private-address") {
            Column(Modifier.padding(horizontal = side)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; invalid = false },
                    singleLine = true,
                    enabled = !saving,
                    isError = invalid,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    textStyle = AppTextStyles.body.copy(color = TextPrimary),
                    label = { Text("Private relay address", style = AppTextStyles.bodySmall) },
                    placeholder = { Text("ws://127.0.0.1:4869", style = AppTextStyles.bodySmall, color = TextSecondary) },
                )
                Text(
                    if (invalid) "Use localhost, a Tailscale IP, a device name without its domain or a v3 ws://…onion address."
                    else "On Direct, use localhost, a Tailscale IP or a short MagicDNS name, e.g. relay-name:8080. On Tor, use ws://…onion.",
                    Modifier.padding(top = Spacing.small), style = AppTextStyles.bodySmall,
                    color = if (invalid) Error else TextSecondary,
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Connects only when opened",
                        Modifier.weight(1f), color = TextSecondary, style = AppTextStyles.caption)
                    TextButton(enabled = input.isNotBlank() && !saving, onClick = {
                        val address = PrivateRelayAddress.parse(input)
                        if (address == null) {
                            invalid = true
                        } else if (entries.any { it.saved && it.url == address.url }) {
                            notice("Already saved")
                        } else edit {
                            add(address)
                            input = ""
                            listFocus.requestFocus()
                        }
                    }) { Text("Add relay", style = AppTextStyles.body) }
                }
            }
        }
        // The same URL can independently be saved in the public and private lists.
        items(entries, key = { "private:${it.url}" }) { entry ->
            HorizontalDivider(Modifier.padding(horizontal = side), color = BorderFaint)
            Row(Modifier.fillMaxWidth().padding(horizontal = side), verticalAlignment = Alignment.CenterVertically) {
                PrivateRelayLink(entry, route, onOpen, Modifier.weight(1f))
                if (!entry.saved) {
                    TextButton(onClick = { edit { add(requireNotNull(PrivateRelayAddress.parse(entry.url))) } }) {
                        Text("Restore", color = Brand, style = AppTextStyles.bodySmall)
                    }
                }
                IconButton(onClick = { confirm = entry }) {
                    Icon(Icons.Filled.DeleteOutline, if (entry.saved) "Remove relay" else "Delete draft", tint = TextSecondary)
                }
            }
        }
    }

    confirm?.let { entry ->
        AlertDialog(
            onDismissRequest = { confirm = null }, containerColor = Surface1,
            title = { Text(if (entry.saved) "Remove private relay?" else "Delete saved draft?", color = TextPrimary) },
            text = {
                Column {
                    Text(entry.url, color = TextSecondary)
                    if (entry.saved && entry.draft != null) {
                        Text("Your draft stays here until you restore the relay or delete the draft.", color = TextSecondary)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel", color = TextSecondary) } },
            confirmButton = {
                TextButton(onClick = { edit { remove(entry); confirm = null } }) {
                    Text(if (entry.saved) "Remove" else "Delete", color = Like)
                }
            },
        )
    }
}
