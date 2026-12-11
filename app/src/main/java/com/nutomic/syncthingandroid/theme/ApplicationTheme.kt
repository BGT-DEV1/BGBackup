package com.nutomic.syncthingandroid.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

@Composable
fun ApplicationTheme(content: @Composable () -> Unit) {
    val green = androidx.compose.ui.graphics.Color(0xFF81FF00)
    val black = androidx.compose.ui.graphics.Color.Black
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = green, onPrimary = black,
            secondary = green, onSecondary = black,
            background = black, surface = black,
            surfaceVariant = androidx.compose.ui.graphics.Color(0xFF202020),
            onBackground = androidx.compose.ui.graphics.Color.White,
            onSurface = androidx.compose.ui.graphics.Color.White
        ),
        content = content
    )
}
