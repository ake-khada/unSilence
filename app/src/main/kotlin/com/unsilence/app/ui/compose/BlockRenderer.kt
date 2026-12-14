package com.unsilence.app.ui.compose

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.DarkPalette
import com.unsilence.app.ui.theme.MediaScrim
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.unsilence.app.data.blossom.AttachmentQuality
import com.unsilence.app.ui.theme.BrandDeep
import com.unsilence.app.ui.theme.Like
import com.unsilence.app.ui.theme.Mint
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.Text3
import com.unsilence.app.ui.theme.TextSecondary
import androidx.compose.ui.platform.LocalContext
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.theme.OnMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TextBlock(
    blockId: String,
    initialText: String,
    onTextChange: (String) -> Unit,
    onFocused: (String) -> Unit,
    pendingInsert: String?,
    onInsertConsumed: () -> Unit,
    autoFocus: Boolean = false,
    placeholder: String = "What's on your mind?",
    modifier: Modifier = Modifier,
    initialSelection: TextRange? = null,
    onSelectionChange: (TextRange) -> Unit = {},
    acceptText: (String) -> Boolean = { true },
) {
    val focusRequester = remember { FocusRequester() }
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()

    var textValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = initialText,
                selection = initialSelection ?: TextRange(initialText.length),
            )
        )
    }

    // Insert mention text at cursor when pendingInsert arrives for this block
    LaunchedEffect(pendingInsert) {
        val insert = pendingInsert ?: return@LaunchedEffect
        val current = textValue
        val cursor = current.selection.start.coerceIn(0, current.text.length)
        val newText = current.text.substring(0, cursor) + insert + current.text.substring(cursor)
        val newCursor = cursor + insert.length
        textValue = TextFieldValue(text = newText, selection = TextRange(newCursor))
        onTextChange(newText)
        onSelectionChange(textValue.selection)
        onInsertConsumed()
        focusRequester.requestFocus()
    }

    if (autoFocus) {
        LaunchedEffect(Unit) {
            focusRequester.requestFocus()
        }
    }

    val inputStyle = AppTextStyles.bodyLarge.copy(color = TextPrimary.copy(alpha = 0.95f))

    BasicTextField(
        value = textValue,
        onValueChange = { value ->
            if (value.text != textValue.text) {
                if (!acceptText(value.text)) return@BasicTextField
                onTextChange(value.text)
            }
            textValue = value
            onSelectionChange(value.selection)
        },
        modifier = modifier
            .focusRequester(focusRequester)
            .bringIntoViewRequester(bringIntoViewRequester)
            .onFocusChanged { state ->
                if (state.isFocused) {
                    onFocused(blockId)
                    onSelectionChange(textValue.selection)
                    scope.launch { bringIntoViewRequester.bringIntoView() }
                }
            },
        textStyle = inputStyle,
        cursorBrush = SolidColor(BrandDeep),
        decorationBox = { innerTextField ->
            Box {
                if (textValue.text.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        style = inputStyle.copy(color = Text3),
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
fun AttachmentBlock(
    state: AttachmentState,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onUpload: () -> Unit,
    onQualityChange: (AttachmentQuality) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val showNotice = LocalShowSnackbar.current
    val hasSource = state !is AttachmentState.Failed || !state.needsReselection
    var opening by remember(state.id) { mutableStateOf(false) }
    var preview by remember(state.id) { mutableStateOf<AttachmentPreviewSource?>(null) }
    preview?.let { AttachmentPreview(it, onDismiss = { preview = null }) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Surface1, RoundedCornerShape(12.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Thumbnail — 60dp square
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MediaScrim.copy(alpha = 0.4f))
                    .clickable(enabled = hasSource && !opening, onClickLabel = "Preview attachment") {
                        opening = true
                        scope.launch {
                            try {
                                preview = withContext(Dispatchers.IO) { state.previewSource(context.contentResolver) }
                                if (preview == null) showNotice("Attachment unavailable")
                            } finally {
                                opening = false
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (hasSource) AsyncImage(
                    model = state.uri,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                when (state) {
                    is AttachmentState.Uploading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MediaScrim.copy(alpha = 0.35f)),
                        )
                    }
                    is AttachmentState.Failed -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MediaScrim.copy(alpha = 0.5f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = DarkPalette.like,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    else -> {}
                }
                if (hasSource) Icon(
                    imageVector = Icons.Filled.Fullscreen,
                    contentDescription = "Preview ${state.displayName}",
                    tint = OnMedia,
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .background(MediaScrim.copy(alpha = 0.6f), RoundedCornerShape(4.dp)).size(18.dp),
                )
            }

            Spacer(Modifier.width(12.dp))

            // Right side: filename, size, quality pills
            Column(modifier = Modifier.weight(1f)) {
                // Filename row with remove button
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = state.displayName,
                        color = TextPrimary.copy(alpha = 0.95f),
                        style = AppTextStyles.bodySmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    IconButton(
                        onClick = onRemove,
                        modifier = Modifier.size(20.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = if (state is AttachmentState.Uploading) {
                                "Cancel"
                            } else {
                                "Remove"
                            },
                            tint = TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                // Size estimate line
                if (state.originalBytes > 0) {
                    Spacer(Modifier.height(2.dp))
                    val sizeLine = when (state) {
                        is AttachmentState.Uploaded ->
                            "${formatBytes(state.originalBytes)} ▸ ${formatBytes(state.blob.sizeBytes)}"
                        else -> {
                            val estimated = (state.originalBytes * state.quality.sizeFactor()).toLong()
                            if (state.quality == AttachmentQuality.ORIGINAL)
                                formatBytes(state.originalBytes)
                            else
                                "${formatBytes(state.originalBytes)} ▸ ~${formatBytes(estimated)}"
                        }
                    }
                    Text(
                        text = sizeLine,
                        color = TextSecondary,
                        style = AppTextStyles.caption,
                    )
                }

                Spacer(Modifier.height(4.dp))

                // State-specific content
                when (state) {
                    is AttachmentState.Idle -> {
                        QualityPills(
                            current = state.quality,
                            enabled = true,
                            onSelect = onQualityChange,
                        )
                    }
                    is AttachmentState.Uploading -> {
                        QualityPills(
                            current = state.quality,
                            enabled = false,
                            onSelect = {},
                        )
                        Spacer(Modifier.height(6.dp))
                        val phaseLabel = when (state.phase) {
                            AttachmentUploadPhase.Preparing -> "Preparing"
                            AttachmentUploadPhase.Transcoding -> state.progressPercent?.let {
                                "Transcoding $it%"
                            } ?: "Transcoding"
                            AttachmentUploadPhase.Uploading -> "Uploading"
                        }
                        Text(
                            text = phaseLabel,
                            color = TextSecondary,
                            style = AppTextStyles.caption,
                        )
                        Spacer(Modifier.height(3.dp))
                        val progressModifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 24.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                        if (state.phase == AttachmentUploadPhase.Transcoding &&
                            state.progressPercent != null
                        ) {
                            LinearProgressIndicator(
                                progress = { state.progressPercent / 100f },
                                modifier = progressModifier,
                                color = BrandDeep,
                                trackColor = TextPrimary.copy(alpha = 0.08f),
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = progressModifier,
                                color = BrandDeep,
                                trackColor = TextPrimary.copy(alpha = 0.08f),
                            )
                        }
                    }
                    is AttachmentState.Uploaded -> {
                        val host = runCatching {
                            val fullHost = java.net.URI(state.blob.url).host ?: ""
                            val parts = fullHost.split(".")
                            if (parts.size > 2) parts.takeLast(2).joinToString(".") else fullHost
                        }.getOrNull() ?: ""
                        Text(
                            text = "${state.quality.displayLabel()} \u00b7 ${formatBytes(state.blob.sizeBytes)}",
                            color = TextSecondary,
                            style = AppTextStyles.caption,
                        )
                        if (host.isNotEmpty()) {
                            Text(
                                text = host,
                                color = TextSecondary.copy(alpha = 0.6f),
                                fontSize = 10.appSp,
                            )
                        }
                    }
                    is AttachmentState.Failed -> {
                        Text(
                            text = state.message.ifBlank { "Upload failed" },
                            color = Like,
                            style = AppTextStyles.caption,
                        )
                        if (hasSource) {
                            Spacer(Modifier.height(4.dp))
                            QualityPills(
                                current = state.quality,
                                enabled = true,
                                onSelect = onQualityChange,
                            )
                            Spacer(Modifier.height(4.dp))
                            TextButton(
                                onClick = onRetry,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(
                                    text = "Retry",
                                    color = BrandDeep,
                                    style = AppTextStyles.footnote,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Status indicator — bottom-end of card
        val statusIcon: androidx.compose.ui.graphics.vector.ImageVector
        val statusTint: Color
        val isTappable: Boolean
        when (state) {
            is AttachmentState.Idle -> {
                statusIcon = Icons.Filled.CloudUpload
                statusTint = BrandDeep
                isTappable = true
            }
            is AttachmentState.Uploading -> {
                statusIcon = Icons.Filled.CloudUpload
                statusTint = BrandDeep.copy(alpha = 0.4f)
                isTappable = false
            }
            is AttachmentState.Uploaded -> {
                statusIcon = Icons.Filled.Check
                statusTint = Mint
                isTappable = false
            }
            is AttachmentState.Failed -> {
                statusIcon = Icons.Filled.ErrorOutline
                statusTint = Like
                isTappable = false
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(40.dp)
                .then(if (isTappable) Modifier.clickable { onUpload() } else Modifier),
            contentAlignment = Alignment.BottomEnd,
        ) {
            Icon(
                imageVector = statusIcon,
                contentDescription = if (isTappable) "Upload" else null,
                tint = statusTint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QualityPills(
    current: AttachmentQuality,
    enabled: Boolean,
    onSelect: (AttachmentQuality) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AttachmentQuality.entries.forEach { quality ->
            val isSelected = quality == current
            val alpha = if (enabled) 1f else 0.5f
            // Keep the tap target large while drawing press feedback only inside the chip.
            val interactions = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .selectable(
                        selected = isSelected,
                        interactionSource = interactions,
                        indication = null,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(quality) },
                    )
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(999.dp))
                    .indication(interactions, LocalIndication.current)
                    .background(
                        if (isSelected) BrandDeep.copy(alpha = 0.18f * alpha)
                        else Color.Transparent
                    )
                    .border(
                        width = 1.dp,
                        color = if (isSelected) BrandDeep.copy(alpha = alpha)
                                else TextPrimary.copy(alpha = 0.12f * alpha),
                        shape = RoundedCornerShape(999.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = quality.displayLabel(),
                    maxLines = 1,
                    softWrap = false,
                    color = if (isSelected) BrandDeep.copy(alpha = alpha)
                            else TextSecondary.copy(alpha = alpha),
                    style = AppTextStyles.caption,
                    fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                )
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    val kb = bytes / 1024.0
    return when {
        kb < 1024 -> "${kb.toInt()} KB"
        else -> "%.1f MB".format(kb / 1024.0)
    }
}
