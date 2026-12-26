package com.fastdrop.transfer.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val type = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontSize = 17.sp, lineHeight = 24.sp, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.sp),
        labelSmall = labelSmall.copy(fontSize = 12.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
        labelMedium = labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
    )
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF235DC7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8F0FF),
    onPrimaryContainer = Color(0xFF15438F),
    secondary = Color(0xFF126B55),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD2F4EF),
    onSecondaryContainer = Color(0xFF003831),
    background = Color(0xFFF5F7F9),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF5F7F9),
    surfaceContainer = Color(0xFFF0F3F7),
    surfaceContainerHigh = Color(0xFFEAF0F6),
    surfaceContainerHighest = Color(0xFFE3E9F2),
    outlineVariant = Color(0xFFDCE3EB),
    tertiary = Color(0xFF955010),
    onBackground = Color(0xFF18212E),
    surface = Color.White,
    onSurface = Color(0xFF18212E),
    surfaceVariant = Color(0xFFECF0F7),
    onSurfaceVariant = Color(0xFF536174)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF94BAFF),
    onPrimary = Color(0xFF102443),
    primaryContainer = Color(0xFF213655),
    onPrimaryContainer = Color(0xFFE8F0FF),
    secondary = Color(0xFF63D6AF),
    onSecondary = Color(0xFF003731),
    background = Color(0xFF11151B),
    surfaceContainerLowest = Color(0xFF10141A),
    surfaceContainerLow = Color(0xFF171B22),
    surfaceContainer = Color(0xFF1D232C),
    surfaceContainerHigh = Color(0xFF232B36),
    surfaceContainerHighest = Color(0xFF293340),
    secondaryContainer = Color(0xFF164339),
    onSecondaryContainer = Color(0xFFC6F7E9),
    outlineVariant = Color(0xFF394352),
    tertiary = Color(0xFFFFBC82),
    onBackground = Color(0xFFEDF2FA),
    surface = Color(0xFF171B22),
    onSurface = Color(0xFFEDF2FA),
    surfaceVariant = Color(0xFF232936),
    onSurfaceVariant = Color(0xFFABB7C8)
)

@Composable
fun CrossDropTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = type,
        content = content
    )
}
