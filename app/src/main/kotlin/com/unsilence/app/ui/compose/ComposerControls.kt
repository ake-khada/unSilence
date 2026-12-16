package com.unsilence.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.*

@Composable
internal fun NewNoteButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier.size(56.dp).background(BrandDeep, CircleShape)
            .clip(CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Outlined.EditNote, "New note", Modifier.size(28.dp), tint = OnAccent)
    }
}

@Composable
internal fun ComposerTopBar(
    title: String,
    onClose: (() -> Unit)?,
    onDelete: (() -> Unit)? = null,
    saving: Boolean = false,
    failed: Boolean = false,
    locked: Boolean = false,
    onTogglePrivacy: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().height(Sizing.topBarHeight).padding(start = Spacing.medium, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = if (failed) Like else TextSecondary, style = AppTextStyles.body, letterSpacing = 0.5.appSp)
        Spacer(Modifier.weight(1f))
        if (locked || onTogglePrivacy != null) {
            IconButton(onClick = { onTogglePrivacy?.invoke() }, enabled = onTogglePrivacy != null) {
                Icon(
                    if (locked) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                    when {
                        !locked -> "Reply privately"
                        onTogglePrivacy != null -> "Switch to public reply"
                        else -> "Private reply only"
                    },
                    modifier = Modifier.size(22.dp), tint = TextSecondary,
                )
            }
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete, enabled = !saving) {
                Icon(Icons.Outlined.Delete, "Delete draft", tint = TextSecondary)
            }
        }
        if (onClose != null) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.Close, "Close", tint = TextSecondary, modifier = Modifier.size(22.dp))
            }
        }
    }
}

@Composable
internal fun ComposerBody(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.background(Background).verticalScroll(rememberScrollState())
            .padding(horizontal = AppType.card.side, vertical = AppType.card.gap),
        verticalArrangement = Arrangement.spacedBy(AppType.card.gap),
        content = content,
    )
}

@Composable
internal fun PlainComposerText(
    id: String,
    text: String,
    placeholder: String,
    autoFocus: Boolean = true,
    maxLength: Int = ParseLimits.MAX_NOTE_PARSE_CHARS,
    onChange: (String) -> Unit,
) {
    val notice = LocalShowSnackbar.current
    TextBlock(
        blockId = id, initialText = text, onTextChange = onChange, onFocused = {},
        pendingInsert = null, onInsertConsumed = {}, autoFocus = autoFocus,
        placeholder = placeholder, modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
        acceptText = {
            val fits = it.length <= maxLength
            if (!fits) notice("This post is too long")
            fits
        },
    )
}

@Composable
internal fun ComposerActions(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun ComposerButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(24.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = BrandDeep,
            contentColor = OnAccent,
            disabledContainerColor = BrandDeep.copy(alpha = 0.3f),
            disabledContentColor = OnAccent.copy(alpha = 0.5f),
        ),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp),
    ) {
        Text(label, style = AppTextStyles.body, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Filled.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp))
    }
}

@Composable
internal fun ConfirmActions(onCancel: () -> Unit, onConfirm: () -> Unit, enabled: Boolean = true) {
    ComposerActions {
        Surface(
            onClick = onCancel,
            shape = RoundedCornerShape(24.dp),
            color = Color.Transparent,
            border = BorderStroke(1.dp, BrandDeep),
            modifier = Modifier.height(36.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 22.dp)) {
                Text("Cancel", color = BrandDeep, style = AppTextStyles.body, fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.weight(1f))
        ComposerButton("Confirm", enabled, onConfirm)
    }
}
