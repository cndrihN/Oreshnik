package com.cndrih.oreshnik.browser

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.webkit.*
import android.widget.*
import androidx.core.view.setPadding
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.R
import java.net.URLEncoder

@SuppressLint("SetJavaScriptEnabled")
class BrowserUsePanel(context: Context) : MaterialCardView(context) {
    private data class Tab(val web: WebView, var title: String)
    private val tabs = mutableListOf<Tab>()
    private var selected = 0
    private var chooser: ValueCallback<Array<Uri>>? = null
    private val address = EditText(context)
    private val frame = FrameLayout(context)
    private val tabBar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val cursor = TextView(context)
    private val status = TextView(context)
    private val foldableViews = mutableListOf<View>()
    private var minimized = false
    private var destroyed = false
    private var minimizeControl: TextView? = null
    var onChooseFile: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val current: WebView? get() = tabs.getOrNull(selected)?.web

    init {
        radius = dp(16).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(context).apply {
            text = "◉ Browser Use · In-chat browser"
            textSize = 13f
            setTextColor(context.getColor(R.color.text_primary))
        }, LinearLayout.LayoutParams(0, dp(40), 1f))
        val minimizeButton = button("−") { setMinimized(!minimized) }.apply {
            contentDescription = "Minimize or expand browser"
        }
        minimizeControl = minimizeButton
        header.addView(minimizeButton, LinearLayout.LayoutParams(dp(42), dp(40)))
        header.addView(button("Exit") { stopAndClose() }, LinearLayout.LayoutParams(-2, dp(40)))
        column.addView(header)

        address.apply {
            setSingleLine(true)
            hint = "URL or search"
            setText("https://www.google.com")
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnEditorActionListener { _, _, _ -> expand(); navigate(text.toString()); true }
        }
        val addressRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        addressRow.addView(address, LinearLayout.LayoutParams(0, dp(44), 1f))
        addressRow.addView(button("Go") { expand(); navigate(address.text.toString()) })
        addressRow.addView(button("+") { expand(); newTab("https://www.google.com") })
        column.addView(addressRow)
        foldableViews.add(addressRow)

        val controls = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(button("‹") { current?.let { if (it.canGoBack()) it.goBack() }; moveCursor(dp(30).toFloat(), dp(18).toFloat(), true) })
        controls.addView(button("›") { current?.let { if (it.canGoForward()) it.goForward() }; moveCursor(dp(72).toFloat(), dp(18).toFloat(), true) })
        controls.addView(button("↻") { current?.reload(); moveCursor(dp(112).toFloat(), dp(18).toFloat(), true) })
        controls.addView(button("⌂") { navigate("https://www.google.com"); moveCursor(dp(150).toFloat(), dp(18).toFloat(), true) })
        controls.addView(button("−") { current?.zoomOut() })
        controls.addView(button("+") { current?.zoomIn() })
        controls.addView(button("×") { closeTab() })
        column.addView(controls)
        foldableViews.add(controls)

        val tabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabBar)
        }
        column.addView(tabsScroll)
        foldableViews.add(tabsScroll)

        cursor.apply {
            text = "●"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(context.getColor(R.color.accent_blue))
            setShadowLayer(dp(9).toFloat(), 0f, 0f, context.getColor(R.color.accent_blue))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x223B82F6)
                setStroke(dp(2), context.getColor(R.color.accent_blue))
            }
            elevation = dp(8).toFloat()
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        column.addView(frame, LinearLayout.LayoutParams(-1, dp(360)))
        foldableViews.add(frame)
        status.textSize = 10f
        status.setTextColor(context.getColor(R.color.text_secondary))
        status.maxLines = 1
        status.ellipsize = android.text.TextUtils.TruncateAt.END
        column.addView(status)
        foldableViews.add(status)
        addView(column)
        newTab("https://www.google.com")
    }

    fun minimize() = setMinimized(true)
    fun expand() = setMinimized(false)

    private fun setMinimized(value: Boolean) {
        if (destroyed) return
        minimized = value
        foldableViews.forEach { it.visibility = if (value) View.GONE else View.VISIBLE }
        minimizeControl?.text = if (value) "+" else "−"
        minimizeControl?.contentDescription = if (value) "Expand browser" else "Minimize browser"
    }

    private fun renderCurrentWeb() {
        frame.removeAllViews()
        val web = current ?: return
        frame.addView(web, FrameLayout.LayoutParams(-1, dp(360)))
        frame.addView(cursor, FrameLayout.LayoutParams(dp(26), dp(26)))
    }

    private fun moveCursor(x: Float, y: Float, clicked: Boolean = false) {
        if (destroyed) return
        cursor.visibility = View.VISIBLE
        cursor.animate().cancel()
        cursor.alpha = 1f
        cursor.scaleX = if (clicked) 1.25f else 1f
        cursor.scaleY = if (clicked) 1.25f else 1f
        cursor.translationX = (x - dp(13)).coerceAtLeast(0f)
        cursor.translationY = (y - dp(13)).coerceAtLeast(0f)
        cursor.animate().scaleX(1f).scaleY(1f).alpha(0.25f).setStartDelay(1100).setDuration(350).start()
    }

    fun stopAndClose() {
        if (destroyed) return
        destroyed = true
        chooser?.onReceiveValue(null)
        chooser = null
        tabs.toList().forEach { tab ->
            runCatching { tab.web.stopLoading(); tab.web.loadUrl("about:blank"); tab.web.destroy() }
                .onFailure { AppFileLogger.warn("Browser", "WebView cleanup failed (${it.javaClass.simpleName}).") }
        }
        tabs.clear()
        frame.removeAllViews()
        onClose?.invoke()
        onClose = null
    }

    fun dispose() {
        if (destroyed) return
        destroyed = true
        chooser?.onReceiveValue(null)
        chooser = null
        tabs.toList().forEach { tab ->
            runCatching { tab.web.stopLoading(); tab.web.loadUrl("about:blank"); tab.web.destroy() }
        }
        tabs.clear()
        frame.removeAllViews()
        onClose = null
    }

    private fun createWebView(): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        if (android.os.Build.VERSION.SDK_INT >= 26) settings.safeBrowsingEnabled = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        CookieManager.getInstance().setAcceptCookie(true)
        webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    AppFileLogger.warn(
                        "Browser",
                        "Main-frame navigation failed: code=${error?.errorCode}, description=${error?.description}, host=${request.url?.host.orEmpty()}"
                    )
                    status.text = "Page load failed · ${error?.errorCode ?: "unknown"}"
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: android.webkit.WebResourceResponse?) {
                if (request?.isForMainFrame == true && (response?.statusCode ?: 200) >= 400) {
                    AppFileLogger.warn("Browser", "Main-frame HTTP error: status=${response?.statusCode}, host=${request.url?.host.orEmpty()}")
                    status.text = "HTTP error · ${response?.statusCode}"
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: android.webkit.SslErrorHandler?, error: android.net.http.SslError?) {
                val host = error?.url?.let { runCatching { java.net.URI(it).host }.getOrNull() }.orEmpty()
                AppFileLogger.error("Browser", "TLS certificate validation failed for host=$host, primaryError=${error?.primaryError}")
                // Never proceed through an invalid certificate.
                handler?.cancel()
                status.text = "Secure connection rejected · certificate error"
            }

            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                AppFileLogger.error(
                    "Browser",
                    "WebView renderer exited (crashed=${detail?.didCrash()}, priority=${detail?.rendererPriorityAtExit()})."
                )
                val index = tabs.indexOfFirst { it.web === view }
                if (index >= 0) {
                    tabs.removeAt(index)
                    runCatching { view?.destroy() }.onFailure {
                        AppFileLogger.warn("Browser", "Failed to release crashed WebView (${it.javaClass.simpleName}).")
                    }
                    if (tabs.isEmpty()) {
                        selected = 0
                        newTab("https://www.google.com")
                    } else {
                        selected = selected.coerceIn(0, tabs.lastIndex)
                        renderCurrentWeb()
                        renderTabs()
                    }
                    status.text = "A page renderer stopped unexpectedly; tab recovered."
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, icon: android.graphics.Bitmap?) {
                if (view === current) { status.text = "Loading…"; if (!url.isNullOrBlank()) address.setText(url) }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                val tab = tabs.firstOrNull { it.web === view } ?: return
                tab.title = view?.title?.take(22)?.ifBlank { url ?: "Tab" } ?: "Tab"
                if (tab.web === current) { status.text = url.orEmpty(); if (!url.isNullOrBlank()) address.setText(url) }
                renderTabs()
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                tabs.firstOrNull { it.web === view }?.let { it.title = title?.take(22)?.ifBlank { "Tab" } ?: "Tab"; renderTabs() }
            }
            override fun onShowFileChooser(view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                chooser?.onReceiveValue(null)
                chooser = callback
                runCatching { onChooseFile?.invoke() }.onFailure {
                    AppFileLogger.error("Browser", "Browser file picker launch failed.", it)
                    chooser?.onReceiveValue(null)
                    chooser = null
                }
                return true
            }
            override fun onCreateWindow(view: WebView?, dialog: Boolean, gesture: Boolean, result: android.os.Message?): Boolean {
                val transport = result?.obj as? WebView.WebViewTransport ?: return false
                val popup = createWebView()
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString() ?: return false
                        newTab(url); return true
                    }
                }
                transport.webView = popup
                result.sendToTarget()
                return true
            }
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                MaterialAlertDialogBuilder(context).setMessage(message.orEmpty()).setPositiveButton("OK") { _, _ -> result?.confirm() }.setOnCancelListener { result?.cancel() }.show()
                return true
            }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                MaterialAlertDialogBuilder(context).setMessage(message.orEmpty()).setPositiveButton("OK") { _, _ -> result?.confirm() }.setNegativeButton("Cancel") { _, _ -> result?.cancel() }.show()
                return true
            }
            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                val input = EditText(context).apply { setText(defaultValue.orEmpty()) }
                MaterialAlertDialogBuilder(context).setTitle(message.orEmpty()).setView(input)
                    .setPositiveButton("OK") { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }.show()
                return true
            }
        }
        setDownloadListener { url, agent, disposition, mime, _ ->
            runCatching {
                val filename = URLUtil.guessFileName(url, disposition, mime)
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mime)
                    addRequestHeader("User-Agent", agent)
                    CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                    setTitle(filename); setDescription("AI-CN Browser download")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                }
                (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                Toast.makeText(context, "Download started", Toast.LENGTH_SHORT).show()
            }.onFailure {
                AppFileLogger.error("Browser", "Browser download failed.", it)
                Toast.makeText(context, "Download failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
        setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                moveCursor(event.x, event.y, event.action == MotionEvent.ACTION_DOWN)
            }
            false
        }
    }

    private fun newTab(url: String) {
        val web = createWebView()
        tabs.add(Tab(web, "New tab")); selected = tabs.lastIndex
        renderCurrentWeb()
        renderTabs()
        navigate(url)
    }
    private fun renderTabs() {
        tabBar.removeAllViews()
        tabs.forEachIndexed { index, tab ->
            tabBar.addView(TextView(context).apply {
                text = (if (index == selected) "● " else "") + tab.title
                maxWidth = dp(145); isSingleLine = true; gravity = Gravity.CENTER
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener {
                    selected = index
                    renderCurrentWeb()
                    tab.web.url?.let { address.setText(it) }
                    renderTabs()
                }
            })
        }
    }
    private fun closeTab() {
        if (tabs.size <= 1) { current?.loadUrl("https://www.google.com"); return }
        tabs.removeAt(selected).web.apply { stopLoading(); destroy() }
        selected = (selected - 1).coerceAtLeast(0)
        renderCurrentWeb()
        renderTabs()
    }
    fun handleFileResult(uri: Uri?) { chooser?.onReceiveValue(if (uri == null) null else arrayOf(uri)); chooser = null }
    fun performAction(args: Map<String, String>): String {
        if (destroyed) return "Browser is closed. Open it again from Add to chat."
        val action = args["action"]?.lowercase().orEmpty()
        if (action == "exit" || action == "close" || action == "stop_browser") {
            stopAndClose()
            return "Browser closed and all browser tabs stopped."
        }
        if (action == "minimize") { minimize(); return "Browser minimized. Use the expand button to reopen it." }
        if (action == "stop") {
            current?.stopLoading()
            status.text = "Navigation stopped"
            return "Browser navigation stopped."
        }
        expand()
        val web = current ?: return "No active browser tab"
        return when (action) {
            "open", "navigate" -> {
                val url = args["url"].orEmpty()
                if (url.isBlank()) "URL required" else {
                    moveCursor((web.width * 0.5f), dp(24).toFloat(), true)
                    navigate(url)
                    "Opened $url"
                }
            }
            "new_tab" -> { newTab(args["url"].orEmpty().ifBlank { "https://www.google.com" }); moveCursor(dp(40).toFloat(), dp(20).toFloat(), true); "New tab opened" }
            "close_tab" -> { closeTab(); "Tab closed" }
            "switch_tab" -> {
                val i = args["index"]?.toIntOrNull() ?: return "Tab index required"
                if (i !in tabs.indices) "Invalid tab index" else {
                    selected = i
                    renderCurrentWeb()
                    renderTabs()
                    "Switched to tab ${i + 1}"
                }
            }
            "back" -> if (web.canGoBack()) { moveCursor(dp(28).toFloat(), dp(18).toFloat(), true); web.goBack(); "Back" } else "No previous page"
            "forward" -> if (web.canGoForward()) { moveCursor(dp(70).toFloat(), dp(18).toFloat(), true); web.goForward(); "Forward" } else "No next page"
            "reload" -> { moveCursor(dp(112).toFloat(), dp(18).toFloat(), true); web.reload(); "Reloaded" }
            "scroll" -> {
                val n = (args["pixels"]?.toIntOrNull() ?: 500).coerceIn(-3000, 3000)
                moveCursor(web.width * 0.5f, web.height * 0.65f, true)
                web.evaluateJavascript("window.scrollBy(0,$n)", null)
                "Scrolled $n pixels"
            }
            "click", "tap" -> {
                val x = args["x"]?.toIntOrNull() ?: return "x and y required"
                val y = args["y"]?.toIntOrNull() ?: return "x and y required"
                val px = x * web.scale
                val py = y * web.scale
                moveCursor(px, py, true)
                web.evaluateJavascript("document.elementFromPoint($x,$y)?.click()", null)
                "Clicked ($x,$y)"
            }
            "type_text" -> {
                moveCursor(web.width * 0.5f, web.height * 0.45f, true)
                val text = org.json.JSONObject.quote(args["text"].orEmpty().take(2000))
                web.evaluateJavascript("(function(){let e=document.activeElement;if(!e)return false;e.value=(e.value||'')+$text;e.dispatchEvent(new Event('input',{bubbles:true}));return true})()", null)
                "Text entered"
            }
            "find" -> {
                moveCursor(web.width * 0.75f, dp(20).toFloat(), true)
                web.findAllAsync(args["text"].orEmpty())
                "Search requested"
            }
            else -> "Unsupported browser action"
        }
    }

    /**
     * Return readable page content and actionable page structure to the agent.
     * Password values and form field contents are deliberately never extracted.
     */
    suspend fun extractPageContext(maxChars: Int = 12000): String =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val web = current
            if (web == null) {
                continuation.resumeWith(Result.success("No active browser tab."))
            } else {
                val limit = maxChars.coerceIn(1000, 16000)
                val script = """
                    (function() {
                      const clean = s => (s || '').replace(/\s+/g, ' ').trim();
                      const text = clean(document.body ? document.body.innerText : '').slice(0, $limit);
                      const links = Array.from(document.querySelectorAll('a[href]')).slice(0, 60)
                        .map((a, i) => ({index:i, text:clean(a.innerText || a.getAttribute('aria-label')), href:a.href}))
                        .filter(a => a.text || a.href);
                      const forms = Array.from(document.forms).slice(0, 20).map((f, i) => ({
                        index:i, action:f.action, method:(f.method || 'get').toUpperCase(),
                        fields:Array.from(f.elements).slice(0, 30).map(e => ({
                          name:e.name || '', type:(e.type || e.tagName || '').toLowerCase(),
                          label:clean(e.labels && e.labels[0] ? e.labels[0].innerText : e.getAttribute('aria-label') || e.placeholder || '')
                        }))
                      }));
                      return JSON.stringify({title:document.title,url:location.href,text,links,forms});
                    })()
                """.trimIndent()
                web.evaluateJavascript(script) { encoded ->
                    if (continuation.isActive) {
                        val decoded = runCatching {
                            org.json.JSONTokener(encoded ?: "null").nextValue() as? String
                        }.getOrNull()
                        val pageContext = decoded ?: "Page context could not be decoded."
                        // The agent has finished reading the page; collapse the live browser but keep
                        // its header so the user can expand it or exit it whenever they like.
                        minimize()
                        continuation.resumeWith(Result.success(pageContext))
                    }
                }
                continuation.invokeOnCancellation { /* WebView owns the evaluation callback. */ }
            }
        }

    private fun navigate(raw: String) {
        if (destroyed) return
        val value = raw.trim(); if (value.isBlank()) return
        val url = when {
            value.startsWith("https://") || value.startsWith("http://") -> value
            value.contains(' ') || !value.contains('.') -> "https://www.google.com/search?q=" + URLEncoder.encode(value, "UTF-8")
            else -> "https://$value"
        }
        current?.loadUrl(url)
    }
    private fun button(label: String, action: () -> Unit) = TextView(context).apply {
        text = label; gravity = Gravity.CENTER; minWidth = dp(38)
        setPadding(dp(5), dp(8), dp(5), dp(8)); setOnClickListener { action() }
    }
}