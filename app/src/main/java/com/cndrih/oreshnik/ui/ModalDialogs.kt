package com.cndrih.oreshnik.ui

import android.content.Context
import com.cndrih.oreshnik.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Creates every app-owned Material alert dialog with Oreshnik's explicit modal theme overlay.
 *
 * Passing the overlay here avoids relying only on the Activity's theme-attribute lookup,
 * which can be bypassed by wrapped or otherwise non-Activity contexts.
 */
internal fun oreshnikAlertDialogBuilder(context: Context): MaterialAlertDialogBuilder =
    MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_AICN_AlertDialog)
