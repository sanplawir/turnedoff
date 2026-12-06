package com.turnedoff.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Manages the system-wide floating JARVIS robot circle + live speaking/dictation subtitle popup.
 * Strictly checks Settings.canDrawOverlays() before attaching to WindowManager.
 */
class JarvisOverlayManager(
    private val context: Context,
    private val onOrbTap: () -> Unit,
    private val onDoneTap: () -> Unit,
    private val onDismissTap: () -> Unit,
    private val onOpenAppTap: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootLayout: LinearLayout? = null
    private var orbView: JarvisRobotOrbView? = null
    private var subtitleCard: LinearLayout? = null
    private var statusTitleView: TextView? = null
    private var actionBtnView: TextView? = null
    private var subtitleTextView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    @Volatile
    private var isAttached = false
    @Volatile
    private var hasDisplayedOutcome = false

    fun canShowOverlay(): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (t: Throwable) {
        JarvisLog.e("UI_OVERLAY", "canDrawOverlays check failed", t)
        false
    }

    fun isOverlayAttached(): Boolean = isAttached

    fun hasDisplayedFinalOutcome(): Boolean = hasDisplayedOutcome

    fun markPendingSession() {
        hasDisplayedOutcome = false
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(mode: JarvisMode, subtitle: String, isFinalOutcome: Boolean = false) {
        if (isFinalOutcome) {
            hasDisplayedOutcome = true
        }
        mainHandler.post {
            if (!canShowOverlay()) {
                JarvisLog.w("UI_OVERLAY", "Cannot show overlay (mode=$mode): SYSTEM_ALERT_WINDOW permission not granted")
                return@post
            }
            if (!isAttached) {
                createAndAttachOverlay()
            }
            updateInternal(mode, subtitle)
        }
    }

    fun update(mode: JarvisMode, subtitle: String, isFinalOutcome: Boolean = false) {
        if (isFinalOutcome) {
            hasDisplayedOutcome = true
        }
        mainHandler.post {
            if (isAttached) {
                updateInternal(mode, subtitle)
            }
        }
    }

    fun updateMicLevel(level: Float) {
        mainHandler.post {
            orbView?.setMicLevel(level)
        }
    }

    /**
     * Dismisses the overlay ONLY when [force] is true (explicit user close or service shutdown)
     * OR a final answer/error was already displayed ([hasDisplayedOutcome]).
     */
    fun hide(reason: String = "UNSPECIFIED", force: Boolean = false): Boolean {
        if (!force && !hasDisplayedOutcome) {
            JarvisLog.w("UI_DISMISS", "Blocked premature dismiss (reason=$reason) because no final answer or error has been shown yet")
            return false
        }
        JarvisLog.d("UI_DISMISS", "Hiding overlay reason=$reason force=$force hasDisplayedOutcome=$hasDisplayedOutcome attached=$isAttached")
        mainHandler.post {
            if (isAttached && rootLayout != null) {
                try {
                    windowManager.removeView(rootLayout)
                } catch (t: Throwable) {
                    JarvisLog.e("UI_DISMISS", "windowManager.removeView failed (reason=$reason)", t)
                }
            }
            isAttached = false
            hasDisplayedOutcome = false
            rootLayout = null
            orbView = null
            subtitleCard = null
            statusTitleView = null
            actionBtnView = null
            subtitleTextView = null
            layoutParams = null
            JarvisStateBus.update { it.copy(isOverlayShowing = false) }
        }
        return true
    }

    private fun updateInternal(mode: JarvisMode, subtitle: String) {
        orbView?.setMode(mode)
        val badgeText = when (mode) {
            JarvisMode.COMMAND_LISTENING -> "JARVIS · LISTENING"
            JarvisMode.THINKING -> "JARVIS · THINKING"
            JarvisMode.SPEAKING -> "JARVIS · SPEAKING"
            JarvisMode.WAKE_LISTENING -> "JARVIS · READY"
            JarvisMode.IDLE -> "JARVIS"
        }
        statusTitleView?.text = badgeText
        statusTitleView?.setTextColor(
            when (mode) {
                JarvisMode.SPEAKING -> Color.parseColor("#34D399")
                JarvisMode.THINKING -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#22D3EE")
            }
        )
        actionBtnView?.text = if (mode == JarvisMode.COMMAND_LISTENING) "Send" else "Ask"
        actionBtnView?.visibility = if (mode == JarvisMode.THINKING) View.GONE else View.VISIBLE
        subtitleTextView?.text = subtitle.ifBlank { "Tap robot to speak..." }
        subtitleCard?.visibility = View.VISIBLE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createAndAttachOverlay() {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        val orb = JarvisRobotOrbView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76))
        }

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#F20B1020"))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#7722D3EE"))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dp(12), dp(9), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(268), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val statusLabel = TextView(context).apply {
            text = "JARVIS"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#22D3EE"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val actionBtn = TextView(context).apply {
            text = "Ask"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#34D399"))
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                if (text == "Send") onDoneTap() else onOrbTap()
            }
        }

        val openBtn = TextView(context).apply {
            text = "Open"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(6), dp(2), dp(8), dp(2))
            setOnClickListener { onOpenAppTap() }
        }

        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FB7185"))
            setPadding(dp(6), dp(2), dp(2), dp(2))
            setOnClickListener { onDismissTap() }
        }

        headerRow.addView(statusLabel)
        headerRow.addView(actionBtn)
        headerRow.addView(openBtn)
        headerRow.addView(closeBtn)

        val subtitleView = TextView(context).apply {
            text = "JARVIS online. How can I help?"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#F1F5F9"))
            maxLines = 6
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(5)
            }
        }

        card.addView(headerRow)
        card.addView(subtitleView)

        container.addView(orb)
        container.addView(card)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(76)
        }

        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragged = false

        orb.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        dragged = true
                        params.x = startX + dx
                        params.y = startY + dy
                        try {
                            windowManager.updateViewLayout(container, params)
                        } catch (t: Throwable) {
                            JarvisLog.e("UI_OVERLAY", "updateViewLayout failed while dragging orb", t)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        onOrbTap()
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager.addView(container, params)
            rootLayout = container
            orbView = orb
            subtitleCard = card
            statusTitleView = statusLabel
            actionBtnView = actionBtn
            subtitleTextView = subtitleView
            layoutParams = params
            isAttached = true
            JarvisStateBus.update { it.copy(isOverlayShowing = true) }
            JarvisLog.d("UI_OVERLAY", "Overlay attached to WindowManager successfully")
        } catch (t: Throwable) {
            JarvisLog.e("UI_OVERLAY", "Failed to attach floating overlay to WindowManager", t)
            JarvisStateBus.update {
                it.copy(
                    isOverlayShowing = false,
                    statusNote = "Could not display JARVIS popup: ${t.message ?: t.javaClass.simpleName}"
                )
            }
        }
    }
}
