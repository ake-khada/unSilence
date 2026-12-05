package com.unsilence.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unsilence.app.domain.model.AppTheme
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.TextPrimary

@Composable
internal fun ThemeSettingsScreen(selected: AppTheme, onSelect: (AppTheme) -> Unit) {
    Column(Modifier.fillMaxSize().background(Background).statusBarsPadding()) {
        Box(
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = Sizing.topBarHeight)
                .padding(horizontal = AppType.card.side),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text("Theme", color = TextPrimary, style = AppTextStyles.subheading, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.selectableGroup()) {
            for (theme in AppTheme.entries) {
                val checked = theme == selected
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .selectable(selected = checked, role = Role.RadioButton, onClick = { onSelect(theme) })
                        .heightIn(min = 48.dp)
                        .padding(horizontal = AppType.card.relative(18.dp), vertical = AppType.card.gap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(theme.name, modifier = Modifier.weight(1f), color = TextPrimary, style = AppTextStyles.body)
                    RadioButton(selected = checked, onClick = null)
                }
            }
        }
    }
}
