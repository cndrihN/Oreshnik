package com.cndrih.oreshnik

import android.content.Intent
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cndrih.oreshnik.data.AgentPreferences
import com.cndrih.oreshnik.ui.OreshnikAnimatedLogo

/** Full-screen, minimal wordmark splash inspired by the supplied reference. */
class SplashActivity : AppCompatActivity() {
    private val launchHandler = Handler(Looper.getMainLooper())
    private var launchStarted = false
    private var splashLogo: com.airbnb.lottie.LottieAnimationView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = AgentPreferences(this).themeMode
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val dark = when (mode) { 1 -> false; 2 -> true; else -> systemDark }

        // Pure white in light mode, with a matching dark surface in dark mode.
        val background = if (dark) android.graphics.Color.rgb(8, 8, 8) else android.graphics.Color.WHITE
        val foreground = if (dark) android.graphics.Color.WHITE else android.graphics.Color.rgb(20, 20, 19)

        window.statusBarColor = background
        window.navigationBarColor = background
        window.decorView.systemUiVisibility = if (dark) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }

        val root = FrameLayout(this).apply { setBackgroundColor(background) }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Play the full entrance, double-blink and ear-wink sequence before entering the app.
        val logo = OreshnikAnimatedLogo.create(
            context = this,
            repeat = false,
            contentDescription = getString(R.string.app_name) + " animated logo",
            autoPlay = false
        )
        splashLogo = logo
        logo.addAnimatorListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                launchMainOnce()
            }
        })
        brand.addView(logo, LinearLayout.LayoutParams(dp(68), dp(68)).apply {
            marginEnd = dp(10)
        })

        brand.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 38f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL), Typeface.NORMAL)
            paint.isFakeBoldText = false
            letterSpacing = 0.01f
            setTextColor(foreground)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(-2, -2))

        // Keep the wordmark centered, with an explicit loading indicator instead of a silent blank screen.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        content.addView(brand, LinearLayout.LayoutParams(-2, -2))
        val loading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(26), 0, 0)
        }
        loading.addView(android.widget.ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(foreground)
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
        loading.addView(TextView(this).apply {
            text = "Starting Oreshnik…"
            textSize = 13.5f
            setTextColor(foreground)
            alpha = 0.72f
        }, LinearLayout.LayoutParams(-2, -2))
        content.addView(loading)
        root.addView(content, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        setContentView(root)
        AppFileLogger.info("Splash", "Displayed ${if (dark) "dark" else "light"} launch screen")
        logo.playAnimation()
        // Safety timeout: the app still opens if an OEM animation engine fails to dispatch its end callback.
        launchHandler.postDelayed({ launchMainOnce() }, 3_800L)
    }

    private fun launchMainOnce() {
        if (launchStarted || isFinishing || isDestroyed) return
        launchStarted = true
        launchHandler.removeCallbacksAndMessages(null)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        launchHandler.removeCallbacksAndMessages(null)
        splashLogo?.cancelAnimation()
        splashLogo = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

}
