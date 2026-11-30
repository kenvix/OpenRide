package org.openride.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OpenRideTheme(settings: RideSettings = RideSettings(), content: @Composable () -> Unit) {
    val dark = when(settings.theme) { ThemeMode.SYSTEM -> isSystemInDarkTheme(); ThemeMode.LIGHT -> false; ThemeMode.DARK -> true }
    val context = LocalContext.current
    val scheme = when {
        settings.dynamicColor && dark -> dynamicDarkColorScheme(context)
        settings.dynamicColor -> dynamicLightColorScheme(context)
        dark -> darkColorScheme(primary=Color(0xFFB4C7FF),onPrimary=Color(0xFF0D2C62),primaryContainer=Color(0xFF2A4379),onPrimaryContainer=Color(0xFFDCE3FF))
        else -> expressiveLightColorScheme().copy(primary=Color(0xFF405B97),onPrimary=Color.White,primaryContainer=Color(0xFFDCE3FF),onPrimaryContainer=Color(0xFF001949))
    }
    MaterialExpressiveTheme(colorScheme = scheme, content = content)
}
