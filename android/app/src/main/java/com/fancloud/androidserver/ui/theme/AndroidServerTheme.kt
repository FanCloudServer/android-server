package com.fancloud.androidserver.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Color & Typography tokens derived from Stitch Design System:
 * "Modern Slate & Cobalt (Android Server v2)" (Project 4285250012337684831).
 */
object AppColors {
    val Canvas = Color(0xFFF6F8FC)
    val SurfaceLowest = Color(0xFFFFFFFF)
    val SurfaceLow = Color(0xFFF1F5F9)
    val SurfaceContainer = Color(0xFFE9EEF7)
    val SurfaceContainerHigh = Color(0xFFDDE5F2)

    val Primary = Color(0xFF2563EB)
    val PrimaryAccent = Color(0xFF3B82F6)
    val PrimaryContainer = Color(0xFF1D4ED8)
    val PrimaryTint = Color(0xFFEFF6FF)
    val PrimaryBorder = Color(0xFFBFDBFE)

    val Secondary = Color(0xFF059669)
    val EmeraldDot = Color(0xFF10B981)
    val SecondaryContainer = Color(0xFFECFDF5)
    val OnSecondaryContainer = Color(0xFF047857)

    val Tertiary = Color(0xFFD97706)
    val AmberDot = Color(0xFFF59E0B)
    val TertiaryContainer = Color(0xFFFFFBEB)
    val OnTertiaryContainer = Color(0xFF92400E)

    val Error = Color(0xFFDC2626)
    val ErrorDot = Color(0xFFEF4444)
    val ErrorContainer = Color(0xFFFEF2F2)
    val OnErrorContainer = Color(0xFF991B1B)

    val InkPrimary = Color(0xFF0F172A)
    val InkSecondary = Color(0xFF475569)
    val InkMuted = Color(0xFF64748B)
    val Hairline = Color(0xFFE2E8F0)
    val HairlineSubtle = Color(0xFFF1F5F9)
}

object AppMonoText {
    val Metric = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.4).sp,
        fontFeatureSettings = "tnum",
    )

    val Code = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum",
    )

    val Caption = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )
}

private val LightColors = lightColorScheme(
    primary = AppColors.Primary,
    onPrimary = Color.White,
    primaryContainer = AppColors.PrimaryContainer,
    onPrimaryContainer = Color(0xFFEFF6FF),
    secondary = AppColors.Secondary,
    onSecondary = Color.White,
    secondaryContainer = AppColors.SecondaryContainer,
    onSecondaryContainer = AppColors.OnSecondaryContainer,
    tertiary = AppColors.Tertiary,
    onTertiary = Color.White,
    tertiaryContainer = AppColors.TertiaryContainer,
    onTertiaryContainer = AppColors.OnTertiaryContainer,
    error = AppColors.Error,
    onError = Color.White,
    errorContainer = AppColors.ErrorContainer,
    onErrorContainer = AppColors.OnErrorContainer,
    background = AppColors.Canvas,
    onBackground = AppColors.InkPrimary,
    surface = AppColors.Canvas,
    onSurface = AppColors.InkPrimary,
    surfaceVariant = AppColors.SurfaceLow,
    onSurfaceVariant = AppColors.InkSecondary,
    outline = AppColors.InkMuted,
    outlineVariant = AppColors.Hairline,
    surfaceContainerLowest = AppColors.SurfaceLowest,
    surfaceContainerLow = AppColors.SurfaceLow,
    surfaceContainer = AppColors.SurfaceContainer,
    surfaceContainerHigh = AppColors.SurfaceContainerHigh,
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

@Composable
fun AndroidServerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LightColors,
        typography = AppTypography,
        content = content,
    )
}
