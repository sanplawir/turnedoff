package com.turnedoff.app.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.sin

/**
 * Lightweight animated circular JARVIS robot orb rendered directly on Android Canvas
 * for the system-wide floating overlay (zero Compose/Lifecycle overhead in a background Service).
 */
class JarvisRobotOrbView(context: Context) : View(context) {

    private var mode: JarvisMode = JarvisMode.COMMAND_LISTENING
    private var phase: Float = 0f
    private var liveMicLevel: Float = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B1020")
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#16233E")
        style = Paint.Style.FILL
    }
    private val headBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val rect = RectF()
    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 1600L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    fun setMode(newMode: JarvisMode) {
        mode = newMode
        invalidate()
    }

    fun setMicLevel(level: Float) {
        liveMicLevel = level.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val size = minOf(w, h)
        if (size <= 0f) return
        val cx = w / 2f
        val cy = h / 2f

        val accent = when (mode) {
            JarvisMode.SPEAKING -> Color.parseColor("#34D399") // Emerald Mint
            JarvisMode.THINKING -> Color.parseColor("#F59E0B") // Amber
            else -> Color.parseColor("#22D3EE")                // Electric Cyan
        }

        val pulse = (sin(phase.toDouble()).toFloat() + 1f) * 0.5f

        // Outer breathing soundwave halo
        glowPaint.color = Color.argb((45 + (pulse * 75)).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
        glowPaint.strokeWidth = size * 0.05f
        canvas.drawCircle(cx, cy, size * (0.43f + pulse * 0.04f), glowPaint)

        // Core obsidian circle
        val coreRadius = size * 0.41f
        canvas.drawCircle(cx, cy, coreRadius, bgPaint)

        // Crisp neon outer border ring
        ringPaint.color = accent
        ringPaint.strokeWidth = size * 0.045f
        canvas.drawCircle(cx, cy, coreRadius, ringPaint)

        // Robot antenna tip
        headBorderPaint.color = accent
        headBorderPaint.strokeWidth = size * 0.03f
        canvas.drawLine(cx, cy - size * 0.24f, cx, cy - size * 0.16f, headBorderPaint)
        eyePaint.color = accent
        canvas.drawCircle(cx, cy - size * 0.255f, size * 0.028f, eyePaint)

        // Rounded geometric robot head
        val headW = size * 0.44f
        val headH = size * 0.34f
        rect.set(cx - headW / 2f, cy - headH / 2f + size * 0.03f, cx + headW / 2f, cy + headH / 2f + size * 0.03f)
        canvas.drawRoundRect(rect, size * 0.10f, size * 0.10f, headPaint)
        canvas.drawRoundRect(rect, size * 0.10f, size * 0.10f, headBorderPaint)

        // Glowing robot visor eyes (gentle periodic blink)
        val eyeY = rect.top + headH * 0.38f
        val eyeOffsetX = headW * 0.22f
        val blinkFactor = if (phase > 5.95f) 0.22f else 1f
        val eyeR = size * 0.042f
        val eyeRectL = RectF(cx - eyeOffsetX - eyeR, eyeY - eyeR * blinkFactor, cx - eyeOffsetX + eyeR, eyeY + eyeR * blinkFactor)
        val eyeRectR = RectF(cx + eyeOffsetX - eyeR, eyeY - eyeR * blinkFactor, cx + eyeOffsetX + eyeR, eyeY + eyeR * blinkFactor)
        canvas.drawOval(eyeRectL, eyePaint)
        canvas.drawOval(eyeRectR, eyePaint)

        // Animated voice mouth equalizer bars (dance dynamically while speaking/listening)
        barPaint.color = accent
        val mouthY = rect.bottom - headH * 0.24f
        val barCount = 5
        val barW = size * 0.026f
        val spacing = size * 0.048f
        val startX = cx - ((barCount - 1) * spacing) / 2f
        for (i in 0 until barCount) {
            val amp = when (mode) {
                JarvisMode.SPEAKING -> 0.35f + 0.65f * abs(sin(phase * 2.5 + i * 1.1)).toFloat()
                JarvisMode.COMMAND_LISTENING -> {
                    val base = 0.22f + liveMicLevel * 0.78f
                    (base * (0.65f + 0.35f * abs(sin(phase * 2.0 + i * 0.9)).toFloat())).coerceIn(0.2f, 1f)
                }
                JarvisMode.THINKING -> 0.25f + 0.35f * abs(sin(phase * 2.0 + i * 0.7)).toFloat()
                else -> 0.2f
            }
            val halfH = size * 0.055f * amp
            val bx = startX + i * spacing
            rect.set(bx - barW / 2f, mouthY - halfH, bx + barW / 2f, mouthY + halfH)
            canvas.drawRoundRect(rect, barW, barW, barPaint)
        }
    }
}
