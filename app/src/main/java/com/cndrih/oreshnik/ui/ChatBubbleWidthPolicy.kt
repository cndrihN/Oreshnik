package com.cndrih.oreshnik.ui

/**
 * Keeps user-authored chat bubbles compact while allowing long messages to wrap.
 * The input is the width actually offered by the chat row, not the physical display width.
 */
internal object ChatBubbleWidthPolicy {
    const val MAX_WIDTH_FRACTION = 0.82f

    fun maxWidthPx(availableWidthPx: Int): Int {
        if (availableWidthPx <= 0) return 0
        return (availableWidthPx * MAX_WIDTH_FRACTION)
            .toInt()
            .coerceIn(1, availableWidthPx)
    }
}
