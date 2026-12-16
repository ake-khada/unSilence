package com.unsilence.app.ui.profile

import com.unsilence.app.data.network.transport.NetworkRouteOwner
import androidx.compose.material.icons.filled.Shield
import com.unsilence.app.ui.settings.connectionLabel
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.OnAccent
import com.unsilence.app.ui.theme.Background
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Drafts
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.BuildConfig
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.drafts.DraftsViewModel
import com.unsilence.app.ui.feed.AvatarImage
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.BorderFaint
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Mint
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.Text4
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.appSp

enum class SettingsPage { APPEARANCE, THEME, CONNECTION, RELAYS, MEDIA_UPLOADS, MEDIA_DATA, ZAPS, FILTERS, DRAFTS, EMOJIS, SOCIAL_GRAPH, KEYS, CONSOLE, LICENCES }

@Composable
internal fun SettingsScreen(
    onDismiss: () -> Unit,
    onLogout: () -> Unit,
    onEditProfile: () -> Unit,
    onOpen: (SettingsPage) -> Unit,
    theme: AppTheme,
    routes: NetworkRouteOwner,
    navigationOwnsBack: Boolean = false,
    viewModel: SettingsViewModel = hiltViewModel(
        key = "settings-${LocalAppSessionKey.current}",
    ),
    draftsViewModel: DraftsViewModel = hiltViewModel(
        key = "drafts-settings-${LocalAppSessionKey.current}",
    ),
) {
    BackHandler(enabled = !navigationOwnsBack, onBack = onDismiss)
    var showLogoutConfirm by remember { mutableStateOf(false) }
    val drafts by draftsViewModel.drafts.collectAsStateWithLifecycle()
    // One-shot snapshots, read on open (lean — no ticker).
    val profile = remember(viewModel) { viewModel.ownProfile() }
    val onlineCount = remember(viewModel) { viewModel.onlineRelayCount() }

    Box(modifier = Modifier.fillMaxSize().background(Background)) {
        Column(modifier = Modifier.fillMaxSize()) {

            // ── Title bar ── (gesture-dismissed; no back arrow) ─────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .heightIn(min = Sizing.topBarHeight)
                    .padding(horizontal = AppType.card.relative(18.dp)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Settings",
                    color = TextPrimary,
                    fontSize = 19.appSp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Column(modifier = Modifier.weight(1f).navigationBarsPadding().verticalScroll(rememberScrollState())) {

                // ── Account card ───────────────────────────────────────────────
                // Tap → Edit Profile (the account hub's real action). The profile page keeps
                // a de-emphasized "Edit Profile" entry too. PHASE: also home for Keys when it ships.
                Row(
                    modifier = Modifier
                        .padding(horizontal = AppType.card.relative(14.dp))
                        .padding(top = Spacing.small, bottom = Spacing.small)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surface1)
                        .border(1.dp, BorderFaint, RoundedCornerShape(14.dp))
                        .clickable(onClick = onEditProfile)
                        .padding(horizontal = AppType.card.relative(14.dp), vertical = AppType.card.relative(13.dp)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AvatarImage(
                        pubkey = viewModel.ownPubkey ?: "",
                        picture = profile?.picture,
                        modifier = Modifier.size(AppType.card.relative(40.dp)),   // layout size comes from modifier, not sizeDp
                        sizeDp = AppType.card.relative(40.dp),
                    )
                    Spacer(Modifier.width(AppType.card.side))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = profile?.displayName?.takeIf { it.isNotBlank() }
                                ?: profile?.name?.takeIf { it.isNotBlank() }
                                ?: "Your profile",
                            color = TextPrimary,
                            style = AppTextStyles.body,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        Text(
                            text = viewModel.ownNpub?.let { "${it.take(12)}…${it.takeLast(6)}" } ?: "",
                            color = Text3,
                            fontSize = 10.appSp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = Text3, modifier = Modifier.size(AppType.card.relative(16.dp)))
                }

                GroupLabel("Interface")
                SettingsRow(Icons.Filled.TextFields, "Size", "Text, icons and spacing", value = AppType.size.name) {
                    onOpen(SettingsPage.APPEARANCE)
                }
                SettingsRow(Icons.Filled.DarkMode, "Theme", "App colors", value = theme.name) {
                    onOpen(SettingsPage.THEME)
                }

                // ── NETWORK ────────────────────────────────────────────────────
                GroupLabel("Network")
                val route by routes.state.collectAsStateWithLifecycle()
                SettingsRow(Icons.Filled.Shield, "Connection", route.connectionLabel) {
                    onOpen(SettingsPage.CONNECTION)
                }
                SettingsRow(Icons.Filled.Dns, "Relays", "Where your notes are published & read",
                    badge = if (onlineCount > 0) "$onlineCount online" else null) { onOpen(SettingsPage.RELAYS) }
                SettingsRow(Icons.Filled.PhotoLibrary, "Media uploads", "Where images & video are hosted") { onOpen(SettingsPage.MEDIA_UPLOADS) }

                // ── WALLET ─────────────────────────────────────────────────────
                GroupLabel("Wallet")
                SettingsRow(Icons.Filled.ElectricBolt, "Zaps", "Default amount & wallet connection") { onOpen(SettingsPage.ZAPS) }

                // ── CONTENT & SAFETY ───────────────────────────────────────────
                GroupLabel("Content & safety")
                SettingsRow(Icons.Filled.Security, "Filters", "Mute words, hide unwanted content") { onOpen(SettingsPage.FILTERS) }
                SettingsRow(Icons.Filled.PhotoLibrary, "Media & data", "Autoplay, images & link previews") { onOpen(SettingsPage.MEDIA_DATA) }
                SettingsRow(
                    Icons.Filled.Drafts,
                    "Drafts",
                    "Saved notes for this account",
                    badge = drafts.takeIf { it.isNotEmpty() }?.size?.toString(),
                ) { onOpen(SettingsPage.DRAFTS) }
                SettingsRow(Icons.Filled.EmojiEmotions, "Custom emojis", "Manage your emoji packs") { onOpen(SettingsPage.EMOJIS) }
                SettingsRow(Icons.Filled.AccountTree, "Social graph", "Web-of-trust provider and coverage") { onOpen(SettingsPage.SOCIAL_GRAPH) }

                // ── ADVANCED ───────────────────────────────────────────────────
                GroupLabel("Advanced")
                SettingsRow(Icons.Filled.Key, "Keys", "Public key, signer, and recovery") { onOpen(SettingsPage.KEYS) }
                SettingsRow(Icons.Filled.Code, "Console", "Relay, store, and log diagnostics") { onOpen(SettingsPage.CONSOLE) }
                SettingsRow(Icons.Filled.Info, "Open-source licences", "Libraries, credits and source links") { onOpen(SettingsPage.LICENCES) }

                // ── Danger zone ────────────────────────────────────────────────
                Column(modifier = Modifier.padding(horizontal = AppType.card.relative(18.dp)).padding(top = Spacing.large)) {
                    HorizontalDivider(color = BorderFaint)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showLogoutConfirm = true }
                            .padding(top = Spacing.medium, bottom = Spacing.micro),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AppType.card.relative(10.dp)),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Logout, null, tint = Like, modifier = Modifier.size(AppType.card.relative(17.dp)))
                        Text("Log out", color = Like, style = AppTextStyles.body, fontWeight = FontWeight.Medium)
                    }
                    Text(
                        text = "unSilence v${BuildConfig.VERSION_NAME}",
                        color = Text4,
                        fontSize = 9.5.appSp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 14.dp, bottom = Spacing.xl),
                    )
                }
            }
        }
    }

    if (showLogoutConfirm) {
        LogoutConfirmSheet(
            onConfirm = { showLogoutConfirm = false; onLogout() },
            onDismiss = { showLogoutConfirm = false },
        )
    }
}

@Composable
private fun GroupLabel(text: String) {
    Text(
        text = text.uppercase(),
        color = Text3,
        fontSize = 9.5.appSp,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 1.5.appSp,
        modifier = Modifier.padding(horizontal = AppType.card.relative(20.dp)).padding(top = 16.dp, bottom = 7.dp),
    )
}

@Composable
private fun SettingsRow(
    icon: ImageVector,
    title: String,
    description: String,
    badge: String? = null,
    value: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = AppType.card.relative(18.dp), vertical = AppType.card.relative(11.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(AppType.card.relative(30.dp))
                .clip(RoundedCornerShape(9.dp))
                .background(Surface2),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = TextPrimary, modifier = Modifier.size(AppType.card.relative(16.dp)))
        }
        Spacer(Modifier.width(AppType.card.relative(14.dp)))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, style = AppTextStyles.body, fontWeight = FontWeight.Medium)
            Text(description, color = Text3, fontSize = 11.5.appSp, modifier = Modifier.padding(top = 2.dp))
        }
        if (badge != null) {
            Text(
                text = badge,
                color = Mint,
                fontSize = 9.appSp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Mint.copy(alpha = 0.10f))
                    .border(1.dp, Mint.copy(alpha = 0.25f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(Spacing.small))
        }
        if (value != null) {
            Spacer(Modifier.width(AppType.card.gap))
            Text(value, color = TextSecondary, style = AppTextStyles.footnote)
            Spacer(Modifier.width(AppType.card.inlineGap))
        }
        Icon(Icons.Filled.ChevronRight, null, tint = TextSecondary, modifier = Modifier.size(AppType.card.relative(15.dp)))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogoutConfirmSheet(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.large, vertical = Spacing.small)) {
            Text("Log out?", color = TextPrimary, style = AppTextStyles.heading, fontWeight = FontWeight.SemiBold)
            Text(
                "You'll need your key to sign back in. Your notes stay on the relays.",
                color = TextSecondary,
                style = AppTextStyles.bodySmall,
                modifier = Modifier.padding(top = Spacing.small),
            )
            Spacer(Modifier.height(Spacing.large))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Like)
                    .clickable(onClick = onConfirm)
                    .padding(vertical = 13.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text("Log out", color = OnAccent, style = AppTextStyles.body, fontWeight = FontWeight.SemiBold)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onDismiss)
                    .padding(vertical = 13.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text("Cancel", color = TextSecondary, style = AppTextStyles.body)
            }
            Spacer(Modifier.height(Spacing.large))
        }
    }
}
