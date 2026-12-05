package com.unsilence.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
internal class AppPalette(
    val background: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val text3: Color,
    val text4: Color,
    val mutedLabel: Color,
    val mutedHint: Color,
    val surfaceVariant: Color,
    val surface1: Color,
    val surface2: Color,
    val bgElev3: Color,
    val brand: Color,
    val brandDeep: Color,
    val zap: Color,
    val mint: Color,
    val like: Color,
    val warn: Color,
    val error: Color,
    val errorContainer: Color,
    val onAccent: Color,
) {
    val brandSoft = brand.copy(alpha = 0.14f)
    val brandGlow = brand.copy(alpha = 0.32f)
    val borderFaint = textPrimary.copy(alpha = 0.05f)
    val borderSubtle = textPrimary.copy(alpha = 0.08f)
    val borderDefault = textPrimary.copy(alpha = 0.12f)
    val divider = textPrimary.copy(alpha = 0.10f)
    val press = textPrimary.copy(alpha = 0.08f)
}

internal val DarkPalette = AppPalette(
    background = Color(0xFF000000),
    textPrimary = Color(0xFFFFFFFF),
    textSecondary = Color(0xFF888888),
    text3 = Color(0xFF848484),
    text4 = Color(0xFF808080),
    mutedLabel = Color.White.copy(alpha = 0.4f),
    mutedHint = Color(0xFF888888).copy(alpha = 0.5f),
    surfaceVariant = Color(0xFF080808),
    surface1 = Color(0xFF0A0A0A),
    surface2 = Color(0xFF141414),
    bgElev3 = Color(0xFF1E1E1E),
    brand = Color(0xFF00E5FF),
    brandDeep = Color(0xFF00B8D4),
    zap = Color(0xFFFFAB00),
    mint = Color(0xFF3DDC97),
    like = Color(0xFFFF3870),
    warn = Color(0xFFFF7849),
    error = Color(0xFFCF6679),
    errorContainer = Color(0xFF4A1F1F),
    onAccent = Color(0xFF000000),
)

internal val LightPalette = AppPalette(
    background = Color(0xFFF6F7F6),
    textPrimary = Color(0xFF17201E),
    textSecondary = Color(0xFF4B5955),
    text3 = Color(0xFF54615E),
    text4 = Color(0xFF57635F),
    mutedLabel = Color(0xFF57635F),
    mutedHint = Color(0xFF57635F),
    surfaceVariant = Color(0xFFEEF2F0),
    surface1 = Color(0xFFFFFFFF),
    surface2 = Color(0xFFE9EFEC),
    bgElev3 = Color(0xFFDFE7E3),
    brand = Color(0xFF006575),
    brandDeep = Color(0xFF005564),
    zap = Color(0xFF815100),
    mint = Color(0xFF006742),
    like = Color(0xFFAC1749),
    warn = Color(0xFF974017),
    error = Color(0xFF9F3147),
    errorContainer = Color(0xFFFCE1E3),
    onAccent = Color(0xFFFFFFFF),
)

internal val LocalPalette = staticCompositionLocalOf { DarkPalette }
internal val AppColors: AppPalette
    @Composable @ReadOnlyComposable get() = LocalPalette.current

val Background: Color
    @Composable @ReadOnlyComposable get() = AppColors.background
val TextPrimary: Color
    @Composable @ReadOnlyComposable get() = AppColors.textPrimary
val TextSecondary: Color
    @Composable @ReadOnlyComposable get() = AppColors.textSecondary
val Text3: Color
    @Composable @ReadOnlyComposable get() = AppColors.text3
val Text4: Color
    @Composable @ReadOnlyComposable get() = AppColors.text4
val SurfaceVariant: Color
    @Composable @ReadOnlyComposable get() = AppColors.surfaceVariant
val Surface1: Color
    @Composable @ReadOnlyComposable get() = AppColors.surface1
val Surface2: Color
    @Composable @ReadOnlyComposable get() = AppColors.surface2
val BgElev3: Color
    @Composable @ReadOnlyComposable get() = AppColors.bgElev3
val Brand: Color
    @Composable @ReadOnlyComposable get() = AppColors.brand
val BrandDeep: Color
    @Composable @ReadOnlyComposable get() = AppColors.brandDeep
val Zap: Color
    @Composable @ReadOnlyComposable get() = AppColors.zap
val Mint: Color
    @Composable @ReadOnlyComposable get() = AppColors.mint
val Like: Color
    @Composable @ReadOnlyComposable get() = AppColors.like
val Warn: Color
    @Composable @ReadOnlyComposable get() = AppColors.warn
val Error: Color
    @Composable @ReadOnlyComposable get() = AppColors.error
val ErrorContainer: Color
    @Composable @ReadOnlyComposable get() = AppColors.errorContainer
val OnAccent: Color
    @Composable @ReadOnlyComposable get() = AppColors.onAccent
val BrandSoft: Color
    @Composable @ReadOnlyComposable get() = AppColors.brandSoft
val BrandGlow: Color
    @Composable @ReadOnlyComposable get() = AppColors.brandGlow
val BorderFaint: Color
    @Composable @ReadOnlyComposable get() = AppColors.borderFaint
val BorderSubtle: Color
    @Composable @ReadOnlyComposable get() = AppColors.borderSubtle
val BorderDefault: Color
    @Composable @ReadOnlyComposable get() = AppColors.borderDefault
val DividerColor: Color
    @Composable @ReadOnlyComposable get() = AppColors.divider
val Surface0: Color
    @Composable @ReadOnlyComposable get() = AppColors.background
val BgBase: Color
    @Composable @ReadOnlyComposable get() = AppColors.background
val BgElev1: Color
    @Composable @ReadOnlyComposable get() = AppColors.surface1
val BgElev2: Color
    @Composable @ReadOnlyComposable get() = AppColors.surface2
val Text1: Color
    @Composable @ReadOnlyComposable get() = AppColors.textPrimary
val Text2: Color
    @Composable @ReadOnlyComposable get() = AppColors.textSecondary

// Intrinsic media and brand colors are independent of the reading surface.
val OnMedia = Color.White
val MediaScrim = Color.Black
val MediaPlaceholderColor = Color(0xFF0A0A0A)
val BitcoinOrange = Color(0xFFF7931A)
