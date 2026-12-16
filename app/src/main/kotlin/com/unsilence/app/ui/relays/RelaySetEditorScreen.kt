package com.unsilence.app.ui.relays

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.appSp

import com.unsilence.app.ui.theme.AppTextStyles
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.unsilence.app.data.memory.RelaySet
import com.unsilence.app.data.relay.normalizeRelayEndpoint
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.common.LocalShowSnackbar
import com.unsilence.app.ui.shared.EditorImageResult
import com.unsilence.app.ui.shared.ResumedEffect
import com.unsilence.app.ui.theme.Brand
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface1
import com.unsilence.app.ui.theme.TextSecondary

private val RELAY_SET_IMAGE_SIZE = 72.dp
private val ADD_RELAY_SIZE = 36.dp

@Composable
fun RelaySetEditorScreen(
    onDismiss: () -> Unit,
    navigationOwnsBack: Boolean = false,
    relaySet: RelaySet? = null,
    viewModel: RelayManagementViewModel = hiltViewModel(
        key = "relay-management-${LocalAppSessionKey.current}",
    ),
) {
    val saveState by viewModel.relaySetSave.collectAsStateWithLifecycle()
    val saving = saveState == RelaySetSaveState.Saving
    BackHandler(enabled = !navigationOwnsBack || saving) { if (!saving) onDismiss() }
    val initialDraft = remember(relaySet) { relaySetEditorDraft(relaySet) }
    var name by rememberSaveable(initialDraft) { mutableStateOf(initialDraft.title) }
    var description by rememberSaveable(initialDraft) { mutableStateOf(initialDraft.description) }
    var image by rememberSaveable(initialDraft) { mutableStateOf(initialDraft.image) }
    val relayUrls = rememberSaveable(initialDraft, saver = listSaver(
        save = { it.toList() },
        restore = { mutableStateListOf<String>().apply { addAll(it) } },
    )) {
        mutableStateListOf<String>().apply { addAll(initialDraft.members) }
    }
    var newRelayUrl by rememberSaveable { mutableStateOf("") }
    val uploadingImage by viewModel.uploadingRelaySetImage.collectAsStateWithLifecycle()
    val showSnackbar = LocalShowSnackbar.current
    ResumedEffect(saveState) {
        when (val result = saveState) {
            RelaySetSaveState.Saved -> {
                viewModel.consumeRelaySetSaveResult()
                onDismiss()
            }
            is RelaySetSaveState.Failed -> {
                viewModel.consumeRelaySetSaveResult()
                showSnackbar(result.message)
            }
            else -> Unit
        }
    }
    val isEdit = relaySet != null
    ResumedEffect(viewModel) {
        viewModel.imageUploadResults.collect { result ->
            when (result) {
                is EditorImageResult.Uploaded -> image = result.url
                is EditorImageResult.Failed -> showSnackbar(result.message)
            }
        }
    }
    val canSave = name.isNotBlank() && relayUrls.isNotEmpty() && !uploadingImage && !saving

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            viewModel.uploadRelaySetImage(
                uri = uri,
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(Sizing.topBarHeight)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss, enabled = !saving) {
                    Icon(Icons.Filled.Close, contentDescription = "Cancel", tint = TextPrimary)
                }
                Text(
                    text = if (isEdit) "Edit Relay Set" else "New Relay Set",
                    color = TextPrimary,
                    style = AppTextStyles.subheading,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        viewModel.saveRelaySet(
                            initialDraft.copy(
                                title = name,
                                description = description,
                                image = image,
                                members = relayUrls.toList(),
                            ),
                        )
                    },
                    enabled = canSave,
                ) {
                    Text(
                        text = if (isEdit) "Save" else "Create",
                        color = if (canSave) Brand else TextSecondary,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            LazyColumn(modifier = Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
                item(key = "metadata") {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = Spacing.medium,
                            vertical = Spacing.medium,
                        ),
                    ) {
                        RelaySetTextField(
                            label = "Name",
                            value = name,
                            placeholder = "e.g. Bitcoin Relays",
                            onValueChange = { name = it },
                            singleLine = true,
                        )
                        Spacer(Modifier.height(Spacing.medium))
                        RelaySetTextField(
                            label = "Description",
                            value = description,
                            placeholder = "Optional",
                            onValueChange = { description = it },
                            singleLine = false,
                        )
                        Spacer(Modifier.height(Spacing.medium))
                        Text(text = "Image", color = TextSecondary, style = AppTextStyles.footnote)
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(RELAY_SET_IMAGE_SIZE)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Surface1)
                                    .clickable(enabled = !uploadingImage) {
                                        imagePicker.launch(
                                            PickVisualMediaRequest(
                                                ActivityResultContracts.PickVisualMedia.ImageOnly,
                                            ),
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (image.isNotBlank()) {
                                    AsyncImage(
                                        model = image,
                                        contentDescription = "Relay set image",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Icon(
                                        Icons.Filled.Image,
                                        contentDescription = "Choose image",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                                if (uploadingImage) {
                                    Box(
                                        modifier = Modifier.fillMaxSize().background(Background.copy(alpha = 0.55f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            color = Brand,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.width(Spacing.small))
                            Column(modifier = Modifier.weight(1f)) {
                                BasicTextField(
                                    value = image,
                                    onValueChange = { image = it },
                                    textStyle = TextStyle(color = TextPrimary, fontSize = 13.appSp),
                                    cursorBrush = SolidColor(Brand),
                                    singleLine = true,
                                    decorationBox = { inner ->
                                        Box {
                                            if (image.isEmpty()) {
                                                Text("Paste image URL", color = TextSecondary, style = AppTextStyles.bodySmall)
                                            }
                                            inner()
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(8.dp))
                                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                                Text(
                                    text = "Tap the preview to upload",
                                    color = TextSecondary,
                                    style = AppTextStyles.caption,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                            if (image.isNotBlank()) {
                                IconButton(
                                    onClick = { image = "" },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = "Remove image",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                }

                item(key = "add-relay") {
                    Text(
                        text = "RELAYS",
                        color = TextSecondary,
                        style = AppTextStyles.caption,
                        modifier = Modifier.padding(
                            start = Spacing.medium,
                            end = Spacing.medium,
                            top = Spacing.medium,
                        ),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.medium, vertical = Spacing.small),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicTextField(
                            value = newRelayUrl,
                            onValueChange = { newRelayUrl = it },
                            textStyle = TextStyle(color = TextPrimary, fontSize = 14.appSp),
                            cursorBrush = SolidColor(Brand),
                            singleLine = true,
                            decorationBox = { inner ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (newRelayUrl.isEmpty()) {
                                        Text("wss://relay.example.com", color = TextSecondary, style = AppTextStyles.body)
                                    }
                                    inner()
                                }
                            },
                            // Keep the entire adjacent action in view when the keyboard opens.
                            modifier = Modifier.weight(1f).heightIn(min = ADD_RELAY_SIZE),
                        )
                        Spacer(Modifier.width(Spacing.small))
                        IconButton(
                            onClick = {
                                val normalized = normalizeRelayEndpoint(newRelayUrl)
                                if (normalized != null && relayUrls.none {
                                        normalizeRelayEndpoint(it) == normalized
                                    }
                                ) {
                                    relayUrls.add(normalized)
                                    newRelayUrl = ""
                                }
                            },
                            modifier = Modifier.size(ADD_RELAY_SIZE),
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = "Add relay", tint = Brand)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                }

                itemsIndexed(
                    items = relayUrls,
                    key = { index, url -> "relay:$index:$url" },
                ) { index, url ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.medium, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = url,
                            color = TextPrimary,
                            style = AppTextStyles.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { relayUrls.removeAt(index) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = "Remove relay",
                                tint = TextSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    HorizontalDivider(
                        color = com.unsilence.app.ui.theme.DividerColor,
                        thickness = 1.dp,
                    )
                }
                item(key = "bottom-space") { Spacer(Modifier.height(Spacing.xl)) }
            }
        }
    }
}

@Composable
private fun RelaySetTextField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    singleLine: Boolean,
) {
    Text(text = label, color = TextSecondary, style = AppTextStyles.footnote)
    Spacer(Modifier.height(6.dp))
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        textStyle = TextStyle(color = TextPrimary, fontSize = 15.appSp),
        cursorBrush = SolidColor(Brand),
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 3,
        maxLines = if (singleLine) 1 else 5,
        decorationBox = { inner ->
            Box(modifier = Modifier.fillMaxWidth()) {
                if (value.isEmpty()) {
                    Text(placeholder, color = TextSecondary, style = AppTextStyles.bodyLarge)
                }
                inner()
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
}
