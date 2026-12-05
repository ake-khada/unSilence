package com.unsilence.app.ui.profile

import com.unsilence.app.ui.theme.AppColors
import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.OnAccent
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.shared.rememberWriteAwareDismiss
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.material3.ExperimentalMaterial3Api
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.ui.shared.SettingsSectionLabel
import com.unsilence.app.ui.shared.SegmentedToggle
import com.unsilence.app.data.memory.SensitiveContentMode
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.repository.MuteSyncState
import com.unsilence.app.ui.feed.AvatarImage
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.BrandDeep
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Mint
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.TextSecondary
import com.unsilence.app.ui.theme.Warn
import androidx.compose.runtime.rememberCoroutineScope
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.data.repository.MuteResult
import kotlinx.coroutines.launch

private enum class MuteTab { USERS, WORDS, HASHTAGS }

@Composable
fun FiltersScreen(
    onDismiss: () -> Unit,
    onOpenProfile: (String) -> Unit,
    navigationOwnsBack: Boolean = false,
    viewModel: FiltersViewModel = hiltViewModel(
        key = "filters-${LocalAppSessionKey.current}",
    ),
) {
    rememberWriteAwareDismiss(viewModel.pendingEdits, navigationOwnsBack, onDismiss)
    val muteList by viewModel.muteList.collectAsStateWithLifecycle()
    val sensitiveMode by viewModel.sensitiveContentMode.collectAsStateWithLifecycle()
    val scoreFilter by viewModel.wotScoreFilter.collectAsStateWithLifecycle()
    val hashtagCap by viewModel.hashtagCap.collectAsStateWithLifecycle()
    val publishSafe by viewModel.publishSafe.collectAsStateWithLifecycle()
    val muteSyncState by viewModel.muteSyncState.collectAsStateWithLifecycle()
    val profileVersion by viewModel.profileVersion.collectAsStateWithLifecycle()

    var activeTab by rememberSaveable { mutableStateOf(MuteTab.USERS) }
    var searchQuery by rememberSaveable(activeTab) { mutableStateOf("") }
    var addInput by remember(activeTab) { mutableStateOf("") }
    var showAdded by remember(activeTab) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val showNotice = LocalShowSnackbar.current
    fun updateMute(edit: suspend () -> MuteResult, onSaved: () -> Unit = {}) {
        scope.launch {
            if (edit() == MuteResult.Unavailable) showNotice("Couldn’t save the mute change. Try again.")
            else onSaved()
        }
    }

    // Auto-clear checkmark after 1.2s
    LaunchedEffect(showAdded) {
        if (showAdded) { delay(1200); showAdded = false }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            // ── Top bar ───────────────────────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Background)
                    .statusBarsPadding()
                    .height(Sizing.topBarHeight)
                    .padding(horizontal = Spacing.medium),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Filters",
                    color = TextPrimary,
                    style = AppTextStyles.subheading,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            LazyColumn(modifier = Modifier.fillMaxSize()) {

                // ── Sync status ──────────────────────────────────────
                item {
                    val total = muteList?.totalCount ?: 0
                    val privateCount = muteList?.let {
                        it.privatePubkeys.size + it.privateHashtags.size +
                            it.privateWords.size + it.privateEventIds.size
                    } ?: 0
                    Text(
                        text = "$total mutes" + if (privateCount > 0) " · $privateCount private" else "",
                        color = TextSecondary,
                        style = AppTextStyles.caption,
                        modifier = Modifier.padding(
                            horizontal = Spacing.medium,
                            vertical = Spacing.medium,
                        ),
                    )
                }

                // ── Mute sync warning ────────────────────────────────
                if (!publishSafe) {
                    item {
                        MuteSyncBanner(
                            isAmberMode = viewModel.isAmberMode,
                            state = muteSyncState,
                            onRetry = { viewModel.retryAmberPermissions() },
                            modifier = Modifier.padding(
                                horizontal = Spacing.large,
                                vertical = Spacing.small,
                            ),
                        )
                    }
                }

                item {
                    scoreFilter?.let { filter ->
                        MinimumScoreControl(filter, viewModel::setMinimumWotScore)
                    }
                }

                // ── Sensitive content toggle ─────────────────────────
                item {
                    HorizontalDivider(color = TextPrimary.copy(alpha = 0.08f))
                    SettingsSectionLabel("SENSITIVE CONTENT")
                    SegmentedToggle(
                        current = sensitiveMode,
                        options = SensitiveContentMode.entries,
                        label = { mode -> when (mode) {
                            SensitiveContentMode.HIDE -> "Hide"
                            SensitiveContentMode.BLUR -> "Tap to reveal"
                            SensitiveContentMode.SHOW -> "Show"
                        } },
                        onSelect = viewModel::setSensitiveContentMode,
                    )
                    Spacer(Modifier.height(Spacing.medium))
                    HashtagCapSelector(
                        current = hashtagCap,
                        onSelect = viewModel::setHashtagCap,
                    )
                    Spacer(Modifier.height(Spacing.medium))
                    HorizontalDivider(color = TextPrimary.copy(alpha = 0.08f))
                }

                // ── Mute tabs ────────────────────────────────────────
                item {
                    Spacer(Modifier.height(Spacing.medium))
                    MuteTabRow(muteList, activeTab) { activeTab = it }
                    Spacer(Modifier.height(Spacing.small))
                }

                // ── Search / Add bar ─────────────────────────────────
                item {
                    when (activeTab) {
                        MuteTab.USERS -> SearchBar(searchQuery) { searchQuery = it }
                        MuteTab.WORDS -> AddBar(
                            value = addInput,
                            onValueChange = { addInput = it },
                            onAdd = {
                                val word = addInput.trim()
                                if (word.isNotEmpty()) {
                                    updateMute({ viewModel.muteWord(word) }) {
                                        if (addInput.trim().removePrefix("#") == word) addInput = ""
                                        showAdded = true
                                    }
                                }
                            },
                            placeholder = "Add a word",
                            showAdded = showAdded,
                        )
                        MuteTab.HASHTAGS -> AddBar(
                            value = addInput,
                            onValueChange = { addInput = it.removePrefix("#") },
                            onAdd = {
                                val tag = addInput.trim().removePrefix("#")
                                if (tag.isNotEmpty()) {
                                    updateMute({ viewModel.muteHashtag(tag) }) {
                                        if (addInput.trim().removePrefix("#") == tag) addInput = ""
                                        showAdded = true
                                    }
                                }
                            },
                            placeholder = "Add a hashtag",
                            showAdded = showAdded,
                        )
                    }
                    Spacer(Modifier.height(Spacing.small))
                }

                // ── Tab content ──────────────────────────────────────
                when (activeTab) {
                    MuteTab.USERS -> {
                        // Newest first: mute entries are appended in chronological order
                        // (LinkedHashSet — see MuteList contract), so reverse = most-recent
                        // mute on top. NEVER sort by name/alpha — insertion order is the feature.
                        val allPubkeys = muteList?.let {
                            (it.pubkeys + it.privatePubkeys).toList().reversed()
                        } ?: emptyList()
                        val filtered = if (searchQuery.isBlank()) allPubkeys
                        else allPubkeys.filter { pk ->
                            val profile = viewModel.getProfile(pk)
                            val name = profile?.displayName ?: profile?.name ?: pk
                            name.contains(searchQuery, ignoreCase = true) ||
                                pk.startsWith(searchQuery, ignoreCase = true)
                        }

                        if (filtered.isEmpty()) {
                            item { EmptyLabel(if (searchQuery.isBlank()) "No muted users" else "No matches") }
                        } else {
                            items(filtered, key = { it }) { pubkey ->
                                val profile = remember(pubkey, profileVersion) { viewModel.getProfile(pubkey) }
                                MutedUserRow(
                                    pubkey = pubkey,
                                    profile = profile,
                                    onOpenProfile = onOpenProfile,
                                    onRemove = { updateMute({ viewModel.unmuteUser(pubkey) }) },
                                )
                            }
                        }
                    }
                    MuteTab.WORDS -> {
                        val allWords = muteList?.let {
                            (it.words + it.privateWords).toList().reversed()  // newest first, never alpha
                        } ?: emptyList()

                        if (allWords.isEmpty()) {
                            item { EmptyLabel("No muted words") }
                        } else {
                            items(allWords, key = { "w:$it" }) { word ->
                                MutedTagRow(
                                    text = word,
                                    onRemove = { updateMute({ viewModel.unmuteWord(word) }) },
                                )
                            }
                        }
                    }
                    MuteTab.HASHTAGS -> {
                        val allHashtags = muteList?.let {
                            (it.hashtags + it.privateHashtags).toList().reversed()  // newest first, never alpha
                        } ?: emptyList()

                        if (allHashtags.isEmpty()) {
                            item { EmptyLabel("No muted hashtags") }
                        } else {
                            items(allHashtags, key = { "t:$it" }) { tag ->
                                MutedTagRow(
                                    text = "#$tag",
                                    onRemove = { updateMute({ viewModel.unmuteHashtag(tag) }) },
                                )
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(Spacing.xxl)) }
            }
        }
    }
}

@Composable
private fun HashtagCapSelector(
    current: Int?,
    onSelect: (Int?) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.large),
    ) {
        Text(
            text = "Hide hashtag-stuffed notes",
            color = TextPrimary,
            style = AppTextStyles.body,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = "Hides notes with more than N hashtags",
            color = TextSecondary,
            style = AppTextStyles.caption,
        )
        Spacer(Modifier.height(Spacing.small))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.small),
        ) {
            listOf<Pair<String, Int?>>(
                "Off" to null,
                "3" to 3,
                "5" to 5,
                "10" to 10,
            ).forEach { (label, value) ->
                val selected = current == value
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Surface2)
                        .border(
                            width = 1.dp,
                            color = if (selected) Brand else TextPrimary.copy(alpha = 0.10f),
                            shape = RoundedCornerShape(8.dp),
                        )
                        .clickable { onSelect(value) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (selected) Brand else TextSecondary,
                        style = AppTextStyles.bodySmall,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

// ── Section label ────────────────────────────────────────────────────────

// ── Segmented toggle for sensitive content mode ─────────────────────────

// ── Mute tab row ────────────────────────────────────────────────────────

@Composable
private fun MuteTabRow(muteList: MuteList?, active: MuteTab, onSelect: (MuteTab) -> Unit) {
    val userCount = muteList?.let { it.pubkeys.size + it.privatePubkeys.size } ?: 0
    val wordCount = muteList?.let { it.words.size + it.privateWords.size } ?: 0
    val hashtagCount = muteList?.let { it.hashtags.size + it.privateHashtags.size } ?: 0

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.large),
        horizontalArrangement = Arrangement.spacedBy(Spacing.large),
    ) {
        TabLabel("Users", userCount, active == MuteTab.USERS) { onSelect(MuteTab.USERS) }
        TabLabel("Words", wordCount, active == MuteTab.WORDS) { onSelect(MuteTab.WORDS) }
        TabLabel("Hashtags", hashtagCount, active == MuteTab.HASHTAGS) { onSelect(MuteTab.HASHTAGS) }
    }
}

@Composable
private fun TabLabel(label: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier.clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "$label $count",
            color = if (selected) Brand else TextSecondary,
            style = AppTextStyles.body,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
        if (selected) {
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .height(2.dp)
                    .width(32.dp)
                    .background(Brand, RoundedCornerShape(1.dp)),
            )
        }
    }
}

// ── Search bar ──────────────────────────────────────────────────────────

@Composable
private fun SearchBar(query: String, onQueryChange: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.large)
            .clip(RoundedCornerShape(8.dp))
            .background(Surface2)
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(Spacing.small))
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            textStyle = TextStyle(color = TextPrimary, fontSize = AppType.body),
            cursorBrush = SolidColor(Brand),
            singleLine = true,
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                if (query.isEmpty()) {
                    Text("Search", color = TextSecondary, style = AppTextStyles.body)
                }
                inner()
            },
        )
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(20.dp)) {
                Icon(Icons.Default.Close, contentDescription = "Clear", tint = TextSecondary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

// ── Muted user row ──────────────────────────────────────────────────────

@Composable
internal fun MutedUserRow(
    pubkey: String,
    profile: UserEntity?,
    onOpenProfile: (String) -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Open profile") { onOpenProfile(pubkey) }
            .padding(horizontal = Spacing.large, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AvatarImage(
            pubkey = pubkey,
            picture = profile?.picture,
            modifier = Modifier.size(36.dp),
            sizeDp = 36.dp,
        )
        Spacer(Modifier.width(Spacing.medium))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = profile?.displayName?.takeIf { it.isNotBlank() }
                    ?: profile?.name?.takeIf { it.isNotBlank() }
                    ?: "${pubkey.take(8)}…",
                color = TextPrimary,
                style = AppTextStyles.body,
            )
            profile?.nip05?.takeIf { it.isNotBlank() }?.let {
                Text(it, color = TextSecondary, style = AppTextStyles.caption)
            }
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "Unmute",
                tint = TextSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    HorizontalDivider(
        color = TextPrimary.copy(alpha = 0.06f),
        modifier = Modifier.padding(start = Spacing.large + 36.dp + Spacing.medium),
    )
}

// ── Add bar (Words / Hashtags tabs) ─────────────────────────────────────

@Composable
private fun AddBar(
    value: String,
    onValueChange: (String) -> Unit,
    onAdd: () -> Unit,
    placeholder: String,
    showAdded: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.large)
            .clip(RoundedCornerShape(8.dp))
            .background(Surface2)
            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Add,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(Spacing.small))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = TextStyle(color = TextPrimary, fontSize = AppType.body),
            cursorBrush = SolidColor(Brand),
            singleLine = true,
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(placeholder, color = TextSecondary, style = AppTextStyles.body)
                }
                inner()
            },
        )
        if (showAdded) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "Added",
                tint = Mint,
                modifier = Modifier.size(18.dp),
            )
        } else if (value.isNotBlank()) {
            Text(
                text = "Add",
                color = Brand,
                style = AppTextStyles.bodySmall,
                modifier = Modifier.clickable(onClick = onAdd),
            )
        }
    }
}

// ── Muted tag/word row ──────────────────────────────────────────────────

@Composable
private fun MutedTagRow(text: String, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.large, vertical = Spacing.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            color = TextPrimary,
            style = AppTextStyles.body,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onRemove, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "Remove",
                tint = TextSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    HorizontalDivider(
        color = TextPrimary.copy(alpha = 0.06f),
        modifier = Modifier.padding(start = Spacing.large),
    )
}

// ── Empty label ─────────────────────────────────────────────────────────

@Composable
private fun EmptyLabel(text: String) {
    Text(
        text = text,
        color = TextSecondary,
        style = AppTextStyles.body,
        modifier = Modifier.padding(horizontal = Spacing.large, vertical = Spacing.large),
    )
}

// ── Mute sync warning banner ────────────────────────────────────────────

@Composable
private fun MuteSyncBanner(
    isAmberMode: Boolean,
    state: MuteSyncState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Spacing.small))
            .background(Warn.copy(alpha = 0.12f))
            .padding(Spacing.medium),
    ) {
        Text(
            text = when (state) {
                MuteSyncState.Preparing ->
                    "Preparing mute sync. Changes are saved locally in the meantime."
                MuteSyncState.WaitingForRelayList ->
                    "Waiting for your relay mute list. Changes are saved locally and will sync automatically."
                MuteSyncState.EncryptionUnavailable -> if (isAmberMode) {
                    "Mute sync needs Amber encryption access. Changes are saved locally until access is restored."
                } else {
                    "Mute-list encryption is unavailable. Changes are saved locally and will retry automatically."
                }
                MuteSyncState.Ready -> "Mute sync is ready."
            },
            color = Warn,
            style = AppTextStyles.caption,
        )
        if (isAmberMode && state == MuteSyncState.EncryptionUnavailable) {
            Spacer(Modifier.height(Spacing.small))
            Button(
                onClick = onRetry,
                shape = RoundedCornerShape(Spacing.small),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Warn,
                    contentColor = OnAccent,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Retry Amber access",
                    fontWeight = FontWeight.SemiBold,
                    style = AppTextStyles.body,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MinimumScoreControl(
    filter: com.unsilence.app.data.relay.WotScoreFilter,
    onMinimum: (Int) -> Unit,
) {
    val selected = if (filter.enabled) filter.minimum else 0
    var value by remember(selected) { mutableIntStateOf(selected) }
    val accent = when (value) {
        0 -> TextSecondary
        in 1..50 -> lerp(Like, BrandDeep, (value - 1) / 49f)
        else -> lerp(BrandDeep, Mint, (value - 50) / 50f)
    }
    val palette = AppColors
    val scaleColors = remember(palette) { listOf(palette.like, palette.brandDeep, palette.mint) }
    val description = if (value == 0) "Off" else "$value out of 100"
    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.medium, vertical = Spacing.small)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Minimum WoT score", Modifier.weight(1f), color = TextPrimary, style = AppTextStyles.body)
            Text(if (value == 0) "Off" else "$value / 100", color = accent,
                style = AppTextStyles.bodySmall, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { value = it.roundToInt() },
            onValueChangeFinished = { if (value != selected) onMinimum(value) },
            valueRange = 0f..100f,
            steps = 99,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Minimum accepted score"
                stateDescription = description
            },
            thumb = {
                Box(Modifier.size(22.dp).background(accent.copy(alpha = 0.22f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(14.dp).background(accent, CircleShape))
                }
            },
            track = { slider ->
                Canvas(Modifier.fillMaxWidth().height(5.dp)) {
                    val gradient = Brush.horizontalGradient(scaleColors)
                    val radius = CornerRadius(size.height / 2)
                    scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
                        drawRoundRect(gradient, cornerRadius = radius, alpha = 0.38f)
                        clipRect(right = size.width * slider.value / 100f) {
                            drawRoundRect(gradient, cornerRadius = radius)
                        }
                    }
                }
            },
        )
        Text("Global Trusted, replies, notifications and people in Search. Slide fully left for Off.",
            color = TextSecondary, style = AppTextStyles.caption)
    }
}
