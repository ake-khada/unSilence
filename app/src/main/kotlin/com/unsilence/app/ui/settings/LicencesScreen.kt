package com.unsilence.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unsilence.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

private val catalogueJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class Catalogue(val libraries: List<Library>, val texts: Map<String, String>)

@Serializable
private data class Library(val id: String, val licence: String, val source: String, val notices: List<String>) {
    val name get() = id.substringAfter(':').substringBeforeLast(':')
    val version get() = id.substringAfterLast(':')
}

@OptIn(ExperimentalSerializationApi::class)
@Composable
internal fun LicencesScreen() {
    val assets = LocalContext.current.assets
    val catalogue by produceState<Catalogue?>(null, assets) {
        value = withContext(Dispatchers.IO) {
            assets.open("notices/third-party.json").use {
                catalogueJson.decodeFromStream<Catalogue>(it)
            }
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val side = AppType.card.side

    Column(Modifier.fillMaxSize().background(Background).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Box(Modifier.fillMaxWidth().heightIn(min = Sizing.topBarHeight).padding(horizontal = side),
            contentAlignment = Alignment.CenterStart) {
            Text("Open-source licences", color = TextPrimary, style = AppTextStyles.subheading,
                fontWeight = FontWeight.SemiBold)
        }
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = side, vertical = Spacing.small),
            label = { Text("Filter libraries") }, textStyle = AppTextStyles.body.copy(color = TextPrimary),
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }, modifier = Modifier.size(48.dp), shape = RectangleShape) {
                        Icon(Icons.Filled.Clear, "Clear filter", tint = TextSecondary)
                    }
                }
            },
        )
        val data = catalogue ?: return@Column
        val filtered = remember(query, data) {
            val term = query.trim()
            if (term.isEmpty()) data.libraries else data.libraries.filter {
                it.id.contains(term, ignoreCase = true) || it.licence.contains(term, ignoreCase = true)
            }
        }
        if (filtered.isEmpty()) {
            Text("No matching libraries", Modifier.padding(side), color = TextSecondary, style = AppTextStyles.body)
        }
        LazyColumn {
            items(filtered, key = { it.id }) { library ->
                Column(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                    focus.clearFocus()
                    selected = library.id
                }.heightIn(min = 48.dp).padding(horizontal = side, vertical = Spacing.medium)) {
                    Text(library.name, color = TextPrimary, style = AppTextStyles.body)
                    Text("${library.version} · ${library.licence}", color = TextSecondary, style = AppTextStyles.bodySmall)
                }
                HorizontalDivider(color = BorderFaint)
            }
        }
        selected?.let { id ->
            data.libraries.find { it.id == id }?.let { library ->
                LicenceDialog(library, data.texts) { selected = null }
            }
        }
    }
}

@Composable
private fun LicenceDialog(library: Library, texts: Map<String, String>, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        containerColor = Surface1,
        title = { Text(library.name, color = TextPrimary, style = AppTextStyles.subheading) },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.medium)) {
                    Text(library.id, color = TextSecondary, style = AppTextStyles.bodySmall)
                    Text(library.source, color = TextSecondary, style = AppTextStyles.bodySmall)
                    for (notice in library.notices) {
                        Text(texts.getValue(notice), color = TextPrimary, style = AppTextStyles.bodySmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = Brand) } },
    )
}
