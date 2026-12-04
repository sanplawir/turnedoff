package com.turnedoff.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object TurnedOffColors {
    val Canvas = Color(0xFF080C18)
    val Surface = Color(0xFF0F1629)
    val SurfaceElevated = Color(0xFF162038)
    val Border = Color(0xFF1F2E4D)
    val Cyan = Color(0xFF22D3EE)
    val CyanDim = Color(0xFF0E3A4A)
    val Emerald = Color(0xFF34D399)
    val EmeraldDim = Color(0xFF0D362B)
    val Amber = Color(0xFFF59E0B)
    val AmberDim = Color(0xFF3D2A0B)
    val Coral = Color(0xFFFB7185)
    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
}

private val TurnedOffColorScheme = darkColorScheme(
    primary = TurnedOffColors.Cyan,
    onPrimary = Color(0xFF04131A),
    primaryContainer = TurnedOffColors.CyanDim,
    onPrimaryContainer = TurnedOffColors.Cyan,
    secondary = TurnedOffColors.Emerald,
    onSecondary = Color(0xFF041A13),
    secondaryContainer = TurnedOffColors.EmeraldDim,
    onSecondaryContainer = TurnedOffColors.Emerald,
    tertiary = TurnedOffColors.Amber,
    background = TurnedOffColors.Canvas,
    onBackground = TurnedOffColors.TextPrimary,
    surface = TurnedOffColors.Surface,
    onSurface = TurnedOffColors.TextPrimary,
    surfaceVariant = TurnedOffColors.SurfaceElevated,
    onSurfaceVariant = TurnedOffColors.TextSecondary,
    outline = TurnedOffColors.Border,
    error = TurnedOffColors.Coral
)

private val TurnedOffTypography = Typography(
    titleLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.3).sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

@Composable
fun TurnedOffTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TurnedOffColorScheme,
        typography = TurnedOffTypography,
        content = content
    )
}
