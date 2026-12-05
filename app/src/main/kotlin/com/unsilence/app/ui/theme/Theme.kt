package com.unsilence.app.ui.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unsilence.app.domain.model.AppTextSize
import kotlin.math.roundToInt

// Golden ratio spacing system: 360dp / φ^n
object Spacing {
    val micro  =  5.dp   // φ⁹ — icon gaps, inline elements
    val small  =  8.dp   // φ⁸ — card gaps, corner radius, vertical padding
    val medium = 12.dp   // φ⁷ — side padding, horizontal card padding
    val large  = 20.dp   // φ⁶ — icon sizes
    val xl     = 32.dp   // φ⁵ — avatars
    val xxl    = 52.dp   // φ⁴ — bar heights
}

// Shared by feed cards, thread replies and draft headers. Indents and touch targets are independent.
@Immutable
internal class CardDimensions(val avatar: Dp, val actionIcon: Dp) {
    fun relative(base: Dp): Dp = (base.value * avatar.value / 32f).roundToInt().dp
    val side = relative(Spacing.medium)
    val gap = relative(Spacing.small)
    val inlineGap = relative(Spacing.micro)
}

// Typography scale — named sizes replacing ad-hoc sp values
@Immutable
internal class TypeScale(val size: AppTextSize) {
    private val factor = size.factor
    val card = when (size) {
        AppTextSize.Smaller -> CardDimensions(28.dp, 17.dp)
        AppTextSize.Default -> CardDimensions(32.dp, 20.dp)
        AppTextSize.Larger -> CardDimensions(36.dp, 22.dp)
    }

    fun scaledSp(value: Float) = (value * factor).sp

    fun addSp(base: TextUnit, extra: Float) = (base.value + extra * factor).sp

    val zapBadge    = scaledSp(8f)  // zap sats overlay inside avatars
    val caption     = scaledSp(11f)  // section labels, NIP-05 domains, tiny metadata
    val footnote    = scaledSp(12f)  // timestamps, secondary info
    val bodySmall   = scaledSp(13f)  // compact body: author names, action counts
    val body        = scaledSp(14f)  // standard body text, buttons, summaries
    val bodyLarge   = scaledSp(15f)  // input fields, emphasized body
    val subheading  = scaledSp(16f)  // card titles, section headers
    val heading     = scaledSp(18f)  // profile display names
    val title       = scaledSp(22f)  // article reader titles
    val display     = scaledSp(24f)  // onboarding hero text
    val styles = TextStyles(this)

    /** Material components use the same sizes and line heights as the cards and editors. */
    val material = Typography(
        displayLarge = TextStyle(fontSize = display, lineHeight = scaledSp(32f), fontWeight = FontWeight.Normal),
        displayMedium = TextStyle(fontSize = display, lineHeight = scaledSp(32f), fontWeight = FontWeight.Normal),
        displaySmall = TextStyle(fontSize = title, lineHeight = scaledSp(30f), fontWeight = FontWeight.Normal),
        headlineLarge = styles.title.copy(fontWeight = FontWeight.SemiBold),
        headlineMedium = styles.heading.copy(fontWeight = FontWeight.SemiBold),
        headlineSmall = styles.subheading.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = TextStyle(fontSize = title, lineHeight = scaledSp(30f), fontWeight = FontWeight.Medium),
        titleMedium = TextStyle(fontSize = subheading, lineHeight = scaledSp(24f), fontWeight = FontWeight.Medium),
        titleSmall = TextStyle(fontSize = body, lineHeight = scaledSp(20f), fontWeight = FontWeight.Medium),
        bodyLarge = styles.bodyLarge,
        bodyMedium = styles.body,
        bodySmall = styles.bodySmall,
        labelLarge = TextStyle(fontSize = body, lineHeight = scaledSp(20f), fontWeight = FontWeight.Medium),
        labelMedium = TextStyle(fontSize = footnote, lineHeight = scaledSp(16f), fontWeight = FontWeight.Medium),
        labelSmall = TextStyle(fontSize = caption, lineHeight = scaledSp(16f), fontWeight = FontWeight.Medium),
    )
}

internal val DefaultType = TypeScale(AppTextSize.Default)
private val LocalTypeScale = staticCompositionLocalOf { DefaultType }

internal val AppType: TypeScale
    @Composable @ReadOnlyComposable get() = LocalTypeScale.current
internal val AppTextStyles: TextStyles
    @Composable @ReadOnlyComposable get() = AppType.styles

internal val Int.appSp: TextUnit
    @Composable @ReadOnlyComposable get() = AppType.scaledSp(toFloat())
internal val Float.appSp: TextUnit
    @Composable @ReadOnlyComposable get() = AppType.scaledSp(this)
internal val Double.appSp: TextUnit
    @Composable @ReadOnlyComposable get() = AppType.scaledSp(toFloat())

object Sizing {
    val avatar: Dp
        @Composable @ReadOnlyComposable get() = AppType.card.avatar
    val actionIcon: Dp
        @Composable @ReadOnlyComposable get() = AppType.card.actionIcon
    val navIcon           = 20.dp   // φ⁶ — top bar action icons
    val topBarHeight      = 52.dp
    val feedTopBarHeight  = 68.dp
    val bottomNavHeight   = 52.dp
    val mediaCornerRadius = 8.dp
}

private val UnsilenceColorScheme = darkColorScheme(
    primary          = Brand,
    onPrimary        = Black,
    primaryContainer = BrandDeep,
    secondary        = BrandDeep,
    onSecondary      = Black,
    background       = Black,
    onBackground     = White,
    surface          = Surface1,
    onSurface        = White,
    surfaceVariant   = SurfaceVariant,
    onSurfaceVariant = TextSecondary,
    // Map M3 container roles to our depth tokens so stock components (dialogs,
    // bottom sheets, menus, cards) render deliberate near-black depth instead of
    // M3's default gray baseline — and aren't accidental pure black either.
    surfaceContainerLowest  = Surface0,
    surfaceContainerLow     = Surface1,
    surfaceContainer        = Surface1,
    surfaceContainerHigh    = Surface2,
    surfaceContainerHighest = BgElev3,
    surfaceDim              = Black,
    surfaceBright           = Surface2,
    error            = Error,
)

@Composable
fun UnsilenceTheme(textSize: AppTextSize = AppTextSize.Default, content: @Composable () -> Unit) {
    val type = remember(textSize) {
        if (textSize == AppTextSize.Default) DefaultType else TypeScale(textSize)
    }
    CompositionLocalProvider(LocalTypeScale provides type) {
        MaterialTheme(colorScheme = UnsilenceColorScheme, typography = type.material) {
            CompositionLocalProvider(LocalIndication provides PressTint, content = content)
        }
    }
}
