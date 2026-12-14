package com.mobileagent.app.ui

import android.annotation.SuppressLint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/** Cool secondary glow for the lab backdrop (the UI accent stays amber). */
private val LabCyan = Color(0xFF3FB6E0)

/**
 * The app's backdrop: a dark AI-lab scene behind every tab.
 * Uses res/drawable-nodpi/lab_bg.(webp|png|jpg) when it is in the build, otherwise draws a
 * stand-in (dark gradient, a faint blueprint grid and two soft glows). A scrim on top keeps text readable.
 */
@SuppressLint("DiscouragedApi")
@Composable
fun LabBackground(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val ctx = LocalContext.current
    val imageId = remember { ctx.resources.getIdentifier("lab_bg", "drawable", ctx.packageName) }
    Box(modifier.fillMaxSize().background(AgentColors.Deep)) {
        if (imageId != 0) {
            // the scene sits low in the picture: keep it pinned to the bottom on any screen shape
            Image(
                painterResource(imageId), contentDescription = null,
                contentScale = ContentScale.Crop, alignment = Alignment.BottomCenter,
                modifier = Modifier.fillMaxSize(),
            )
            // the top is already dark; a light scrim lower down keeps chat text readable over the room
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.5f to AgentColors.Deep.copy(alpha = 0.15f),
                        1f to AgentColors.Deep.copy(alpha = 0.45f),
                    ),
                ),
            )
        } else {
            DrawnLab()
        }
        // screens over the backdrop are see-through; Material falls back to black text on a
        // transparent container, so set the theme's text colour as the default here
        CompositionLocalProvider(LocalContentColor provides AgentColors.Text) { content() }
    }
}

@Composable
private fun DrawnLab() {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(listOf(Color(0xFF060A12), AgentColors.Page, Color(0xFF05070C))))
        // blueprint grid, fading out toward the bottom
        val step = 32.dp.toPx()
        var x = 0f
        while (x < size.width) {
            drawLine(LabCyan.copy(alpha = 0.035f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
            x += step
        }
        var y = 0f
        while (y < size.height) {
            val fade = 1f - (y / size.height)
            drawLine(LabCyan.copy(alpha = 0.035f * fade + 0.01f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            y += step
        }
        // cool glow behind the upper content, warm glow low on the right
        drawCircle(
            Brush.radialGradient(listOf(LabCyan.copy(alpha = 0.16f), Color.Transparent), center = Offset(size.width * 0.2f, size.height * 0.18f), radius = size.width * 0.9f),
            radius = size.width * 0.9f, center = Offset(size.width * 0.2f, size.height * 0.18f),
        )
        drawCircle(
            Brush.radialGradient(listOf(AgentColors.Accent.copy(alpha = 0.08f), Color.Transparent), center = Offset(size.width * 0.95f, size.height * 0.85f), radius = size.width * 0.7f),
            radius = size.width * 0.7f, center = Offset(size.width * 0.95f, size.height * 0.85f),
        )
        // horizon line of a console desk
        val hy = size.height * 0.62f
        drawLine(
            Brush.horizontalGradient(listOf(Color.Transparent, LabCyan.copy(alpha = 0.18f), Color.Transparent)),
            Offset(0f, hy), Offset(size.width, hy), strokeWidth = 1.5f,
        )
    }
}
