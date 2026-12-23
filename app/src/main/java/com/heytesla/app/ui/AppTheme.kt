package com.heytesla.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

internal val Obsidian = Color(0xFF0B0C0E)
internal val Carbon = Color(0xFF14161A)
internal val Elevated = Color(0xFF1D2027)
internal val Hairline = Color(0xFF252932)
internal val PrimaryText = Color(0xFFF4F6F9)
internal val SecondaryText = Color(0xFF8E95A5)
internal val MutedText = Color(0xFF5C6370)
internal val CoolBlue = Color(0xFF5BA4FF)
internal val AppSuccessColor = Color(0xFF2DD4A0)
internal val AppWarningColor = Color(0xFFF5A623)
internal val Coral = Color(0xFFEF5350)

private val HeyTeslaColors = darkColorScheme(
    primary = PrimaryText, onPrimary = Obsidian,
    primaryContainer = Elevated, onPrimaryContainer = PrimaryText,
    secondary = CoolBlue, onSecondary = Obsidian,
    secondaryContainer = Color(0xFF182B42), onSecondaryContainer = PrimaryText,
    tertiary = CoolBlue, onTertiary = Obsidian,
    background = Obsidian, onBackground = PrimaryText,
    surface = Carbon, onSurface = PrimaryText, surfaceTint = Color.Transparent,
    surfaceVariant = Elevated, onSurfaceVariant = SecondaryText,
    surfaceContainerLowest = Obsidian, surfaceContainerLow = Carbon, surfaceContainer = Carbon,
    surfaceContainerHigh = Elevated, surfaceContainerHighest = Elevated,
    outline = MutedText, outlineVariant = Hairline,
    error = Coral, onError = Obsidian,
    inverseSurface = PrimaryText, inverseOnSurface = Obsidian,
)

private val HeyTeslaTypography = Typography(
    headlineLarge = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp),
    headlineSmall = TextStyle(fontSize = 24.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold),
)

@Composable
internal fun HeyTeslaTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = HeyTeslaColors, typography = HeyTeslaTypography, content = content)
}
