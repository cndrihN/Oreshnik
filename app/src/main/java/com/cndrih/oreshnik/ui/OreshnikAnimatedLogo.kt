package com.cndrih.oreshnik.ui

import android.content.Context
import android.view.View
import android.widget.ImageView
import com.airbnb.lottie.LottieAnimationView
import com.airbnb.lottie.LottieDrawable
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.R

/**
 * Builds the shared Oreshnik cat-robot animation from the bundled Lottie asset, preserving the supplied white app-icon tile.
 * The launcher icon is retained as a safe fallback if a future asset update becomes invalid.
 */
internal object OreshnikAnimatedLogo {
    fun create(
        context: Context,
        repeat: Boolean = false,
        contentDescription: String = "Oreshnik animated logo",
        autoPlay: Boolean = true
    ): LottieAnimationView = LottieAnimationView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        this.contentDescription = contentDescription
        setFallbackResource(R.mipmap.ic_launcher)
        setFailureListener { error ->
            AppFileLogger.error("Branding", "Oreshnik Lottie asset failed to load; using the launcher icon fallback.", error)
        }
        repeatMode = LottieDrawable.RESTART
        repeatCount = if (repeat) LottieDrawable.INFINITE else 0
        setAnimation(R.raw.oreshnik_cat_robot)
        if (autoPlay) {
            if (isAttachedToWindow) {
                playAnimation()
            } else {
                val attachListener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) {
                        view.removeOnAttachStateChangeListener(this)
                        (view as? LottieAnimationView)?.playAnimation()
                    }

                    override fun onViewDetachedFromWindow(view: View) = Unit
                }
                addOnAttachStateChangeListener(attachListener)
            }
        }
    }
}
