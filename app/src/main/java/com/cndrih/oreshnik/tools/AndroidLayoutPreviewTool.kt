package com.cndrih.oreshnik.tools

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.util.Xml
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import com.cndrih.oreshnik.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.util.ArrayDeque
import java.util.UUID

/**
 * Builds a best-effort preview from the selected Android project's actual layout XML.
 * Project code is never compiled or executed by this read-only tool.
 */
class AndroidLayoutPreviewTool(
    context: Context,
    private val workspaceAccess: WorkspaceFolderAccess
) : AgentTool {
    private val app = context.applicationContext
    private val previewDirectory = File(app.filesDir, PREVIEW_DIR).apply { mkdirs() }

    override val descriptor = ToolDescriptor(
        id = "android_layout_preview",
        name = "Android Activity layout preview",
        description = "Render an Android Activity's real XML layout inside the assistant reply. Arguments: activity (Activity class or file name, for example AboutAct), layout (layout resource name or relative XML path; use this instead of activity when known), project (optional path relative to the selected workspace root). The tool reads AndroidManifest.xml and Kotlin/Java setContentView references, renders common Android widgets and simple ConstraintLayout anchors into a phone preview image, and returns a marker that must be copied unchanged into the final answer. Read-only: it never changes project files and does not execute project code. Custom views, themes, drawable assets and advanced constraints are best-effort.",
        permissionLabel = "Read Android project XML and render an Activity layout preview"
    )

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        try {
            workspaceAccess.syncFromSelected()
            val workspaceRoot = workspaceAccess.root.canonicalFile
            val projectArg = request.arguments["project"].orEmpty().trim()
            val project = if (projectArg.isBlank() || projectArg == ".") workspaceRoot else File(workspaceRoot, projectArg).canonicalFile
            require(project.path == workspaceRoot.path || project.path.startsWith(workspaceRoot.path + File.separator)) {
                "Project path escapes the selected workspace."
            }
            require(project.isDirectory) { "The Android project folder does not exist: " + projectArg }

            val requestedActivity = request.arguments["activity"].orEmpty().trim()
            val requestedLayout = request.arguments["layout"].orEmpty().trim()
            require(requestedActivity.isNotBlank() || requestedLayout.isNotBlank()) {
                "Provide an Activity class in 'activity' (for example AboutAct), or a layout resource/path in 'layout'."
            }

            val manifests = findFiles(project, 12) {
                it.name == "AndroidManifest.xml" && it.path.replace('\\', '/').contains("/src/main/")
            }
            val declaredActivities = manifests.firstOrNull()?.let(::readManifestActivities).orEmpty()
            val activityName = requestedActivity.ifBlank { declaredActivities.firstOrNull().orEmpty() }
            val sourceFiles = findFiles(project, 2500) {
                (it.extension.equals("kt", true) || it.extension.equals("java", true)) &&
                    (it.path.replace('\\', '/').contains("/src/main/java/") ||
                     it.path.replace('\\', '/').contains("/src/main/kotlin/")) &&
                    it.length() in 1..700_000
            }
            val source = if (activityName.isBlank()) "" else findActivitySource(sourceFiles, activityName)
                ?.let { runCatching { it.readText().take(700_000) }.getOrNull() }.orEmpty()
            val layoutName = if (requestedLayout.isBlank()) inferLayoutName(source) else requestedLayout
            require(layoutName.isNotBlank()) {
                "Could not determine the XML layout for " + activityName.ifBlank { "the requested Activity" } +
                    ". Pass the layout resource name explicitly, or ensure its source calls setContentView(R.layout.your_layout). Compose-only Activities do not have XML layouts to preview."
            }

            val layoutFiles = findFiles(project, 3000) {
                it.extension.equals("xml", true) && it.parentFile?.name?.startsWith("layout") == true
            }
            val layoutFile = findLayoutFile(project, layoutFiles, layoutName)
            require(layoutFile != null && layoutFile.isFile) {
                "Layout '" + layoutName + "' was not found under an Android res/layout* directory."
            }
            require(layoutFile.length() in 1..1_500_000) { "Layout XML is empty or exceeds the 1.5 MB preview limit." }

            val rootNode = unwrapDataBindingRoot(parseLayout(layoutFile.readText()))
            val strings = readValueResources(project, "string")
            val colors = readValueResources(project, "color")
            val dimensions = readValueResources(project, "dimen")
            val notes = linkedSetOf<String>()
            collectPreviewNotes(rootNode, notes)
            val bitmap = withContext(Dispatchers.Main) { renderPreview(rootNode, strings, colors, dimensions, notes) }

            val id = UUID.randomUUID().toString()
            FileOutputStream(File(previewDirectory, "$id.png")).use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) { "Preview image could not be encoded." }
            }
            bitmap.recycle()
            pruneOldPreviews()

            val marker = "[[ORESHNIK_ANDROID_LAYOUT_PREVIEW:$id]]"
            val relativeLayout = layoutFile.relativeTo(project).invariantSeparatorsPath
            val output = buildString {
                appendLine("Android Activity layout preview generated from the selected project's actual XML.")
                append("Activity: ").appendLine(activityName.ifBlank { "(layout-only preview)" })
                append("Layout: ").appendLine(relativeLayout)
                appendLine(if (notes.isEmpty()) "Rendering note: standard widgets and parsed layout attributes were rendered from XML."
                    else "Rendering limitations: " + notes.joinToString("; "))
                appendLine("Copy this exact marker unchanged into your final response on its own line so Oreshnik can display the preview inside the existing assistant message card:")
                append(marker)
            }
            ToolResult(true, output)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ToolResult(false, error.message ?: "Unable to render Android layout preview.", "android_layout_preview_failed")
        }
    }

    private fun readManifestActivities(file: File): List<String> = runCatching {
        val parser = Xml.newPullParser()
        file.inputStream().buffered().use { parser.setInput(it, "UTF-8") }
        val result = mutableListOf<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && (parser.name == "activity" || parser.name == "activity-alias")) {
                parser.getAttributeValue(ANDROID_NS, "name")?.takeIf { it.isNotBlank() }?.let(result::add)
            }
        }
        result
    }.getOrDefault(emptyList())

    private fun findActivitySource(files: List<File>, activity: String): File? {
        val simple = activity.substringAfterLast('.').removeSuffix(".kt").removeSuffix(".java")
        return files.firstOrNull { it.nameWithoutExtension.equals(simple, true) } ?: files.firstOrNull { file ->
            runCatching { Regex("\\b(?:class|object)\\s+" + Regex.escape(simple) + "\\b").containsMatchIn(file.readText()) }
                .getOrDefault(false)
        }
    }

    private fun inferLayoutName(source: String): String {
        val direct = Regex("""setContentView\s*\(\s*(?:[A-Za-z0-9_.]+\.)?R\.layout\.([A-Za-z0-9_]+)\s*\)""")
            .find(source)?.groupValues?.getOrNull(1)
        if (!direct.isNullOrBlank()) return direct
        val binding = Regex("""([A-Z][A-Za-z0-9]*)Binding\s*\.\s*(?:inflate|bind)\s*\(""")
            .find(source)?.groupValues?.getOrNull(1)
        if (!binding.isNullOrBlank()) {
            val snake = binding.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
            return snake
        }
        return ""
    }

    private fun findLayoutFile(project: File, files: List<File>, requested: String): File? {
        val value = requested.removePrefix("@layout/").trim()
        val relative = File(project, value).canonicalFile
        if (relative.isFile && relative.path.startsWith(project.canonicalPath + File.separator) &&
            relative.extension.equals("xml", true)) return relative
        val base = value.substringAfterLast('/').removeSuffix(".xml")
        val matches = files.filter { it.nameWithoutExtension.equals(base, true) }
        return matches.firstOrNull { it.parentFile?.name == "layout" } ?: matches.firstOrNull()
    }

    private fun findFiles(root: File, limit: Int, predicate: (File) -> Boolean): List<File> {
        if (!root.isDirectory) return emptyList()
        val found = mutableListOf<File>()
        val skipped = setOf(".git", ".gradle", ".idea", "build", ".kotlin", "node_modules")
        root.walkTopDown().onEnter { dir -> dir == root || dir.name !in skipped }.forEach { file ->
            if (file.isFile && predicate(file)) {
                found += file
                if (found.size >= limit) return found
            }
        }
        return found
    }

    private fun parseLayout(xml: String): PreviewNode {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        val stack = ArrayDeque<PreviewNode>()
        var root: PreviewNode? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    val attrs = linkedMapOf<String, String>()
                    for (index in 0 until parser.attributeCount) attrs[parser.getAttributeName(index)] = parser.getAttributeValue(index)
                    val node = PreviewNode(parser.name.substringAfterLast('.'), attrs)
                    val parent = stack.peekLast()\n                    if (parent == null) root = node else parent.children += node
                    stack.addLast(node)
                }
                XmlPullParser.END_TAG -> if (!stack.isEmpty()) stack.removeLast()
            }
        }
        return root ?: error("The selected layout XML does not contain a view root.")
    }

    private fun unwrapDataBindingRoot(root: PreviewNode): PreviewNode =
        if (root.name.equals("layout", true)) root.children.firstOrNull { !it.name.equals("data", true) }
            ?: error("The data-binding layout has no view root.") else root

    private fun readValueResources(project: File, tag: String): Map<String, String> {
        val values = linkedMapOf<String, String>()
        findFiles(project, 800) { it.extension.equals("xml", true) && it.parentFile?.name?.startsWith("values") == true }
            .forEach { file ->
                runCatching {
                    val parser = Xml.newPullParser()
                    file.inputStream().buffered().use { parser.setInput(it, "UTF-8") }
                    while (parser.next() != XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType == XmlPullParser.START_TAG && parser.name == tag) {
                            val name = parser.getAttributeValue(null, "name")
                            if (!name.isNullOrBlank()) values[name] = runCatching { parser.nextText() }.getOrDefault("")
                        }
                    }
                }
            }
        return values
    }

    private fun collectPreviewNotes(node: PreviewNode, notes: MutableSet<String>) {
        if (node.attributes["style"]?.startsWith("@style/") == true ||
            node.attributes["background"]?.startsWith("@drawable/") == true ||
            node.attributes["src"]?.startsWith("@drawable/") == true) {
            notes += "style/theme/drawable resources are not fully resolved; appearance may be approximate"
        }
        val lower = node.name.lowercase()
        if (lower.contains("recyclerview") || lower.contains("listview") || lower.contains("webview") || lower.contains("mapview")) {
            notes += node.name + " data/content is represented by a placeholder"
        }
        if (lower.contains("surfaceview") || lower.contains("textureview") || lower.contains("videoview")) {
            notes += node.name + " live content is not executed"
        }
        if (lower == "include") notes += "included XML layouts are not expanded"
        node.children.forEach { collectPreviewNotes(it, notes) }
    }

    private fun renderPreview(
        node: PreviewNode,
        strings: Map<String, String>,
        colors: Map<String, String>,
        dimensions: Map<String, String>,
        notes: MutableSet<String>
    ): Bitmap {
        val density = app.resources.displayMetrics.density.coerceAtLeast(1f)
        fun dp(value: Int) = (value * density + .5f).toInt()
        val context = android.view.ContextThemeWrapper(app, R.style.Theme_AICN)
        val ids = linkedMapOf<String, Int>()
        fun collect(current: PreviewNode) {
            Regex("@(?:\\+)?id/([A-Za-z0-9_]+)").find(current.attributes["id"].orEmpty())
                ?.groupValues?.getOrNull(1)?.let { ids[it] = View.generateViewId() }
            current.children.forEach(::collect)
        }
        collect(node)
        val contentView = inflateNode(node, context, ids, strings, colors, dimensions, notes)
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        root.addView(TextView(context).apply {
            text = "9:41                                      ●  ●  ▰"
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            setTextColor(Color.rgb(35, 35, 35))
            setBackgroundColor(Color.rgb(246, 247, 249))
        }, LinearLayout.LayoutParams(-1, dp(30)))
        val content = FrameLayout(context).apply { setBackgroundColor(Color.WHITE) }
        content.addView(contentView, FrameLayout.LayoutParams(-1, -1))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(TextView(context).apply {
            text = "━━━━━━━━"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(75, 75, 75))
            setBackgroundColor(Color.rgb(246, 247, 249))
        }, LinearLayout.LayoutParams(-1, dp(24)))
        val width = dp(393).coerceAtMost(1120)
        val height = dp(852).coerceAtMost(2300)
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            root.draw(canvas)
        }
    }

    private fun inflateNode(
        node: PreviewNode,
        context: Context,
        ids: Map<String, Int>,
        strings: Map<String, String>,
        colors: Map<String, String>,
        dimensions: Map<String, String>,
        notes: MutableSet<String>
    ): View {
        val view = createView(node, context, notes)
        Regex("@(?:\\+)?id/([A-Za-z0-9_]+)").find(node.attributes["id"].orEmpty())
            ?.groupValues?.getOrNull(1)?.let { view.id = ids[it] ?: View.generateViewId() }
        applyAttributes(view, node.attributes, strings, colors, dimensions)
        val group = view as? ViewGroup
        if (group != null) {
            node.children.filterNot { it.name.equals("data", true) || it.name.equals("include", true) }.forEach { child ->
                group.addView(inflateNode(child, context, ids, strings, colors, dimensions, notes),
                    makeLayoutParams(group, child.attributes, ids, context, dimensions))
            }
        } else if (node.children.isNotEmpty()) notes += node.name + " child views could not be attached"
        return view
    }

    private fun createView(node: PreviewNode, context: Context, notes: MutableSet<String>): View {
        val name = node.name.substringAfterLast('.')
        val lower = name.lowercase()
        return when {
            lower == "linearlayout" -> LinearLayout(context).apply {
                orientation = if (node.attributes["orientation"]?.equals("horizontal", true) == true) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            lower == "framelayout" -> FrameLayout(context)
            lower == "relativelayout" -> RelativeLayout(context)
            lower == "scrollview" -> ScrollView(context)
            lower == "horizontalscrollview" -> HorizontalScrollView(context)
            lower == "constraintlayout" -> ConstraintPreviewLayout(context)
            lower == "textview" || lower.endsWith("textview") -> TextView(context)
            lower == "edittext" || lower.endsWith("edittext") || lower == "textinputedittext" -> TextInputEditText(context)
            lower == "button" || lower.endsWith("button") -> MaterialButton(context)
            lower == "textinputlayout" -> TextInputLayout(context)
            lower == "materialcardview" || lower == "cardview" -> MaterialCardView(context)
            lower == "toolbar" || lower == "materialtoolbar" -> Toolbar(context)
            lower == "imageview" || lower.endsWith("imageview") -> ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setBackgroundColor(Color.rgb(238, 240, 243))
                contentDescription = node.attributes["contentDescription"] ?: "Image placeholder"
            }
            lower == "progressbar" -> ProgressBar(context)
            lower == "checkbox" -> CheckBox(context)
            lower == "radiobutton" -> RadioButton(context)
            lower == "switch" || lower == "switchcompat" -> Switch(context)
            lower == "space" -> Space(context)
            lower == "view" -> View(context)
            lower == "recyclerview" || lower == "listview" || lower == "webview" || lower == "surfaceview" ||
                lower == "textureview" || lower == "videoview" -> TextView(context).apply {
                    text = node.attributes["text"] ?: (name + " · preview placeholder")
                    gravity = Gravity.CENTER
                    textSize = 12f
                    setTextColor(Color.DKGRAY)
                    setBackgroundColor(Color.rgb(238, 240, 243))
                    setPadding(12, 12, 12, 12)
                }
            else -> {
                notes += "custom view '" + name + "' is represented by a placeholder"
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.rgb(245, 246, 248))
                    addView(TextView(context).apply {
                        text = node.attributes["text"] ?: name
                        textSize = 12f
                        setTextColor(Color.DKGRAY)
                        setPadding(8, 6, 8, 6)
                    }, LinearLayout.LayoutParams(-1, -2))
                }
            }
        }
    }

    private fun applyAttributes(view: View, attrs: Map<String, String>, strings: Map<String, String>, colors: Map<String, String>, dimensions: Map<String, String>) {
        val density = view.resources.displayMetrics.density
        fun pixels(raw: String?): Int {
            if (raw.isNullOrBlank()) return 0
            val value = if (raw.startsWith("@dimen/")) dimensions[raw.removePrefix("@dimen/")] ?: raw else raw
            val number = Regex("-?[0-9]+(?:\\.[0-9]+)?").find(value)?.value?.toFloatOrNull() ?: return 0
            return when {
                value.endsWith("px", true) -> number.toInt()
                value.endsWith("sp", true) -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, number, view.resources.displayMetrics).toInt()
                else -> (number * density + .5f).toInt()
            }
        }
        val padding = pixels(attrs["padding"])
        view.setPadding(
            if (attrs.containsKey("paddingLeft")) pixels(attrs["paddingLeft"]) else padding,
            if (attrs.containsKey("paddingTop")) pixels(attrs["paddingTop"]) else padding,
            if (attrs.containsKey("paddingRight")) pixels(attrs["paddingRight"]) else padding,
            if (attrs.containsKey("paddingBottom")) pixels(attrs["paddingBottom"]) else padding
        )
        attrs["background"]?.let { resolveColor(it, colors)?.let(view::setBackgroundColor) }
        attrs["backgroundTint"]?.let { resolveColor(it, colors)?.let { color -> view.backgroundTintList = ColorStateList.valueOf(color) } }
        attrs["visibility"]?.let { view.visibility = when (it.lowercase()) {
            "gone" -> View.GONE; "invisible" -> View.INVISIBLE; else -> View.VISIBLE
        } }
        attrs["enabled"]?.let { view.isEnabled = it.toBooleanStrictOrNull() ?: true }
        attrs["alpha"]?.toFloatOrNull()?.let { view.alpha = it.coerceIn(0f, 1f) }
        attrs["minHeight"]?.let { view.minimumHeight = pixels(it) }
        attrs["minWidth"]?.let { view.minimumWidth = pixels(it) }
        if (view is LinearLayout) {
            attrs["orientation"]?.let { view.orientation = if (it.equals("horizontal", true)) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
            attrs["gravity"]?.let { view.gravity = parseGravity(it) }
        }
        if (view is TextView) {
            attrs["text"]?.let { view.text = resolveText(it, strings) }
            attrs["hint"]?.let { view.hint = resolveText(it, strings) }
            attrs["textColor"]?.let { resolveColor(it, colors)?.let(view::setTextColor) }
            attrs["textSize"]?.let { view.setTextSize(TypedValue.COMPLEX_UNIT_SP, pixels(it).toFloat() / density) }
            attrs["gravity"]?.let { view.gravity = parseGravity(it) }
            attrs["maxLines"]?.toIntOrNull()?.let { view.maxLines = it.coerceIn(1, 100) }
            attrs["singleLine"]?.let { view.isSingleLine = it.toBooleanStrictOrNull() ?: false }
            attrs["textStyle"]?.let { style ->
                val flags = when (style) {
                    "bold" -> Typeface.BOLD; "italic" -> Typeface.ITALIC
                    "bold|italic", "italic|bold" -> Typeface.BOLD_ITALIC
                    else -> Typeface.NORMAL
                }
                view.setTypeface(view.typeface, flags)
            }
            attrs["ellipsize"]?.let { view.ellipsize = when (it) {
                "start" -> android.text.TextUtils.TruncateAt.START
                "middle" -> android.text.TextUtils.TruncateAt.MIDDLE
                "marquee" -> android.text.TextUtils.TruncateAt.MARQUEE
                else -> android.text.TextUtils.TruncateAt.END
            } }
        }
        if (view is EditText) attrs["inputType"]?.let {
            val input = it.lowercase()
            view.inputType = when {
                input.contains("textpassword") -> android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                input.contains("number") -> android.text.InputType.TYPE_CLASS_NUMBER
                input.contains("phone") -> android.text.InputType.TYPE_CLASS_PHONE
                input.contains("email") -> android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                else -> android.text.InputType.TYPE_CLASS_TEXT
            }
        }
        if (view is ImageView) attrs["scaleType"]?.let {
            view.scaleType = runCatching { ImageView.ScaleType.valueOf(it.uppercase()) }.getOrDefault(ImageView.ScaleType.CENTER_INSIDE)
        }
        if (view is MaterialCardView) {
            attrs["cardCornerRadius"]?.let { view.radius = pixels(it).toFloat() }
            attrs["cardElevation"]?.let { view.cardElevation = pixels(it).toFloat() }
        }
    }

    private fun makeLayoutParams(parent: ViewGroup, attrs: Map<String, String>, ids: Map<String, Int>, context: Context, dimensions: Map<String, String>): ViewGroup.LayoutParams {
        val density = context.resources.displayMetrics.density
        val width = dimension(attrs["layout_width"], density, dimensions)
        val height = dimension(attrs["layout_height"], density, dimensions)
        fun px(key: String) = dimension(attrs[key], density, dimensions).takeIf { it >= 0 } ?: 0
        val margin = px("layout_margin")
        val ml = if (attrs.containsKey("layout_marginLeft")) px("layout_marginLeft") else margin
        val mr = if (attrs.containsKey("layout_marginRight")) px("layout_marginRight") else margin
        val mt = if (attrs.containsKey("layout_marginTop")) px("layout_marginTop") else margin
        val mb = if (attrs.containsKey("layout_marginBottom")) px("layout_marginBottom") else margin
        return when (parent) {
            is LinearLayout -> LinearLayout.LayoutParams(width, height, attrs["layout_weight"]?.toFloatOrNull() ?: 0f).apply {
                setMargins(ml, mt, mr, mb)
                attrs["layout_gravity"]?.let { gravity = parseGravity(it) }
            }
            is ConstraintPreviewLayout -> ConstraintPreviewLayout.Params(width, height, attrs, ids).apply { setMargins(ml, mt, mr, mb) }
            is RelativeLayout -> RelativeLayout.LayoutParams(width, height).apply {
                setMargins(ml, mt, mr, mb)
                fun anchor(key: String, rule: Int) {
                    val id = relationId(attrs[key], ids)
                    if (id >= 0) addRule(rule, id)
                }
                anchor("layout_below", RelativeLayout.BELOW)
                anchor("layout_above", RelativeLayout.ABOVE)
                anchor("layout_toStartOf", RelativeLayout.LEFT_OF)
                anchor("layout_toEndOf", RelativeLayout.RIGHT_OF)
                if (attrs["layout_alignParentTop"] == "true") addRule(RelativeLayout.ALIGN_PARENT_TOP)
                if (attrs["layout_alignParentBottom"] == "true") addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                if (attrs["layout_centerInParent"] == "true") addRule(RelativeLayout.CENTER_IN_PARENT)
                if (attrs["layout_centerHorizontal"] == "true") addRule(RelativeLayout.CENTER_HORIZONTAL)
                if (attrs["layout_centerVertical"] == "true") addRule(RelativeLayout.CENTER_VERTICAL)
            }
            is FrameLayout, is ScrollView, is HorizontalScrollView -> FrameLayout.LayoutParams(width, height).apply {
                setMargins(ml, mt, mr, mb)
                attrs["layout_gravity"]?.let { gravity = parseGravity(it) }
            }
            else -> ViewGroup.MarginLayoutParams(width, height).apply { setMargins(ml, mt, mr, mb) }
        }
    }

    private fun dimension(raw: String?, density: Float, dimensions: Map<String, String>): Int {
        if (raw.isNullOrBlank()) return ViewGroup.LayoutParams.WRAP_CONTENT
        val resolved = if (raw.startsWith("@dimen/")) dimensions[raw.removePrefix("@dimen/")] ?: raw else raw
        return when (resolved.lowercase()) {
            "match_parent", "fill_parent" -> ViewGroup.LayoutParams.MATCH_PARENT
            "wrap_content" -> ViewGroup.LayoutParams.WRAP_CONTENT
            else -> {
                val value = Regex("-?[0-9]+(?:\\.[0-9]+)?").find(resolved)?.value?.toFloatOrNull() ?: 0f
                when {
                    resolved.endsWith("px", true) -> value.toInt()
                    resolved.endsWith("sp", true) -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, android.content.res.Resources.getSystem().displayMetrics).toInt()
                    else -> (value * density + .5f).toInt()
                }
            }
        }
    }

    private fun relationId(raw: String?, ids: Map<String, Int>): Int {
        if (raw.isNullOrBlank()) return -1
        if (raw == "parent" || raw == "0") return 0
        return ids[raw.substringAfterLast('/').removePrefix("+")] ?: -1
    }

    private fun resolveText(raw: String, strings: Map<String, String>): String =
        if (raw.startsWith("@string/")) strings[raw.removePrefix("@string/")] ?: raw else raw

    private fun resolveColor(raw: String, colors: Map<String, String>): Int? {
        val value = when {
            raw.startsWith("@color/") -> colors[raw.removePrefix("@color/")] ?: return null
            raw == "@android:color/white" -> "#FFFFFF"
            raw == "@android:color/black" -> "#000000"
            raw == "@android:color/transparent" -> "#00000000"
            else -> raw
        }
        return runCatching { Color.parseColor(value) }.getOrNull()
    }

    private fun parseGravity(raw: String): Int {
        var result = 0
        raw.split('|').forEach { part ->
            result = result or when (part.trim()) {
                "center" -> Gravity.CENTER; "center_vertical" -> Gravity.CENTER_VERTICAL
                "center_horizontal" -> Gravity.CENTER_HORIZONTAL; "left" -> Gravity.LEFT
                "right" -> Gravity.RIGHT; "start" -> Gravity.START; "end" -> Gravity.END
                "top" -> Gravity.TOP; "bottom" -> Gravity.BOTTOM; else -> 0
            }
        }
        return if (result == 0) Gravity.NO_GRAVITY else result
    }

    private fun pruneOldPreviews() {
        val files = previewDirectory.listFiles().orEmpty().filter { it.extension == "png" }.sortedByDescending { it.lastModified() }
        files.drop(MAX_PREVIEWS).forEach { it.delete() }
        val cutoff = System.currentTimeMillis() - PREVIEW_MAX_AGE_MS
        files.filter { it.lastModified() < cutoff }.forEach { it.delete() }
    }

    private data class PreviewNode(val name: String, val attributes: Map<String, String>, val children: MutableList<PreviewNode> = mutableListOf())

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private const val PREVIEW_DIR = "android-layout-previews"
        private const val MAX_PREVIEWS = 40
        private const val PREVIEW_MAX_AGE_MS = 14L * 24L * 60L * 60L * 1000L

        fun previewFile(context: Context, id: String): File? {
            if (!Regex("[0-9a-fA-F-]{36}").matches(id)) return null
            return runCatching {
                val root = File(context.applicationContext.filesDir, PREVIEW_DIR).canonicalFile
                val file = File(root, "$id.png").canonicalFile
                if (file.path.startsWith(root.path + File.separator) && file.isFile) file else null
            }.getOrNull()
        }
    }
}

/** Constraint container for the common parent and sibling anchors used in straightforward layouts. */
private class ConstraintPreviewLayout(context: Context) : ViewGroup(context) {
    class Params(width: Int, height: Int, attrs: Map<String, String>, ids: Map<String, Int>) : ViewGroup.MarginLayoutParams(width, height) {
        val leftToLeft = rel(attrs["layout_constraintLeft_toLeftOf"] ?: attrs["layout_constraintStart_toStartOf"], ids)
        val leftToRight = rel(attrs["layout_constraintLeft_toRightOf"] ?: attrs["layout_constraintStart_toEndOf"], ids)
        val rightToLeft = rel(attrs["layout_constraintRight_toLeftOf"] ?: attrs["layout_constraintEnd_toStartOf"], ids)
        val rightToRight = rel(attrs["layout_constraintRight_toRightOf"] ?: attrs["layout_constraintEnd_toEndOf"], ids)
        val topToTop = rel(attrs["layout_constraintTop_toTopOf"], ids)
        val topToBottom = rel(attrs["layout_constraintTop_toBottomOf"], ids)
        val bottomToTop = rel(attrs["layout_constraintBottom_toTopOf"], ids)
        val bottomToBottom = rel(attrs["layout_constraintBottom_toBottomOf"], ids)
        val horizontalBias = attrs["layout_constraintHorizontal_bias"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: .5f
        val verticalBias = attrs["layout_constraintVertical_bias"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: .5f
        companion object {
            private fun rel(raw: String?, ids: Map<String, Int>): Int {
                if (raw.isNullOrBlank()) return -1
                if (raw == "parent" || raw == "0") return 0
                return ids[raw.substringAfterLast('/').removePrefix("+")] ?: -1
            }
        }
    }

    private val positions = mutableMapOf<Int, Rect>()

    override fun generateDefaultLayoutParams(): ViewGroup.LayoutParams =
        Params(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, emptyMap(), emptyMap())

    override fun generateLayoutParams(p: ViewGroup.LayoutParams): ViewGroup.LayoutParams =
        Params(p.width, p.height, emptyMap(), emptyMap()).also {
            if (p is ViewGroup.MarginLayoutParams) it.setMargins(p.leftMargin, p.topMargin, p.rightMargin, p.bottomMargin)
        }

    override fun checkLayoutParams(p: ViewGroup.LayoutParams): Boolean = p is Params

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentWidth = MeasureSpec.getSize(widthMeasureSpec)
        val parentHeight = MeasureSpec.getSize(heightMeasureSpec)
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val lp = child.layoutParams as Params
            val left = lp.leftToLeft >= 0 || lp.leftToRight >= 0
            val right = lp.rightToLeft >= 0 || lp.rightToRight >= 0
            val top = lp.topToTop >= 0 || lp.topToBottom >= 0
            val bottom = lp.bottomToTop >= 0 || lp.bottomToBottom >= 0
            val w = if (lp.width == 0 && left && right) MeasureSpec.makeMeasureSpec(
                (parentWidth - paddingLeft - paddingRight - lp.leftMargin - lp.rightMargin).coerceAtLeast(0), MeasureSpec.EXACTLY
            ) else getChildMeasureSpec(widthMeasureSpec, paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin, lp.width)
            val h = if (lp.height == 0 && top && bottom) MeasureSpec.makeMeasureSpec(
                (parentHeight - paddingTop - paddingBottom - lp.topMargin - lp.bottomMargin).coerceAtLeast(0), MeasureSpec.EXACTLY
            ) else getChildMeasureSpec(heightMeasureSpec, paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin, lp.height)
            child.measure(w, h)
        }
        setMeasuredDimension(resolveSize(parentWidth, widthMeasureSpec), resolveSize(parentHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        positions.clear()
        var flowY = paddingTop
        repeat(3) {
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                val lp = child.layoutParams as Params
                fun l(id: Int): Int? = if (id == 0) paddingLeft else positions[id]?.left
                fun r(id: Int): Int? = if (id == 0) width - paddingRight else positions[id]?.right
                fun t(id: Int): Int? = if (id == 0) paddingTop else positions[id]?.top
                fun b(id: Int): Int? = if (id == 0) height - paddingBottom else positions[id]?.bottom
                val leftAnchor = lp.leftToLeft.takeIf { it >= 0 }?.let(::l) ?: lp.leftToRight.takeIf { it >= 0 }?.let(::r)
                val rightAnchor = lp.rightToRight.takeIf { it >= 0 }?.let(::r) ?: lp.rightToLeft.takeIf { it >= 0 }?.let(::l)
                val topAnchor = lp.topToTop.takeIf { it >= 0 }?.let(::t) ?: lp.topToBottom.takeIf { it >= 0 }?.let(::b)
                val bottomAnchor = lp.bottomToBottom.takeIf { it >= 0 }?.let(::b) ?: lp.bottomToTop.takeIf { it >= 0 }?.let(::t)
                val childWidth = if (lp.width == 0 && leftAnchor != null && rightAnchor != null)
                    (rightAnchor - lp.rightMargin - leftAnchor - lp.leftMargin).coerceAtLeast(0) else child.measuredWidth
                val childHeight = if (lp.height == 0 && topAnchor != null && bottomAnchor != null)
                    (bottomAnchor - lp.bottomMargin - topAnchor - lp.topMargin).coerceAtLeast(0) else child.measuredHeight
                val x = when {
                    leftAnchor != null && rightAnchor != null -> (leftAnchor + lp.leftMargin +
                        ((rightAnchor - lp.rightMargin - leftAnchor - lp.leftMargin - childWidth) * lp.horizontalBias)).toInt()
                    leftAnchor != null -> leftAnchor + lp.leftMargin
                    rightAnchor != null -> rightAnchor - lp.rightMargin - childWidth
                    else -> paddingLeft + lp.leftMargin
                }
                val y = when {
                    topAnchor != null && bottomAnchor != null -> (topAnchor + lp.topMargin +
                        ((bottomAnchor - lp.bottomMargin - topAnchor - lp.topMargin - childHeight) * lp.verticalBias)).toInt()
                    topAnchor != null -> topAnchor + lp.topMargin
                    bottomAnchor != null -> bottomAnchor - lp.bottomMargin - childHeight
                    else -> flowY + lp.topMargin
                }
                child.layout(x, y, x + childWidth, y + childHeight)
                if (leftAnchor == null && rightAnchor == null) flowY = y + childHeight + lp.bottomMargin
                positions[child.id] = Rect(x, y, x + childWidth, y + childHeight)
            }
        }
    }
}