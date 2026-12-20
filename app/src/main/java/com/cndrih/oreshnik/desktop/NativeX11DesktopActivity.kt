package com.cndrih.oreshnik.desktop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import au.com.darkside.xserver.ScreenView
import au.com.darkside.xserver.XServer
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import java.security.SecureRandom

/**
 * Primary embedded Android X11 display for the Ubuntu PRoot desktop.
 *
 * If this lightweight X server cannot host the XFCE session, XServer XSDL is
 * offered as an independent native X.Org fallback. No VNC/RFB/WebSocket path
 * is retained.
 */
class NativeX11DesktopActivity : AppCompatActivity() {
    private var displayServer: XServer? = null
    private var receiverRegistered = false
    private var stoppedByService = false
    private var desktopServiceStarted = false
    private var nativeStartFailed = false
    private var fallbackRequested = false
    private var keepDesktopService = false
    private lateinit var status: TextView
    private lateinit var screen: ScreenView

    private val desktopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UbuntuDesktopService.ACTION_READY -> {
                    if (fallbackRequested) {
                        keepDesktopService = true
                        status.text = "Ubuntu XFCE is ready in XServer XSDL."
                        status.setBackgroundColor(0x88000000.toInt())
                        finish()
                    } else {
                        status.text = "Ubuntu XFCE desktop"
                        status.setBackgroundColor(0x88000000.toInt())
                    }
                }
                UbuntuDesktopService.ACTION_FAILED -> {
                    val message = intent.getStringExtra(UbuntuDesktopService.EXTRA_ERROR)
                        ?: "Unknown desktop startup error."
                    nativeStartFailed = true
                    status.text = if (fallbackRequested) {
                        "XServer XSDL fallback could not start. Tap to retry.\n$message"
                    } else {
                        "Embedded X11 could not start. Tap to open the XServer XSDL fallback.\n$message"
                    }
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    status.isClickable = true
                    status.setOnClickListener { launchXsdlFallback() }
                }
                UbuntuDesktopService.ACTION_STOPPED -> {
                    stoppedByService = true
                    desktopServiceStarted = false
                    if (fallbackRequested) {
                        launchXsdlSession()
                    } else if (!nativeStartFailed) {
                        finish()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val manager = UbuntuRuntimeManager(applicationContext)
        if (!manager.isInstalled()) {
            showUnavailable("Ubuntu runtime is not installed. Complete Ubuntu Linux runtime setup in Settings first.", false)
            return
        }

        val cookie = ByteArray(16).also(SecureRandom()::nextBytes)
        val server = XServer(applicationContext, X11_PORT, null)
        server.setAuthorizationCookie(cookie)
        val configuredCookie = requireNotNull(server.getAuthorizationCookie()) {
            "The embedded X11 server did not retain its authorization cookie."
        }
        check(configuredCookie.contentEquals(cookie)) {
            "The embedded X11 server changed its authorization cookie during configuration."
        }
        val cookieHex = configuredCookie.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        server.setAccessControl(true)
        // XServer uses the conventional IPv4 integer representation for host ACL entries.
        server.accessControlHosts.add(0x7f000001)
        if (!server.start()) {
            showUnavailable("The embedded Android X11 server could not bind to localhost:$X11_PORT.", true)
            return
        }
        displayServer = server
        screen = server.screen

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(screen, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        status = TextView(this).apply {
            text = "Starting native Ubuntu desktop…"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(14, 8, 14, 8)
            setBackgroundColor(0x99000000.toInt())
            isClickable = false
        }
        root.addView(status, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ))
        setContentView(root)

        val filter = IntentFilter().apply {
            addAction(UbuntuDesktopService.ACTION_READY)
            addAction(UbuntuDesktopService.ACTION_FAILED)
            addAction(UbuntuDesktopService.ACTION_STOPPED)
        }
        ContextCompat.registerReceiver(this, desktopReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

        // Android first lays this Activity out using the previous (portrait) display bounds.
        // The forced landscape rotation is applied asynchronously. Starting the X server
        // before that rotation settles causes ScreenView.onSizeChanged() to replace its root
        // window while XFCE clients are connecting, leaving invalid X11 drawable/window IDs.
        screen.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (!screen.isLaidOut || screen.width <= 0 || screen.height <= 0) return
                if (screen.viewTreeObserver.isAlive) {
                    screen.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
                startNativeDesktopWhenDisplayStable(cookieHex)
            }
        })
    }

    /**
     * Wait for Android's requested landscape transition to finish before starting X11.
     * Re-check the measured geometry after the delay; if WindowManager is still rotating or
     * resizing the Activity, wait another full stable interval instead of starting XFCE early.
     */
    private fun startNativeDesktopWhenDisplayStable(cookieHex: String) {
        if (isFinishing || isDestroyed || desktopServiceStarted || nativeStartFailed) return
        val expectedWidth = screen.width
        val expectedHeight = screen.height
        screen.postDelayed({
            if (isFinishing || isDestroyed || desktopServiceStarted || nativeStartFailed) return@postDelayed
            val geometryStable = screen.isLaidOut &&
                screen.width > 0 && screen.height > 0 &&
                screen.width == expectedWidth && screen.height == expectedHeight &&
                screen.width >= screen.height
            if (!geometryStable) {
                startNativeDesktopWhenDisplayStable(cookieHex)
                return@postDelayed
            }

            Log.i("NativeX11Desktop", "Landscape display geometry stabilized at ${screen.width}x${screen.height}; starting Ubuntu X11.")
            try {
                UbuntuDesktopService.startNativeX11(this@NativeX11DesktopActivity, cookieHex)
                desktopServiceStarted = true
            } catch (error: Exception) {
                status.text = "Unable to start Ubuntu desktop: ${error.message ?: error.javaClass.simpleName}"
                status.setBackgroundColor(0xCC8B1E1E.toInt())
                nativeStartFailed = true
                status.isClickable = true
                status.setOnClickListener { launchXsdlFallback() }
                stopDisplayServerAsync("Ubuntu desktop service start failed")
                displayServer = null
            }
        }, 1_250L)
    }

    /**
     * XServer.stop() closes every active X11 client and may wait on client/resource locks.
     * Never run that synchronized teardown from Android's main thread during Activity shutdown.
     */
    private fun stopDisplayServerAsync(reason: String) {
        val server = displayServer ?: return
        displayServer = null
        Thread({
            runCatching { server.stop() }
                .onSuccess { Log.i("NativeX11Desktop", "Embedded X11 server stopped ($reason).") }
                .onFailure { Log.e("NativeX11Desktop", "Embedded X11 server shutdown failed ($reason).", it) }
        }, "oreshnik-x11-shutdown").apply {
            isDaemon = true
            start()
        }
    }

    private fun launchXsdlFallback() {
        val launchIntent = packageManager.getLaunchIntentForPackage(UbuntuDesktopService.XSDL_PACKAGE)
        if (launchIntent == null) {
            status.text = "XServer XSDL is not installed. Tap here to install it from Google Play, then return and tap again."
            status.setBackgroundColor(0xCC6D4C00.toInt())
            status.isClickable = true
            status.setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=${UbuntuDesktopService.XSDL_PACKAGE}")
                        )
                    )
                }.onFailure {
                    status.text = "Open Google Play and search for XServer XSDL (package x.org.server)."
                }
            }
            return
        }

        fallbackRequested = true
        status.isClickable = false
        status.text = "Switching to the standalone XServer XSDL display…"
        stopDisplayServerAsync("XSDL fallback")

        // Stop the embedded desktop service first if the native session is still alive.
        // The STOPPED broadcast starts the external XSDL session only after cleanup.
        if (desktopServiceStarted && !stoppedByService) {
            UbuntuDesktopService.stop(this)
        } else {
            launchXsdlSession(launchIntent)
        }
    }

    private fun launchXsdlSession(existingIntent: Intent? = null) {
        val launchIntent = existingIntent
            ?: packageManager.getLaunchIntentForPackage(UbuntuDesktopService.XSDL_PACKAGE)
        if (launchIntent == null) {
            status.text = "XServer XSDL is no longer installed. Reinstall it from Google Play and tap to retry."
            status.isClickable = true
            status.setOnClickListener { launchXsdlFallback() }
            return
        }

        try {
            // Start the foreground service before moving XSDL to the foreground.
            // The service waits for XSDL's local TCP display on 127.0.0.1:6000.
            UbuntuDesktopService.startXsdl(this)
            desktopServiceStarted = true
            stoppedByService = false
            keepDesktopService = true
            startActivity(launchIntent)
            status.text = "XServer XSDL opened. Select its display settings if prompted; Ubuntu XFCE will start when its X11 display is ready."
        } catch (error: Exception) {
            keepDesktopService = false
            status.text = "Unable to open XServer XSDL: ${error.message ?: error.javaClass.simpleName}"
            status.setBackgroundColor(0xCC8B1E1E.toInt())
            status.isClickable = true
            status.setOnClickListener { launchXsdlFallback() }
        }
    }

    private fun showUnavailable(message: String, offerXsdl: Boolean) {
        val text = TextView(this).apply {
            this.text = if (offerXsdl) {
                "$message\n\nTap to open the XServer XSDL fallback (a separate native Android X11 app)."
            } else {
                message
            }
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(28, 28, 28, 28)
            setBackgroundColor(0xFF101216.toInt())
            isClickable = offerXsdl
            if (offerXsdl) setOnClickListener { launchXsdlFallback() }
        }
        status = text
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(text, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        })
    }

    override fun onDestroy() {
        if (receiverRegistered) runCatching { unregisterReceiver(desktopReceiver) }
        stopDisplayServerAsync("Activity destroyed")
        if (isFinishing && desktopServiceStarted && !stoppedByService && !keepDesktopService) {
            UbuntuDesktopService.stop(this)
        }
        super.onDestroy()
    }

    companion object {
        const val X11_PORT = 6100
        const val X11_DISPLAY = "127.0.0.1:100"
    }
}
