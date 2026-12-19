package com.cndrih.oreshnik.desktop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.tools.UbuntuRuntimeManager

/** Landscape noVNC viewer for the Ubuntu desktop running inside the app's PRoot rootfs. */
class UbuntuDesktopActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var credentialHint: TextView
    private var ready = false

    private val desktopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UbuntuDesktopService.ACTION_READY -> {
                    ready = true
                    status.visibility = View.GONE
                    progress.visibility = View.GONE
                    showVncCredential()
                    webView.loadUrl(DESKTOP_URL)
                }
                UbuntuDesktopService.ACTION_FAILED -> showError(
                    intent.getStringExtra(UbuntuDesktopService.EXTRA_ERROR) ?: "Ubuntu desktop failed to start."
                )
                UbuntuDesktopService.ACTION_STOPPED -> finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        progress = ProgressBar(this).apply { isIndeterminate = true }
        status = TextView(this).apply {
            text = "Starting Ubuntu desktop…"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xCC101216.toInt())
        }
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))
        root.addView(progress, FrameLayout.LayoutParams(48, 48, android.view.Gravity.CENTER))
        root.addView(status, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
        credentialHint = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13f
            setPadding(18, 12, 18, 12)
            setBackgroundColor(0xDD101216.toInt())
            visibility = View.GONE
            setOnClickListener {
                val password = getSharedPreferences("ubuntu_desktop_credentials", Context.MODE_PRIVATE)
                    .getString("vnc_password", null)
                if (!password.isNullOrBlank()) {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("Ubuntu VNC password", password))
                    Toast.makeText(this@UbuntuDesktopActivity, "VNC password copied", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(credentialHint, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL))
        setContentView(root)

        val filter = IntentFilter().apply {
            addAction(UbuntuDesktopService.ACTION_READY)
            addAction(UbuntuDesktopService.ACTION_FAILED)
            addAction(UbuntuDesktopService.ACTION_STOPPED)
        }
        ContextCompat.registerReceiver(this, desktopReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val manager = UbuntuRuntimeManager(applicationContext)
        if (!manager.isInstalled()) {
            showError("Ubuntu runtime is not installed yet. Open Settings → Ubuntu Linux runtime and complete setup.")
            return
        }
        UbuntuDesktopService.start(this)
        status.text = "Preparing XFCE desktop and local VNC session…"
        // Service may already have opened the gateway before this Activity registered.
        Thread {
            repeat(120) {
                val connected = runCatching {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", 6080), 350) }
                    true
                }.getOrDefault(false)
                if (connected) {
                    runOnUiThread {
                        if (!isFinishing && !ready) {
                            ready = true
                            status.visibility = View.GONE
                            progress.visibility = View.GONE
                            showVncCredential()
                            webView.loadUrl(DESKTOP_URL)
                        }
                    }
                    return@Thread
                }
                Thread.sleep(500)
            }
            runOnUiThread {
                if (!ready && !isFinishing) showError("Ubuntu desktop is taking too long to start. Check Ubuntu runtime logs in Settings.")
            }
        }.start()
    }

    private fun showVncCredential() {
        val password = getSharedPreferences("ubuntu_desktop_credentials", Context.MODE_PRIVATE)
            .getString("vnc_password", null) ?: return
        credentialHint.text = "VNC password: $password  •  Tap to copy"
        credentialHint.visibility = View.VISIBLE
    }

    private fun showError(message: String) {
        progress.visibility = View.GONE
        status.visibility = View.VISIBLE
        status.text = "$message\n\nClose this screen and inspect Settings → Ubuntu Linux runtime logs."
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(desktopReceiver) }
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val DESKTOP_URL =
            "http://127.0.0.1:6080/vnc.html?host=127.0.0.1&port=6080&autoconnect=true&resize=remote&reconnect=true"
    }
}
