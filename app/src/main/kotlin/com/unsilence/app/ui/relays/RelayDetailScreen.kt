package com.unsilence.app.ui.relays

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.OnAccent
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.shared.rememberWriteAwareDismiss
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.unsilence.app.data.relay.Reachability
import com.unsilence.app.data.relay.RelayActivitySnapshot
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.memory.RelayConfig
import com.unsilence.app.data.relay.EyesAlliance
import com.unsilence.app.data.relay.CountryStatus
import com.unsilence.app.data.relay.RelayDirectory
import com.unsilence.app.data.relay.RelayDirectoryEntry
import com.unsilence.app.data.relay.isOnionRelay
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.ui.feed.AvatarImage
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.shared.NostrAddressDisplay
import com.unsilence.app.ui.shared.SelfDeclaredNostrAddressText
import com.unsilence.app.ui.shared.selfDeclaredNostrAddressPresentation
import com.unsilence.app.ui.theme.BorderFaint
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.BrandSoft
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Mint
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Zap
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip19Bech32.toNpub

/**
 * §05 Relay detail page. Everything about ONE relay on one screen: device-fetched NIP-11
 * (the authority — PERSPECTIVE RULE), an honest reachability verdict from THIS device, a
 * live latency probe, supported NIPs, and operator policy. Read-only here; Browse + the
 * sticky action footer land in the next commit. Reuses the shared RelayManagementViewModel
 * (activity-scoped) so membership state is consistent with the relay list.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RelayDetailScreen(
    relayUrl: String,
    onDismiss: () -> Unit,
    navigationOwnsBack: Boolean = false,
    onOpenProfile: (pubkeyHex: String) -> Unit = {},
    onBrowse: (url: String, label: String) -> Unit = { _, _ -> },
    viewModel: RelayManagementViewModel = hiltViewModel(
        key = "relay-management-${LocalAppSessionKey.current}",
    ),
) {
    val dismiss = rememberWriteAwareDismiss(viewModel.pendingEdits, navigationOwnsBack, onDismiss)
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    val history by viewModel.relayHistory.collectAsStateWithLifecycle()
    val activity = history.collectActivity()
    var entry by remember(relayUrl, history) { mutableStateOf<RelayDirectoryEntry?>(null) }
    var loading by remember(relayUrl, history) { mutableStateOf(true) }
    LaunchedEffect(relayUrl, history) {
        loading = true
        entry = viewModel.loadRelayDetail(relayUrl)
        loading = false
    }

    // Membership state (drives the sticky footer) — collected from the shared relay VM.
    val readWriteRelays by viewModel.readWriteRelays.collectAsStateWithLifecycle(initialValue = emptyList())
    val favoriteRelays by viewModel.favoriteRelays.collectAsStateWithLifecycle(initialValue = emptyList())
    val blockedRelays by viewModel.blockedRelays.collectAsStateWithLifecycle(initialValue = emptyList())
    val norm = remember(relayUrl) { normalizeRelayEndpoint(relayUrl) ?: relayUrl }
    val memberConfig = readWriteRelays.firstOrNull { normalizeRelayEndpoint(it.url) == norm }
    val isFavorite = favoriteRelays.any { it.url != null && normalizeRelayEndpoint(it.url!!) == norm }
    val isBlocked = blockedRelays.any { normalizeRelayEndpoint(it) == norm }
    var showBlockConfirm by remember { mutableStateOf(false) }
    var showRemoveConfirm by remember { mutableStateOf(false) }
    val label = entry?.name?.takeIf { it.isNotBlank() } ?: relayHost(relayUrl)

    Box(modifier = Modifier.fillMaxSize().background(Background)) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ── Top bar ──────────────────────────────────────────────────────
            Box(modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(Sizing.topBarHeight).padding(horizontal = Spacing.small),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = dismiss) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextPrimary, modifier = Modifier.size(22.dp))
                    }
                    Text("Relay", color = TextPrimary, style = AppTextStyles.subheading, fontWeight = FontWeight.SemiBold)
                }
            }

            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            ) {
                val e = entry
                // ── Hero ─────────────────────────────────────────────────────
                RelayDetailHero(relayUrl, e, loading) {
                    clipboard.setText(AnnotatedString(relayUrl))
                }

                ReachabilityRow(norm, activity, e)
                if (loading && e == null) {
                    DetailSkeleton()
                } else if (e != null) {
                    StatsStrip(e)
                    if (!e.description.isNullOrBlank()) {
                        DetailSection("About") {
                            Text(e.description!!, color = TextSecondary, fontSize = 13.5f.appSp, lineHeight = 20.appSp)
                        }
                    }
                    if (e.supportedNips.isNotEmpty()) {
                        DetailSection("Supported features") { NipChips(e.supportedNips) }
                    }
                    DetailSection("Policy") {
                        PolicyRows(e)
                        e.operatorPubkey?.let { op ->
                            OperatorRow(op, viewModel) { onOpenProfile(op) }
                        }
                    }
                    Spacer(Modifier.height(40.dp))
                }
            }

            RelayDetailFooter(
                relayLabel = label,
                memberConfig = memberConfig,
                isFavorite = isFavorite,
                isBlocked = isBlocked,
                onBrowse = { onBrowse(relayUrl, label) },
                onAdd = { viewModel.addReadWriteRelay(relayUrl) },
                onSetMarker = { m -> memberConfig?.let { viewModel.setRelayMarker(it, m) } },
                onRemoveMember = { showRemoveConfirm = true },
                onToggleFavorite = { if (isFavorite) viewModel.removeFavoriteRelay(relayUrl) else viewModel.addFavoriteRelay(relayUrl) },
                onBlock = { showBlockConfirm = true },
                onUnblock = { viewModel.removeBlockedRelay(relayUrl) },
                onCopyUrl = { clipboard.setText(AnnotatedString(relayUrl.removeSuffix("/"))) },
                onShare = { shareText(context, relayUrl.removeSuffix("/")) },
            )
        }
    }

    if (showBlockConfirm) {
        ConfirmDialog(
            title = "Block this relay?",
            body = "You'll stop receiving events from ${relayHost(relayUrl)} and it's added to your block list.",
            confirmLabel = "Block",
            onConfirm = { showBlockConfirm = false; viewModel.addBlockedRelay(relayUrl) },
            onDismiss = { showBlockConfirm = false },
        )
    }
    if (showRemoveConfirm) {
        ConfirmDialog(
            title = "Remove from my relays?",
            body = "${relayHost(relayUrl)} will be removed from your relay list.",
            confirmLabel = "Remove",
            onConfirm = { showRemoveConfirm = false; viewModel.removeReadWriteRelay(relayUrl) },
            onDismiss = { showRemoveConfirm = false },
        )
    }
}

@Composable
private fun RelayDetailHero(url: String, e: RelayDirectoryEntry?, loading: Boolean, onCopy: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.medium, vertical = Spacing.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RelayIcon(e?.icon, Modifier.size(50.dp))
        Spacer(Modifier.width(Spacing.medium))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = e?.name ?: relayHost(url),
                color = TextPrimary,
                style = AppTextStyles.heading,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = url.removeSuffix("/"),
                    color = TextSecondary,
                    style = AppTextStyles.footnote,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                com.unsilence.app.ui.common.TouchTarget(onClick = onCopy) {
                    Icon(
                        Icons.Filled.ContentCopy,
                        contentDescription = "Copy URL",
                        tint = Text3,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ReachabilityRow(url: String, activity: RelayActivitySnapshot, entry: RelayDirectoryEntry? = null) {
    val result = activity.entries[url]
    val color = if (result != null) Mint else TextSecondary
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.medium)
            .clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.10f))
            .padding(horizontal = Spacing.medium, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(activity.status(url, entry?.reachability), color = color, style = AppTextStyles.body, fontWeight = FontWeight.SemiBold)
        if (activity.route == NetworkRoute.Tor) {
            val path = if (isOnionRelay(url)) "Onion service" else "Tor exit to the public address"
            Text(path, color = TextSecondary, style = AppTextStyles.footnote)
        }
        if (entry?.monitorPubkeys?.isNotEmpty() == true) {
            Text("Seen by a relay monitor", color = TextSecondary, style = AppTextStyles.footnote)
        }
        if (entry?.reachability == Reachability.AUTH_WALL && !entry.auth) {
            Text("Access restrictions reported", color = TextSecondary, style = AppTextStyles.footnote)
        }
        result?.readAt?.let {
            Text("Last read ${activityAge(activity.now, it)}", color = TextSecondary, style = AppTextStyles.footnote)
        }
        result?.publishedAt?.let {
            Text("Last publish accepted ${activityAge(activity.now, it)}", color = TextSecondary, style = AppTextStyles.footnote)
        }
    }
}

/** [latency · NIPs · you-follow]. The doc's "30d uptime" cell is dropped — no honest source
 *  (the monitor schema carries no uptime field; fabricating one would lie). */
@Composable
private fun StatsStrip(e: RelayDirectoryEntry) {
    val rtt = e.ourRttMs ?: e.monitorRttMs
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.medium, vertical = Spacing.medium)
            .clip(RoundedCornerShape(12.dp))
            .background(Surface1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatCell(Modifier.weight(1f), if (rtt != null) "$rtt" else "—", "ms", if (e.ourRttMs != null) "Device handshake" else "Monitor latency", if (rtt != null) latencyTier(rtt) else Text3)
        StatDivider()
        StatCell(Modifier.weight(1f), "${e.supportedNips.size}", null, "NIPs", TextPrimary)
        StatDivider()
        StatCell(Modifier.weight(1f), "${e.followsUsing}", null, "You follow", TextPrimary)
    }
}

@Composable
private fun StatCell(modifier: Modifier, value: String, unit: String?, label: String, valueColor: Color) {
    Column(modifier = modifier.padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, color = valueColor, fontSize = 20.appSp, fontWeight = FontWeight.SemiBold)
            if (unit != null) Text(unit, color = valueColor, fontSize = 10.appSp, modifier = Modifier.padding(start = 1.dp, bottom = 2.dp))
        }
        Spacer(Modifier.height(3.dp))
        Text(label, color = Text3, style = AppTextStyles.caption)
    }
}

@Composable
private fun StatDivider() {
    Box(modifier = Modifier.height(34.dp).width(1.dp).background(BorderFaint))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NipChips(nips: Set<Int>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        nips.sorted().forEach { nip ->
            val label = NIP_LABELS[nip]
            NipChip(text = if (label != null) "NIP-$nip $label" else "NIP-$nip", highlighted = label != null)
        }
    }
}

@Composable
private fun NipChip(text: String, highlighted: Boolean) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (highlighted) BrandSoft else Surface1)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(text, color = if (highlighted) Brand else TextSecondary, style = AppTextStyles.footnote, fontWeight = if (highlighted) FontWeight.Medium else FontWeight.Normal)
    }
}

@Composable
private fun PolicyRows(e: RelayDirectoryEntry) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val (payValue, payColor) = when {
            e.payment && e.feeMsats != null -> "${e.feeMsats / 1000} sats" to Zap
            e.payment -> "Required" to Zap
            else -> "Free" to Mint
        }
        PolicyRow("Payment", payValue, payColor)
        PolicyRow("Auth required", if (e.auth) "Yes" else "No", if (e.auth) Zap else TextSecondary)
        if (!e.software.isNullOrBlank()) {
            val sw = remember(e.software) { cleanSoftware(e.software!!) }
            val ver = e.version?.takeIf { it.isNotBlank() && !sw.contains(it, ignoreCase = true) }
            PolicyRow("Software", listOfNotNull(sw, ver).joinToString(" "), TextSecondary)
        }
        MonitorLocationRow(e)
    }
}

/** Optional endpoint observation, never a privacy verdict or operator jurisdiction. */
@Composable
internal fun MonitorLocationRow(entry: RelayDirectoryEntry) {
    var showInfo by remember(entry.url) { mutableStateOf(false) }
    var nowSeconds by remember(entry) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    LifecycleResumeEffect(entry) {
        nowSeconds = System.currentTimeMillis() / 1000L
        onPauseOrDispose { }
    }
    val code = RelayDirectory.normalizeCountryCode(entry.countryCode)
    val country = remember(code) {
        code?.let { java.util.Locale("", it).getDisplayCountry(java.util.Locale.ENGLISH) } ?: "Unknown"
    }
    val status = RelayDirectory.countryStatus(entry, nowSeconds)
    val qualification = when (status) {
        CountryStatus.UNKNOWN -> "unverified"
        CountryStatus.STALE -> "older report"
        CountryStatus.CONFLICTING -> "monitors disagree"
        CountryStatus.REPORTED -> when (RelayDirectory.eyesAlliance(code)) {
            EyesAlliance.FIVE -> "Five Eyes"
            EyesAlliance.NINE -> "Nine Eyes"
            EyesAlliance.FOURTEEN -> "14 Eyes"
            EyesAlliance.NONE -> "outside 14 Eyes"
            EyesAlliance.UNKNOWN -> "unknown"
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "About relay location") {
            nowSeconds = System.currentTimeMillis() / 1000L
            showInfo = true
        }.padding(vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Monitor-reported location", color = TextSecondary, style = AppTextStyles.bodySmall, modifier = Modifier.weight(1f))
            Icon(Icons.Default.Info, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(16.dp))
        }
        Text(
            "$country · $qualification",
            color = TextSecondary, style = AppTextStyles.bodySmall,
        )
    }
    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text("About relay location") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("A monitor's IP-location estimate may identify a hosting or CDN endpoint, not the operator or its legal jurisdiction. Outside 14 Eyes is not a privacy guarantee.")
                    Text("Location: $country · $qualification")
                    entry.countryMonitorPubkey?.let { Text("Reporting monitor: $it") }
                    if (entry.countryObservedAt > 0) {
                        val observed = runCatching { java.time.Instant.ofEpochSecond(entry.countryObservedAt).toString() }.getOrDefault("Unknown")
                        Text("Observed: $observed")
                    }
                    Text("The discovery filter includes only sourced reports from the last 24 hours without conflicting countries. Location never controls automatic relay connections.")
                }
            },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("Close") } },
            containerColor = Surface1,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
        )
    }
}

/** NIP-11 `software` is often a repo URL (e.g. "git+https://github.com/hoytech/strfry.git").
 *  Show its readable name ("strfry") rather than dumping the URL; bare names pass through. */
private fun cleanSoftware(software: String): String {
    val token = software.trim().substringBefore(' ')
    val s = token.removePrefix("git+").trimEnd('/')
    return if (s.startsWith("http://") || s.startsWith("https://"))
        s.substringAfterLast('/').removeSuffix(".git").ifBlank { software }
    else software
}

/** Self-declared operator (NIP-11 `pubkey`), depicted like a feed author: avatar + name +
 *  neutral, self-declared Nostr address. Resolves the npub to a profile once the kind-0 lands;
 *  taps open the profile. Neither the profile handle nor the NIP-11 self-ID proves that this
 *  account verifiably operates the relay (self-ID ≠ verification). */
@Composable
private fun OperatorRow(pubkeyHex: String, viewModel: RelayManagementViewModel, onOpen: () -> Unit) {
    val profile by viewModel.operatorProfileFlow(pubkeyHex).collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(pubkeyHex) { viewModel.fetchOperatorProfile(pubkeyHex) }
    val npub = remember(pubkeyHex) { runCatching { pubkeyHex.hexToByteArray().toNpub() }.getOrNull() }
    val name = profile?.displayName?.takeIf { it.isNotBlank() }
        ?: profile?.name?.takeIf { it.isNotBlank() }
        ?: npub?.let { shortNpub(it) }
        ?: shortNpub(pubkeyHex)
    val nostrAddress = remember(profile?.nip05) {
        selfDeclaredNostrAddressPresentation(profile?.nip05, NostrAddressDisplay.DOMAIN)
    }
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // "Operator" label takes the left slack so the author chip right-aligns like the KV rows.
        Text("Operator", color = TextSecondary, style = AppTextStyles.bodySmall, modifier = Modifier.weight(1f))
        AvatarImage(pubkey = pubkeyHex, picture = profile?.picture, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(7.dp))
        Text(
            name,
            color = TextPrimary,
            style = AppTextStyles.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 150.dp),
        )
        if (nostrAddress != null) {
            Spacer(Modifier.width(4.dp))
            SelfDeclaredNostrAddressText(
                pubkey = pubkeyHex,
                presentation = nostrAddress,
                fontSize = 13.appSp,
                modifier = Modifier.widthIn(max = 130.dp),
            )
        }
    }
}

@Composable
private fun PolicyRow(key: String, value: String, valueColor: Color, onClick: (() -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(key, color = TextSecondary, style = AppTextStyles.bodySmall, modifier = Modifier.weight(1f))
        Text(value, color = valueColor, style = AppTextStyles.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DetailSection(label: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.medium, vertical = Spacing.small)) {
        Text(label.uppercase(), color = Text3, style = AppTextStyles.caption, fontWeight = FontWeight.Medium, letterSpacing = 0.8.appSp)
        Spacer(Modifier.height(Spacing.small))
        content()
    }
}

@Composable
private fun DetailSkeleton() {
    Column(modifier = Modifier.fillMaxWidth().padding(Spacing.medium)) {
        repeat(4) {
            Box(modifier = Modifier.fillMaxWidth().height(if (it == 0) 56.dp else 38.dp).clip(RoundedCornerShape(10.dp)).background(Surface1))
            Spacer(Modifier.height(Spacing.small))
        }
    }
}

private fun relayHost(url: String): String =
    url.removePrefix("wss://").removePrefix("ws://").removeSuffix("/")

private fun shortNpub(npub: String): String =
    if (npub.length > 18) "${npub.take(10)}…${npub.takeLast(6)}" else npub

private val NIP_LABELS = mapOf(50 to "Search", 65 to "Outbox", 42 to "Auth")

// ── Sticky action footer ──────────────────────────────────────────────────────

/** §05 sticky footer: Browse-this-relay's-feed (drops into the single-relay feed we already
 *  have) + membership actions — Add/R-W editor, favorite star, block, and an overflow for
 *  copy/share. All actions publish through the existing relay-list repository paths. */
@Composable
private fun RelayDetailFooter(
    relayLabel: String,
    memberConfig: RelayConfig?,
    isFavorite: Boolean,
    isBlocked: Boolean,
    onBrowse: () -> Unit,
    onAdd: () -> Unit,
    onSetMarker: (String?) -> Unit,
    onRemoveMember: () -> Unit,
    onToggleFavorite: () -> Unit,
    onBlock: () -> Unit,
    onUnblock: () -> Unit,
    onCopyUrl: () -> Unit,
    onShare: () -> Unit,
) {
    var rwEditorOpen by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    if (memberConfig == null) rwEditorOpen = false

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Surface1)
            .navigationBarsPadding()
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
    ) {
        // Browse → single-relay feed
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Surface2)
                .clickable(onClick = onBrowse),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Brand, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Browse $relayLabel's feed", color = Brand, style = AppTextStyles.body, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(Spacing.small))

        // Inline R/W editor (when a member and the membership pill is tapped)
        AnimatedVisibility(visible = rwEditorOpen && memberConfig != null) {
            val readOn = memberConfig?.marker != "write"
            val writeOn = memberConfig?.marker != "read"
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Reads / writes", color = TextSecondary, style = AppTextStyles.bodySmall, modifier = Modifier.weight(1f))
                RwPill("R", readOn) { val n = !readOn; if (n || writeOn) onSetMarker(rwMarkerOf(n, writeOn)) }
                Spacer(Modifier.width(4.dp))
                RwPill("W", writeOn) { val n = !writeOn; if (readOn || n) onSetMarker(rwMarkerOf(readOn, n)) }
                Spacer(Modifier.width(14.dp))
                Text("Remove", color = Like, style = AppTextStyles.bodySmall, fontWeight = FontWeight.Medium, modifier = Modifier.clickable(onClick = onRemoveMember))
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            // Membership pill (primary)
            val isMember = memberConfig != null
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isMember) Surface2 else Brand)
                    .clickable { if (isMember) rwEditorOpen = !rwEditorOpen else onAdd() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (isMember) markerStateLabel(memberConfig?.marker) else "Add to my relays",
                    color = if (isMember) TextPrimary else OnAccent,
                    style = AppTextStyles.body,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.width(Spacing.small))
            FooterIconButton(Icons.Filled.StarBorder.let { if (isFavorite) Icons.Filled.Star else it }, if (isFavorite) Zap else TextSecondary, "Favorite", onToggleFavorite)
            Spacer(Modifier.width(Spacing.small))
            FooterIconButton(Icons.Filled.Block, if (isBlocked) Like else TextSecondary, "Block", { if (isBlocked) onUnblock() else onBlock() })
            Spacer(Modifier.width(Spacing.small))
            Box {
                FooterIconButton(Icons.Filled.MoreVert, TextSecondary, "More", { showMenu = true })
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(text = { Text("Copy URL", color = TextPrimary, style = AppTextStyles.body) }, onClick = { showMenu = false; onCopyUrl() })
                    DropdownMenuItem(text = { Text("Share", color = TextPrimary, style = AppTextStyles.body) }, onClick = { showMenu = false; onShare() })
                }
            }
        }
    }
}

@Composable
private fun FooterIconButton(icon: ImageVector, tint: Color, desc: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(Surface2).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = desc, tint = tint, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun ConfirmDialog(title: String, body: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel, color = Like) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) } },
        title = { Text(title, color = TextPrimary) },
        text = { Text(body, color = TextSecondary) },
        containerColor = Surface1,
    )
}

private fun markerStateLabel(marker: String?): String = when (marker) {
    "read" -> "Read only ✓"
    "write" -> "Write only ✓"
    else -> "Read & write ✓"
}

private fun rwMarkerOf(read: Boolean, write: Boolean): String? = when {
    read && write -> null
    read -> "read"
    else -> "write"
}

private fun shareText(context: android.content.Context, text: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_TEXT, text)
    }
    runCatching { context.startActivity(android.content.Intent.createChooser(intent, null)) }
}
