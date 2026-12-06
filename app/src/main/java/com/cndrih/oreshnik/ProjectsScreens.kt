package com.cndrih.oreshnik

import com.cndrih.oreshnik.ui.oreshnikBottomSheetDialog

import com.cndrih.oreshnik.ui.oreshnikAlertDialogBuilder

import android.app.Activity

import android.os.Bundle
import android.graphics.Typeface
import android.widget.ImageView
import android.widget.FrameLayout
import androidx.core.widget.doAfterTextChanged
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

internal fun MainActivity.projects() {
    AppFileLogger.functionEvent("Screen", "projects", "ENTER")
        val activity = this
        resetBody(R.id.nav_projects)
        currentProjectId = null
        setTopBar("", null, null)
        setLogicalScreenTitle("Projects")
        topBar.menu.findItem(R.id.action_project_more)?.isVisible = true
        topMoreItems = listOf(
            (if (showArchivedProjects) "Show active projects" else "Show archived projects") to { showArchivedProjects = !showArchivedProjects; projects() }
        )
        body.addView(TextView(this).apply {
            text = if (showArchivedProjects) "Archived projects" else "Projects"
            typeface = Typeface.SERIF; textSize = 34f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(8), 0, dp(4))
        })
        body.addView(TextView(this).apply {
            text = "Keep chats, files and instructions together."
            textSize = 15f; setTextColor(getColor(R.color.text_secondary)); setPadding(0, 0, 0, dp(14))
        })
        // Use one shared 56dp input frame for both the text and the trailing search glyph.
        // TextInputLayout's custom end-icon slot and the EditText's own font padding use
        // different vertical insets on some Android versions, making the hint look lower
        // than the icon. A single FrameLayout gives both controls the same center line.
        val search = EditText(this).apply {
            hint = "Search projects"
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_secondary))
            setSingleLine(true)
            includeFontPadding = false
            gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
            minHeight = dp(56)
            background = null
            // Reserve the trailing icon's full touch-sized slot so typed text cannot overlap it.
            setPaddingRelative(dp(18), 0, dp(56), 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val searchContainer = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.button_surface))
                cornerRadius = dp(28).toFloat()
            }
            clipToOutline = true
            addView(search, FrameLayout.LayoutParams(-1, -1))
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_search)
                setColorFilter(getColor(R.color.text_secondary))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(48), dp(56),
                android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL))
        }
        body.addView(searchContainer, LinearLayout.LayoutParams(-1, dp(56)).apply {
            bottomMargin = dp(12)
        })
        val listColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listColumn, LinearLayout.LayoutParams(-1, 0, 1f))
        fun render(query: String) {
            listColumn.removeAllViews()
            val items = projectStore.list().filter { it.archived == showArchivedProjects }
                .filter { query.isBlank() || it.name.contains(query, true) || it.description.contains(query, true) }
                .sortedWith(compareByDescending<Project> { it.pinned }.thenByDescending { it.updatedAt })
            if (items.isEmpty()) {
                listColumn.addView(emptyState(R.drawable.ic_projects,
                    if (query.isNotBlank()) "No projects match “$query”." else if (showArchivedProjects) "No archived projects." else "No projects yet",
                    if (query.isBlank() && !showArchivedProjects) "Create a project to keep chats, files and custom instructions in one place." else null))
                return
            }
            items.forEach { p ->
                val card = softCard({ projectDetail(p.id) }) {
                    val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                    top.addView(cardTitle(p.name).apply { textSize = 18f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
                    if (p.pinned) top.addView(ImageView(activity).apply { setImageResource(R.drawable.ic_pin) }, LinearLayout.LayoutParams(dp(20), dp(20)))
                    (this as LinearLayout).addView(top)
                    if (p.description.isNotBlank()) addView(TextView(activity).apply {
                        text = p.description; textSize = 14f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(4), 0, 0)
                    })
                    addView(TextView(activity).apply {
                        text = "Updated ${relTime(p.updatedAt)}"; textSize = 13f
                        setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(8), 0, 0)
                    })
                }
                listColumn.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            }
            listColumn.addView(View(this), LinearLayout.LayoutParams(-1, dp(84)))
        }
        render("")
        search.doAfterTextChanged { render(it?.toString().orEmpty().trim()) }
        if (!showArchivedProjects) showFab(
            blackPill("New project", R.drawable.ic_plus, compact = true) { showProjectForm(null) },
            heightDp = 52
        )
    }

    /** Bottom sheet used for "Create a project" and "Edit details". */

internal fun MainActivity.showProjectForm(existing: Project?, onCreated: ((Project) -> Unit)? = null) {
        val dialog = oreshnikBottomSheetDialog(this)
        // Claude's project composer is a near-full-screen modal sheet, not a centered dialog.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(resources.getDimensionPixelSize(R.dimen.modal_sheet_horizontal_padding), 0, resources.getDimensionPixelSize(R.dimen.modal_sheet_horizontal_padding), resources.getDimensionPixelSize(R.dimen.modal_sheet_bottom_padding))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.modal_sheet_background))
                val topRadius = resources.getDimension(R.dimen.modal_sheet_corner_radius)
                cornerRadii = floatArrayOf(
                    topRadius, topRadius, topRadius, topRadius,
                    0f, 0f, 0f, 0f
                )
            }
            clipToOutline = true
            layoutParams = android.view.ViewGroup.LayoutParams(-1, -1)
        }

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val systemBottom = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()).bottom
            val imeBottom = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(resources.getDimensionPixelSize(R.dimen.modal_sheet_horizontal_padding), 0, resources.getDimensionPixelSize(R.dimen.modal_sheet_horizontal_padding), maxOf(resources.getDimensionPixelSize(R.dimen.modal_sheet_bottom_padding), maxOf(systemBottom, imeBottom) + dp(12)))
            windowInsets
        }

        // Small centered grabber at the top edge.
        val handleRow = FrameLayout(this)
        handleRow.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.modal_handle))
                cornerRadius = dp(3).toFloat()
            }
        }, FrameLayout.LayoutParams(resources.getDimensionPixelSize(R.dimen.modal_handle_width), resources.getDimensionPixelSize(R.dimen.modal_handle_height), android.view.Gravity.CENTER))
        root.addView(handleRow, LinearLayout.LayoutParams(-1, dp(12)))

        // Header: close control at the left and a genuinely centered title.
        val titleRow = FrameLayout(this)
        val close = iconButton(R.drawable.ic_close, "Close") { dialog.dismiss() }.apply {
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.modal_icon_tint))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        titleRow.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL).apply {
            marginStart = -dp(8)
        })
        titleRow.addView(TextView(this).apply {
            text = if (existing == null) "Create a project" else "Edit details"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(getColor(R.color.modal_primary_text))
            gravity = android.view.Gravity.CENTER
            maxLines = 1
        }, FrameLayout.LayoutParams(-1, dp(56), android.view.Gravity.CENTER))
        root.addView(titleRow, LinearLayout.LayoutParams(-1, dp(56)))

        fun label(text: String) = TextView(this).apply {
            this.text = text
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(getColor(R.color.modal_secondary_text))
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        val fieldStroke = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(getColor(R.color.accent_blue), getColor(R.color.composer_stroke))
        )

        fun field(hint: String, value: String, heightDp: Int, multiline: Boolean): TextInputEditText {
            val layout = TextInputLayout(this).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                setBoxCornerRadii(dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat())
                setBoxStrokeColorStateList(fieldStroke)
                boxStrokeWidth = dp(1)
                boxStrokeWidthFocused = dp(2)
                boxBackgroundColor = android.graphics.Color.TRANSPARENT
                this.hint = null
            }
            val edit = TextInputEditText(layout.context).apply {
                setText(value)
                this.hint = hint
                textSize = 17f
                setTextColor(getColor(R.color.modal_primary_text))
                setHintTextColor(getColor(R.color.modal_secondary_text))
                setPadding(dp(16), dp(12), dp(16), dp(12))
                if (multiline) {
                    minLines = 3
                    maxLines = 4
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                } else {
                    setSingleLine(true)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                }
            }
            layout.addView(edit, LinearLayout.LayoutParams(-1, -1))
            root.addView(layout, LinearLayout.LayoutParams(-1, dp(heightDp)))
            return edit
        }

        root.addView(label("What are you working on?"), LinearLayout.LayoutParams(-1, dp(24)).apply {
            topMargin = dp(8)
        })
        val name = field("Name your project", existing?.name.orEmpty(), 56, false)

        root.addView(label("What are you trying to achieve?"), LinearLayout.LayoutParams(-1, dp(24)).apply {
            topMargin = dp(8)
        })
        val description = field("Describe your project, goals, or subject", existing?.description.orEmpty(), 104, true)

        // Keep the primary action anchored to the bottom edge, as in Claude's sheet.
        root.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        val action = MaterialButton(this).apply {
            text = if (existing == null) "Create project" else "Save"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAllCaps = false
            cornerRadius = dp(24)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(40)
            minimumHeight = dp(40)
            elevation = 0f
            stateListAnimator = null
            backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.send_button))
            setTextColor(getColor(R.color.send_button_text))
            setOnClickListener {
                val n = name.text?.toString().orEmpty().trim()
                if (n.isBlank()) {
                    name.error = "Give your project a name"
                    name.requestFocus()
                    return@setOnClickListener
                }
                val d = description.text?.toString().orEmpty().trim()
                dialog.dismiss()
                if (existing == null) {
                    val created = projectStore.create(n, d)
                    if (onCreated != null) onCreated(created) else projectDetail(created.id)
                } else {
                    projectStore.update(existing.id) { it.copy(name = n.take(80), description = d.take(500)) }
                    projectDetail(existing.id)
                }
            }
        }
        root.addView(action, LinearLayout.LayoutParams(-1, dp(40)).apply {
            topMargin = dp(16)
        })

        dialog.setContentView(root)
        dialog.setOnShowListener {
            val sheet = dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            sheet?.layoutParams = sheet?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }

            // Offset the expanded sheet below the status-bar region and keep its full-width shape.
            dialog.behavior.isFitToContents = false
            dialog.behavior.expandedOffset = dp(24)
            dialog.behavior.skipCollapsed = true
            dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED

            dialog.window?.let { window ->
                applyModalScrim(window)
                applyModalNavigationBar(window)
                window.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                )
            }
        }
        dialog.show()
        androidx.core.view.ViewCompat.requestApplyInsets(root)
        // Focus gives the name field its blue active outline without automatically opening IME.
        name.requestFocus()
    }

    // -------------------------------------------------------------------------------- project detail

internal fun MainActivity.projectDetail(id: String) {
    AppFileLogger.functionEvent("Screen", "projectDetail", "ENTER", "projectId=$id")
        val activity = this
        val project = projectStore.get(id) ?: run { projects(); return }
        resetBody(R.id.nav_projects)
        currentProjectId = id
        setTopBar("", { projects() }, listOf(
            (if (project.pinned) "Unpin" else "Pin") to { projectStore.update(id) { it.copy(pinned = !it.pinned) }; projectDetail(id) },
            "Edit details" to { showProjectForm(project) },
            (if (project.archived) "Unarchive" else "Archive") to {
                projectStore.update(id) { it.copy(archived = !it.archived) }
                toast(if (project.archived) "Project restored" else "Project archived")
                projects()
            },
            "Delete" to {
                confirm("Permanently delete project '${project.name}'? Its chats stay in Sessions but are removed from the project.", "Delete") {
                    projectStore.delete(id); projects()
                }
            }
        ))
        setLogicalScreenTitle(project.name)
        body.addView(TextView(this).apply {
            text = project.name; typeface = Typeface.SERIF; textSize = 36f
            setTextColor(getColor(R.color.text_primary)); setPadding(0, dp(12), 0, dp(6))
        })
        if (project.description.isNotBlank()) body.addView(TextView(this).apply {
            text = project.description; textSize = 18f; setTextColor(getColor(R.color.text_primary)); setPadding(0, 0, 0, dp(12))
        })
        body.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            background = roundedBg(getColor(R.color.chip_background), 24)
            setPadding(dp(12), dp(8), dp(16), dp(8))
            addView(ImageView(activity).apply { setImageResource(R.drawable.ic_lock); imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary)) }, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(TextView(activity).apply { text = "Private"; textSize = 15f; setTextColor(getColor(R.color.text_secondary)); setPadding(dp(8), 0, 0, 0) })
        }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(16) })

        val pair = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val fileLabel = when (project.files.size) { 0 -> null; 1 -> "1 file"; else -> "${project.files.size} files" }
        pair.addView(softCard({ projectContext(id) }) {
            addView(cardTitle("Context"))
            addView(View(activity), LinearLayout.LayoutParams(-1, dp(28)))
            addView(TextView(activity).apply {
                text = fileLabel ?: "Add content"; textSize = 16f
                setTextColor(getColor(if (fileLabel == null) R.color.accent_blue else R.color.text_primary))
            })
        }, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(8) })
        pair.addView(softCard({ editInstructions(id) }) {
            addView(cardTitle("Custom instructions"))
            addView(TextView(activity).apply {
                if (project.instructions.isBlank()) { text = "Add instructions"; setTextColor(getColor(R.color.accent_blue)); setPadding(0, dp(22), 0, 0) }
                else { text = project.instructions; setTextColor(getColor(R.color.text_secondary)); maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(10), 0, 0) }
                textSize = 16f
            })
        }, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(8) })
        body.addView(pair, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        fun navRow(label: String, sub: String?, onClick: () -> Unit) = softCard(onClick) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(cardTitle(label))
            if (!sub.isNullOrBlank()) texts.addView(TextView(activity).apply { text = sub; textSize = 13f; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(2), 0, 0) })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ImageView(activity).apply { setImageResource(R.drawable.ic_chevron_right) }, LinearLayout.LayoutParams(dp(24), dp(24)))
            (this as LinearLayout).addView(row)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        body.addView(navRow("Memory", null) { projectMemory(id) }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })

        body.addView(TextView(this).apply {
            text = "Chats"; textSize = 20f; setTextColor(getColor(R.color.text_primary)); setPadding(0, dp(8), 0, dp(10))
        })
        val chats = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(chats, LinearLayout.LayoutParams(-1, -2))
        body.addView(View(this), LinearLayout.LayoutParams(-1, dp(88)))
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { sessionStore.listFromRoom() }
            if (currentProjectId != id || isFinishing) return@launch
            val ids = projectStore.sessionIds(id)
            val pinned = projectStore.pinnedChats()
            val mine = all.filter { it.id in ids && it.messages.isNotEmpty() }
                .sortedWith(compareByDescending<ConversationSession> { it.id in pinned }.thenByDescending { it.updatedAt })
            chats.removeAllViews()
            if (mine.isEmpty()) {
                chats.addView(TextView(activity).apply { text = "No chats yet"; textSize = 15f; setTextColor(getColor(R.color.text_secondary)); setPadding(dp(8), dp(8), dp(8), dp(12)) })
            }
            mine.forEach { s ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(10), 0, dp(10)); isClickable = true; isFocusable = true
                    setOnClickListener { openSession(s.id) }; ripple(this)
                }
                row.addView(ImageView(activity).apply { setImageResource(R.drawable.ic_chat) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(14) })
                val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(TextView(activity).apply { text = s.title; textSize = 18f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(getColor(R.color.text_primary)) })
                texts.addView(TextView(activity).apply {
                    text = (if (s.id in pinned) "Pinned · " else "") + relTime(s.updatedAt); textSize = 15f; setTextColor(getColor(R.color.text_secondary)) })
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(overflowButton(listOf(
                    (if (s.id in pinned) "Unpin" else "Pin") to { projectStore.togglePinnedChat(s.id); projectDetail(id) },
                    "Rename" to { renameProjectChat(s) { projectDetail(id) } },
                    "Remove from project" to { projectStore.link(s.id, null); projectDetail(id) },
                    "Delete" to { deleteProjectChat(s) { projectDetail(id) } }
                )))
                chats.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }
        showFab(blackPill("New chat", R.drawable.ic_plus) { startNewSession(id) })
    }

internal fun MainActivity.editInstructions(id: String) {
        val project = projectStore.get(id) ?: return
        val edit = EditText(this).apply {
            setText(project.instructions); setSelection(text.length)
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            hint = "Tone, format, rules or background for this project"
            setTextColor(getColor(R.color.modal_primary_text))
            setHintTextColor(getColor(R.color.modal_secondary_text))
            textSize = 16f
            includeFontPadding = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.modal_card_nested_background))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        showPillDialog(
            "Set custom instructions",
            "Instruct Oreshnik how to behave and respond within ${project.name}.",
            FrameLayout(this).apply {
                addView(edit, FrameLayout.LayoutParams(-1, dp(122)))
            },
            "Save"
        ) {
            projectStore.update(id) { it.copy(instructions = edit.text?.toString().orEmpty().trim()) }
            projectDetail(id)
        }
    }

    // ------------------------------------------------------------------------------- context (files)

internal fun MainActivity.projectContext(id: String) {
        val activity = this
        val project = projectStore.get(id) ?: run { projects(); return }
        // Context is part of Projects, so keep the Projects tab selected and visible.
        resetBody(R.id.nav_projects)
        currentProjectId = id
        setTopBar("Context", { projectDetail(id) }, null)

        if (project.files.isEmpty()) {
            body.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
                addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_context_add)
                    // Preserve the two-tone document-plus artwork (gray outline, light plus mark).
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(76), dp(76)))
                addView(TextView(activity).apply {
                    text = "Add relevant documents, text, code, or other files here so Oreshnik can use them as context for everything in ${project.name}."
                    textSize = 18f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(getColor(R.color.text_secondary))
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(18), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
            }
            body.addView(empty, LinearLayout.LayoutParams(-1, -2))
            body.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1.4f))
        } else {
            body.addView(TextView(this).apply {
                text = "Oreshnik reads these files as context in every chat in ${project.name}."
                textSize = 14f; setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(4), 0, dp(12))
            })
            project.files.sortedByDescending { it.addedAt }.forEach { f ->
                val card = softCard({ editProjectFile(id, f) }) {
                    val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                    row.addView(ImageView(activity).apply { setImageResource(R.drawable.ic_file_doc) }, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(14) })
                    val t = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    t.addView(cardTitle(f.name).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    t.addView(TextView(activity).apply { text = "${f.content.length} characters · added ${relTime(f.addedAt)}"; textSize = 13f; setTextColor(getColor(R.color.text_secondary)) })
                    row.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(overflowButton(listOf(
                        "Edit" to { editProjectFile(id, f) },
                        "Remove" to { confirm("Remove '${f.name}' from this project?", "Remove") { projectStore.removeFile(id, f.id); projectContext(id) } }
                    )))
                    (this as LinearLayout).addView(row)
                    setPadding(dp(16), dp(10), dp(6), dp(10))
                }
                body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            }
            body.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        }

        // Claude-style full-width black pill, pinned immediately above the Projects dock.
        val add = MaterialButton(this).apply {
            text = "Add content"
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAllCaps = false
            cornerRadius = dp(28)
            insetTop = 0
            insetBottom = 0
            icon = androidx.core.content.ContextCompat.getDrawable(activity, R.drawable.ic_doc_add)
            iconSize = dp(22)
            iconPadding = dp(8)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconTint = android.content.res.ColorStateList.valueOf(getColor(R.color.send_button_text))
            backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.send_button))
            setTextColor(getColor(R.color.send_button_text))
            minHeight = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { showAddContentSheet(id) }
        }
        body.addView(add, LinearLayout.LayoutParams(-1, dp(40)).apply {
            topMargin = dp(10)
            marginStart = dp(8)
            marginEnd = dp(8)
        })
    }

internal fun MainActivity.showAddContentSheet(id: String) {
        val dialog = oreshnikBottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.modal_sheet_background))
                val radius = resources.getDimension(R.dimen.modal_sheet_corner_radius)
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            }
            clipToOutline = true
            setPadding(resources.getDimensionPixelSize(R.dimen.modal_sheet_horizontal_padding), resources.getDimensionPixelSize(R.dimen.modal_sheet_top_padding), resources.getDimensionPixelSize(R.dimen.modal_sheet_horizontal_padding), resources.getDimensionPixelSize(R.dimen.modal_sheet_bottom_padding))
        }

        // Claude-style grabber, centered title, and subtitle, with the close control at left.
        val handleRow = FrameLayout(this)
        handleRow.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.modal_handle))
                cornerRadius = dp(3).toFloat()
            }
        }, FrameLayout.LayoutParams(resources.getDimensionPixelSize(R.dimen.modal_handle_width), resources.getDimensionPixelSize(R.dimen.modal_handle_height), android.view.Gravity.CENTER))
        root.addView(handleRow, LinearLayout.LayoutParams(-1, dp(12)))

        val header = FrameLayout(this)
        header.addView(iconButton(R.drawable.ic_close, "Close") { dialog.dismiss() }.apply {
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.modal_icon_tint))
        }, FrameLayout.LayoutParams(dp(48), dp(48), android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL).apply {
                marginStart = -dp(8)
            })
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
        }
        titleColumn.addView(TextView(this).apply {
            text = "Add Content to Project"
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(getColor(R.color.modal_primary_text))
            gravity = android.view.Gravity.CENTER
        })
        titleColumn.addView(TextView(this).apply {
            text = "Upload files or create new text content"
            textSize = 14f
            setTextColor(getColor(R.color.modal_secondary_text))
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleColumn, FrameLayout.LayoutParams(-1, dp(64), android.view.Gravity.CENTER))
        root.addView(header, LinearLayout.LayoutParams(-1, dp(72)))

        fun option(label: String, icon: Int, action: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = roundedBg(getColor(R.color.modal_card_background), 16)
                setPadding(dp(18), 0, dp(18), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { dialog.dismiss(); action() }
            }
            row.addView(ImageView(this).apply {
                setImageResource(icon)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setColorFilter(getColor(R.color.modal_icon_tint))
                setPadding(dp(7), dp(7), dp(7), dp(7))
                background = roundedBg(getColor(R.color.modal_icon_background), modalIconRadiusDp())
            }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(14) })
            row.addView(TextView(this).apply {
                text = label
                textSize = 16f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(getColor(R.color.modal_primary_text))
            })
            root.addView(row, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = resources.getDimensionPixelSize(R.dimen.modal_card_spacing) })
        }
        option("Upload from device", R.drawable.ic_file_upload) {
            pendingProjectFileTarget = id
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            startExternalActivityForResult(intent, requestAddProjectFile)
        }
        option("Create new document", R.drawable.ic_edit) { editProjectFile(id, null) }

        dialog.setContentView(root)
        dialog.behavior.isFitToContents = true
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.setOnShowListener {
            dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)?.apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                clipToOutline = true
            }
            dialog.window?.let { window ->
                applyModalScrim(window)
                applyModalNavigationBar(window)
            }
        }
        dialog.show()
    }

internal fun MainActivity.handleProjectFileResult(resultCode: Int, data: Intent?) {
        val id = pendingProjectFileTarget ?: return
        pendingProjectFileTarget = null
        if (resultCode != Activity.RESULT_OK || data == null) return
        val uris = buildList {
            data.clipData?.let { clip -> for (i in 0 until clip.itemCount) add(clip.getItemAt(i).uri) }
            data.data?.let { add(it) }
        }.distinct()
        lifecycleScope.launch {
            var added = 0
            val problems = mutableListOf<String>()
            for (uri in uris) {
                val name = withContext(Dispatchers.IO) {
                    runCatching { contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull()
                } ?: "file"
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("cannot be opened")
                        com.cndrih.oreshnik.projects.DocumentTextExtractor.extract(applicationContext, name, bytes)
                    }
                }
                result.onSuccess { projectStore.addFile(id, name, it); added++ }
                    .onFailure { problems.add("$name ${it.message}") }
            }
            if (added > 0) toast("Added $added file${if (added == 1) "" else "s"} to the project")
            if (problems.isNotEmpty()) toast("Unable to add: " + problems.joinToString("; "))
            if (currentProjectId == id) projectContext(id)
        }
    }

    /** Creates (file == null) or edits a text context document. */

internal fun MainActivity.editProjectFile(id: String, file: ProjectFile?) {
        val nameEdit = EditText(this).apply {
            setText(file?.name.orEmpty())
            hint = "Document name (e.g. notes.md)"
            setSingleLine(true)
            minHeight = dp(56)
            gravity = android.view.Gravity.CENTER_VERTICAL
            includeFontPadding = false
            setTextColor(getColor(R.color.text_primary))
        }
        val contentEdit = EditText(this).apply {
            setText(file?.content.orEmpty()); hint = "Text, code or notes Oreshnik should know"
            minLines = 8; maxLines = 14; gravity = android.view.Gravity.TOP or android.view.Gravity.START
            typeface = Typeface.MONOSPACE; textSize = 13f; setTextColor(getColor(R.color.text_primary))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        column.addView(nameEdit); column.addView(contentEdit)
        oreshnikAlertDialogBuilder(this).setTitle(if (file == null) "Create new document" else "Edit document").setView(ScrollView(this).apply { addView(column) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val name = nameEdit.text?.toString().orEmpty().trim().ifBlank { "Untitled.txt" }
                val content = contentEdit.text?.toString().orEmpty()
                runCatching {
                    if (file == null) projectStore.addFile(id, name, content) else projectStore.updateFile(id, file.id, name, content)
                }.onFailure { toast("Unable to save document: ${it.message}") }
                projectContext(id)
            }.show()
    }

    // ------------------------------------------------------------------------------------- memory

internal fun MainActivity.projectMemory(id: String) {
        val project = projectStore.get(id) ?: run { projects(); return }
        // Project memory is still within the Projects section; preserve its selected dock item.
        resetBody(R.id.nav_projects)
        currentProjectId = id
        // Claude's Memory page has only a back arrow and centered title (no overflow action menu).
        setTopBar("Memory", { projectDetail(id) }, null)

        if (project.memory.isBlank()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
                isClickable = true
                isFocusable = true
                setOnClickListener { editProjectMemory(id) }
                addView(ImageView(this@projectMemory).apply {
                    setImageResource(R.drawable.ic_project_brain)
                    imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(80), dp(80)))
                addView(TextView(this@projectMemory).apply {
                    text = "No memory yet"
                    textSize = 18f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(getColor(R.color.text_secondary))
                    setPadding(0, dp(18), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
                addView(TextView(this@projectMemory).apply {
                    text = "Project memory will show here after a few chats."
                    textSize = 16f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(getColor(R.color.text_secondary))
                    setPadding(0, dp(9), 0, 0)
                }, LinearLayout.LayoutParams(-1, -2))
            }
            body.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            body.addView(softCard({ editProjectMemory(id) }) {
                addView(TextView(this@projectMemory).apply {
                    text = project.memory
                    textSize = 16f
                    setTextColor(getColor(R.color.text_primary))
                    setLineSpacing(dp(3).toFloat(), 1f)
                })
            }, LinearLayout.LayoutParams(-1, -2))
            body.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        }

        // Two separate white cards match Claude's project-memory controls.
        val accountCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(getColor(R.color.composer_surface), 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.TOP
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = "Use account memory"
            textSize = 18f
            setTextColor(getColor(R.color.text_primary))
        })
        texts.addView(TextView(this).apply {
            text = "Allow Oreshnik to share memory between this project and your chats outside of projects."
            textSize = 16f
            setTextColor(getColor(R.color.text_secondary))
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(5), 0, 0)
        })
        switchRow.addView(texts, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        val switchColors = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.accent_blue), 0xFFB8B8B8.toInt())
        )
        val switchTrackColors = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(0xFFB9D0F5.toInt(), 0xFFE2E2E2.toInt())
        )
        switchRow.addView(SwitchMaterial(this).apply {
            isChecked = project.useAccountMemory
            thumbTintList = switchColors
            trackTintList = switchTrackColors
            setOnCheckedChangeListener { _, checked -> projectStore.update(id) { it.copy(useAccountMemory = checked) } }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(-2) })
        accountCard.addView(switchRow, LinearLayout.LayoutParams(-1, -2))
        body.addView(accountCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

        val viewAccount = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = roundedBg(getColor(R.color.composer_surface), 14)
            setPadding(dp(12), 0, dp(12), 0)
            minimumHeight = dp(56)
            isClickable = true
            isFocusable = true
            ripple(this)
            setOnClickListener { memories() }
        }
        viewAccount.addView(TextView(this).apply {
            text = "View account memory"
            textSize = 18f
            setTextColor(getColor(R.color.text_primary))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        viewAccount.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary))
        }, LinearLayout.LayoutParams(dp(22), dp(22)))
        body.addView(viewAccount, LinearLayout.LayoutParams(-1, -2))
    }

internal fun MainActivity.editProjectMemory(id: String) {
        val project = projectStore.get(id) ?: return
        val edit = EditText(this).apply {
            setText(project.memory); minLines = 6; maxLines = 12; gravity = android.view.Gravity.TOP or android.view.Gravity.START
            hint = "Facts, decisions and preferences for this project"; setTextColor(getColor(R.color.text_primary))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        oreshnikAlertDialogBuilder(this).setTitle("Project memory")
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(edit) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                projectStore.update(id) { it.copy(memory = edit.text?.toString().orEmpty().trim().take(20_000)) }
                projectMemory(id)
            }.show()
    }

    // --------------------------------------------------------------------------- automatic memory
    /** Every 3rd user message in a project chat, asks the model to fold durable facts into the project's memory. */

internal fun MainActivity.maybeUpdateProjectMemory(projectId: String, snapshot: List<ChatMessage>, force: Boolean) {
        val project = projectStore.get(projectId) ?: return
        if (!force && (!project.autoMemory || snapshot.count { it.role == "user" } % 3 != 0)) return
        val recent = snapshot.filter { it.content.isNotBlank() && !it.isTransientNotice }.takeLast(12)
        if (recent.isEmpty()) return
        lifecycleScope.launch {
            runCatching {
                val agent = agentProfileStore.active()
                val transcript = recent.joinToString("\n\n") { (if (it.role == "user") "User: " else "Assistant: ") + it.content.take(1500) }
                val request = JSONArray()
                    .put(JSONObject().put("role", "system").put("content",
                        "You maintain the long-term memory of a project called \"${project.name}\". Merge the existing memory with durable facts, decisions, " +
                        "constraints and user preferences from the recent conversation. Drop anything outdated or trivial. Output ONLY the updated memory " +
                        "as a concise bullet list (max 15 bullets, under 1500 characters). If nothing should change, output the existing memory unchanged."))
                    .put(JSONObject().put("role", "user").put("content",
                        "Existing memory:\n" + project.memory.ifBlank { "(empty)" } + "\n\nRecent conversation:\n" + transcript))
                val updated = api.completeWithTools(request, JSONArray(), agent.model.ifBlank { prefs.model }, agent.reasoningEffort).optString("content").trim()
                if (updated.isNotBlank() && !updated.startsWith("(empty)")) {
                    projectStore.update(projectId) { it.copy(memory = updated.take(6000), memoryUpdatedAt = System.currentTimeMillis()) }
                }
            }.onFailure {
                AppFileLogger.warn("Projects", "Automatic project memory update failed: ${it.message}")
                if (force) toast("Memory update failed: ${it.message}")
            }.onSuccess { if (force && currentProjectId == projectId) projectMemory(projectId) }
        }
    }

internal fun MainActivity.refreshMemoryNow(id: String) {
        lifecycleScope.launch {
            val ids = projectStore.sessionIds(id)
            val latest = withContext(Dispatchers.IO) { sessionStore.listFromRoom() }.filter { it.id in ids && it.messages.isNotEmpty() }.maxByOrNull { it.updatedAt }
            if (latest == null) { toast("No chats in this project yet"); return@launch }
            toast("Updating memory…")
            maybeUpdateProjectMemory(id, latest.messages, force = true)
        }
    }

    // ---------------------------------------------------------------------------- project chat helpers
    /** Toolbar + menu for a chat that belongs to a project: back arrow, "Project / Title" breadcrumb and the Claude-style overflow menu. */

internal fun MainActivity.applyProjectChatBar(projectId: String, chatTitle: String) {
        val project = projectStore.get(projectId) ?: return
        val crumb = android.text.SpannableString(project.name + "  /  " + chatTitle.ifBlank { "New chat" }).apply {
            setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.text_secondary)), 0, project.name.length + 5, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        setTopBar("", { projectDetail(projectId) }, projectChatMenu(projectId), newChat = true, leftTitle = true)
        topMoreTitle = chatTitle.ifBlank { "New chat" }
        topBar.title = crumb
        topBar.menu.findItem(R.id.action_ghost)?.isVisible = false
    }

internal fun MainActivity.projectChatMenu(projectId: String): List<Pair<String, () -> Unit>> {
        val sessionId = sessionStore.activeId()
        val pinned = sessionId != null && sessionId in projectStore.pinnedChats()
        return listOf(
            (if (pinned) "Unpin" else "Pin") to { sessionId?.let { projectStore.togglePinnedChat(it); chat() } ; Unit },
            "Share" to { shareConversation() },
            "Rename" to { lifecycleScope.launch { sessionId?.let { sessionStore.findFromRoom(it) }?.let { s -> renameProjectChat(s) { chat() } } } ; Unit },
            "Conversation outline" to { showConversationOutline() },
            "Change project" to { chooseProjectForChat() },
            "Remove from project" to {
                sessionId?.let { projectStore.link(it, null) }
                chatProjectId = null
                chat()
            },
            "Add to home" to { addChatToHome() },
            "Delete" to {
                lifecycleScope.launch {
                    val s = sessionId?.let { sessionStore.findFromRoom(it) }
                    if (s != null) deleteProjectChat(s) { projectDetail(projectId) }
                }
                Unit
            }
        )
    }

internal fun MainActivity.renameProjectChat(session: ConversationSession, after: () -> Unit) {
        val title = dialogField("Conversation title", session.title)
        oreshnikAlertDialogBuilder(this).setTitle("Rename chat")
            .setView(dialogFieldContainer(title))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                lifecycleScope.launch {
                    runCatching { sessionStore.renameInRoom(session.id, title.text?.toString().orEmpty()) }.onFailure { toast(it.message ?: "Invalid title") }
                    after()
                }
            }.show()
    }

internal fun MainActivity.deleteProjectChat(session: ConversationSession, after: () -> Unit) {
        confirm("Permanently delete '${session.title}'?", "Delete") {
            lifecycleScope.launch {
                val wasActive = session.id == sessionStore.activeId()
                val replacement = sessionStore.deleteInRoom(session.id, agentProfileStore.active().id)
                purgeMessageExtras(session.id, session.messages)
                projectStore.link(session.id, null)
                if (wasActive) {
                    messages.clear()
                    messages.addAll(replacement?.messages.orEmpty())
                    replacement?.agentId?.let { aid -> if (agentProfileStore.get(aid) != null) agentProfileStore.setActive(aid) }
                    chatProjectId = projectStore.projectOf(replacement?.id)
                }
                after()
            }
        }
    }

internal fun MainActivity.chooseProjectForChat() {
        val all = projectStore.list().filter { !it.archived }
        val current = projectStore.get(chatProjectId)
        val choices = buildList {
            add("＋ Create a new project…")
            all.forEach { add(it.name) }
            if (current != null) add("Remove this chat from " + current.name)
        }
        oreshnikAlertDialogBuilder(this)
            .setTitle("Add this chat to a project")
            .setItems(choices.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showProjectForm(null) { created ->
                        sessionStore.activeId()?.let { projectStore.link(it, created.id) }
                        chatProjectId = created.id
                        chat()
                    }
                    which in 1..all.size -> {
                        val project = all[which - 1]
                        sessionStore.activeId()?.let { projectStore.link(it, project.id) }
                        chatProjectId = project.id
                        chat()
                    }
                    current != null && which == choices.lastIndex -> {
                        sessionStore.activeId()?.let { projectStore.link(it, null) }
                        chatProjectId = null
                        chat()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
