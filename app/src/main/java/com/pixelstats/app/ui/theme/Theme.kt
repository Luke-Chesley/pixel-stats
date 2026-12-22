package com.pixelstats.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val FallbackDarkColors = darkColorScheme(
    primary = Color(0xFF9CD6B2),
    onPrimary = Color(0xFF003920),
    primaryContainer = Color(0xFF195136),
    onPrimaryContainer = Color(0xFFB8F2CD),
    secondary = Color(0xFFB6CCB9),
    secondaryContainer = Color(0xFF384B3C),
    tertiary = Color(0xFFA2CEDF),
    tertiaryContainer = Color(0xFF214C5B),
    surface = Color(0xFF101511),
    surfaceContainer = Color(0xFF1C211D),
    surfaceContainerHigh = Color(0xFF262C27)
)

private val FallbackLightColors = lightColorScheme(
    primary = Color(0xFF2A6A4A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB8F2CD),
    onPrimaryContainer = Color(0xFF002111),
    secondary = Color(0xFF4F6353),
    secondaryContainer = Color(0xFFD2E8D4),
    tertiary = Color(0xFF3B6474),
    tertiaryContainer = Color(0xFFBEEAFD),
    surface = Color(0xFFF6FBF4),
    surfaceContainer = Color(0xFFEBEFE9),
    surfaceContainerHigh = Color(0xFFE5EAE4)
)

@Composable
fun PixelStatsTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (darkTheme) FallbackDarkColors else FallbackLightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
