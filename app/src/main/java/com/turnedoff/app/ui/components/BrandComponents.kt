package com.turnedoff.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.turnedoff.app.ui.theme.TurnedOffColors
import com.turnedoff.app.voice.JarvisMode
import kotlin.math.abs
import kotlin.math.sin

@Composable
fun TurnedOffLogoMark(
    modifier: Modifier = Modifier,
    size: Dp = 32.dp
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w / 2f
        val cy = h / 2f

        // Obsidian rounded background circle
        drawCircle(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF0B1020), Color(0xFF14213D))
            ),
            radius = w * 0.5f,
            center = Offset(cx, cy)
        )

        // Power-off arc (electric cyan)
        val radius = w * 0.30f
        val strokeWidth = w * 0.085f
        drawArc(
            color = TurnedOffColors.Cyan,
            startAngle = -55f,
            sweepAngle = 290f,
            useCenter = false,
            topLeft = Offset(cx - radius, cy - radius + h * 0.03f),
            size = Size(radius * 2f, radius * 2f),
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
        )

        // Power-off vertical stem
        drawLine(
            color = TurnedOffColors.Cyan,
            start = Offset(cx, h * 0.16f),
            end = Offset(cx, h * 0.40f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )

        // Center four-pointed AI spark (emerald mint)
        val sparkR = w * 0.14f
        val sparkY = cy + h * 0.05f
        val path = Path().apply {
            moveTo(cx, sparkY - sparkR)
            quadraticTo(cx + sparkR * 0.15f, sparkY - sparkR * 0.15f, cx + sparkR, sparkY)
            quadraticTo(cx + sparkR * 0.15f, sparkY + sparkR * 0.15f, cx, sparkY + sparkR)
            quadraticTo(cx - sparkR * 0.15f, sparkY + sparkR * 0.15f, cx - sparkR, sparkY)
            quadraticTo(cx - sparkR * 0.15f, sparkY - sparkR * 0.15f, cx, sparkY - sparkR)
            close()
        }
        drawPath(path = path, color = TurnedOffColors.Emerald)
    }
}

@Composable
fun StatusPill(
    label: String,
    accent: Color,
    background: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .background(background, RoundedCornerShape(50))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(accent, CircleShape)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = accent
        )
    }
}

@Composable
fun SparkIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        val r = w * 0.42f
        val p = Path().apply {
            moveTo(cx, cy - r)
            quadraticTo(cx + r * 0.18f, cy - r * 0.18f, cx + r, cy)
            quadraticTo(cx + r * 0.18f, cy + r * 0.18f, cx, cy + r)
            quadraticTo(cx - r * 0.18f, cy + r * 0.18f, cx - r, cy)
            quadraticTo(cx - r * 0.18f, cy - r * 0.18f, cx, cy - r)
            close()
        }
        drawPath(p, color = tint)
    }
}

@Composable
fun FeedWaveIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val sw = size.width * 0.11f
        drawCircle(color = tint, radius = size.width * 0.11f, center = Offset(size.width * 0.25f, size.height * 0.75f))
        drawArc(
            color = tint,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(size.width * -0.18f, size.height * 0.32f),
            size = Size(size.width * 0.86f, size.height * 0.86f),
            style = Stroke(width = sw, cap = StrokeCap.Round)
        )
        drawArc(
            color = tint,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(size.width * -0.46f, size.height * 0.04f),
            size = Size(size.width * 1.42f, size.height * 1.42f),
            style = Stroke(width = sw, cap = StrokeCap.Round)
        )
    }
}

@Composable
fun QueueClockIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val sw = size.width * 0.1f
        drawCircle(
            color = tint,
            radius = size.width * 0.38f,
            center = Offset(size.width / 2f, size.height / 2f),
            style = Stroke(width = sw)
        )
        drawLine(
            color = tint,
            start = Offset(size.width / 2f, size.height / 2f),
            end = Offset(size.width / 2f, size.height * 0.28f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(size.width / 2f, size.height / 2f),
            end = Offset(size.width * 0.68f, size.height * 0.58f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
    }
}

@Composable
fun ChipModelIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val sw = size.width * 0.095f
        val inset = size.width * 0.25f
        drawRoundRect(
            color = tint,
            topLeft = Offset(inset, inset),
            size = Size(size.width - inset * 2f, size.height - inset * 2f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.width * 0.1f),
            style = Stroke(width = sw)
        )
        drawCircle(color = tint, radius = size.width * 0.1f, center = Offset(size.width / 2f, size.height / 2f))
        val pins = listOf(0.36f, 0.64f)
        for (p in pins) {
            drawLine(tint, Offset(size.width * p, size.height * 0.1f), Offset(size.width * p, inset), sw, StrokeCap.Round)
            drawLine(tint, Offset(size.width * p, size.height - inset), Offset(size.width * p, size.height * 0.9f), sw, StrokeCap.Round)
            drawLine(tint, Offset(size.width * 0.1f, size.height * p), Offset(inset, size.height * p), sw, StrokeCap.Round)
            drawLine(tint, Offset(size.width - inset, size.height * p), Offset(size.width * 0.9f, size.height * p), sw, StrokeCap.Round)
        }
    }
}

@Composable
fun SendArrowIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.14f, h * 0.2f)
            lineTo(w * 0.88f, h * 0.5f)
            lineTo(w * 0.14f, h * 0.8f)
            lineTo(w * 0.28f, h * 0.5f)
            close()
        }
        drawPath(path, color = tint)
    }
}

@Composable
fun MicIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = w * 0.1f
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.34f, h * 0.12f),
            size = Size(w * 0.32f, h * 0.44f),
            cornerRadius = CornerRadius(w * 0.16f)
        )
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.22f, h * 0.28f),
            size = Size(w * 0.56f, h * 0.44f),
            style = Stroke(width = sw, cap = StrokeCap.Round)
        )
        drawLine(tint, Offset(w * 0.5f, h * 0.72f), Offset(w * 0.5f, h * 0.88f), sw, StrokeCap.Round)
        drawLine(tint, Offset(w * 0.34f, h * 0.88f), Offset(w * 0.66f, h * 0.88f), sw, StrokeCap.Round)
    }
}

@Composable
fun RobotFaceIcon(tint: Color, modifier: Modifier = Modifier.size(20.dp)) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = w * 0.095f
        drawLine(tint, Offset(w * 0.5f, h * 0.12f), Offset(w * 0.5f, h * 0.26f), sw, StrokeCap.Round)
        drawCircle(tint, radius = w * 0.06f, center = Offset(w * 0.5f, h * 0.12f))
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.16f, h * 0.26f),
            size = Size(w * 0.68f, h * 0.56f),
            cornerRadius = CornerRadius(w * 0.16f),
            style = Stroke(width = sw)
        )
        drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.37f, h * 0.49f))
        drawCircle(tint, radius = w * 0.07f, center = Offset(w * 0.63f, h * 0.49f))
        drawLine(tint, Offset(w * 0.35f, h * 0.67f), Offset(w * 0.65f, h * 0.67f), sw, StrokeCap.Round)
    }
}

@Composable
fun JarvisRobotOrbCompose(
    mode: JarvisMode,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp
) {
    val transition = rememberInfiniteTransition(label = "jarvis_orb")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2.0).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_phase"
    )

    val accent = when (mode) {
        JarvisMode.SPEAKING -> TurnedOffColors.Emerald
        JarvisMode.THINKING -> TurnedOffColors.Amber
        JarvisMode.COMMAND_LISTENING, JarvisMode.WAKE_LISTENING -> TurnedOffColors.Cyan
        JarvisMode.IDLE -> TurnedOffColors.Cyan.copy(alpha = 0.7f)
    }

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val s = minOf(w, h)
        val cx = w / 2f
        val cy = h / 2f
        val pulse = (sin(phase.toDouble()).toFloat() + 1f) * 0.5f

        val isActive = mode != JarvisMode.IDLE
        if (isActive) {
            drawCircle(
                color = accent.copy(alpha = 0.22f + pulse * 0.25f),
                radius = s * (0.45f + pulse * 0.04f),
                center = Offset(cx, cy),
                style = Stroke(width = s * 0.045f)
            )
        }

        val coreR = s * 0.41f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFF14213D), Color(0xFF0B1020)),
                center = Offset(cx, cy),
                radius = coreR
            ),
            radius = coreR,
            center = Offset(cx, cy)
        )
        drawCircle(
            color = accent,
            radius = coreR,
            center = Offset(cx, cy),
            style = Stroke(width = s * 0.042f)
        )

        // Antenna
        drawLine(accent, Offset(cx, cy - s * 0.24f), Offset(cx, cy - s * 0.16f), s * 0.03f, StrokeCap.Round)
        drawCircle(accent, radius = s * 0.028f, center = Offset(cx, cy - s * 0.255f))

        // Robot Head
        val headW = s * 0.44f
        val headH = s * 0.34f
        val left = cx - headW / 2f
        val top = cy - headH / 2f + s * 0.03f
        drawRoundRect(
            color = Color(0xFF16233E),
            topLeft = Offset(left, top),
            size = Size(headW, headH),
            cornerRadius = CornerRadius(s * 0.1f)
        )
        drawRoundRect(
            color = accent,
            topLeft = Offset(left, top),
            size = Size(headW, headH),
            cornerRadius = CornerRadius(s * 0.1f),
            style = Stroke(width = s * 0.028f)
        )

        // Blinking visor eyes
        val eyeY = top + headH * 0.38f
        val eyeOffset = headW * 0.22f
        val blink = if (phase > 5.95f) 0.25f else 1f
        val eyeR = s * 0.04f
        drawOval(
            color = accent,
            topLeft = Offset(cx - eyeOffset - eyeR, eyeY - eyeR * blink),
            size = Size(eyeR * 2f, eyeR * 2f * blink)
        )
        drawOval(
            color = accent,
            topLeft = Offset(cx + eyeOffset - eyeR, eyeY - eyeR * blink),
            size = Size(eyeR * 2f, eyeR * 2f * blink)
        )

        // Animated voice mouth equalizer bars
        val mouthY = top + headH * 0.74f
        val barW = s * 0.026f
        val spacing = s * 0.048f
        val startX = cx - 2f * spacing
        for (i in 0 until 5) {
            val amp = when (mode) {
                JarvisMode.SPEAKING -> 0.35f + 0.65f * abs(sin(phase * 2.5 + i * 1.1)).toFloat()
                JarvisMode.COMMAND_LISTENING -> 0.28f + 0.45f * abs(sin(phase * 1.6 + i * 0.9)).toFloat()
                JarvisMode.THINKING -> 0.25f + 0.35f * abs(sin(phase * 2.0 + i * 0.7)).toFloat()
                else -> 0.18f
            }
            val halfH = s * 0.052f * amp
            val bx = startX + i * spacing
            drawRoundRect(
                color = accent,
                topLeft = Offset(bx - barW / 2f, mouthY - halfH),
                size = Size(barW, halfH * 2f),
                cornerRadius = CornerRadius(barW)
            )
        }
    }
}

