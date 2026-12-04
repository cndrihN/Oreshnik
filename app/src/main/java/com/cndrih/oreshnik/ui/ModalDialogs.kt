package com.cndrih.oreshnik.ui

import android.app.Dialog
import android.os.Build
import android.view.Window
import android.view.WindowManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.R
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AlertDialog

/**
 * Creates every app-owned Material alert dialog with Oreshnik's explicit modal theme overlay.
 *
 * Passing the overlay here avoids relying only on the Activity's theme-attribute lookup,
 * which can be bypassed by wrapped or otherwise non-Activity contexts.
 */
private class OreshnikMaterialAlertDialogBuilder(
    private val modalContext: Context
) : MaterialAlertDialogBuilder(modalContext, R.style.ThemeOverlay_AICN_AlertDialog) {
    override fun create(): AlertDialog {
        val dialog = super.create()
        applyOreshnikModalWindowEffects(modalContext, dialog.window)
        return dialog
    }
}

/**
 * Creates every app-owned Material alert dialog with Oreshnik's explicit modal theme overlay.
 * The builder's create() hook applies the blur before show(), including dialogs that install
 * their own OnShowListener later in their lifecycle.
 */
internal fun oreshnikAlertDialogBuilder(context: Context): MaterialAlertDialogBuilder {
    val modalBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(ContextCompat.getColor(context, R.color.modal_dialog_background))
        cornerRadius = context.resources.getDimension(R.dimen.modal_dialog_corner_radius)
    }
    return OreshnikMaterialAlertDialogBuilder(context).setBackground(modalBackground)
}

/**
 * Applies a subtle Android cross-window blur and the standard dim scrim to app-owned modal
 * windows. Android can disable cross-window blur for battery/performance reasons; the dim
 * scrim remains as a graceful fallback on those devices and on Android versions before S.
 */
internal fun applyOreshnikModalWindowEffects(context: Context, window: Window?) {
    if (window == null) return
    window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.setDimAmount(context.resources.getFraction(R.fraction.modal_scrim_dim_amount, 1, 1))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        val attributes = window.attributes
        attributes.blurBehindRadius = context.resources.getDimensionPixelSize(R.dimen.modal_blur_radius)
        window.attributes = attributes
    }
}


/**
 * Creates app-owned bottom sheets with a dedicated Oreshnik theme overlay.
 * The overlay pins Material 3 surface roles to the app's light/dark modal tokens,
 * preventing Android 12+ dynamic system palettes from tinting sheet surfaces.
 */
internal fun oreshnikBottomSheetDialog(context: Context): BottomSheetDialog =
    BottomSheetDialog(context, R.style.ThemeOverlay_AICN_BottomSheetDialog).also { dialog ->
        // Configure before show(), so custom OnShowListeners cannot accidentally bypass blur.
        applyOreshnikModalWindowEffects(context, dialog.window)
    }


/** Creates borderless custom floating dialogs on the same day/night app palette. */
internal fun oreshnikFloatingDialog(context: Context): Dialog =
    Dialog(context, R.style.Theme_AICN_FloatingDialog).also { dialog ->
        applyOreshnikModalWindowEffects(context, dialog.window)
    }
