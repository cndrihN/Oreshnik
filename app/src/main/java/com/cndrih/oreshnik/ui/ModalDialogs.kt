package com.cndrih.oreshnik.ui

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.R
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Creates every app-owned Material alert dialog with Oreshnik's explicit modal theme overlay.
 *
 * Passing the overlay here avoids relying only on the Activity's theme-attribute lookup,
 * which can be bypassed by wrapped or otherwise non-Activity contexts.
 */
internal fun oreshnikAlertDialogBuilder(context: Context): MaterialAlertDialogBuilder {
    // MaterialAlertDialogBuilder creates its own MaterialShapeDrawable during construction.
    // Supplying the modal surface here prevents its default surfaceContainerHigh tint from
    // leaking the device's dynamic blue/grey palette into Oreshnik dialogs.
    val modalBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(ContextCompat.getColor(context, R.color.modal_dialog_background))
        cornerRadius = context.resources.getDimension(R.dimen.modal_dialog_corner_radius)
    }
    return MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_AICN_AlertDialog)
        .setBackground(modalBackground)
}


/**
 * Creates app-owned bottom sheets with a dedicated Oreshnik theme overlay.
 * The overlay pins Material 3 surface roles to the app's light/dark modal tokens,
 * preventing Android 12+ dynamic system palettes from tinting sheet surfaces.
 */
internal fun oreshnikBottomSheetDialog(context: Context): BottomSheetDialog =
    BottomSheetDialog(context, R.style.ThemeOverlay_AICN_BottomSheetDialog)


/** Creates borderless custom floating dialogs on the same day/night app palette. */
internal fun oreshnikFloatingDialog(context: Context): Dialog =
    Dialog(context, R.style.Theme_AICN_FloatingDialog)
