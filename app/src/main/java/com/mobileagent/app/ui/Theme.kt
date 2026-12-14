package com.mobileagent.app.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.app.R

/*
 * Direction (unslop pass):
 *  Product   — an agent on your phone that runs your own Ollama model and works on files, apps and code
 *  Character — exact, quiet, hands-on
 *  World     — a terminal session on a workbench at night: ink surfaces, phosphor amber
 *  Moments   — the work log (tool calls and results as a terminal transcript) and the setup readout
 *  Signature — the amber `›` prompt that marks every action the agent takes
 */
object AgentColors {
    // Ink neutral ramp
    val Deep = Color(0xFF07080D)
    val Page = Color(0xFF0B0D14)
    val Card = Color(0xFF11141C)
    val Raised = Color(0xFF1A1E28)
    val Hairline = Color(0x14EEF0F5)

    // Text roles
    val Text = Color(0xFFEEF0F5)
    val Text2 = Color(0xFFA3A9B8)
    val Muted = Color(0xFF7A8296)

    // One accent: phosphor amber
    val Accent = Color(0xFFE8B35A)

    // Semantic
    val Positive = Color(0xFF4CC38A)
    val Negative = Color(0xFFE5484D)
}

val Sans = FontFamily(
    Font(R.font.geist_regular, FontWeight.Normal),
    Font(R.font.geist_medium, FontWeight.Medium),
    Font(R.font.geist_semibold, FontWeight.SemiBold),
)

val Mono = FontFamily(
    Font(R.font.geist_mono_regular, FontWeight.Normal),
    Font(R.font.geist_mono_medium, FontWeight.Medium),
)

val ControlShape = RoundedCornerShape(8.dp)
val CardShape = RoundedCornerShape(12.dp)
val PanelShape = RoundedCornerShape(16.dp)

/** Mono 12.5 for the work log, code and meta. */
val CodeStyle = TextStyle(fontFamily = Mono, fontSize = 12.5.sp, lineHeight = 18.sp)
val MetaStyle = TextStyle(fontFamily = Mono, fontSize = 12.sp, lineHeight = 16.sp, color = AgentColors.Muted)

private val scheme = darkColorScheme(
    primary = AgentColors.Text,
    onPrimary = AgentColors.Page,
    primaryContainer = AgentColors.Raised,
    onPrimaryContainer = AgentColors.Text,
    secondary = AgentColors.Text2,
    onSecondary = AgentColors.Page,
    secondaryContainer = AgentColors.Raised,
    onSecondaryContainer = AgentColors.Text,
    tertiary = AgentColors.Accent,
    onTertiary = AgentColors.Page,
    background = AgentColors.Page,
    onBackground = AgentColors.Text,
    surface = AgentColors.Page,
    onSurface = AgentColors.Text,
    surfaceVariant = AgentColors.Raised,
    onSurfaceVariant = AgentColors.Text2,
    surfaceContainerLowest = AgentColors.Deep,
    surfaceContainerLow = AgentColors.Card,
    surfaceContainer = AgentColors.Card,
    surfaceContainerHigh = AgentColors.Card,
    surfaceContainerHighest = AgentColors.Raised,
    surfaceTint = Color.Transparent,
    outline = Color(0x29EEF0F5),
    outlineVariant = AgentColors.Hairline,
    error = AgentColors.Negative,
    onError = AgentColors.Text,
)

private val typography = Typography().let { t ->
    t.copy(
        headlineSmall = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 24.sp, lineHeight = 30.sp),
        titleLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 18.sp, lineHeight = 24.sp),
        titleMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 20.sp),
        titleSmall = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
        bodyLarge = TextStyle(fontFamily = Sans, fontSize = 15.sp, lineHeight = 22.sp),
        bodyMedium = TextStyle(fontFamily = Sans, fontSize = 14.sp, lineHeight = 20.sp),
        bodySmall = TextStyle(fontFamily = Sans, fontSize = 13.sp, lineHeight = 20.sp),
        labelLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
        labelMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 16.sp),
        labelSmall = TextStyle(fontFamily = Sans, fontSize = 12.sp, lineHeight = 16.sp),
    )
}

@Composable
fun MobileAgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography, content = content)
}
