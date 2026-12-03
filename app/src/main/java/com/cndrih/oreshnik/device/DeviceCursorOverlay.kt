package com.cndrih.oreshnik.device

import android.animation.ValueAnimator
import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator

/**
 * Non-interactive arrow pointer shown during explicit user-requested Accessibility gestures.
 * Uses an accessibility overlay, so it neither requests overlay permission nor intercepts touch.
 */
internal class DeviceCursorOverlay(private val service: AccessibilityService) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private val width = (34 * density).toInt()
    private val height = (44 * density).toInt()
    private val params = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }
    private val pointer = ArrowView()
    private var animator: ValueAnimator? = null
    private var x = 0f
    private var y = 0f
    private var attached = false
    private var hideRunnable: Runnable? = null

    @Synchronized
    fun animateTo(targetX: Float, targetY: Float, durationMs: Long = 220L) {
        ensureAttached()
        animator?.cancel()
        pointer.visibility = View.VISIBLE
        pointer.alpha = 1f
        hideRunnable?.let(pointer::removeCallbacks)
        val fromX = x
        val fromY = y
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs.coerceIn(100L, 700L)
            interpolator = DecelerateInterpolator()
            addUpdateListener { value ->
                val fraction = value.animatedValue as Float
                setPosition(fromX + (targetX - fromX) * fraction, fromY + (targetY - fromY) * fraction)
            }
            start()
        }
        scheduleHide()
    }

    @Synchronized
    fun animatePath(path: Path, durationMs: Long) {
        val measure = PathMeasure(path, false)
        val length = measure.length
        if (length <= 1f) {
            val bounds = RectF()
            path.computeBounds(bounds, true)
            animateTo(bounds.left, bounds.top, 160L)
            return
        }
        ensureAttached()
        animator?.cancel()
        pointer.visibility = View.VISIBLE
        pointer.alpha = 1f
        hideRunnable?.let(pointer::removeCallbacks)
        val position = FloatArray(2)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs.coerceIn(120L, 1800L)
            interpolator = DecelerateInterpolator()
            addUpdateListener { value ->
                measure.getPosTan(length * (value.animatedValue as Float), position, null)
                setPosition(position[0], position[1])
            }
            start()
        }
        scheduleHide()
    }

    private fun ensureAttached() {
        if (attached) return
        runCatching {
            windowManager.addView(pointer, params)
            attached = true
        }
    }

    private fun setPosition(screenX: Float, screenY: Float) {
        x = screenX
        y = screenY
        if (!attached) return
        params.x = screenX.toInt().coerceAtLeast(0)
        params.y = screenY.toInt().coerceAtLeast(0)
        runCatching { windowManager.updateViewLayout(pointer, params) }
    }

    private fun scheduleHide() {
        val hide = Runnable {
            pointer.animate().alpha(0f).setDuration(260L).withEndAction {
                pointer.visibility = View.INVISIBLE
            }.start()
        }
        hideRunnable = hide
        pointer.postDelayed(hide, 1050L)
    }

    @Synchronized
    fun dispose() {
        animator?.cancel()
        animator = null
        hideRunnable?.let(pointer::removeCallbacks)
        hideRunnable = null
        if (attached) runCatching { windowManager.removeView(pointer) }
        attached = false
    }

    private inner class ArrowView : View(service) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 111, 217)
            style = Paint.Style.FILL
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val shape = Path().apply {
            moveTo(1f * density, 1f * density)
            lineTo(1f * density, 32f * density)
            lineTo(9f * density, 24f * density)
            lineTo(16f * density, 39f * density)
            lineTo(21f * density, 36.5f * density)
            lineTo(14f * density, 21.5f * density)
            lineTo(31f * density, 21.5f * density)
            close()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawPath(shape, fill)
            canvas.drawPath(shape, outline)
        }
    }
}
