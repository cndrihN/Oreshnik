package com.cndrih.oreshnik

import com.cndrih.oreshnik.ui.oreshnikAlertDialogBuilder

import android.app.Activity

import android.os.Bundle
import android.graphics.Typeface
import android.widget.ImageView
import android.widget.FrameLayout
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetDialog
import android.content.Intent
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.provider.Settings
import com.cndrih.oreshnik.browser.BrowserUsePanel
import com.cndrih.oreshnik.ui.FaviconLoader
import com.cndrih.oreshnik.device.DeviceUseAccessibilityService
import com.cndrih.oreshnik.device.RootAccessManager
import android.net.Uri
import android.util.Log
import androidx.room.Room
import com.cndrih.oreshnik.tools.DeviceUseTool
import com.cndrih.oreshnik.tools.BrowserUseTool
import com.cndrih.oreshnik.tools.RootShellTool
import com.cndrih.oreshnik.tools.WorkspaceFileTool
import com.cndrih.oreshnik.projects.Project
import com.cndrih.oreshnik.projects.ProjectFile
import com.cndrih.oreshnik.projects.ProjectStore
import com.cndrih.oreshnik.artifacts.Artifact
import com.cndrih.oreshnik.artifacts.ArtifactStore
import com.cndrih.oreshnik.tools.WorkspaceChangeSetStore
import com.cndrih.oreshnik.tools.WorkspaceBuildTool
import com.cndrih.oreshnik.tools.WorkspaceCommandTool
import com.cndrih.oreshnik.tools.WorkspaceFolderAccess
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import com.cndrih.oreshnik.data.*
import com.cndrih.oreshnik.agents.AgentProfile
import com.cndrih.oreshnik.agents.AgentProfileStore
import com.cndrih.oreshnik.mcp.McpProfileStore
import com.cndrih.oreshnik.mcp.McpHttpClient
import com.cndrih.oreshnik.mcp.McpRemoteTool
import com.cndrih.oreshnik.mcp.McpCredentialVault
import org.json.JSONObject
import org.json.JSONArray
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import com.cndrih.oreshnik.mcp.McpServerProfile
import com.cndrih.oreshnik.skills.AgentSkill
import com.cndrih.oreshnik.skills.SkillStore
import com.cndrih.oreshnik.tools.ToolPermissionStore
import com.cndrih.oreshnik.tools.ToolRegistry
import com.cndrih.oreshnik.tools.ToolRequest
import com.cndrih.oreshnik.tools.DeviceInfoTool
import com.cndrih.oreshnik.tools.LocalTimeTool
import com.cndrih.oreshnik.network.OpenAiCompatibleClient
import com.cndrih.oreshnik.network.OreshnikProxySelector
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import java.util.UUID
import java.io.File
import android.Manifest
import android.content.pm.PackageManager
import android.provider.MediaStore
import com.cndrih.oreshnik.tools.WebSearch
import com.cndrih.oreshnik.voice.VoiceModeController
import com.cndrih.oreshnik.notifications.TaskNotificationCenter
import android.os.Build

internal suspend fun MainActivity.scanArtifacts() = withContext(Dispatchers.IO) {
        val sessions = runCatching { sessionStore.listFromRoom() }.getOrDefault(emptyList())
        sessions.forEach { session ->
            val projectId = projectStore.projectOf(session.id)
            session.messages.forEach { m ->
                if (m.role == "assistant" && !m.isTransientNotice && m.content.contains("```")) {
                    ArtifactStore.extractBlocks(m.content).forEach { (lang, source) ->
                        artifactStore.resolve("${session.id}:${m.createdAt}:${source.hashCode()}", lang, source,
                            session.id, projectId, persist = true, createdAt = m.createdAt)
                    }
                }
            }
        }
    }

internal fun MainActivity.editedLabel(time: Long): String =
        if (System.currentTimeMillis() - time < 60_000) "Edited now" else "Edited " + relTime(time).replaceFirstChar { it.lowercase() }

internal fun MainActivity.artifacts(sessionId: String? = null) {
    AppFileLogger.functionEvent("Screen", "artifacts", "ENTER")
        artSession = sessionId
        resetBody(R.id.nav_artifacts)
        setScreenTitle("Artifacts")
        topBar.menu.findItem(R.id.action_filter)?.isVisible = true
        val token = ++artifactsToken

        if (artSession != null) {
            val chip = chipView("This chat  ✕").apply {
                isClickable = true
                isFocusable = true
                setOnClickListener { artifacts(null) }
            }
            body.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10) })
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.composer_surface))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), getColor(R.color.composer_stroke))
            }
            setPadding(dp(18), 0, dp(14), 0)
        }
        searchBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary))
        }, LinearLayout.LayoutParams(dp(26), dp(26)))
        val search = EditText(this).apply {
            hint = "Search artifacts"
            setText(artQuery)
            setSingleLine(true)
            textSize = 18f
            background = null
            setHintTextColor(getColor(R.color.composer_hint))
            setTextColor(getColor(R.color.text_primary))
            setPadding(dp(14), 0, 0, 0)
        }
        searchBox.addView(search, LinearLayout.LayoutParams(0, -1, 1f))
        body.addView(searchBox, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(16) })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list, LinearLayout.LayoutParams(-1, -2))
        fun render() {
            releasePreviews()
            list.removeAllViews()
            val q = artQuery.trim()
            val items = if (artScope == "shared") emptyList() else artifactStore.list()
                .filter { artScope != "pinned" || it.pinned }
                .filter { artType == "all" || it.kind == artType }
                .filter { artSession == null || it.sessionId == artSession }
                .filter { q.isBlank() || it.title.contains(q, true) || it.content.contains(q, true) }
                .sortedWith(compareByDescending<Artifact> { it.pinned }.thenByDescending { it.updatedAt })
            if (items.isEmpty()) {
                list.addView(emptyState(R.drawable.ic_artifacts,
                    when {
                        artScope == "shared" -> "Nothing shared with you"
                        q.isNotBlank() -> "No artifacts match “$q”."
                        artScope != "all" || artType != "all" || artSession != null -> "No artifacts here"
                        else -> "No artifacts yet"
                    },
                    if (artScope == "all" && artType == "all" && q.isBlank() && artSession == null)
                        "Pages, documents and slides that Oreshnik builds in your chats show up here." else null))
                return
            }
            items.forEach { a -> list.addView(artifactRow(a), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }) }
            list.addView(View(this), LinearLayout.LayoutParams(-1, dp(16)))
        }
        render()
        search.doAfterTextChanged { artQuery = it?.toString().orEmpty(); render() }
        lifecycleScope.launch {
            val before = artifactStore.list().size
            scanArtifacts()
            if (token == artifactsToken && selectedTab == R.id.nav_artifacts && !isFinishing && artifactStore.list().size != before) render()
        }
    }

internal fun MainActivity.artifactMenu(a: Artifact, back: () -> Unit): List<Pair<String, () -> Unit>> = buildList {
        add("Copy" to { copyArtifact(a) })
        add("Share" to { shareArtifact(a) })
        add("Save to Code folder" to { saveArtifactToWorkspace(a) })
        if (!a.transient && a.sessionId != null) add("Go to chat" to { openSession(a.sessionId) })
        if (!a.transient) {
            add((if (a.pinned) "Unpin" else "Pin") to { artifactStore.setPinned(a.id, !a.pinned); back() })
            add("Rename" to { renameArtifact(a, back) })
            add("Delete" to {
                confirm("Delete '${a.title}'? The code stays in the chat.", "Delete") { artifactStore.delete(a.id); back() }
            })
        }
    }

internal fun MainActivity.copyArtifact(a: Artifact) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(a.title, a.content))
        toast("Copied")
    }

internal fun MainActivity.shareArtifact(a: Artifact) {
        startExternalActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, a.title); putExtra(Intent.EXTRA_TEXT, a.content)
        }, "Share artifact"))
    }

internal fun MainActivity.renameArtifact(a: Artifact, after: () -> Unit) {
        val title = dialogField("Title", a.title)
        oreshnikAlertDialogBuilder(this).setTitle("Rename artifact")
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(title) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val value = title.text?.toString().orEmpty().trim().take(80)
                if (value.isNotBlank()) artifactStore.update(a.id) { it.copy(title = value) }
                after()
            }.show()
    }

internal fun MainActivity.saveArtifactToWorkspace(a: Artifact) {
        runCatching {
            val dir = File(workspaceRoot(), "artifacts").apply { mkdirs() }
            val safe = a.title.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').take(40).ifBlank { "artifact" }
            var target = File(dir, "$safe.${a.extension}")
            var n = 2
            while (target.exists()) { target = File(dir, "$safe-$n.${a.extension}"); n++ }
            target.writeText(a.content)
            if (workspaceFolderAccess.isExternalSelected) workspaceFolderAccess.syncToSelected()
            toast("Saved to Code: artifacts/${target.name}")
        }.onFailure { toast("Couldn't save: ${it.message}") }
    }

    /** Filter dropdown on the Artifacts screen: scope (All, Pinned, Yours, Shared with you) and type (Design, Docs, Slides, Other). */

internal fun MainActivity.showArtifactFilter(anchor: View) {
        val wrapper = FrameLayout(this).apply { setPadding(dp(4), dp(2), dp(4), dp(6)) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(getColor(R.color.overflow_menu_background), 20)
            elevation = dp(1).toFloat()
            setPadding(0, dp(4), 0, dp(4))
        }
        wrapper.addView(column, FrameLayout.LayoutParams(-1, -2))
        val popup = android.widget.PopupWindow(
            wrapper,
            minOf(dp(268), resources.displayMetrics.widthPixels - dp(32)),
            -2,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            isOutsideTouchable = true
            // The rounded filter surface supplies the single 1dp shadow.
            elevation = 0f
        }
        fun row(label: String, iconRes: Int, selected: Boolean, onPick: () -> Unit) {
            val labelTint = getColor(if (selected) R.color.accent_blue else R.color.modal_primary_text)
            val iconTint = getColor(R.color.modal_icon_tint)
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(14), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { popup.dismiss(); onPick() }
                ripple(this)
            }
            line.addView(ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(iconTint)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(5), dp(5), dp(5), dp(5))
                val darkMode = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                background = roundedBg(getColor(R.color.modal_icon_background), if (darkMode) 15 else 9)
            }, LinearLayout.LayoutParams(dp(30), dp(30)))
            line.addView(TextView(this).apply {
                text = label; textSize = 16f; setTextColor(labelTint); setPadding(dp(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (selected) line.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_check)
                imageTintList = android.content.res.ColorStateList.valueOf(labelTint)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            column.addView(line, LinearLayout.LayoutParams(-1, dp(48)))
        }
        fun scope(label: String, icon: Int, value: String) = row(label, icon, artScope == value) { artScope = value; artifacts(artSession) }
        fun type(label: String, icon: Int, value: String) = row(label, icon, artType == value) { artType = value; artifacts(artSession) }
        scope("All", R.drawable.ic_artifacts, "all")
        scope("Pinned", R.drawable.ic_pin, "pinned")
        scope("Yours", R.drawable.ic_person, "yours")
        scope("Shared with you", R.drawable.ic_file_upload, "shared")
        column.addView(View(this).apply { setBackgroundColor(getColor(R.color.divider)) }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(6); bottomMargin = dp(6) })
        type("All types", R.drawable.ic_artifacts, "all")
        type("Design", R.drawable.ic_palette, "design")
        type("Docs", R.drawable.ic_file_doc, "docs")
        type("Slides", R.drawable.ic_slides, "slides")
        type("Projects", R.drawable.ic_code, "project")
        type("Other", R.drawable.ic_code, "other")
        popup.showAsDropDown(anchor, 0, 0, android.view.Gravity.END)
    }

internal fun MainActivity.artifactRow(a: Artifact): View {
        val open = { openArtifact(a) { artifacts(artSession) } }
        val card = MaterialCardView(this).apply {
            radius = dp(22).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = getColor(R.color.card_stroke)
            setCardBackgroundColor(getColor(R.color.app_background))
            isClickable = true
            isFocusable = true
            setOnClickListener { open() }
            setOnLongClickListener { showMenu(this, artifactMenu(a) { artifacts(artSession) }); true }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(6), dp(12))
        }
        row.addView(artifactPreview(a, dp(112), dp(75), open) { showMenu(card, artifactMenu(a) { artifacts(artSession) }) }, LinearLayout.LayoutParams(dp(112), dp(75)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = a.title; textSize = 17f; maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text_primary))
        })
        val privacy = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, 0) }
        privacy.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_lock)
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary))
        }, LinearLayout.LayoutParams(dp(18), dp(18)))
        privacy.addView(TextView(this).apply {
            text = if (a.pinned) "Only you · Pinned" else "Only you"; textSize = 14f
            setTextColor(getColor(R.color.text_secondary)); setPadding(dp(6), 0, 0, 0)
        })
        texts.addView(privacy)
        texts.addView(TextView(this).apply {
            text = editedLabel(a.updatedAt); textSize = 14f
            setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(6), 0, 0)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        row.addView(overflowButton(artifactMenu(a) { artifacts(artSession) }))
        card.addView(row)
        return card
    }

    // ------------------------------------------------------------------------------- artifact cards

internal fun MainActivity.webHtml(a: Artifact): String {
        val viewport = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        if (a.language == "svg") {
            return "<!doctype html><html><head>$viewport<style>html,body{margin:0;height:100%;background:#fff}body{display:flex;align-items:center;justify-content:center}svg{max-width:100%;height:auto}</style></head><body>${a.content}</body></html>"
        }
        if (a.content.contains("viewport", ignoreCase = true)) return a.content
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(a.content)
        return if (head != null) a.content.replaceRange(head.range.last + 1, head.range.last + 1, viewport) else viewport + a.content
    }

    /** Small non-interactive thumbnail: a scaled-down WebView for pages, a text snapshot for documents and code. */

internal fun MainActivity.artifactPreview(a: Artifact, widthPx: Int, heightPx: Int, onOpen: () -> Unit, onLongPress: (() -> Unit)? = null): View {
        val frame = FrameLayout(this).apply {
            background = roundedBg(getColor(R.color.chip_background), 14)
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        if (a.isWeb) {
            val baseWidth = dp(390)
            val scale = widthPx.toFloat() / baseWidth
            val web = android.webkit.WebView(this).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                setBackgroundColor(0xFFFFFFFF.toInt())
                pivotX = 0f
                pivotY = 0f
                scaleX = scale
                scaleY = scale
            }
            previewViews.add(web)
            web.loadDataWithBaseURL(artifactBase, webHtml(a), "text/html", "utf-8", null)
            frame.addView(web, FrameLayout.LayoutParams(baseWidth, (heightPx / scale).toInt()))
        } else {
            frame.addView(TextView(this).apply {
                text = a.content.take(700)
                textSize = if (widthPx < dp(200)) 5.5f else 8f
                typeface = if (a.kind == "docs") Typeface.DEFAULT else Typeface.MONOSPACE
                setTextColor(getColor(R.color.text_secondary))
                setPadding(dp(8), dp(8), dp(8), dp(8))
                maxLines = 40
            }, FrameLayout.LayoutParams(-1, -1))
        }
        // Transparent overlay so taps reach our listener instead of the WebView.
        frame.addView(View(this).apply {
            isClickable = true
            setOnClickListener { onOpen() }
            if (onLongPress != null) setOnLongClickListener { onLongPress(); true }
        }, FrameLayout.LayoutParams(-1, -1))
        frame.layoutParams = LinearLayout.LayoutParams(widthPx, heightPx)
        return frame
    }

    /** The card that replaces a page/document/slides code block inside a chat message. */

internal fun MainActivity.artifactCard(a: Artifact, onOpen: () -> Unit): View {
        val card = MaterialCardView(this).apply {
            radius = dp(22).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = getColor(R.color.card_stroke)
            setCardBackgroundColor(getColor(R.color.button_surface))
            isClickable = true
            isFocusable = true
            setOnClickListener { onOpen() }
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(14)) }
        val previewWidth = resources.displayMetrics.widthPixels - dp(32 + 24)
        column.addView(artifactPreview(a, previewWidth, dp(190), onOpen), LinearLayout.LayoutParams(previewWidth, dp(190)))
        column.addView(TextView(this).apply {
            text = a.title; textSize = 18f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text_primary)); setPadding(dp(8), dp(12), dp(8), 0)
        })
        column.addView(TextView(this).apply {
            text = when (a.kind) { "docs" -> "Document · Artifact"; "slides" -> "Slides · Artifact"; "project" -> "Created project · Build record"; else -> "Artifact" }
            textSize = 15f; setTextColor(getColor(R.color.text_secondary)); setPadding(dp(8), dp(2), dp(8), 0)
        })
        card.addView(column)
        return card
    }

    // -------------------------------------------------------------------------------- artifact viewer
    @android.annotation.SuppressLint("SetJavaScriptEnabled")

internal fun MainActivity.viewerWebView(a: Artifact): android.webkit.WebView {
        val web = android.webkit.WebView(this)
        previewViews.add(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
        }
        web.setBackgroundColor(0xFFFFFFFF.toInt())
        // Keep vertical drags inside the page instead of letting the outer ScrollView steal them.
        web.setOnTouchListener { v, _ -> v.parent?.requestDisallowInterceptTouchEvent(true); false }
        web.webViewClient = object : android.webkit.WebViewClient() {
            override fun shouldOverrideUrlLoading(view: android.webkit.WebView, request: android.webkit.WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith(artifactBase)) return false
                if (request.url.scheme == "http" || request.url.scheme == "https") openUrl(url)
                return true
            }
        }
        web.loadDataWithBaseURL(artifactBase, webHtml(a), "text/html", "utf-8", null)
        return web
    }

    /** Full-screen artifact viewer with Preview / Code toggle. [back] returns to wherever it was opened from. */

internal fun MainActivity.projectArtifactSummary(a: Artifact): String {
    val metadata = runCatching { JSONObject(a.content) }.getOrNull() ?: return a.content
    val files = metadata.optJSONArray("topLevelFiles") ?: JSONArray()
    val apkFiles = metadata.optJSONArray("apkFiles") ?: JSONArray()
    return buildString {
        append("# ").appendLine(metadata.optString("projectName", a.title))
        appendLine()
        append("**Project folder:** ").appendLine(metadata.optString("projectFolder", "unknown"))
        append("**Workspace:** ").appendLine(metadata.optString("workspaceFolder", "Oreshnik workspace"))
        append("**Status:** ").appendLine(metadata.optString("status", "created-or-updated"))
        append("**Recorded:** ").appendLine(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(metadata.optLong("recordedAt", a.updatedAt))))
        appendLine()
        appendLine("## Project files")
        if (files.length() == 0) appendLine("- No top-level files were indexed")
        else for (index in 0 until files.length()) append("- ").appendLine(files.optString(index))
        if (apkFiles.length() > 0) {
            appendLine()
            appendLine("## APK outputs")
            for (index in 0 until apkFiles.length()) append("- ").appendLine(apkFiles.optString(index))
        }
        if (metadata.optString("buildOutput").isNotBlank()) {
            appendLine()
            appendLine("## Build verification")
            appendLine()
            appendLine("```text")
            appendLine(metadata.optString("buildOutput").take(6000))
            appendLine("```")
        }
        appendLine()
        appendLine("_Project record generated from successful workspace tool activity. The source files remain in the selected project folder._")
    }
}

internal fun MainActivity.openArtifact(artifact: Artifact, back: () -> Unit) {
        val a = if (artifact.transient) artifact else artifactStore.get(artifact.id) ?: artifact
        resetBody(tabHidden)
        setTopBar(a.title, back, artifactMenu(a) { openArtifact(a, back) })
        var showCode = !(a.isWeb || a.kind == "docs" || a.kind == "project")
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun renderContent() {
            releasePreviews()
            holder.removeAllViews()
            if (!showCode && a.isWeb) {
                val frame = MaterialCardView(this).apply {
                    radius = dp(16).toFloat(); cardElevation = 0f
                    strokeWidth = dp(1); strokeColor = getColor(R.color.card_stroke)
                    setCardBackgroundColor(0xFFFFFFFF.toInt())
                }
                frame.addView(viewerWebView(a), FrameLayout.LayoutParams(-1, -1))
                holder.addView(frame, LinearLayout.LayoutParams(-1, -1))
            } else if (!showCode) {
                val previewText = if (a.kind == "project") projectArtifactSummary(a) else a.content
                holder.addView(proseView(previewText, getColor(R.color.text_primary), true, true), LinearLayout.LayoutParams(-1, -2))
            } else {
                val codeCard = MaterialCardView(this).apply {
                    radius = dp(14).toFloat(); cardElevation = 0f; strokeWidth = 0
                    setCardBackgroundColor(getColor(R.color.code_background))
                    setContentPadding(dp(10), dp(8), dp(10), dp(8))
                }
                val text = TextView(this).apply {
                    this.text = highlightCode(a.content)
                    textSize = 12f; typeface = Typeface.MONOSPACE
                    setTextColor(getColor(R.color.text_primary)); setTextIsSelectable(true)
                    setPadding(dp(4), dp(6), dp(4), dp(8))
                }
                codeCard.addView(HorizontalScrollView(this).apply { addView(text, FrameLayout.LayoutParams(-2, -2)) })
                holder.addView(codeCard, LinearLayout.LayoutParams(-1, -2))
            }
        }
        if (a.isWeb || a.kind == "docs" || a.kind == "project") {
            val toggle = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = roundedBg(getColor(R.color.chip_background), 22)
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            lateinit var previewTab: TextView
            lateinit var codeTab: TextView
            fun paintToggle() {
                listOf(previewTab to !showCode, codeTab to showCode).forEach { (tab, on) ->
                    tab.background = if (on) roundedBg(getColor(R.color.button_surface), 18) else null
                    tab.setTextColor(getColor(if (on) R.color.text_primary else R.color.text_secondary))
                }
            }
            fun tab(label: String, code: Boolean) = TextView(this).apply {
                text = label; textSize = 15f; gravity = android.view.Gravity.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isClickable = true; isFocusable = true
                setOnClickListener { showCode = code; paintToggle(); renderContent() }
            }
            previewTab = tab(when (a.kind) { "docs" -> "Document"; "project" -> "Summary"; else -> "Preview" }, false)
            codeTab = tab(when (a.kind) { "docs" -> "Markdown"; "project" -> "Metadata"; else -> "Code" }, true)
            toggle.addView(previewTab, LinearLayout.LayoutParams(0, dp(36), 1f))
            toggle.addView(codeTab, LinearLayout.LayoutParams(0, dp(36), 1f))
            paintToggle()
            body.addView(toggle, LinearLayout.LayoutParams(dp(240), -2).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = dp(10) })
        }
        body.addView(holder, if (a.isWeb) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, -2))
        renderContent()
    }
