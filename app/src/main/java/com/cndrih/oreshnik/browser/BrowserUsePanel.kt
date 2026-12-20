package com.cndrih.oreshnik.browser

import com.cndrih.oreshnik.ui.oreshnikAlertDialogBuilder

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewParent
import android.view.ViewGroup
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import android.webkit.*
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.ProfileStore
import android.widget.*
import androidx.core.view.setPadding
import com.google.android.material.card.MaterialCardView
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.data.RichResult
import com.cndrih.oreshnik.tools.WebSearchQueryBuilder
import com.cndrih.oreshnik.tools.normalizeBrowserSearchQuery
import com.cndrih.oreshnik.network.isLocalProxyDestinationHost
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume
import com.cndrih.oreshnik.R
import java.net.URLEncoder
import java.util.UUID

data class BrowserActionResult(
    val success: Boolean,
    val output: String,
    val imageDataUrl: String? = null,
    val richResults: List<RichResult> = emptyList()
)

/**
 * Binds an in-chat WebView to the exact conversation/task that requested it.
 * A null session ID is valid only for an incognito task and is disambiguated
 * by the live assistant placeholder timestamp.
 */
internal data class BrowserPanelOwner(
    val sessionId: String?,
    val incognito: Boolean,
    /** Non-null for a task-owned panel; null for a user-opened, session-scoped panel. */
    val placeholderTimestamp: Long?
) {
    fun belongsToVisibleConversation(
        activeSessionId: String?,
        visibleIncognito: Boolean,
        visibleMessageTimestamps: Set<Long>
    ): Boolean = if (incognito) {
        visibleIncognito && (placeholderTimestamp == null || placeholderTimestamp in visibleMessageTimestamps)
    } else {
        !visibleIncognito && !sessionId.isNullOrBlank() && sessionId == activeSessionId
    }
}

internal object BrowserPanelLayoutPolicy {
    const val VIEWPORT_HEIGHT_DP = 240
}

@SuppressLint("SetJavaScriptEnabled")
class BrowserUsePanel(context: Context, private val incognito: Boolean = false) : MaterialCardView(context) {
    private data class Tab(
        val web: WebView,
        var title: String,
        var isLoading: Boolean = false,
        val loadWaiters: MutableList<CancellableContinuation<Unit>> = mutableListOf()
    )
    private val tabs = mutableListOf<Tab>()
    private val popupViews = linkedSetOf<WebView>()
    // One ephemeral, non-default WebView profile per incognito panel. All tabs/popups in this
    // panel share it; other panels and the regular browser use separate profiles.
    private val incognitoProfileName: String? = if (
        incognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    ) {
        "oreshnik-private-" + UUID.randomUUID().toString().replace("-", "")
    } else null
    private var incognitoProfileFailure: String? = null
    private var selected = 0
    private var chooser: ValueCallback<Array<Uri>>? = null
    private var chooserWaiter: CompletableDeferred<Array<Uri>?>? = null
    private val address = EditText(context)
    private val frame = FrameLayout(context)
    private val tabBar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val cursor = ImageView(context)
    private val status = TextView(context)
    private val foldableViews = mutableListOf<View>()
    private var minimized = false
    private var destroyed = false
    private var pageLoading = false
    private val currentTab: Tab? get() = tabs.getOrNull(selected)
    private val pageDiagnostics = java.util.ArrayDeque<String>()
    private val recentDownloads = linkedMapOf<Long, String>()
    private var minimizeControl: TextView? = null
    var onChooseFile: ((WebChromeClient.FileChooserParams) -> Unit)? = null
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
        controls.addView(button("‹") {
            current?.takeIf { it.canGoBack() }?.let {
                currentTab?.isLoading = true
                pageLoading = true
                it.goBack()
            }
            moveCursor(dp(30).toFloat(), dp(18).toFloat(), true)
        })
        controls.addView(button("›") {
            current?.takeIf { it.canGoForward() }?.let {
                currentTab?.isLoading = true
                pageLoading = true
                it.goForward()
            }
            moveCursor(dp(72).toFloat(), dp(18).toFloat(), true)
        })
        controls.addView(button("↻") {
            current?.let {
                currentTab?.isLoading = true
                pageLoading = true
                it.reload()
            }
            moveCursor(dp(112).toFloat(), dp(18).toFloat(), true)
        })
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
            setImageResource(R.drawable.ic_cursor_arrow)
            imageTintList = android.content.res.ColorStateList.valueOf(context.getColor(R.color.accent_blue))
            scaleType = ImageView.ScaleType.FIT_CENTER
            elevation = dp(8).toFloat()
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            contentDescription = "Browser automation pointer"
        }
        column.addView(frame, LinearLayout.LayoutParams(-1, dp(BrowserPanelLayoutPolicy.VIEWPORT_HEIGHT_DP)))
        foldableViews.add(frame)
        status.textSize = 10f
        status.setTextColor(context.getColor(R.color.text_secondary))
        status.maxLines = 1
        status.ellipsize = android.text.TextUtils.TruncateAt.END
        column.addView(status)
        foldableViews.add(status)
        addView(column)
        if (incognito && incognitoProfileName == null) {
            incognitoProfileFailure =
                "This Android System WebView does not support isolated browsing profiles. Update Android System WebView to use private browsing."
            status.text = incognitoProfileFailure
            address.isEnabled = false
        } else {
            newTab("https://www.google.com")
        }
    }

    fun minimize() = setMinimized(true)
    fun expand() = setMinimized(false)

    private fun setMinimized(value: Boolean) {
        if (destroyed || minimized == value) return
        minimized = value
        foldableViews.forEach { it.visibility = if (value) View.GONE else View.VISIBLE }
        minimizeControl?.text = if (value) "+" else "−"
        minimizeControl?.contentDescription = if (value) "Expand browser" else "Minimize browser"
    }

    private fun renderCurrentWeb() {
        frame.removeAllViews()
        pageLoading = currentTab?.isLoading == true
        val web = current ?: return
        frame.addView(web, FrameLayout.LayoutParams(-1, -1))
        frame.addView(cursor, FrameLayout.LayoutParams(dp(30), dp(38)))
    }

    private fun moveCursor(x: Float, y: Float, clicked: Boolean = false) {
        if (destroyed) return
        cursor.visibility = View.VISIBLE
        cursor.animate().cancel()
        cursor.alpha = 1f
        cursor.scaleX = if (clicked) 1.25f else 1f
        cursor.scaleY = if (clicked) 1.25f else 1f
        cursor.translationX = (x - dp(2)).coerceAtLeast(0f)
        cursor.translationY = (y - dp(2)).coerceAtLeast(0f)
        cursor.animate().scaleX(1f).scaleY(1f).alpha(0.25f).setStartDelay(1100).setDuration(350).start()
    }

    fun stopAndClose() {
        if (destroyed) return
        destroyed = true
        finishAllPageLoads()
        handleFileResult(null)
        frame.removeAllViews()
        tabs.toList().forEach { tab ->
            runCatching { destroyWebView(tab.web) }
                .onFailure { AppFileLogger.warn("Browser", "WebView cleanup failed (${it.javaClass.simpleName}).") }
        }
        tabs.clear()
        popupViews.toList().forEach(::destroyPopupWebView)
        clearIncognitoStorage()
        onClose?.invoke()
        onClose = null
    }

    fun dispose() {
        if (destroyed) return
        destroyed = true
        finishAllPageLoads()
        handleFileResult(null)
        frame.removeAllViews()
        tabs.toList().forEach { tab -> runCatching { destroyWebView(tab.web) } }
        tabs.clear()
        popupViews.toList().forEach(::destroyPopupWebView)
        clearIncognitoStorage()
        onClose = null
    }

    private fun destroyWebView(web: WebView) {
        popupViews.remove(web)
        (web.parent as? ViewGroup)?.removeView(web)
        runCatching { web.stopLoading() }
        runCatching { web.loadUrl("about:blank") }
        web.destroy()
    }

    private fun destroyPopupWebView(web: WebView) {
        popupViews.remove(web)
        runCatching { destroyWebView(web) }
            .onFailure { AppFileLogger.warn("Browser", "Popup WebView cleanup failed (${it.javaClass.simpleName}).") }
    }

    private fun clearIncognitoStorage() {
        val profileName = incognitoProfileName ?: return
        // All WebViews (including popups) are destroyed before this call. Do not fetch a Profile
        // object with ProfileStore.getProfile/getOrCreateProfile: AndroidX keeps loaded Profile
        // objects alive and deleteProfile rejects deletion while one is loaded.
        runCatching {
            val deleted = ProfileStore.getInstance().deleteProfile(profileName)
            AppFileLogger.info(
                "Browser",
                "Deleted isolated private browser profile name=" + profileName.take(36) +
                    " profileFound=" + deleted
            )
        }.onFailure {
            AppFileLogger.error(
                "Browser",
                "Could not delete the isolated private browser profile name=" + profileName.take(36),
                it
            )
        }
    }

    private fun createWebView(): WebView = object : WebView(context) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    setAncestorScrollInterception(this, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    setAncestorScrollInterception(this, false)
            }
            val handled = super.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                setAncestorScrollInterception(this, false)
            }
            return handled
        }
    }.apply {
        // Must be the first WebView API call: it selects the isolated profile before any page
        // load, storage access or default-profile CookieManager lookup can occur.
        incognitoProfileName?.let { WebViewCompat.setProfile(this, it) }
        isFocusable = true
        isFocusableInTouchMode = true
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.loadsImagesAutomatically = true
        if (android.os.Build.VERSION.SDK_INT >= 26) settings.safeBrowsingEnabled = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        if (!incognito) {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        } else {
            // Persistent state (cookies, DOM storage, service workers and HTTP cache) belongs to
            // the dedicated profile and is discarded when ProfileStore.deleteProfile runs.
            settings.saveFormData = false
        }

        webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                val url = request?.url
                val mainFrame = request?.isForMainFrame == true
                val description = redactDiagnostic(error?.description?.toString().orEmpty()).take(180)
                if (url != null) {
                    val item = (if (mainFrame) "Main-frame" else "Subresource") +
                        " network failure · code=" + error?.errorCode +
                        " · host=" + url.host.orEmpty() +
                        if (description.isBlank()) "" else " · " + description
                    recordDiagnostic(item)
                    AppFileLogger.warn("Browser", item)
                }
                if (mainFrame) {
                    status.text = "Page load failed · " + (error?.errorCode ?: "unknown")
                    finishPageLoad(view)
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?) {
                val code = response?.statusCode ?: return
                if (code >= 400) {
                    val host = request?.url?.host.orEmpty()
                    val mainFrame = request?.isForMainFrame == true
                    val item = (if (mainFrame) "Main-frame" else "Subresource") +
                        " HTTP error · status=" + code + " · host=" + host
                    recordDiagnostic(item)
                    AppFileLogger.warn("Browser", item)
                    if (mainFrame) status.text = "HTTP error · " + code
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: android.net.http.SslError?) {
                val host = error?.url?.let { runCatching { java.net.URI(it).host }.getOrNull() }.orEmpty()
                recordDiagnostic("TLS certificate validation failed · host=" + host)
                AppFileLogger.error("Browser", "TLS certificate validation failed for host=" +
                    host + ", primaryError=" + error?.primaryError)
                handler?.cancel()
                status.text = "Secure connection rejected · certificate error"
                finishPageLoad(view)
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                if (handler == null) return
                showManualHttpAuth(host.orEmpty(), realm.orEmpty(), handler)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                recordDiagnostic("WebView renderer exited · crashed=" + detail?.didCrash())
                AppFileLogger.error("Browser", "WebView renderer exited (crashed=" +
                    detail?.didCrash() + ", priority=" + detail?.rendererPriorityAtExit() + ").")
                finishPageLoad(view)
                val index = tabs.indexOfFirst { it.web === view }
                if (index >= 0) {
                    tabs.removeAt(index)
                    view?.let { crashed -> runCatching { destroyWebView(crashed) }.onFailure {
                        AppFileLogger.warn("Browser", "Failed to release crashed WebView (" +
                            it.javaClass.simpleName + ").")
                    } }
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

            override fun onPageStarted(view: WebView?, url: String?, icon: Bitmap?) {
                val tab = tabs.firstOrNull { it.web === view } ?: return
                tab.isLoading = true
                if (tab.web === current) {
                    pageLoading = true
                    status.text = "Loading…"
                    if (!url.isNullOrBlank()) address.setText(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val tab = tabs.firstOrNull { it.web === view } ?: return
                tab.title = view?.title?.take(22)?.ifBlank { url ?: "Tab" } ?: "Tab"
                if (tab.web === current) {
                    status.text = url.orEmpty()
                    if (!url.isNullOrBlank()) address.setText(url)
                    if (!incognito) CookieManager.getInstance().flush()
                }
                finishPageLoad(tab.web)
                renderTabs()
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (view === current && pageLoading) status.text = "Loading… " + newProgress + "%"
            }

            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                if (message != null && message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val safeMessage = redactDiagnostic(message.message())
                    val source = message.sourceId()?.substringAfterLast('/')?.substringBefore('?')
                        ?.substringBefore('#')?.take(80).orEmpty()
                    recordDiagnostic("JavaScript error · " + source + ":" + message.lineNumber() +
                        " · " + safeMessage.take(260))
                    AppFileLogger.warn("Browser", "JavaScript console error: " +
                        safeMessage.take(260) + " at " + source + ":" + message.lineNumber())
                }
                return true
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                tabs.firstOrNull { it.web === view }?.let {
                    it.title = title?.take(22)?.ifBlank { "Tab" } ?: "Tab"
                    renderTabs()
                }
            }

            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                handleFileResult(null)
                chooser = callback
                chooserWaiter = CompletableDeferred()
                val chooserParams = params ?: run {
                    handleFileResult(null)
                    return false
                }
                val launchChooser = onChooseFile ?: run {
                    handleFileResult(null)
                    return false
                }
                runCatching { launchChooser(chooserParams) }.onFailure {
                    AppFileLogger.error("Browser", "Browser file picker launch failed.", it)
                    handleFileResult(null)
                }
                return true
            }

            override fun onCreateWindow(view: WebView?, dialog: Boolean, gesture: Boolean, result: android.os.Message?): Boolean {
                val transport = result?.obj as? WebView.WebViewTransport ?: return false
                val popup = createWebView()
                popupViews.add(popup)
                // A popup is a real, visible tab rather than an untracked hidden WebView.
                // It inherits this panel's WebView clients, navigation tracking and incognito mode.
                tabs.add(Tab(popup, "New tab"))
                selected = tabs.lastIndex
                renderCurrentWeb()
                renderTabs()
                transport.webView = popup
                result.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                window?.takeIf { popupViews.contains(it) }?.let(::closePopupTab)
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                oreshnikAlertDialogBuilder(context)
                    .setMessage(BrowserDialogTextPolicy.display(message))
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                val dialog = oreshnikAlertDialogBuilder(context)
                    .setMessage(BrowserDialogTextPolicy.display(message))
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .create()
                dialog.setOnCancelListener { result?.cancel() }
                dialog.setCanceledOnTouchOutside(true)
                dialog.show()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                val input = EditText(context).apply {
                    setText(BrowserDialogTextPolicy.promptDefault(defaultValue))
                    filters = arrayOf(android.text.InputFilter.LengthFilter(BrowserDialogTextPolicy.MAX_DIALOG_TEXT_CHARS))
                }
                val dialog = oreshnikAlertDialogBuilder(context).setTitle(BrowserDialogTextPolicy.display(message)).setView(input)
                    .setPositiveButton("OK") { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .create()
                dialog.setOnCancelListener { result?.cancel() }
                dialog.setCanceledOnTouchOutside(true)
                dialog.show()
                return true
            }
        }

        setDownloadListener { url, agent, disposition, mime, _ ->
            val outcome = enqueueDownload(url, agent.orEmpty(), disposition.orEmpty(), mime.orEmpty())
            status.text = outcome
            Toast.makeText(context, outcome, Toast.LENGTH_LONG).show()
        }
        setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                moveCursor(event.x, event.y, event.action == MotionEvent.ACTION_DOWN)
            }
            false
        }
    }

    private fun setAncestorScrollInterception(view: View, disallow: Boolean) {
        var ancestor: ViewParent? = view.parent
        while (ancestor != null) {
            ancestor.requestDisallowInterceptTouchEvent(disallow)
            ancestor = (ancestor as? View)?.parent
        }
    }

    private fun recordDiagnostic(value: String) {
        pageDiagnostics.addLast(value.take(420))
        while (pageDiagnostics.size > 40) pageDiagnostics.removeFirst()
    }

    private fun redactDiagnostic(value: String): String =
        Regex("(?i)(password|passwd|token|secret|authorization|cookie)(\\s*[:=]\\s*)[^ ,;]+")
            .replace(value) { match -> match.groupValues[1] + match.groupValues[2] + "<redacted>" }
            .replace(Regex("https?://[^\\s?#]+[?#][^\\s]+"), "<URL with query redacted>")

    private fun showManualHttpAuth(host: String, realm: String, handler: HttpAuthHandler) {
        val username = EditText(context).apply {
            hint = "Username"
            setAutofillHints(View.AUTOFILL_HINT_USERNAME)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val password = EditText(context).apply {
            hint = "Password"
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val fields = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18))
            addView(username, LinearLayout.LayoutParams(-1, dp(52)))
            addView(password, LinearLayout.LayoutParams(-1, dp(52)))
        }
        val title = if (realm.isBlank()) "Sign in to " + host else "Sign in to " + host + " · " + realm
        val dialog = oreshnikAlertDialogBuilder(context)
            .setTitle(title.take(100))
            .setMessage("Enter credentials for this website. Oreshnik will use them for this request only and will not save them.")
            .setView(fields)
            .setPositiveButton("Sign in") { _, _ -> handler.proceed(username.text.toString(), password.text.toString()) }
            .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
            .create()
        dialog.setOnCancelListener { handler.cancel() }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        username.requestFocus()
        username.post {
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.showSoftInput(username, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun finishPageLoad(web: WebView? = current) {
        val tab = tabs.firstOrNull { it.web === web } ?: return
        tab.isLoading = false
        if (tab.web === current) pageLoading = false
        val waiting = tab.loadWaiters.toList()
        tab.loadWaiters.clear()
        waiting.forEach { if (it.isActive) it.resume(Unit) }
    }

    private fun finishAllPageLoads() {
        tabs.toList().forEach { finishPageLoad(it.web) }
    }

    private suspend fun awaitPageLoad(timeoutMillis: Long = 25000L): Boolean {
        val tab = currentTab ?: return true
        if (!tab.isLoading) return true
        return withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine<Unit> { continuation ->
                if (!tab.isLoading) {
                    continuation.resume(Unit)
                } else {
                    tab.loadWaiters.add(continuation)
                    continuation.invokeOnCancellation { tab.loadWaiters.remove(continuation) }
                }
            }
        } != null
    }

    private fun decodeJavascriptResult(encoded: String?): String? =
        runCatching { org.json.JSONTokener(encoded ?: "null").nextValue() as? String }.getOrNull()

    private suspend fun evaluateJavascriptString(script: String): String =
        withTimeoutOrNull(BROWSER_JS_EVALUATION_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val web = current
                if (web == null || destroyed || !web.isAttachedToWindow) {
                    continuation.resume("")
                } else {
                    web.evaluateJavascript(script) { encoded ->
                        if (continuation.isActive) continuation.resume(decodeJavascriptResult(encoded).orEmpty())
                    }
                }
            }
        } ?: throw java.io.IOException("Browser JavaScript evaluation timed out; the agent task remains active.")

    private fun enqueueDownload(
        rawUrl: String,
        userAgent: String = "",
        contentDisposition: String = "",
        mimeType: String = "",
        referrer: String = current?.url.orEmpty()
    ): String {
        val uri = runCatching { Uri.parse(rawUrl.trim()) }.getOrNull()
            ?: return "Download failed: invalid URL."
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
            return "Download failed: only HTTP and HTTPS download URLs are supported. Blob or data URLs must be exported by the website itself."
        }
        return runCatching {
            val guessed = URLUtil.guessFileName(uri.toString(), contentDisposition, mimeType)
            val safeBase = guessed.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(130).ifBlank { "download" }
            val dot = safeBase.lastIndexOf('.')
            val filename = if (dot > 0) {
                safeBase.substring(0, dot) + "_" + System.currentTimeMillis() + safeBase.substring(dot)
            } else safeBase + "_" + System.currentTimeMillis()
            val request = DownloadManager.Request(uri).apply {
                if (mimeType.isNotBlank()) setMimeType(mimeType)
                if (userAgent.isNotBlank()) addRequestHeader("User-Agent", userAgent)
                if (referrer.startsWith("http://") || referrer.startsWith("https://")) {
                    addRequestHeader("Referer", referrer)
                }
                CookieManager.getInstance().getCookie(uri.toString())?.takeIf { it.isNotBlank() }
                    ?.let { addRequestHeader("Cookie", it) }
                setTitle(filename)
                setDescription("Oreshnik in-chat browser download")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            }
            val id = (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            recentDownloads[id] = filename
            while (recentDownloads.size > 20) recentDownloads.remove(recentDownloads.keys.first())
            AppFileLogger.info("Browser", "Download queued · id=" + id + " · filename=" + filename)
            "Download queued: " + filename + " · ID " + id + " · saved in Downloads."
        }.getOrElse {
            AppFileLogger.error("Browser", "Unable to queue browser download.", it)
            "Download failed: " + (it.message ?: it.javaClass.simpleName).take(240)
        }
    }

    private fun queryDownload(rawId: String): String {
        val id = rawId.toLongOrNull() ?: return "A valid download_id is required."
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = runCatching { manager.query(DownloadManager.Query().setFilterById(id)) }.getOrNull()
            ?: return "Download status could not be read."
        cursor.use {
            if (!it.moveToFirst()) return "No download found for ID " + id + "."
            val state = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            val label = when (state) {
                DownloadManager.STATUS_PENDING -> "pending"
                DownloadManager.STATUS_RUNNING -> "running"
                DownloadManager.STATUS_PAUSED -> "paused"
                DownloadManager.STATUS_SUCCESSFUL -> "completed"
                DownloadManager.STATUS_FAILED -> "failed"
                else -> "unknown"
            }
            val progress = if (total > 0L) " · " + ((downloaded * 100L) / total).coerceIn(0L, 100L) + "%" else ""
            val detail = if (state == DownloadManager.STATUS_FAILED) " · reason=" + reason else ""
            return "Download " + id + ": " + label + progress + detail + " · " + (recentDownloads[id] ?: "file")
        }
    }

    private suspend fun downloadLink(index: Int): String {
        if (index !in 0..200) return "Link index must be between 0 and 200."
        val script = """
            (function() {
              const a = Array.from(document.querySelectorAll('a[href]'))[$index];
              if (!a) return JSON.stringify({error:'No link at that index.'});
              return JSON.stringify({url:a.href, name:a.getAttribute('download') || '', text:(a.innerText || a.getAttribute('aria-label') || '').trim().slice(0,120)});
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val result = runCatching { org.json.JSONObject(decoded) }.getOrNull()
            ?: return "The selected page link could not be read."
        val url = result.optString("url")
        if (url.isBlank()) return result.optString("error", "The selected page link has no URL.")
        val suggestedName = result.optString("name").ifBlank { result.optString("text") }
        val disposition = if (suggestedName.isBlank()) "" else "attachment; filename=\"" +
            suggestedName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100) + "\""
        return enqueueDownload(url, current?.settings?.userAgentString.orEmpty(), disposition, "", current?.url.orEmpty())
    }

    private suspend fun scrollPage(pixels: Int): String {
        val safePixels = pixels.coerceIn(-5000, 5000)
        val script = """
            (function() {
              const point = document.elementFromPoint(window.innerWidth/2, window.innerHeight/2);
              let target = null;
              for (let node = point; node && node !== document.body && node !== document.documentElement; node = node.parentElement) {
                const style = getComputedStyle(node);
                const canScroll = node.scrollHeight > node.clientHeight + 2 &&
                  (style.overflowY === 'auto' || style.overflowY === 'scroll' || style.overflowY === 'overlay');
                if (canScroll) { target = node; break; }
              }
              target = target || document.scrollingElement || document.documentElement;
              const before = target.scrollTop;
              target.scrollBy({top:$safePixels,behavior:'auto'});
              return JSON.stringify({
                before:before, after:target.scrollTop,
                max:Math.max(0,target.scrollHeight-target.clientHeight),
                container:target === document.scrollingElement ? 'document' : (target.id || target.className || target.tagName)
              });
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val result = runCatching { org.json.JSONObject(decoded) }.getOrNull()
            ?: return "Scroll action ran, but the page did not return scroll-position details."
        val before = result.optInt("before")
        val after = result.optInt("after")
        val max = result.optInt("max")
        val container = result.optString("container", "page")
        return "Scrolled $container: $before → $after (maximum $max)."
    }

    private suspend fun clickPageLink(index: Int): String {
        if (index !in 0..200) return "Link index must be between 0 and 200."
        val script = """
            (function() {
              const links = Array.from(document.querySelectorAll('a[href]'));
              const a = links[$index];
              if (!a) return JSON.stringify({ok:false,message:'No link at that index.'});
              const label = (a.innerText || a.getAttribute('aria-label') || a.title || '').trim().slice(0,120);
              a.scrollIntoView({block:'center',behavior:'auto'});
              a.click();
              return JSON.stringify({ok:true,message:'Activated link ' + $index + ': ' + label});
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val result = runCatching { org.json.JSONObject(decoded) }.getOrNull()
            ?: return "The selected page link could not be activated."
        return result.optString("message", "Link activation completed.")
    }

    private suspend fun runFieldAction(
        action: String,
        field: String,
        selector: String,
        value: String
    ): String {
        if (field.isBlank() && selector.isBlank()) return "Provide a field label/name or a CSS selector."
        val script = """
            (function() {
              const key = ${org.json.JSONObject.quote(field)};
              const css = ${org.json.JSONObject.quote(selector)};
              const value = ${org.json.JSONObject.quote(value)};
              const visible = e => !!(e.offsetWidth || e.offsetHeight || e.getClientRects().length) && !e.disabled && !e.readOnly;
              const all = Array.from(document.querySelectorAll('input,textarea,select,[contenteditable="true"]'));
              let el = null;
              if (css) { try { el = document.querySelector(css); } catch (_) {} }
              const labels = e => {
                const list = (e.labels ? Array.from(e.labels).map(x => x.innerText) : []);
                return [e.id,e.name,e.getAttribute('aria-label'),e.getAttribute('placeholder'),...list]
                  .filter(Boolean).map(x => String(x).trim().toLowerCase());
              };
              if (!el && key) {
                const wanted = key.trim().toLowerCase();
                el = all.find(e => visible(e) && labels(e).some(x => x === wanted)) ||
                     all.find(e => visible(e) && labels(e).some(x => x.includes(wanted)));
              }
              if (!el || !visible(el)) return JSON.stringify({ok:false,message:'No visible enabled field matched.'});
              const kind = (el.type || el.tagName || '').toLowerCase();
              const hints = [kind,el.name,el.id,el.autocomplete,el.getAttribute('aria-label'),el.getAttribute('placeholder')]
                .filter(Boolean).join(' ').toLowerCase();
              const sensitive = kind === 'password' ||
                /(password|passwd|passphrase|one.?time|otp|token|secret|security.?code|verification.?code|cc.?number|cc.?csc|cvv|credit.?card)/i.test(hints);
              const mode = ${org.json.JSONObject.quote(action)};
              if (mode === 'focus') {
                el.focus();
                el.scrollIntoView({block:'center',behavior:'smooth'});
                return JSON.stringify({ok:true,message:sensitive
                  ? 'Sensitive field focused. Enter the password or verification code manually with the device keyboard.'
                  : 'Field focused. Enter text with the device keyboard.'});
              }
              if (sensitive) return JSON.stringify({ok:false,sensitive:true,message:'This is a password, one-time code, token or other sensitive field. Enter it manually using the device keyboard; Oreshnik will not auto-fill or read it.'});
              if (mode === 'select') {
                if (!(el instanceof HTMLSelectElement)) return JSON.stringify({ok:false,message:'The target is not a select field.'});
                const choice = Array.from(el.options).find(o => o.value === value || o.text.trim() === value);
                if (!choice) return JSON.stringify({ok:false,message:'No option matched the supplied value.'});
                el.value = choice.value;
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
                return JSON.stringify({ok:true,message:'Selected option in ' + (el.name || el.id || 'field') + '.'});
              }
              if (mode === 'toggle') {
                if (kind !== 'checkbox' && kind !== 'radio') return JSON.stringify({ok:false,message:'The target is not a checkbox or radio field.'});
                el.click();
                return JSON.stringify({ok:true,message:'Updated checkbox/radio selection.'});
              }
              if (el.isContentEditable) {
                el.focus();
                document.execCommand('selectAll',false,null);
                document.execCommand('insertText',false,value);
              } else {
                if (!(el instanceof HTMLInputElement) && !(el instanceof HTMLTextAreaElement))
                  return JSON.stringify({ok:false,message:'This field cannot accept text.'});
                const proto = el instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                const setter = Object.getOwnPropertyDescriptor(proto,'value')?.set;
                if (setter) setter.call(el,value); else el.value = value;
              }
              el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:value}));
              el.dispatchEvent(new Event('change',{bubbles:true}));
              el.focus();
              el.scrollIntoView({block:'center',behavior:'smooth'});
              return JSON.stringify({ok:true,message:'Filled non-sensitive field ' + (el.name || el.id || el.getAttribute('aria-label') || 'field') + '.'});
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val json = runCatching { org.json.JSONObject(decoded) }.getOrNull()
            ?: return "The page did not return a valid form response."
        return json.optString("message", "The form action completed.")
    }

    private fun showKeyboardForCurrentWebView() {
        val web = current ?: return
        web.requestFocus()
        web.requestFocusFromTouch()
        val inputMethod = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        inputMethod?.showSoftInput(web, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private suspend fun typeIntoFocusedField(text: String): String {
        if (text.length > 4000) return "Text is too long; limit is 4,000 characters."
        val script = """
            (function() {
              const e = document.activeElement;
              if (!e) return JSON.stringify({ok:false,message:'No focused field. Tap a field first.'});
              const kind = (e.type || e.tagName || '').toLowerCase();
              const hints = [kind,e.name,e.id,e.autocomplete,e.getAttribute('aria-label'),e.getAttribute('placeholder')].filter(Boolean).join(' ');
              if (kind === 'password' || /(password|passwd|passphrase|one.?time|otp|token|secret|security.?code|verification.?code|cc.?number|cc.?csc|cvv|credit.?card)/i.test(hints))
                return JSON.stringify({ok:false,message:'This is a sensitive sign-in field. Enter the password or one-time code manually with the device keyboard.'});
              if (e.isContentEditable) {
                document.execCommand('insertText',false,${org.json.JSONObject.quote(text)});
              } else if (e instanceof HTMLInputElement || e instanceof HTMLTextAreaElement) {
                const proto = e instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                const setter = Object.getOwnPropertyDescriptor(proto,'value')?.set;
                const start = typeof e.selectionStart === 'number' ? e.selectionStart : e.value.length;
                const end = typeof e.selectionEnd === 'number' ? e.selectionEnd : e.value.length;
                const next = e.value.slice(0,start) + ${org.json.JSONObject.quote(text)} + e.value.slice(end);
                if (setter) setter.call(e,next); else e.value = next;
                if (e.setSelectionRange) e.setSelectionRange(start + ${text.length},start + ${text.length});
              } else {
                return JSON.stringify({ok:false,message:'The focused element is not an editable text field.'});
              }
              e.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:${org.json.JSONObject.quote(text)}}));
              e.dispatchEvent(new Event('change',{bubbles:true}));
              return JSON.stringify({ok:true,message:'Text entered in the focused non-sensitive field.'});
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val json = runCatching { org.json.JSONObject(decoded) }.getOrNull()
            ?: return "The page did not return a valid text-input response."
        return json.optString("message", "Text entry completed.")
    }

    /**
     * Explicit one-time sign-in autofill. Credentials are entered into a native Oreshnik dialog,
     * sent directly to the active page, never persisted, and never exposed through page extraction.
     */
    private suspend fun requestOneTimeSignIn(): String {
        val username = EditText(context).apply {
            hint = "Email or username"
            setAutofillHints(View.AUTOFILL_HINT_USERNAME, View.AUTOFILL_HINT_EMAIL_ADDRESS)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine(true)
        }
        val password = EditText(context).apply {
            hint = "Password"
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            setSingleLine(true)
        }
        val fields = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18))
            addView(username, LinearLayout.LayoutParams(-1, dp(52)))
            addView(password, LinearLayout.LayoutParams(-1, dp(52)))
        }
        val credentials = suspendCancellableCoroutine<Pair<String, String>?> { continuation ->
            val dialog = oreshnikAlertDialogBuilder(context)
                .setTitle("Sign in to website")
                .setMessage("Enter credentials for the current website. They will be used once, not saved, and will not be shown to the AI model.")
                .setView(fields)
                .setNegativeButton("Cancel") { _, _ -> if (continuation.isActive) continuation.resume(null) }
                .setPositiveButton("Fill & sign in") { _, _ ->
                    if (continuation.isActive) continuation.resume(username.text.toString() to password.text.toString())
                }
                .create()
            dialog.setOnCancelListener { if (continuation.isActive) continuation.resume(null) }
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            dialog.show()
            username.requestFocus()
            username.post {
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.showSoftInput(username, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        } ?: return "Sign-in cancelled. No credentials were entered into the website."

        if (credentials.first.isBlank() || credentials.second.isBlank()) {
            return "Enter both a username and password. Nothing was submitted."
        }
        val userJson = org.json.JSONObject.quote(credentials.first)
        val passJson = org.json.JSONObject.quote(credentials.second)
        val script = """
            (function() {
              const user = $userJson, pass = $passJson;
              const visible = e => !!(e.offsetWidth || e.offsetHeight || e.getClientRects().length) && !e.disabled;
              const all = Array.from(document.querySelectorAll('input')).filter(visible);
              const password = all.find(e => (e.type || '').toLowerCase() === 'password');
              const username = all.find(e => {
                const hints = [e.type,e.name,e.id,e.autocomplete,e.getAttribute('aria-label'),e.placeholder].filter(Boolean).join(' ').toLowerCase();
                return ['email','text','tel'].includes((e.type || 'text').toLowerCase()) &&
                  /(user|email|login|account|identifier)/i.test(hints) && e !== password;
              }) || all.find(e => ['email','text'].includes((e.type || '').toLowerCase()) && e !== password);
              if (!password) return JSON.stringify({ok:false,message:'No visible password field was found. No credential was submitted.'});
              const setValue = (el,value) => {
                const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')?.set;
                if (setter) setter.call(el,value); else el.value = value;
                el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:value}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
              };
              if (username) setValue(username,user);
              setValue(password,pass);
              const form = password.form || (username ? username.form : null);
              if (form) {
                const submitter = form.querySelector('button[type=submit],input[type=submit]') ||
                  Array.from(form.querySelectorAll('button,[role=button]')).find(b => /(sign.?in|log.?in|continue)/i.test((b.innerText || b.textContent || '').trim()));
                if (typeof form.requestSubmit === 'function') {
                  try { submitter ? form.requestSubmit(submitter) : form.requestSubmit(); }
                  catch (_) { form.requestSubmit(); }
                } else form.submit();
                return JSON.stringify({ok:true,message:'Filled the sign-in fields and submitted the website form. You may still need to complete a CAPTCHA or one-time verification step manually.'});
              }
              const submit = Array.from(document.querySelectorAll('button,[role=button],input[type=submit]'))
                .find(b => visible(b) && /(sign.?in|log.?in|continue)/i.test((b.innerText || b.value || b.textContent || '').trim()));
              if (submit) {
                submit.click();
                return JSON.stringify({ok:true,message:'Filled the sign-in fields and clicked the website sign-in control. Complete any additional verification manually.'});
              }
              return JSON.stringify({ok:false,message:'Credentials were filled, but no sign-in form or button was found. Review the page and submit manually.'});
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val result = runCatching { org.json.JSONObject(decoded) }.getOrNull()
        val output = result?.optString("message").orEmpty().ifBlank { "The sign-in form did not return a valid result." }
        AppFileLogger.info("Browser", "One-time sign-in autofill finished · success=" + (result?.optBoolean("ok") == true) +
            " · credentialsStored=false")
        return output
    }

    private suspend fun confirmFormSubmission(formIndex: Int): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dialog = oreshnikAlertDialogBuilder(context)
                .setTitle("Submit website form?")
                .setMessage("This will submit form " + (formIndex + 1) + " on the current website. Check the form before continuing.")
                .setNegativeButton("Cancel") { _, _ -> if (continuation.isActive) continuation.resume(false) }
                .setPositiveButton("Submit") { _, _ -> if (continuation.isActive) continuation.resume(true) }
                .create()
            dialog.setOnCancelListener { if (continuation.isActive) continuation.resume(false) }
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    private suspend fun submitForm(formIndex: Int): String {
        val script = """
            (function() {
              const form = document.forms[$formIndex];
              if (!form) return JSON.stringify({ok:false,message:'No form at that index.'});
              if (typeof form.checkValidity === 'function' && !form.checkValidity()) {
                form.reportValidity();
                return JSON.stringify({ok:false,message:'The form has invalid or required fields. Review the highlighted fields before submitting.'});
              }
              if (typeof form.requestSubmit === 'function') form.requestSubmit();
              else form.submit();
              return JSON.stringify({ok:true,message:'Form submission requested.'});
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        val json = runCatching { org.json.JSONObject(decoded) }.getOrNull()
            ?: return "The page did not return a form submission result."
        return json.optString("message", "Form submission requested.")
    }

    /**
     * Wait for the actual WebView view hierarchy to be measured before drawing it.
     * Navigation may finish before the chat card is attached/measured, especially when
     * the browser panel has just been created or expanded by an agent tool call.
     */
    private suspend fun awaitBrowserViewport(web: WebView): Boolean {
        expand()
        visibility = View.VISIBLE
        frame.visibility = View.VISIBLE
        requestLayout()
        frame.requestLayout()
        web.requestLayout()
        invalidate()
        val ready = withTimeoutOrNull(BROWSER_VIEWPORT_LAYOUT_TIMEOUT_MS) {
            while (!destroyed && current === web) {
                if (web.width > 0 && web.height > 0) return@withTimeoutOrNull true

                // Prefer the frame's actual measured dimensions. If the frame has not
                // completed its own measure pass but its card has a real width, use that
                // width and the browser's declared 420dp viewport height for one layout pass.
                val displayWidth = resources.displayMetrics.widthPixels.takeIf { it > 0 } ?: dp(412)
                val fallbackWidth = minOf(dp(412), (displayWidth - dp(24)).coerceAtLeast(dp(280)))
                val availableWidth = frame.width.takeIf { it > 0 }
                    ?: (width - paddingLeft - paddingRight - dp(20)).takeIf { it > 0 }
                    ?: fallbackWidth
                // A fixed fallback viewport is intentional: some WebView implementations
                // report 0x0 from the view hierarchy even while the DOM has a live layout.
                // Use a phone-sized 412x915dp viewport so screenshots remain possible.
                val availableHeight = frame.height.takeIf { it > 0 } ?: dp(BrowserPanelLayoutPolicy.VIEWPORT_HEIGHT_DP)
                if (availableWidth > 0 && availableHeight > 0) {
                    val widthSpec = View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY)
                    val heightSpec = View.MeasureSpec.makeMeasureSpec(availableHeight, View.MeasureSpec.EXACTLY)
                    // Measure only the WebView child. Do not reposition its parent frame;
                    // Android owns the frame's position below the browser controls.
                    web.measure(widthSpec, heightSpec)
                    web.layout(0, 0, availableWidth, availableHeight)
                    if (web.width > 0 && web.height > 0) return@withTimeoutOrNull true
                }
                frame.requestLayout()
                web.requestLayout()
                delay(BROWSER_VIEWPORT_POLL_INTERVAL_MS)
            }
            false
        } ?: false
        return ready && !destroyed && current === web && web.width > 0 && web.height > 0
    }

    private suspend fun captureScreenshot(): BrowserActionResult {
        val web = current ?: return BrowserActionResult(false, "No active browser tab.")
        if (!web.isAttachedToWindow || web.parent == null) {
            return BrowserActionResult(false, "The current browser WebView is detached. Reopen the browser panel and retry the screenshot.")
        }
        if (!awaitBrowserViewport(web) || !web.isAttachedToWindow || web.parent == null || !web.isShown) {
            val attached = web.isAttachedToWindow
            return BrowserActionResult(
                false,
                "The browser screenshot could not be captured because the WebView did not receive a measured viewport within " +
                    (BROWSER_VIEWPORT_LAYOUT_TIMEOUT_MS / 1000) + " seconds " +
                    "(panel attached=$isAttachedToWindow, WebView attached=$attached, frame=${frame.width}x${frame.height}, " +
                    "WebView=${web.width}x${web.height}). Return to the chat that opened this browser and expand the browser panel, then retry."
            )
        }
        return runCatching {
            val factor = minOf(1f, 1280f / web.width.toFloat())
            val outWidth = (web.width * factor).toInt().coerceAtLeast(1)
            val outHeight = (web.height * factor).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(factor, factor)
            web.draw(canvas)
            val output = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)
            bitmap.recycle()
            val bytes = output.toByteArray()
            require(bytes.isNotEmpty() && bytes.size <= 2_000_000) { "Screenshot exceeded the 2 MB image limit." }
            val folder = File(context.filesDir, "browser-captures").apply { mkdirs() }
            val file = File(folder, "website-" + System.currentTimeMillis() + ".jpg")
            file.writeBytes(bytes)
            folder.listFiles()?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }
            val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            val pageLabel = web.url?.takeIf { it.isNotBlank() } ?: "the in-chat browser"
            val rich = RichResult.localFile(file, description = "Screenshot captured from $pageLabel")
            BrowserActionResult(
                true,
                "Captured the visible website viewport at " + (web.url ?: "the current page") +
                    ". The screenshot is attached for visual inspection.",
                dataUrl,
                listOfNotNull(rich)
            )
        }.getOrElse {
            AppFileLogger.error("Browser", "Website screenshot capture failed.", it)
            BrowserActionResult(false, "Screenshot failed: " + (it.message ?: it.javaClass.simpleName).take(240))
        }
    }

    suspend fun performActionForAgent(args: Map<String, String>): BrowserActionResult {
        if (destroyed) return BrowserActionResult(false, "Browser is closed. Open it again from Add to chat.")
        val action = args["action"]?.lowercase().orEmpty()
        if (action !in setOf("exit", "close", "stop_browser")) {
            incognitoProfileFailure?.let { return BrowserActionResult(false, it) }
        }
        return when (action) {
            "search" -> {
                val startedAt = android.os.SystemClock.elapsedRealtime()
                val normalizedQuery = normalizeBrowserSearchQuery(args)
                val query = normalizedQuery.query
                val requestedEngine = args["engine"].orEmpty().lowercase()
                val engine = requestedEngine.takeIf { it in WebSearchQueryBuilder.supportedEngines } ?: "google"
                val excluded = args["exclude_terms"].orEmpty()
                    .split(',', ';').map { it.trim() }.filter { it.isNotBlank() }
                val filterCount = listOf(
                    args["site"], args["file_type"], args["exact_phrase"],
                    args["after"], args["before"], args["operators"]
                ).count { !it.isNullOrBlank() } + if (excluded.isEmpty()) 0 else 1
                AppFileLogger.functionEvent(
                    "BrowserSearch", "search", "START",
                    "engine=" + engine + " engineFallback=" + (requestedEngine.isNotBlank() && requestedEngine != engine) +
                        " querySource=" + normalizedQuery.sourceArgument + " queryChars=" + query.length +
                        " filterGroups=" + filterCount
                )
                if (query.isBlank()) {
                    AppFileLogger.functionEvent("BrowserSearch", "search", "REJECTED", "reason=empty_query")
                    return BrowserActionResult(
                        false,
                        "A search query is required. Pass it as query (recommended), search_query, q, text, value, or exact_phrase."
                    )
                }
                val searchQuery = WebSearchQueryBuilder.buildQuery(
                    query = query,
                    site = args["site"].orEmpty(),
                    fileType = args["file_type"].orEmpty(),
                    exactPhrase = args["exact_phrase"].orEmpty(),
                    excludeTerms = excluded,
                    after = args["after"].orEmpty(),
                    before = args["before"].orEmpty(),
                    operators = args["operators"].orEmpty()
                )
                if (searchQuery.isBlank()) {
                    AppFileLogger.functionEvent(
                        "BrowserSearch", "search", "REJECTED",
                        "reason=query_builder_empty durationMs=" + (android.os.SystemClock.elapsedRealtime() - startedAt)
                    )
                    return BrowserActionResult(false, "The search query could not be prepared.")
                }
                val searchUrl = WebSearchQueryBuilder.searchUrl(engine, searchQuery)
                val opened = performAction(mapOf("action" to "navigate", "url" to searchUrl))
                val rejected = opened.startsWith("Browser is closed") ||
                    opened.startsWith("Unsupported browser action") ||
                    opened.startsWith("No active browser tab")
                if (rejected) {
                    AppFileLogger.functionEvent(
                        "BrowserSearch", "search", "FAILED",
                        "stage=navigate engine=" + engine + " durationMs=" +
                            (android.os.SystemClock.elapsedRealtime() - startedAt)
                    )
                    return BrowserActionResult(false, opened)
                }
                val completed = awaitPageLoad()
                AppFileLogger.functionEvent(
                    "BrowserSearch", "search", if (completed) "SUCCESS" else "PAGE_LOAD_PENDING",
                    "engine=" + engine + " durationMs=" +
                        (android.os.SystemClock.elapsedRealtime() - startedAt)
                )
                BrowserActionResult(
                    true,
                    "Opened " + engine + " search in the in-chat browser for \"" + query + "\". " +
                        if (completed) "The results page finished loading; use inspect or extract_page to review results."
                        else opened + " Results are still loading; inspect again shortly."
                )
            }
            "extract_page" -> {
                awaitPageLoad()
                val page = extractPageContext()
                BrowserActionResult(!page.startsWith("Page context could not be read"), page)
            }
            "inspect" -> {
                awaitPageLoad()
                val page = extractPageContext()
                val errors = pageDiagnostics.toList()
                val diagnostics = if (errors.isEmpty()) "No browser network/TLS/JavaScript errors were recorded." else
                    errors.joinToString("\n") { "• " + it }
                BrowserActionResult(!page.startsWith("Page context could not be read"),
                    page + "\n\nBrowser diagnostics:\n" + diagnostics)
            }
            "screenshot" -> {
                awaitPageLoad()
                captureScreenshot()
            }
            "scroll" -> {
                val output = scrollPage(args["pixels"]?.toIntOrNull() ?: 500)
                BrowserActionResult(output.startsWith("Scrolled "), output)
            }
            "click_link" -> {
                val index = args["index"]?.toIntOrNull() ?: return BrowserActionResult(false, "A link index is required.")
                val output = clickPageLink(index)
                awaitPageLoad(8000L)
                BrowserActionResult(output.startsWith("Activated link "), output)
            }
            "download" -> {
                val url = args["url"].orEmpty().ifBlank { current?.url.orEmpty() }
                val output = enqueueDownload(
                    url,
                    current?.settings?.userAgentString.orEmpty(),
                    referrer = current?.url.orEmpty()
                )
                BrowserActionResult(!output.startsWith("Download failed"), output)
            }
            "download_link" -> {
                awaitPageLoad()
                val index = args["index"]?.toIntOrNull() ?: return BrowserActionResult(false, "A link index is required.")
                val output = downloadLink(index)
                BrowserActionResult(output.startsWith("Download queued:"), output)
            }
            "download_status" -> {
                val output = queryDownload(args["download_id"].orEmpty())
                BrowserActionResult(
                    Regex("^Download \\d+:").containsMatchIn(output),
                    output
                )
            }
            "type_text" -> {
                val output = typeIntoFocusedField(args["text"].orEmpty())
                BrowserActionResult(
                    output.startsWith("Text entered in the focused non-sensitive field"),
                    output
                )
            }
            "fill_field" -> {
                val output = runFieldAction("fill", args["field"].orEmpty(), args["selector"].orEmpty(), args["value"].orEmpty())
                BrowserActionResult(output.startsWith("Filled non-sensitive field"), output)
            }
            "focus_field" -> {
                val output = runFieldAction("focus", args["field"].orEmpty(), args["selector"].orEmpty(), "")
                val focused = output.startsWith("Field focused") || output.startsWith("Sensitive field focused")
                if (focused) showKeyboardForCurrentWebView()
                BrowserActionResult(focused, output)
            }
            "select_option" -> {
                val output = runFieldAction("select", args["field"].orEmpty(), args["selector"].orEmpty(), args["value"].orEmpty())
                BrowserActionResult(output.startsWith("Selected option"), output)
            }
            "toggle_checkbox" -> {
                val output = runFieldAction("toggle", args["field"].orEmpty(), args["selector"].orEmpty(), "")
                BrowserActionResult(output.startsWith("Updated checkbox/radio"), output)
            }
            "sign_in" -> {
                val output = requestOneTimeSignIn()
                BrowserActionResult(output.startsWith("Filled the sign-in fields"), output)
            }
            "submit_form" -> {
                val index = args["index"]?.toIntOrNull()?.coerceIn(0, 20) ?: 0
                if (!confirmFormSubmission(index)) BrowserActionResult(false, "Form submission cancelled by the user.")
                else {
                    currentTab?.isLoading = true
                    pageLoading = true
                    val output = submitForm(index)
                    awaitPageLoad(12000L)
                    BrowserActionResult(output.startsWith("Form submission requested."), output)
                }
            }
            else -> {
                val output = performAction(args)
                if (action in setOf("click", "tap")) {
                    kotlinx.coroutines.delay(120L)
                    awaitFileChooserIfRequested()?.let { return it }
                }
                if (action in setOf("open", "navigate", "new_tab", "back", "forward", "reload", "click", "tap")) {
                    val succeeded = BrowserActionResultPolicy.isSuccessful(action, output)
                    if (!succeeded) {
                        BrowserActionResult(false, output)
                    } else {
                        val completed = awaitPageLoad()
                        BrowserActionResult(true, if (completed) output else output + " Page is still loading; inspect again shortly.")
                    }
                } else {
                    val succeeded = BrowserActionResultPolicy.isSuccessful(action, output)
                    BrowserActionResult(succeeded, output)
                }
            }
        }
    }


    private fun newTab(url: String) {
        if (incognito && incognitoProfileName == null) {
            status.text = incognitoProfileFailure
                ?: "Private browsing is unavailable because isolated WebView profiles are not supported."
            return
        }
        val web = try {
            createWebView()
        } catch (error: Exception) {
            incognitoProfileFailure = if (incognito) {
                "Could not start an isolated private browser profile: " +
                    (error.message ?: error.javaClass.simpleName).take(160)
            } else {
                "Could not create browser tab: " + (error.message ?: error.javaClass.simpleName).take(160)
            }
            status.text = incognitoProfileFailure
            AppFileLogger.error("Browser", "Unable to create an in-chat browser tab.", error)
            return
        }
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
    private fun closePopupTab(web: WebView) {
        val index = tabs.indexOfFirst { it.web === web }
        if (index < 0) {
            destroyPopupWebView(web)
            return
        }
        val wasSelected = index == selected
        val closing = tabs.removeAt(index)
        finishPageLoad(closing.web)
        destroyPopupWebView(web)
        if (tabs.isEmpty()) {
            selected = 0
            newTab("https://www.google.com")
            return
        }
        selected = when {
            index < selected -> selected - 1
            wasSelected -> index.coerceAtMost(tabs.lastIndex)
            else -> selected.coerceAtMost(tabs.lastIndex)
        }
        renderCurrentWeb()
        renderTabs()
    }

    private fun closeTab() {
        if (tabs.size <= 1) { navigate("https://www.google.com"); return }
        val closing = tabs.removeAt(selected)
        finishPageLoad(closing.web)
        destroyWebView(closing.web)
        selected = (selected - 1).coerceAtLeast(0)
        renderCurrentWeb()
        renderTabs()
    }
    fun handleFileResult(uris: Array<Uri>?) {
        val callback = chooser
        chooser = null
        val selectedCount = uris?.size ?: 0
        status.text = if (selectedCount > 0) {
            "Selected $selectedCount file(s) for the website · review before submitting"
        } else {
            "File selection cancelled"
        }
        AppFileLogger.functionEvent("Browser", "fileChooserResult",
            if (selectedCount > 0) "SELECTED" else "CANCELLED", "selectedCount=$selectedCount")
        runCatching { callback?.onReceiveValue(uris) }
            .onFailure { AppFileLogger.error("Browser", "WebView file chooser callback failed.", it) }
        chooserWaiter?.let { waiter ->
            if (!waiter.isCompleted) waiter.complete(uris)
        }
    }

    private suspend fun awaitFileChooserIfRequested(): BrowserActionResult? {
        val waiter = chooserWaiter ?: return null
        val selection = withTimeoutOrNull(FILE_CHOOSER_TIMEOUT_MS) { waiter.await() }
        if (chooserWaiter === waiter) chooserWaiter = null
        return when {
            selection == null -> BrowserActionResult(false, "The browser file chooser timed out before a file was selected. No upload was sent.")
            selection.isEmpty() -> BrowserActionResult(false, "File selection was cancelled. No upload was sent.")
            else -> BrowserActionResult(true, "The user selected ${selection.size} file(s) for the website's file input. Inspect the page to verify the selected filename(s); the website has not been submitted yet.")
        }
    }

    companion object {
        private const val BROWSER_VIEWPORT_LAYOUT_TIMEOUT_MS = 3_000L
        private const val BROWSER_VIEWPORT_POLL_INTERVAL_MS = 50L
        private const val BROWSER_JS_EVALUATION_TIMEOUT_MS = 12_000L
        private const val FILE_CHOOSER_TIMEOUT_MS = 180_000L
    }

    fun performAction(args: Map<String, String>): String {
        if (destroyed) return "Browser is closed. Open it again from Add to chat."
        incognitoProfileFailure?.let { failure ->
            if (args["action"]?.lowercase() !in setOf("exit", "close", "stop_browser")) return failure
        }
        val action = args["action"]?.lowercase().orEmpty()
        if (action == "exit" || action == "close" || action == "stop_browser") {
            stopAndClose()
            return "Browser closed and all browser tabs stopped."
        }
        if (action == "minimize") {
            minimize()
            return "Browser minimized. Use the expand button to reopen it."
        }
        if (action == "expand") {
            expand()
            return "Browser expanded."
        }
        if (action == "stop") {
            current?.stopLoading()
            finishPageLoad()
            status.text = "Navigation stopped"
            return "Browser navigation stopped."
        }
        expand()
        val web = current ?: return "No active browser tab"
        return when (action) {
            "open", "navigate" -> {
                val url = args["url"].orEmpty()
                if (url.isBlank()) "URL required" else {
                    moveCursor(web.width * 0.5f, dp(24).toFloat(), true)
                    navigate(url)
                    val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
                    "Opened website" + if (host.isBlank()) "." else ": " + host
                }
            }
            "new_tab" -> {
                newTab(args["url"].orEmpty().ifBlank { "https://www.google.com" })
                moveCursor(dp(40).toFloat(), dp(20).toFloat(), true)
                "New tab opened"
            }
            "close_tab" -> {
                closeTab()
                "Tab closed"
            }
            "switch_tab" -> {
                val i = args["index"]?.toIntOrNull() ?: return "Tab index required"
                if (i !in tabs.indices) "Invalid tab index" else {
                    selected = i
                    renderCurrentWeb()
                    renderTabs()
                    "Switched to tab " + (i + 1)
                }
            }
            "back" -> if (web.canGoBack()) {
                currentTab?.isLoading = true
                pageLoading = true
                moveCursor(dp(28).toFloat(), dp(18).toFloat(), true)
                web.goBack()
                "Back"
            } else "No previous page"
            "forward" -> if (web.canGoForward()) {
                currentTab?.isLoading = true
                pageLoading = true
                moveCursor(dp(70).toFloat(), dp(18).toFloat(), true)
                web.goForward()
                "Forward"
            } else "No next page"
            "reload" -> {
                currentTab?.isLoading = true
                pageLoading = true
                moveCursor(dp(112).toFloat(), dp(18).toFloat(), true)
                web.reload()
                "Reloaded"
            }
            "scroll" -> {
                val n = (args["pixels"]?.toIntOrNull() ?: 500).coerceIn(-5000, 5000)
                moveCursor(web.width * 0.5f, web.height * 0.65f, true)
                val script = """
                    (function() {
                      const point = document.elementFromPoint(window.innerWidth/2, window.innerHeight/2);
                      let target = null;
                      for (let node = point; node && node !== document.body; node = node.parentElement) {
                        const style = getComputedStyle(node);
                        if (node.scrollHeight > node.clientHeight + 2 && style.overflowY !== 'hidden' && style.overflowY !== 'visible') {
                          target = node; break;
                        }
                      }
                      target = target || document.scrollingElement || document.documentElement;
                      target.scrollBy({top:$n,behavior:'auto'});
                      return JSON.stringify({top:target.scrollTop,max:target.scrollHeight-target.clientHeight});
                    })()
                """.trimIndent()
                web.evaluateJavascript(script, null)
                "Scroll command sent to the page's active scroll container."
            }
            "click", "tap" -> {
                val x = args["x"]?.toIntOrNull() ?: return "x and y required"
                val y = args["y"]?.toIntOrNull() ?: return "x and y required"
                val px = x * web.scale
                val py = y * web.scale
                if (px < 0f || py < 0f || px >= web.width || py >= web.height) {
                    return "Click coordinates are outside the visible browser viewport."
                }
                moveCursor(px, py, true)
                // Dispatch a real WebView touch sequence rather than HTMLElement.click().
                // The WebView user-activation path is required for <input type=file> to invoke
                // WebChromeClient.onShowFileChooser on Android.
                val downTime = android.os.SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                val upTime = android.os.SystemClock.uptimeMillis()
                val up = MotionEvent.obtain(downTime, maxOf(downTime + 1L, upTime), MotionEvent.ACTION_UP, px, py, 0)
                try {
                    web.dispatchTouchEvent(down)
                    web.dispatchTouchEvent(up)
                } finally {
                    down.recycle()
                    up.recycle()
                }
                "Tapped the browser page at (" + x + "," + y + ")."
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
     * Read page text and structure for navigation and inspection. Never return form values,
     * password values, cookies, tokens or other credential material.
     */
    suspend fun extractPageContext(maxChars: Int = 16000): String {
        val limit = maxChars.coerceIn(1000, 24000)
        val script = """
            (function() {
              const clean = s => (s || '').replace(/\s+/g, ' ').trim();
              const scrub = s => clean(s)
                .replace(/\b(Bearer\s+)[A-Za-z0-9._~+/-]+/gi, '$1<redacted>')
                .replace(/\b(password|passwd|api[_ -]?key|access[_ -]?token|refresh[_ -]?token|client[_ -]?secret)\s*[:=]\s*[^\s,;]+/gi, '$1=<redacted>');
              const labelFor = e => {
                const labels = e.labels ? Array.from(e.labels).map(x => x.innerText) : [];
                return clean([e.getAttribute('aria-label'),e.getAttribute('placeholder'),...labels].filter(Boolean).join(' '));
              };
              const safeUrl = raw => {
                try {
                  const u = new URL(raw, location.href);
                  u.username = '';
                  u.password = '';
                  for (const key of Array.from(u.searchParams.keys())) {
                    if (/(token|auth|secret|signature|session|password|passwd|otp|code|credential|api.?key|state|nonce)/i.test(key))
                      u.searchParams.set(key,'<redacted>');
                  }
                  if (u.hash && /(token|auth|secret|session|code)/i.test(u.hash)) u.hash = '#<redacted>';
                  return u.toString();
                } catch (_) { return ''; }
              };
              const text = scrub(document.body ? document.body.innerText : '').slice(0, $limit);
              const links = Array.from(document.querySelectorAll('a[href]')).slice(0, 120)
                .map((a, i) => ({
                  index:i, text:clean(a.innerText || a.getAttribute('aria-label') || a.title),
                  href:safeUrl(a.href), download:a.getAttribute('download') || '', target:a.target || ''
                }))
                .filter(a => a.text || a.href);
              const fields = Array.from(document.querySelectorAll('input,textarea,select,[contenteditable="true"]')).slice(0, 80)
                .map((e, i) => ({
                  index:i, name:e.name || '', id:e.id || '',
                  type:(e.type || e.tagName || '').toLowerCase(),
                  label:labelFor(e), placeholder:e.getAttribute('placeholder') || '',
                  autocomplete:e.autocomplete || '', required:!!e.required,
                  disabled:!!e.disabled, readOnly:!!e.readOnly,
                  checked:('checked' in e) ? !!e.checked : undefined,
                  accept:(e instanceof HTMLInputElement && e.type === 'file') ? e.accept : '',
                  multiple:(e instanceof HTMLInputElement && e.type === 'file') ? !!e.multiple : false,
                  selectedFiles:(e instanceof HTMLInputElement && e.type === 'file') ?
                    Array.from(e.files || []).slice(0,12).map(f => ({name:f.name,size:f.size,mime:f.type})) : undefined,
                  options:(e instanceof HTMLSelectElement) ? Array.from(e.options).slice(0,30).map(o => ({text:clean(o.text),value:o.value,selected:o.selected})) : undefined
                }));
              const forms = Array.from(document.forms).slice(0, 20).map((f, i) => ({
                index:i, action:safeUrl(f.action), method:(f.method || 'get').toUpperCase(),
                fields:Array.from(f.elements).slice(0, 40).map(e => ({
                  name:e.name || '', id:e.id || '', type:(e.type || e.tagName || '').toLowerCase(),
                  label:labelFor(e), required:!!e.required, disabled:!!e.disabled,
                  autocomplete:e.autocomplete || ''
                }))
              }));
              const buttons = Array.from(document.querySelectorAll('button,input[type=submit],input[type=button],[role=button]')).slice(0,60)
                .map((b,i)=>({index:i,text:clean(b.innerText || b.value || b.getAttribute('aria-label')),disabled:!!b.disabled}));
              return JSON.stringify({
                title:document.title,url:safeUrl(location.href),readyState:document.readyState,
                viewport:{width:innerWidth,height:innerHeight,scrollY:scrollY,scrollHeight:document.documentElement.scrollHeight},
                text,links,forms,fields,buttons
              });
            })()
        """.trimIndent()
        val decoded = evaluateJavascriptString(script)
        return decoded.ifBlank { "Page context could not be read. The page may still be loading or blocked by the site." }
    }


    private fun navigate(raw: String) {
        if (destroyed) return
        val value = raw.trim()
        if (value.isBlank()) return
        val addressPart = value.substringBefore('/').substringBefore('?')
        val hostCandidate = if (addressPart.startsWith("[")) {
            addressPart.substringAfter('[').substringBefore(']')
        } else {
            addressPart.substringBefore(':')
        }
        val localHostOrAddress = isLocalProxyDestinationHost(hostCandidate)
        val hostWithPort = Regex("""^(?:localhost|(?:\d{1,3}\.){3}\d{1,3}|\[[0-9a-fA-F:]+\]|[0-9a-fA-F:]+):\d+(?:/.*)?$""")
            .matches(value)
        val url = when {
            value.startsWith("https://", ignoreCase = true) || value.startsWith("http://", ignoreCase = true) -> value
            value.startsWith("//") -> "https:" + value
            value.any(Char::isWhitespace) || (!value.contains('.') && !localHostOrAddress && !hostWithPort) ->
                "https://www.google.com/search?q=" + URLEncoder.encode(value, "UTF-8")
            localHostOrAddress || hostWithPort -> "http://" + value
            else -> "https://" + value
        }
        val parsed = runCatching { Uri.parse(url) }.getOrNull()
        if (parsed?.scheme?.lowercase() !in setOf("http", "https") || parsed?.host.isNullOrBlank()) {
            status.text = "Only HTTP and HTTPS pages are supported."
            return
        }
        currentTab?.isLoading = true
        pageLoading = true
        current?.loadUrl(url)
    }
    private fun button(label: String, action: () -> Unit) = TextView(context).apply {
        text = label; gravity = Gravity.CENTER; minWidth = dp(38)
        setPadding(dp(5), dp(8), dp(5), dp(8)); setOnClickListener { action() }
    }
}