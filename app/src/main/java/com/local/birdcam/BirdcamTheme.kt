package com.local.birdcam

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object BirdcamColors {
    val Ink = Color(0xFF101311)
    val Panel = Color(0xFF1B201C)
    val Line = Color(0xFF2D342F)
    val Paper = Color(0xFFF3EFE4)
    val Mute = Color(0xFFA8A396)
    val Faint = Color(0xFF6E6A60)
    val InkSoft = Color(0xFF3E453F)
    val Signal = Color(0xFF3DDC97)
    val Amber = Color(0xFFE4B15A)
    val TranslucentInk = Color(0xAA101311)
    val TranslucentPanel = Color(0xF51B201C)
    val GlassBar = Color(0xA3101311)
}

private val DarkColorScheme = darkColorScheme(
    background = BirdcamColors.Ink,
    surface = BirdcamColors.Panel,
    onBackground = BirdcamColors.Paper,
    onSurface = BirdcamColors.Paper,
    primary = BirdcamColors.Signal,
    secondary = BirdcamColors.Amber
)

@Composable
fun BirdcamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
