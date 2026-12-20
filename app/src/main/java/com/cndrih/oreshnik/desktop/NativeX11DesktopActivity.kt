package com.cndrih.oreshnik.desktop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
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
 * Native Android-hosted X11 display for the Ubuntu PRoot desktop.
 *
 * The embedded X server listens only on 127.0.0.1 and requires a fresh
 * per-session MIT-MAGIC-COOKIE-1 credential. The PRoot desktop connects to
 * DISPLAY=127.0.0.1:100; no VNC server, WebSocket proxy or WebView is involved.
 */
class NativeX11DesktopActivity : AppCompatActivity() {
    private var displayServer: XServer? = null
    private var receiverRegistered = false
    private var stoppedByService = false
    private var desktopServiceStarted = false
    private var nativeStartFailed = false
    private var fallbackRequested = false
    private lateinit var status: TextView
    private lateinit var screen: ScreenView

    private val desktopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UbuntuDesktopService.ACTION_READY -> {
                    status.text = "Ubuntu XFCE desktop"
                    status.setBackgroundColor(0x88000000.toInt())
                }
                UbuntuDesktopService.ACTION_FAILED -> {
                    nativeStartFailed = true
                    status.text = "Native X11 could not start. Tap here to open the VNC fallback.\n" +
                        (intent.getStringExtra(UbuntuDesktopService.EXTRA_ERROR) ?: "Unknown error")
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    status.isClickable = true
                    status.setOnClickListener {
                        fallbackRequested = true
                        status.isClickable = false
                        status.text = "Stopping native display and opening VNC fallback…"
                        UbuntuDesktopService.stop(this@NativeX11DesktopActivity)
                    }
                }
                UbuntuDesktopService.ACTION_STOPPED -> {
                    stoppedByService = true
                    if (fallbackRequested) {
                        startActivity(Intent(this@NativeX11DesktopActivity, UbuntuDesktopActivity::class.java))
                        finish()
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
            showUnavailable("Ubuntu runtime is not installed. Complete Ubuntu Linux runtime setup in Settings first.")
            return
        }

        val cookie = ByteArray(16).also(SecureRandom()::nextBytes)
        val cookieHex = cookie.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val server = XServer(applicationContext, X11_PORT, null)
        server.setAuthorizationCookie(cookie)
        server.setAccessControl(true)
        // XServer uses the conventional IPv4 integer representation for host ACL entries.
        server.accessControlHosts.add(0x7f000001)
        if (!server.start()) {
            showUnavailable("The native X11 display could not bind to localhost:$X11_PORT.")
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

        // ScreenView creates the X11 root window from its measured width/height in
        // onSizeChanged(). Do not start XFCE/accept X11 clients before that first layout:
        // an early client would negotiate a zero-sized root screen.
        screen.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (!screen.isLaidOut || screen.width <= 0 || screen.height <= 0) return
                if (screen.viewTreeObserver.isAlive) {
                    screen.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
                try {
                    UbuntuDesktopService.startNativeX11(this@NativeX11DesktopActivity, cookieHex)
                    desktopServiceStarted = true
                } catch (error: Exception) {
                    status.text = "Unable to start Ubuntu desktop: ${error.message ?: error.javaClass.simpleName}"
                    status.setBackgroundColor(0xCC8B1E1E.toInt())
                    server.stop()
                    displayServer = null
                }
            }
        })
    }

    private fun showUnavailable(message: String) {
        val text = TextView(this).apply {
            this.text = "$message\n\nTap to open the legacy VNC desktop viewer."
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(28, 28, 28, 28)
            setBackgroundColor(0xFF101216.toInt())
            isClickable = true
            setOnClickListener {
                nativeStartFailed = true
                startActivity(Intent(this@NativeX11DesktopActivity, UbuntuDesktopActivity::class.java))
                finish()
            }
        }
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
        displayServer?.stop()
        displayServer = null
        if (isFinishing && desktopServiceStarted && !stoppedByService) UbuntuDesktopService.stop(this)
        super.onDestroy()
    }

    companion object {
        const val X11_PORT = 6100
        const val X11_DISPLAY = "127.0.0.1:100"
    }
}
