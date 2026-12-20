package com.vozagent.app.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import com.vozagent.app.domain.model.AgentState
import kotlin.math.abs

/**
 * Lightweight, draggable non-root floating status orb (requires SYSTEM_ALERT_WINDOW).
 * Lets the user see live listening status and tap to trigger a command from any app.
 */
class FloatingAssistantOverlay(
    private val context: Context,
    private val onTapOrb: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var orbView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    fun show() {
        if (orbView != null) return
        if (!Settings.canDrawOverlays(context)) return

        val density = context.resources.displayMetrics.density
        val sizePx = (58 * density).toInt()

        val badge = TextView(context).apply {
            text = "VOZ"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = createOrbDrawable(Color.parseColor("#0EA5E9"))
            elevation = 8 * density
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * density).toInt()
            y = (220 * density).toInt()
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        badge.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    runCatching { windowManager.updateViewLayout(badge, params) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) onTapOrb()
                    true
                }

                else -> false
            }
        }

        runCatching {
            windowManager.addView(badge, params)
            orbView = badge
            layoutParams = params
        }
    }

    fun updateState(state: AgentState) {
        val view = orbView ?: return
        val (label, colorHex) = when (state) {
            is AgentState.ListeningCommand -> "REC" to "#10B981"
            is AgentState.Processing, is AgentState.Executing -> "..." to "#F59E0B"
            is AgentState.Error -> "ERR" to "#EF4444"
            else -> "VOZ" to "#0EA5E9"
        }
        view.text = label
        view.background = createOrbDrawable(Color.parseColor(colorHex))
    }

    fun hide() {
        val view = orbView ?: return
        runCatching { windowManager.removeView(view) }
        orbView = null
        layoutParams = null
    }

    private fun createOrbDrawable(fillColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(4, Color.parseColor("#E0F2FE"))
        }
}
