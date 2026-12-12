package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val MuseBridgeDarkScheme = darkColorScheme(
    primary = PhosphorGreen,
    onPrimary = InkOnAccent,
    primaryContainer = PhosphorGreenDim,
    onPrimaryContainer = PhosphorGreen,
    secondary = MatrixEmerald,
    onSecondary = InkOnAccent,
    secondaryContainer = MatrixEmeraldDim,
    onSecondaryContainer = RadMint,
    tertiary = RadMint,
    onTertiary = InkOnAccent,
    tertiaryContainer = RadMintDim,
    onTertiaryContainer = RadMint,
    error = HazardRed,
    onError = InkPrimary,
    errorContainer = HazardRedDim,
    onErrorContainer = HazardRed,
    background = TerminalBlack,
    onBackground = InkPrimary,
    surface = TerminalSurface,
    onSurface = InkPrimary,
    surfaceVariant = TerminalCard,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLowest = TerminalBlack,
    surfaceContainerLow = TerminalSurface,
    surfaceContainer = TerminalCard,
    surfaceContainerHigh = TerminalCardHigh,
    outline = TerminalBorder,
    outlineVariant = ColorTokens.SubtleDivider
)

object ColorTokens {
    val SubtleDivider = Color(0xFF14311B)
    val WarningAccent = PipAmber
    val WarningSurface = PipAmberDim
}

private val MuseBridgeShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun MuseBridgeTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = MuseBridgeDarkScheme,
        typography = MuseBridgeTypography,
        shapes = MuseBridgeShapes,
        content = content
    )
}
