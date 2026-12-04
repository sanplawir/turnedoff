package com.turnedoff.app.ui.components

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
