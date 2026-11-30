package com.cndrih.oreshnik.ui

import android.view.View

/** Little "Light / Dark / System" preview tile used by the Color mode picker. */
internal class ThemePreviewView(
    context: android.content.Context,
    private val mode: Int,
    private val selected: Boolean
) : View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 14 * d
        val outer = android.graphics.RectF(3 * d, 3 * d, w - 3 * d, h - 3 * d)

        fun drawCard(dark: Boolean, clip: android.graphics.Path?) {
            canvas.save()
            if (clip != null) canvas.clipPath(clip)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = if (dark) 0xFF141413.toInt() else 0xFFF5F4EE.toInt()
            canvas.drawRoundRect(outer, r, r, paint)
            val inner = android.graphics.RectF(outer.left + 8 * d, outer.top + 8 * d, outer.right - 8 * d, outer.bottom - 8 * d)
            paint.color = if (dark) 0xFF202020.toInt() else 0xFFFFFFFF.toInt()
            canvas.drawRoundRect(inner, 10 * d, 10 * d, paint)
            paint.color = if (dark) 0xFF8A887F.toInt() else 0xFF9A988F.toInt()
            canvas.drawRoundRect(android.graphics.RectF(inner.left + 12 * d, inner.top + 14 * d, inner.left + 60 * d, inner.top + 17 * d), 2 * d, 2 * d, paint)
            canvas.drawRoundRect(android.graphics.RectF(inner.left + 12 * d, inner.top + 22 * d, inner.left + 44 * d, inner.top + 25 * d), 2 * d, 2 * d, paint)
            paint.color = if (dark) 0xFF9CC2FF.toInt() else 0xFF1E6FD9.toInt()
            canvas.drawCircle(inner.right - 14 * d, inner.bottom - 14 * d, 6 * d, paint)
            canvas.restore()
        }

        when (mode) {
            1 -> drawCard(false, null)
            2 -> drawCard(true, null)
            else -> {
                drawCard(false, null)
                val lowerRight = android.graphics.Path().apply {
                    moveTo(w, 0f); lineTo(w, h); lineTo(0f, h); close()
                }
                drawCard(true, lowerRight)
            }
        }
        if (selected) {
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = 2.5f * d
            paint.color = 0xFF8AB4F8.toInt()
            canvas.drawRoundRect(outer, r, r, paint)
            paint.style = android.graphics.Paint.Style.FILL
        }
    }
}
