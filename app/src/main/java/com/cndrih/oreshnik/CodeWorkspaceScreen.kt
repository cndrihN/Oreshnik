package com.cndrih.oreshnik

import com.cndrih.oreshnik.ui.oreshnikAlertDialogBuilder

import android.app.Activity

import android.os.Bundle
import android.graphics.Typeface
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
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
import com.cndrih.oreshnik.ui.CodeSyntaxHighlighter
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
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import android.Manifest
import android.content.pm.PackageManager
import android.provider.MediaStore
import com.cndrih.oreshnik.tools.WebSearch
import com.cndrih.oreshnik.voice.VoiceModeController
import com.cndrih.oreshnik.notifications.TaskNotificationCenter
import android.os.Build

internal fun MainActivity.pickWorkspaceFolder(returnToChat: Boolean = false) {
        workspacePickerReturnToChat = returnToChat
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startExternalActivityForResult(intent, requestPickWorkspaceFolder)
    }

internal fun MainActivity.workspaceRoot(): File = workspaceFolderAccess.root

internal fun MainActivity.workspaceFile(relativePath: String): File {
        require(relativePath.isNotBlank() && !relativePath.startsWith("/") && !relativePath.contains('\\')) {
            "Use a relative workspace path"
        }
        val root = workspaceRoot().canonicalFile
        val target = File(root, relativePath).canonicalFile
        require(target.path.startsWith(root.path + File.separator)) { "Path escapes the project workspace" }
        return target
    }

internal fun MainActivity.workspaceFiles() {
    AppFileLogger.functionEvent("Screen", "workspaceFiles", "ENTER")
        runCatching { workspaceFolderAccess.syncFromSelected() }
            .onFailure { toast("Project folder sync failed: ${it.message}") }
        resetBody(R.id.nav_code)
        val root = workspaceRoot()
        val current = if (workspaceDirectory.isBlank()) root else workspaceFile(workspaceDirectory)
        if (!current.exists() || !current.isDirectory) workspaceDirectory = ""
        val directory = if (current.exists() && current.isDirectory) current else root
        heading("Code", if (workspaceFolderAccess.isExternalSelected) "Working directly with ${workspaceFolderAccess.selectedName}. Changes sync to the selected original folder." else "Browse and edit files in Oreshnik's private workspace, or connect an existing project folder.",
            back = null)
        val entries = directory.listFiles()?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }).orEmpty()
        val actionButtons = buildList<View> {
            if (workspaceDirectory.isNotBlank()) add(iconButton(R.drawable.ic_up, "Up one folder") {
                workspaceDirectory = workspaceDirectory.substringBeforeLast('/', "")
                workspaceFiles()
            })
            add(iconButton(R.drawable.ic_plus, "New file") { createWorkspaceFile() })
            add(iconButton(R.drawable.ic_plus, "Select project folder") { pickWorkspaceFolder(false) })
            if (workspaceFolderAccess.isExternalSelected) add(iconButton(R.drawable.ic_up, "Return to sandbox") {
                if (workspaceChangeSet.list().isNotEmpty()) {
                    toast("Apply or discard staged changes before switching workspaces.")
                } else {
                    runCatching { workspaceFolderAccess.restoreSandbox(); workspaceDirectory = ""; workspaceFiles() }
                        .onFailure { toast("Unable to return to sandbox: ${it.message}") }
                }
            })
            add(iconButton(R.drawable.ic_review, "Review staged changes") { reviewWorkspaceChanges() })
            add(iconButton(R.drawable.ic_play, "Build or test project") { showWorkspaceBuildDialog() })
        }
        // Keep the workspace shortcuts visually grouped: one shared surface behind every action,
        // rather than four (or more) separate filled icon circles.
        val actionRipple = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, actionRipple, true)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            actionButtons.forEach { action ->
                action.setBackgroundResource(actionRipple.resourceId)
                action.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                addView(action)
            }
        }
        val actionGroup = MaterialCardView(this).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            maxCardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(getColor(R.color.modal_icon_background))
            setContentPadding(dp(4), dp(2), dp(4), dp(2))
            addView(actionRow, LinearLayout.LayoutParams(-2, dp(40)))
            layoutParams = LinearLayout.LayoutParams(-2, dp(44))
        }
        val column = panel(
            if (workspaceDirectory.isBlank()) "Files" else "Files / $workspaceDirectory",
            chips = listOf(if (workspaceFolderAccess.isExternalSelected) "Direct folder" else "Sandbox", "${entries.size} items"),
            actions = listOf(actionGroup)
        )
        lateinit var search: TextInputEditText
        search = column.input("Search files and code", "", endIcon = R.drawable.ic_search,
            onEndIcon = { searchWorkspace(search.text?.toString().orEmpty()) })
        search.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        search.setOnEditorActionListener { _, _, _ -> searchWorkspace(search.text?.toString().orEmpty()); true }
        if (entries.isEmpty()) column.note("No files yet. Create one with + or ask your agent to build something here.")
        entries.take(150).forEach { file ->
            val relative = file.canonicalPath.removePrefix(root.canonicalPath).trimStart(File.separatorChar)
            column.row(file.name, if (file.isDirectory) "Folder" else file.length().toString() + " bytes",
                trailing = listOf(ImageView(this).apply {
                    setImageResource(if (file.isDirectory) R.drawable.ic_chevron_right else R.drawable.ic_edit)
                    layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                }),
                onClick = {
                    if (file.isDirectory) { workspaceDirectory = relative; workspaceFiles() } else openWorkspaceEditor(relative)
                })
        }
        column.note((workspaceFolderAccess.selectedName?.let { "Selected: $it · " }.orEmpty()) + root.absolutePath + (if (entries.size > 150) " · Showing the first 150 entries." else ""))
    }

internal fun MainActivity.createWorkspaceFile() {
        val name = EditText(this).apply {
            hint = "src/Main.kt"
            setSingleLine(true)
            setTextColor(getColor(R.color.modal_primary_text))
        }
        oreshnikAlertDialogBuilder(this).setTitle("Create project file")
            .setView(name).setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                val leaf = name.text?.toString()?.trim().orEmpty()
                val relative = listOf(workspaceDirectory, leaf).filter { it.isNotBlank() }.joinToString("/")
                runCatching {
                    val target = workspaceFile(relative)
                    require(!target.exists()) { "A file or folder already exists at this path" }
                    target.parentFile?.mkdirs()
                    openWorkspaceEditor(relative, "")
                }.onFailure { toast("Unable to create file: " + it.message) }
            }.show()
    }

internal fun MainActivity.openWorkspaceEditor(relativePath: String, initialContent: String? = null) {
        val target = runCatching { workspaceFile(relativePath) }.getOrElse {
            toast("Invalid workspace path: " + it.message)
            return
        }
        val original = initialContent ?: runCatching {
            require(target.exists() && target.isFile) { "File does not exist" }
            require(target.length() <= 1_048_576) { "File exceeds 1 MB editor limit" }
            target.readText(Charsets.UTF_8)
        }.getOrElse {
            toast("Unable to open file: " + it.message)
            return
        }
        val nightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val editor = EditText(this).apply {
            setText(original)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            minLines = 12
            setSingleLine(false)
            setTextColor(getColor(R.color.modal_primary_text))
            setHintTextColor(getColor(R.color.modal_secondary_text))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(14), dp(12), dp(14), dp(16))
            setHorizontallyScrolling(true)
            isVerticalScrollBarEnabled = false
            includeFontPadding = false
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        CodeSyntaxHighlighter.apply(editor.text, target.name, nightMode)

        // Re-color after a short pause instead of rebuilding the EditText text. This keeps the
        // caret/selection stable and avoids doing a full syntax pass for every IME keystroke.
        val highlightHandler = Handler(Looper.getMainLooper())
        var pendingHighlight: Runnable? = null
        editor.doAfterTextChanged {
            pendingHighlight?.let(highlightHandler::removeCallbacks)
            val task = Runnable { CodeSyntaxHighlighter.apply(editor.text, target.name, nightMode) }
            pendingHighlight = task
            highlightHandler.postDelayed(task, 140L)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(10))
        }
        header.addView(TextView(this).apply {
            text = target.name
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.modal_primary_text))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val parentPath = relativePath.substringBeforeLast('/', "")
        val extensionLabel = target.extension.ifBlank { "TEXT" }.uppercase()
        val pathLabel = if (parentPath.isNotBlank()) parentPath else "$extensionLabel · ${original.lines().size} lines"
        header.addView(TextView(this).apply {
            text = pathLabel
            textSize = 12f
            setTextColor(getColor(R.color.modal_secondary_text))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val codeSurface = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(getColor(R.color.modal_card_nested_background))
                cornerRadius = resources.getDimension(R.dimen.modal_card_corner_radius)
            }
            clipToOutline = true
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            addView(editor, FrameLayout.LayoutParams(-1, -2))
        }
        codeSurface.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        root.addView(codeSurface, LinearLayout.LayoutParams(-1, 0, 1f))

        var dialogRef: androidx.appcompat.app.AlertDialog? = null
        val utilityActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val closeButton = MaterialButton(this).apply {
            text = "Close"
            isAllCaps = false
            textSize = 13f
            minWidth = 0
            insetTop = 0
            insetBottom = 0
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            setTextColor(getColor(R.color.modal_secondary_text))
            setOnClickListener { dialogRef?.dismiss() }
        }
        val copyButton = MaterialButton(this).apply {
            text = "Copy"
            isAllCaps = false
            textSize = 13f
            minWidth = 0
            insetTop = 0
            insetBottom = 0
            strokeWidth = 0
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.modal_card_background))
            setTextColor(getColor(R.color.modal_primary_text))
            contentDescription = "Copy file contents"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(target.name, editor.text?.toString().orEmpty()))
                toast("File contents copied")
            }
        }
        utilityActions.addView(closeButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            marginEnd = dp(6)
        })
        utilityActions.addView(copyButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            marginStart = dp(6)
        })
        root.addView(utilityActions, LinearLayout.LayoutParams(-1, -2))

        val reviewButton = MaterialButton(this).apply {
            text = "Review changes"
            isAllCaps = false
            textSize = 14f
            minWidth = 0
            insetTop = 0
            insetBottom = 0
            setOnClickListener {
                val updated = editor.text?.toString().orEmpty()
                if (updated.toByteArray(Charsets.UTF_8).size > 1_048_576) {
                    toast("File exceeds the 1 MB editor limit")
                    return@setOnClickListener
                }
                if (updated == original) {
                    toast("No changes to save")
                    return@setOnClickListener
                }
                showWorkspaceDiff(relativePath, original, updated) {
                    runCatching {
                        val safeTarget = workspaceFile(relativePath)
                        val parent = safeTarget.parentFile
                            ?: throw IllegalArgumentException("Workspace file has no parent directory")
                        require(parent.mkdirs() || parent.isDirectory) { "Unable to create parent directory" }
                        if (initialContent == null) {
                            require(safeTarget.isFile && safeTarget.readText(Charsets.UTF_8) == original) {
                                "File changed on disk while you were editing. Reopen it to avoid overwriting newer work."
                            }
                        } else {
                            require(!safeTarget.exists()) { "A file was created at this path while you were editing." }
                        }
                        val temp = File(parent, safeTarget.name + ".oreshnik-tmp-" + UUID.randomUUID())
                        try {
                            FileOutputStream(temp).use { output ->
                                output.write(updated.toByteArray(Charsets.UTF_8))
                                output.fd.sync()
                            }
                            try {
                                Files.move(
                                    temp.toPath(),
                                    safeTarget.toPath(),
                                    StandardCopyOption.ATOMIC_MOVE,
                                    StandardCopyOption.REPLACE_EXISTING
                                )
                            } catch (unsupported: AtomicMoveNotSupportedException) {
                                throw IllegalStateException(
                                    "This storage cannot atomically replace the file; the original was left unchanged.",
                                    unsupported
                                )
                            }
                        } finally {
                            if (temp.exists()) temp.delete()
                        }
                    }.onSuccess {
                        runCatching { workspaceFolderAccess.syncToSelected() }
                            .onFailure { toast("Folder sync failed: ${it.message}") }
                        dialogRef?.dismiss()
                        toast("Saved " + relativePath)
                        workspaceFiles()
                    }.onFailure { toast("Save failed: " + it.message) }
                }
            }
        }
        root.addView(reviewButton, LinearLayout.LayoutParams(-1, dp(48)))

        val dialog = oreshnikAlertDialogBuilder(this).setView(root).create()
        dialogRef = dialog
        dialog.setOnDismissListener {
            pendingHighlight?.let(highlightHandler::removeCallbacks)
            pendingHighlight = null
        }
        dialog.show()
        val dialogWidth = (resources.displayMetrics.widthPixels - dp(40)).coerceAtMost(dp(720)).coerceAtLeast(dp(240))
        val dialogHeight = (resources.displayMetrics.heightPixels * 0.78f).toInt()
            .coerceAtMost(dp(760))
        root.minimumHeight = (dialogHeight - dp(24)).coerceAtLeast(dp(280))
        dialog.window?.setLayout(dialogWidth, dialogHeight)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

internal fun MainActivity.showWorkspaceBuildDialog() {
        val projectInput = EditText(this).apply {
            hint = "Project folder (blank = workspace root)"
            setSingleLine(true)
            setText(workspaceDirectory)
            setTextColor(getColor(R.color.modal_primary_text))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        oreshnikAlertDialogBuilder(this).setTitle("Gradle build and test")
            .setMessage("Enter a project folder containing gradlew. Build scripts execute code; only run projects you trust.")
            .setView(projectInput)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Choose task") { _, _ ->
                val project = projectInput.text?.toString()?.trim().orEmpty()
                val tasks = arrayOf("tasks", "test", "check", "build", "assembleDebug", "assembleRelease")
                oreshnikAlertDialogBuilder(this).setTitle("Select Gradle task")
                    .setItems(tasks) { _, which -> runWorkspaceBuild(project, tasks[which]) }
                    .setNegativeButton("Cancel", null).show()
            }.show()
    }

internal fun MainActivity.runWorkspaceBuild(project: String, task: String) {
        val activity = this
        val liveOutput = TextView(this).apply {
            text = "Preparing Gradle process…"
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(getColor(R.color.modal_primary_text))
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val outputScroll = ScrollView(this).apply {
            addView(liveOutput)
            layoutParams = LinearLayout.LayoutParams(-1, dp(280))
        }
        val progress = oreshnikAlertDialogBuilder(this)
            .setTitle("Running Gradle · $task")
            .setMessage("Project: ${project.ifBlank { "workspace root" }}\nLive output · maximum 3 minutes")
            .setView(outputScroll)
            .setNegativeButton("Cancel build", null)
            .setCancelable(false)
            .create()
        progress.setOnShowListener {
            progress.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                workspaceBuildTool.cancel()
                liveOutput.append("\n\nCancellation requested…")
                progress.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            }
        }
        progress.show()
        workspaceBuildTool.onProgress = { chunk ->
            runOnUiThread {
                liveOutput.append(chunk)
                if (liveOutput.length() > 24_000) liveOutput.text = liveOutput.text.takeLast(18_000)
                outputScroll.post { outputScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        lifecycleScope.launch {
            val result = try {
                toolRegistry.execute("workspace_build", ToolRequest(mapOf(
                    "action" to "run", "project" to project, "task" to task
                )))
            } finally {
                workspaceBuildTool.onProgress = null
            }
            if (isFinishing || isDestroyed) return@launch
            progress.dismiss()
            val output = TextView(activity).apply {
                text = result.output
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(getColor(R.color.modal_primary_text))
                setTextIsSelectable(true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            oreshnikAlertDialogBuilder(activity)
                .setTitle(if (result.success) "Build completed" else "Build did not complete")
                .setMessage(result.errorCode?.let { "$it · Check Tools & Runtime permissions and the Gradle output." }
                    ?: "Gradle task: $task")
                .setView(ScrollView(activity).apply { addView(output) })
                .setPositiveButton("Close", null).show()
        }
    }

internal fun MainActivity.reviewWorkspaceChanges() {
        val activity = this
        val changes = runCatching { workspaceChangeSet.list() }.getOrElse {
            toast("Unable to load staged changes: ${it.message}")
            return
        }
        resetBody(R.id.nav_code)
        heading("Review changes", "Review the agent's staged multi-file edits before applying them.")
        button("Back to project workspace") { workspaceFiles() }
        if (changes.isEmpty()) {
            card("No staged changes", "Ask the agent to use stage_write or stage_delete, or edit a file and save it directly.", "Workspace clean")
            return
        }
        changes.forEach { change ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            row.addView(TextView(this).apply {
                text = change.path
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.text_primary))
            })
            row.addView(TextView(this).apply {
                text = change.action.uppercase() + " · " + change.bytes + " bytes" + if (change.isNew) " · new file" else ""
                textSize = 11f
                setTextColor(getColor(R.color.text_secondary))
            })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(MaterialButton(activity).apply {
                text = "Preview"
                isAllCaps = false
                setOnClickListener { previewStagedChange(change.path) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(MaterialButton(activity).apply {
                text = "Discard"
                isAllCaps = false
                setOnClickListener {
                    runCatching { workspaceChangeSet.discard(change.path) }
                        .onSuccess { reviewWorkspaceChanges(); toast("Discarded " + change.path) }
                        .onFailure { toast("Unable to discard: " + it.message) }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(actions)
            val card = MaterialCardView(this).apply {
                radius = dp(12).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(getColor(R.color.surface_card))
                addView(row)
            }
            body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        button("Apply all ${changes.size} changes") {
            oreshnikAlertDialogBuilder(this)
                .setTitle("Apply staged changes?")
                .setMessage("All ${changes.size} files will be updated as one reviewed change set. Every original file is checked before applying; if an operation fails, completed file operations are rolled back.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Apply all") { _, _ ->
                    lifecycleScope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) {
                                workspaceFolderAccess.syncFromSelected()
                                val staged = workspaceChangeSet.list()
                                val applied = workspaceChangeSet.apply()
                                staged.filter { it.action == "delete" }.forEach { workspaceFolderAccess.deleteSelectedPath(it.path) }
                                workspaceFolderAccess.syncToSelected()
                                applied
                            }
                        }
                        result.onSuccess { toast(it); workspaceFiles() }
                            .onFailure { toast("Changes were not applied: " + it.message); reviewWorkspaceChanges() }
                    }
                }.show()
        }
        button("Discard entire change set") {
            oreshnikAlertDialogBuilder(this).setTitle("Discard all staged changes?")
                .setMessage("No project files will be modified.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Discard") { _, _ ->
                    runCatching { workspaceChangeSet.discard() }
                        .onSuccess { reviewWorkspaceChanges(); toast("Staged changes discarded") }
                        .onFailure { toast("Unable to discard: " + it.message) }
                }.show()
        }
        card("Safety checks", "Maximum 30 files and 5 MB staged content. Apply validates SHA-256 snapshots for every file before making changes.", "Review before apply")
    }

internal fun MainActivity.previewStagedChange(path: String) {
        val pair = runCatching { workspaceChangeSet.preview(path) }.getOrElse {
            toast("Unable to preview $path: ${it.message}")
            return
        }
        val preview = TextView(this).apply {
            text = buildString {
                append("--- a/").append(path).append('\n')
                append("+++ b/").append(path).append('\n')
                val before = pair.first.lines()
                val after = pair.second.lines()
                if (before.size + after.size > 2400) append("Preview exceeds the inline limit.")
                else {
                    before.forEach { append("- ").append(it).append('\n') }
                    after.forEach { append("+ ").append(it).append('\n') }
                }
            }
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(getColor(R.color.modal_primary_text))
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        oreshnikAlertDialogBuilder(this).setTitle(path)
            .setMessage("Staged content preview · not yet applied")
            .setView(ScrollView(this).apply { addView(preview) })
            .setPositiveButton("Close", null).show()
    }

internal fun MainActivity.searchWorkspace(rawQuery: String) {
        val activity = this
        val query = rawQuery.trim()
        if (query.isBlank()) { toast("Enter a word or phrase to search"); return }
        resetBody(R.id.nav_code)
        heading("Workspace search", "Matches for “$query” across project files.")
        button("Back to project workspace") { workspaceFiles() }
        val root = workspaceRoot()
        val matches = mutableListOf<Triple<String, Int, String>>()
        var scanned = 0
        var skippedLarge = 0
        val queue = ArrayDeque<File>()
        queue.add(root)
        while (queue.isNotEmpty() && scanned < 500 && matches.size < 200) {
            val directory = queue.removeFirst()
            directory.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { file ->
                if (file.isDirectory) {
                    if (!file.name.startsWith(".") && scanned < 500) queue.add(file)
                } else if (scanned < 500) {
                    scanned++
                    if (file.length() <= 1_048_576) {
                        val relative = file.canonicalPath.removePrefix(root.canonicalPath).trimStart(File.separatorChar)
                        runCatching {
                            val content = file.readText(Charsets.UTF_8)
                            if (content.indexOf('\u0000') < 0) content.lineSequence().forEachIndexed { index, line ->
                                if (line.contains(query, ignoreCase = true) && matches.size < 200)
                                    matches.add(Triple(relative, index + 1, line.trim().take(220)))
                            }
                        }
                    } else skippedLarge++
                }
            }
        }
        if (matches.isEmpty()) card("No matches", "No text matches were found in $scanned files.", "Search complete")
        matches.forEach { (path, line, snippet) ->
            val item = MaterialCardView(this).apply {
                radius = dp(12).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(getColor(R.color.surface_card))
                setContentPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { openWorkspaceEditor(path) }
                val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                column.addView(TextView(activity).apply {
                    text = "$path : $line"
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(getColor(R.color.purple_500))
                })
                column.addView(TextView(activity).apply {
                    text = snippet
                    textSize = 12f
                    setTextColor(getColor(R.color.text_primary))
                    setPadding(0, dp(5), 0, 0)
                })
                addView(column)
            }
            body.addView(item, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        card("Search limits", "Scanned $scanned files · ${matches.size} matches" +
            (if (skippedLarge > 0) " · skipped $skippedLarge files over 1 MB" else "") +
            (if (scanned >= 500) " · scan stopped at 500 files" else ""), "Case-insensitive")
    }

internal fun MainActivity.showWorkspaceDiff(path: String, before: String, after: String, apply: () -> Unit) {
        val oldLines = before.split("\n")
        val newLines = after.split("\n")
        val output = StringBuilder()
        output.append("--- a/").append(path).append('\n')
        output.append("+++ b/").append(path).append('\n')
        if (oldLines.size > 1200 || newLines.size > 1200) {
            output.append("@@ -1,").append(oldLines.size).append(" +1,").append(newLines.size).append(" @@\n")
            output.append("Diff exceeds the 1,200-line preview limit. Review the full file in the editor before applying.")
        } else {
            val lcs = Array(oldLines.size + 1) { IntArray(newLines.size + 1) }
            for (i in oldLines.indices.reversed()) for (j in newLines.indices.reversed()) {
                lcs[i][j] = if (oldLines[i] == newLines[j]) 1 + lcs[i + 1][j + 1]
                    else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
            val operations = mutableListOf<Pair<Char, String>>()
            var i = 0
            var j = 0
            while (i < oldLines.size || j < newLines.size) {
                when {
                    i < oldLines.size && j < newLines.size && oldLines[i] == newLines[j] -> {
                        operations.add(' ' to oldLines[i]); i++; j++
                    }
                    j < newLines.size && (i == oldLines.size || lcs[i][j + 1] >= lcs[i + 1][j]) -> {
                        operations.add('+' to newLines[j]); j++
                    }
                    i < oldLines.size -> { operations.add('-' to oldLines[i]); i++ }
                }
            }
            val changed = operations.indices.filter { operations[it].first != ' ' }
            val included = sortedSetOf<Int>()
            changed.forEach { index -> (maxOf(0, index - 3)..minOf(operations.lastIndex, index + 3)).forEach(included::add) }
            if (changed.isEmpty()) output.append("@@ no changes @@\n")
            else {
                var previous = -2
                included.take(500).forEach { index ->
                    if (index > previous + 1) output.append("...\n")
                    val (kind, line) = operations[index]
                    output.append(kind).append(line).append('\n')
                    previous = index
                }
                if (included.size > 500) output.append("... preview truncated ...\n")
            }
        }
        val preview = TextView(this).apply {
            text = output.toString()
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(getColor(R.color.modal_primary_text))
            setTextIsSelectable(true)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        oreshnikAlertDialogBuilder(this).setTitle("Review file changes")
            .setMessage("Unified diff preview · changes are not saved until you apply them.")
            .setView(ScrollView(this).apply { addView(preview) })
            .setNegativeButton("Keep editing", null)
            .setPositiveButton("Apply changes") { _, _ -> apply() }
            .show()
    }
