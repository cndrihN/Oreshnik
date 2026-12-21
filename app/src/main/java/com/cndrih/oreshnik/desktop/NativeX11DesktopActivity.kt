package com.cndrih.oreshnik.desktop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import au.com.darkside.xserver.ScreenView
import au.com.darkside.xserver.XServer
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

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
    @Volatile private var activityDestroyed = false
    private var nativeServerStartPending = false
    private var nativeGeometryWaitStartedAtMs = 0L
    private var nativeAuthorizationCookie: ByteArray? = null
    private var xsdlLaunchPending = false
    private var resumingPersistedXsdlHandoff = false
    private lateinit var status: TextView
    private lateinit var screen: ScreenView
    private var activityRoot: FrameLayout? = null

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
                        // The service has persisted the hand-off before this broadcast.
                        // Treat the live transition like a recovered hand-off so any
                        // missing-app or launch failure clears the stale persisted flag.
                        resumingPersistedXsdlHandoff = true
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

        // A completed service hand-off is persisted because the Activity receiver may
        // be destroyed before ACTION_STOPPED is delivered.
        if (UbuntuDesktopService.hasPendingXsdlHandoff(this)) {
            resumingPersistedXsdlHandoff = true
            fallbackRequested = true
            showUnavailable("Resuming the XServer XSDL desktop switch…", false)
            launchXsdlSession()
            return
        }

        // Keep the native XServer process-owned across non-finishing Activity recreation.
        // The service and its XFCE process continue using the same cookie and display.
        val session = synchronized(displaySessionLock) {
            val existing = retainedDisplayServer
            if (existing != null) {
                Triple(existing, requireNotNull(retainedNativeCookie).copyOf(), true)
            } else {
                val cookie = savedInstanceState?.getByteArray(STATE_X11_COOKIE)
                    ?.takeIf { it.size == 16 }
                    ?.copyOf()
                    ?: ByteArray(16).also(SecureRandom()::nextBytes)
                val server = XServer(applicationContext, X11_PORT, null)
                server.setAuthorizationCookie(cookie)
                val configuredCookie = requireNotNull(server.getAuthorizationCookie()) {
                    "The embedded X11 server did not retain its authorization cookie."
                }
                check(configuredCookie.contentEquals(cookie)) {
                    "The embedded X11 server changed its authorization cookie during configuration."
                }
                server.setAccessControl(true)
                // XServer uses the conventional IPv4 integer representation for host ACL entries.
                server.accessControlHosts.add(0x7f000001)
                retainedDisplayServer = server
                retainedNativeCookie = cookie.copyOf()
                Triple(server, cookie, false)
            }
        }
        val server = session.first
        val cookie = session.second
        // A recreated Activity must reattach to the existing display, not call XServer.start()
        // again. Reinitializing the retained server invalidates live X11 drawable/window IDs.
        val retainedSessionActive = session.third && UbuntuDesktopService.isSessionActive(this)
        desktopServiceStarted = retainedSessionActive
        nativeAuthorizationCookie = cookie.copyOf()
        val cookieHex = cookie.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        displayServer = server
        screen = server.screen
        // Preserve the running XFCE/X11 root through Android's transient portrait layout
        // when the landscape host Activity is recreated.
        screen.setRetainLandscapeRootGeometry(true)
        // A retained ScreenView may still be attached to the previous Activity's root.
        (screen.parent as? ViewGroup)?.removeView(screen)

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
        activityRoot = root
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
                if (retainedSessionActive) {
                    // The recreated Activity is initially measured with the previous window
                    // bounds. Do not expose the retained X11 session as ready until Android's
                    // orientation/resize transition has settled; ScreenView.onSizeChanged()
                    // otherwise resizes the live root drawable while XFCE is reconnecting.
                    showRetainedDesktopWhenDisplayStable()
                    return
                }
                startNativeDesktopWhenDisplayStable(cookieHex)
            }
        })
    }

    /**
     * A recreated Activity reuses the live X server and XFCE process. Wait for the
     * replacement ScreenView to settle at its final geometry before declaring the
     * retained session attached. This path must never restart the X server/service.
     */
    private fun showRetainedDesktopWhenDisplayStable() {
        if (isFinishing || isDestroyed || !desktopServiceStarted) return
        if (nativeGeometryWaitStartedAtMs == 0L) {
            nativeGeometryWaitStartedAtMs = SystemClock.elapsedRealtime()
        }

        val expectedWidth = screen.width
        val expectedHeight = screen.height
        screen.postDelayed({
            if (isFinishing || isDestroyed || !desktopServiceStarted) return@postDelayed
            val geometryStable = screen.isLaidOut &&
                screen.width > 0 && screen.height > 0 &&
                screen.width == expectedWidth && screen.height == expectedHeight
            val landscapeReady = screen.width >= screen.height
            val geometryWaitExpired = SystemClock.elapsedRealtime() - nativeGeometryWaitStartedAtMs >=
                NATIVE_GEOMETRY_WAIT_TIMEOUT_MS
            if (!geometryStable || (!landscapeReady && !geometryWaitExpired)) {
                showRetainedDesktopWhenDisplayStable()
                return@postDelayed
            }

            if (!landscapeReady) {
                Log.w("NativeX11Desktop",
                    "Retained X11 session reattached after geometry timeout at ${screen.width}x${screen.height}.")
            } else {
                Log.i("NativeX11Desktop",
                    "Retained X11 session reattached after stable display geometry ${screen.width}x${screen.height}.")
            }
            status.text = "Ubuntu XFCE desktop"
            status.setBackgroundColor(0x88000000.toInt())
        }, 1_250L)
    }

    /**
     * Wait for Android's requested landscape transition to finish before starting X11.
     * Re-check the measured geometry after the delay; if WindowManager is still rotating or
     * resizing the Activity, wait another full stable interval instead of starting XFCE early.
     */
    private fun startNativeDesktopWhenDisplayStable(cookieHex: String) {
        if (isFinishing || isDestroyed || desktopServiceStarted || nativeStartFailed ||
            nativeServerStartPending) return
        if (nativeGeometryWaitStartedAtMs == 0L) {
            nativeGeometryWaitStartedAtMs = SystemClock.elapsedRealtime()
        }

        val expectedWidth = screen.width
        val expectedHeight = screen.height
        screen.postDelayed({
            if (isFinishing || isDestroyed || desktopServiceStarted || nativeStartFailed ||
                nativeServerStartPending) return@postDelayed
            val geometryStable = screen.isLaidOut &&
                screen.width > 0 && screen.height > 0 &&
                screen.width == expectedWidth && screen.height == expectedHeight
            val landscapeReady = screen.width >= screen.height
            val geometryWaitExpired = SystemClock.elapsedRealtime() - nativeGeometryWaitStartedAtMs >=
                NATIVE_GEOMETRY_WAIT_TIMEOUT_MS
            if (!geometryStable || (!landscapeReady && !geometryWaitExpired)) {
                startNativeDesktopWhenDisplayStable(cookieHex)
                return@postDelayed
            }
            if (!landscapeReady) {
                // X11 also works on portrait/square surfaces. Do not wait forever
                // when multi-window or foldable geometry cannot become landscape.
                Log.w("NativeX11Desktop",
                    "Landscape geometry timeout; using ${screen.width}x${screen.height}.")
            } else {
                Log.i("NativeX11Desktop",
                    "Stable display geometry ${screen.width}x${screen.height}; starting Ubuntu X11.")
            }
            startNativeDisplayServerAndDesktop(cookieHex)
        }, 1_250L)
    }

    /**
     * Serialize XServer start against the previous Activity's asynchronous shutdown.
     * This prevents rapid reopen from racing ServerSocket release on port 6100.
     */
    private fun startNativeDisplayServerAndDesktop(cookieHex: String) {
        val server = displayServer ?: return
        nativeServerStartPending = true

        // All ServerSocket start/stop operations share one ordered executor. If the
        // Activity is destroyed while start() is queued or running, onDestroy appends
        // stop() behind it; the start can never happen after the final stop.
        displayLifecycleExecutor.execute {
            val startResult = runCatching { server.start() }
            runOnUiThread {
                nativeServerStartPending = false
                if (activityDestroyed || isFinishing || isDestroyed) return@runOnUiThread
                if (startResult.getOrNull() != true) {
                    val detail = startResult.exceptionOrNull()?.message
                    nativeStartFailed = true
                    status.text = "The embedded Android X11 server could not bind to localhost:$X11_PORT." +
                        (detail?.let { "\n$it" } ?: "") +
                        "\nTap to open the XServer XSDL fallback."
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    status.isClickable = true
                    status.setOnClickListener { launchXsdlFallback() }
                    stopDisplayServerAsync("X11 server startup failed")
                    return@runOnUiThread
                }

                try {
                    UbuntuDesktopService.startNativeX11(this@NativeX11DesktopActivity, cookieHex)
                    desktopServiceStarted = true
                } catch (error: Exception) {
                    nativeStartFailed = true
                    status.text = "Unable to start Ubuntu desktop: ${error.message ?: error.javaClass.simpleName}"
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    status.isClickable = true
                    status.setOnClickListener { launchXsdlFallback() }
                    stopDisplayServerAsync("Ubuntu desktop service start failed")
                }
            }
        }
    }

    private fun launchXsdlFallback() {
        val launchIntent = packageManager.getLaunchIntentForPackage(UbuntuDesktopService.XSDL_PACKAGE)
        if (launchIntent == null) {
            clearAbandonedXsdlHandoff()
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

        // The service persists the hand-off before broadcasting STOPPED. A new Activity
        // can resume it from saved state if this Activity is destroyed before that broadcast.
        if (desktopServiceStarted && !stoppedByService) {
            UbuntuDesktopService.stopForXsdl(this)
        } else {
            launchXsdlSession(launchIntent)
        }
    }

    private fun clearAbandonedXsdlHandoff() {
        if (!resumingPersistedXsdlHandoff) return
        UbuntuDesktopService.clearPendingXsdlHandoff(this)
        resumingPersistedXsdlHandoff = false
    }

    private fun launchXsdlSession(existingIntent: Intent? = null) {
        if (xsdlLaunchPending) return
        val launchIntent = existingIntent
            ?: packageManager.getLaunchIntentForPackage(UbuntuDesktopService.XSDL_PACKAGE)
        if (launchIntent == null) {
            clearAbandonedXsdlHandoff()
            status.text = "XServer XSDL is not installed. Reinstall it from Google Play and tap to retry."
            status.isClickable = true
            status.setOnClickListener { launchXsdlFallback() }
            return
        }

        xsdlLaunchPending = true
        val displayShutdown = synchronized(displaySessionLock) { pendingDisplayShutdown }
        displayShutdown.whenComplete { _, shutdownError ->
            runOnUiThread {
                xsdlLaunchPending = false
                if (activityDestroyed || isFinishing || isDestroyed) return@runOnUiThread
                if (shutdownError != null) {
                    clearAbandonedXsdlHandoff()
                    status.text = "Unable to stop the embedded X11 display before switching: ${shutdownError.message}"
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    return@runOnUiThread
                }
                try {
                    // Bring XSDL forward first, then start the foreground service. The service
                    // waits for its local display socket and no longer burns its startup window
                    // while the external application is still launching.
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                    UbuntuDesktopService.startXsdl(this@NativeX11DesktopActivity)
                    UbuntuDesktopService.clearPendingXsdlHandoff(this@NativeX11DesktopActivity)
                    resumingPersistedXsdlHandoff = false
                    desktopServiceStarted = true
                    stoppedByService = false
                    keepDesktopService = true
                    status.text = "XServer XSDL opened. Ubuntu XFCE will start when its X11 display is ready."
                    // A recreated Activity used only to resume a persisted hand-off has no
                    // receiver attached; close its placeholder after handing off to XSDL.
                    if (!receiverRegistered) finish()
                } catch (error: Exception) {
                    clearAbandonedXsdlHandoff()
                    keepDesktopService = false
                    status.text = "Unable to open XServer XSDL: ${error.message ?: error.javaClass.simpleName}"
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    status.isClickable = true
                    status.setOnClickListener { launchXsdlFallback() }
                }
            }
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

    override fun onSaveInstanceState(outState: Bundle) {
        nativeAuthorizationCookie?.let { outState.putByteArray(STATE_X11_COOKIE, it.copyOf()) }
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (UbuntuDesktopService.hasPendingXsdlHandoff(this)) {
            resumingPersistedXsdlHandoff = true
            fallbackRequested = true
            launchXsdlSession()
        }
    }

    override fun onDestroy() {
        activityDestroyed = true
        if (receiverRegistered) runCatching { unregisterReceiver(desktopReceiver) }
        if (isFinishing) {
            clearAbandonedXsdlHandoff()
            // Only an explicit close tears down the retained native session. Configuration
            // and system-driven recreation keep the foreground XFCE session and XServer.
            stopDisplayServerAsync("Activity finishing")
            if (desktopServiceStarted && !stoppedByService && !keepDesktopService) {
                UbuntuDesktopService.stop(this)
            }
        } else {
            Log.i("NativeX11Desktop", "Activity destroyed without finishing; retaining the native X11 session for recreation.")
        }
        // Detach the retained ScreenView so it does not keep the old Activity's view tree
        // and window context alive. The next Activity attaches the same ScreenView instance.
        if (::screen.isInitialized && screen.parent === activityRoot) {
            (activityRoot as? ViewGroup)?.removeView(screen)
        }
        activityRoot = null
        super.onDestroy()
    }

    private fun stopDisplayServerAsync(reason: String): CompletableFuture<Unit> {
        val server = displayServer ?: return synchronized(displaySessionLock) { pendingDisplayShutdown }
        displayServer = null
        val shutdownComplete = CompletableFuture<Unit>()
        synchronized(displaySessionLock) {
            if (retainedDisplayServer === server) {
                retainedDisplayServer = null
                retainedNativeCookie = null
            }
            pendingDisplayShutdown = shutdownComplete
        }
        displayLifecycleExecutor.execute {
            try {
                server.stop()
                Log.i("NativeX11Desktop", "Embedded X11 server stopped ($reason).")
            } catch (error: Throwable) {
                Log.e("NativeX11Desktop", "Embedded X11 server shutdown failed ($reason).", error)
            } finally {
                shutdownComplete.complete(Unit)
            }
        }
        return shutdownComplete
    }

    companion object {
        const val X11_PORT = 6100
        const val X11_DISPLAY = "127.0.0.1:100"

        private const val STATE_X11_COOKIE = "native_x11_cookie"
        private const val NATIVE_GEOMETRY_WAIT_TIMEOUT_MS = 20_000L
        private val displaySessionLock = Any()
        private val displayLifecycleExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "oreshnik-x11-lifecycle").apply { isDaemon = true }
        }
        private var retainedDisplayServer: XServer? = null
        private var retainedNativeCookie: ByteArray? = null
        @Volatile private var pendingDisplayShutdown =
            CompletableFuture.completedFuture(Unit)
    }
}
