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
    var onChooseFile: (() -> Unit)? = null
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val current: WebView? get() = tabs.getOrNull(selected)?.web

    init {
        radius = dp(16).toFloat(); cardElevation = dp(2).toFloat()
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10)) }
        column.addView(TextView(context).apply { text = "◉ Browser Use · In-chat browser"; textSize = 13f })
        address.apply {
            setSingleLine(true); hint = "URL or search"; setText("https://www.google.com")
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnEditorActionListener { _, _, _ -> navigate(text.toString()); true }
        }
        val addressRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        addressRow.addView(address, LinearLayout.LayoutParams(0, dp(44), 1f))
        addressRow.addView(button("Go") { navigate(address.text.toString()) })
        addressRow.addView(button("+") { newTab("https://www.google.com") })
        column.addView(addressRow)
        val controls = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(button("‹") { current?.let { if (it.canGoBack()) it.goBack() } })
        controls.addView(button("›") { current?.let { if (it.canGoForward()) it.goForward() } })
        controls.addView(button("↻") { current?.reload() })
        controls.addView(button("⌂") { navigate("https://www.google.com") })
        controls.addView(button("−") { current?.zoomOut() })
        controls.addView(button("+") { current?.zoomIn() })
        controls.addView(button("×") { closeTab() })
        column.addView(controls)
        column.addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(tabBar) })
        cursor.text = "●"; cursor.textSize = 22f; cursor.setTextColor(0xffb455ff.toInt()); cursor.visibility = View.GONE
        column.addView(frame)
        status.textSize = 10f; column.addView(status)
        addView(column)
        newTab("https://www.google.com")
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
                onChooseFile?.invoke()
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
            }.onFailure { Toast.makeText(context, "Download failed: ${it.message}", Toast.LENGTH_LONG).show() }
        }
        setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                cursor.visibility = View.VISIBLE
                cursor.translationX = (event.x - dp(5)).coerceAtLeast(0f)
                cursor.translationY = (event.y - dp(5)).coerceAtLeast(0f)
            }
            false
        }
    }

    private fun newTab(url: String) {
        val web = createWebView()
        tabs.add(Tab(web, "New tab")); selected = tabs.lastIndex
        frame.removeAllViews()
        frame.addView(web, FrameLayout.LayoutParams(-1, dp(360)))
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
                    selected = index; frame.removeAllViews()
                    frame.addView(tab.web, FrameLayout.LayoutParams(-1, dp(360)))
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
        frame.removeAllViews(); current?.let { frame.addView(it, FrameLayout.LayoutParams(-1, dp(360))) }
        renderTabs()
    }
    fun handleFileResult(uri: Uri?) { chooser?.onReceiveValue(if (uri == null) null else arrayOf(uri)); chooser = null }
    fun performAction(args: Map<String, String>): String {
        val web = current ?: return "No active browser tab"
        return when (args["action"]?.lowercase()) {
            "open", "navigate" -> { val url = args["url"].orEmpty(); if (url.isBlank()) "URL required" else { navigate(url); "Opened $url" } }
            "new_tab" -> { newTab(args["url"].orEmpty().ifBlank { "https://www.google.com" }); "New tab opened" }
            "close_tab" -> { closeTab(); "Tab closed" }
            "switch_tab" -> { val i = args["index"]?.toIntOrNull() ?: return "Tab index required"; if (i !in tabs.indices) "Invalid tab index" else { selected = i; frame.removeAllViews(); frame.addView(tabs[i].web, FrameLayout.LayoutParams(-1, dp(360))); renderTabs(); "Switched to tab ${i + 1}" } }
            "back" -> if (web.canGoBack()) { web.goBack(); "Back" } else "No previous page"
            "forward" -> if (web.canGoForward()) { web.goForward(); "Forward" } else "No next page"
            "reload" -> { web.reload(); "Reloaded" }
            "scroll" -> { val n = (args["pixels"]?.toIntOrNull() ?: 500).coerceIn(-3000, 3000); web.evaluateJavascript("window.scrollBy(0,$n)", null); "Scrolled $n pixels" }
            "click", "tap" -> { val x = args["x"]?.toIntOrNull() ?: return "x and y required"; val y = args["y"]?.toIntOrNull() ?: return "x and y required"; web.evaluateJavascript("document.elementFromPoint($x,$y)?.click()", null); "Clicked ($x,$y)" }
            "type_text" -> { val text = org.json.JSONObject.quote(args["text"].orEmpty().take(2000)); web.evaluateJavascript("(function(){let e=document.activeElement;if(!e)return false;e.value=(e.value||'')+$text;e.dispatchEvent(new Event('input',{bubbles:true}));return true})()", null); "Text entered" }
            "find" -> { web.findAllAsync(args["text"].orEmpty()); "Search requested" }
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
                        continuation.resumeWith(Result.success(decoded ?: "Page context could not be decoded."))
                    }
                }
                continuation.invokeOnCancellation { /* WebView owns the evaluation callback. */ }
            }
        }

    private fun navigate(raw: String) {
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