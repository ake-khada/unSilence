package com.unsilence.app.ui.settings

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.OnAccent
import com.unsilence.app.ui.theme.Background
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unsilence.app.domain.model.AppTextSize
import com.unsilence.app.ui.theme.AppType
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.theme.BorderSubtle
import com.unsilence.app.ui.theme.BrandDeep
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.TextSecondary
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppearanceSettingsScreen(textSize: AppTextSize, onSizeChange: (AppTextSize) -> Unit) {
    Column(Modifier.fillMaxSize().background(Background)) {
        Box(
            Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = Sizing.topBarHeight)
                .padding(horizontal = Spacing.medium),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text("Size", color = TextPrimary, style = AppTextStyles.subheading, fontWeight = FontWeight.SemiBold)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = Spacing.large)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = AppType.card.side),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppType.card.gap),
            ) {
                Text("Interface size", Modifier.weight(1f), style = AppTextStyles.body, color = TextPrimary)
                Text(textSize.name, style = AppTextStyles.footnote, color = TextSecondary)
            }
            val interaction = remember { MutableInteractionSource() }
            val colors = SliderDefaults.colors(
                thumbColor = BrandDeep, activeTrackColor = BrandDeep, inactiveTrackColor = Surface2,
                activeTickColor = OnAccent, inactiveTickColor = TextSecondary,
            )
            Slider(
                value = textSize.ordinal.toFloat(),
                onValueChange = { value ->
                    val next = AppTextSize.entries[value.roundToInt()]
                    if (next != textSize) onSizeChange(next)
                },
                colors = colors,
                interactionSource = interaction,
                thumb = {
                    Box(Modifier.height(48.dp), contentAlignment = Alignment.Center) {
                        SliderDefaults.Thumb(interactionSource = interaction, colors = colors)
                    }
                },
                valueRange = 0f..AppTextSize.entries.lastIndex.toFloat(),
                steps = AppTextSize.entries.size - 2,
                modifier = Modifier.fillMaxWidth().padding(horizontal = AppType.card.side)
                    .semantics {
                        contentDescription = "Interface size"
                        stateDescription = textSize.name
                    }.height(48.dp),
            )
            HorizontalDivider(color = BorderSubtle)
            AppearancePreview(Modifier.fillMaxWidth())
            HorizontalDivider(color = BorderSubtle)
        }
    }
}
