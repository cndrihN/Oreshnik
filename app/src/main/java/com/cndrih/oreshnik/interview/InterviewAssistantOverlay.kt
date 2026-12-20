package com.cndrih.oreshnik.interview

import android.app.Activity
import android.content.ClipData
import android.content.res.ColorStateList
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.ui.isOreshnikDarkMode
import com.cndrih.oreshnik.ui.oreshnikModalIconContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * User-invoked floating interview assistant. It has two explicit modes:
 * microphone-only audio analysis and screenshots of the currently visible screen.
 * It never starts capture on an incoming-call event or reads hidden/background messages.
 */
class InterviewAssistantOverlay(
    private val activity: Activity,
    private val audioAllowed: () -> Boolean,
    private val visualAllowed: () -> Boolean,
    private val analyzeAudio: suspend (ByteArray) -> String,
    private val analyzeScreen: suspend () -> String,
    private val onClosed: () -> Unit = {}
) {
    private enum class Mode { AUDIO, VISUAL }

    private val windowManager = activity.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val busy = AtomicBoolean(false)
    private var root: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var mode = if (audioAllowed()) Mode.AUDIO else Mode.VISUAL
    private var capturing = false
    private var visualJob: Job? = null
    private var closed = false
    val isClosed: Boolean get() = closed
    private var resultText: TextView? = null
    private var statusText: TextView? = null
    private var startButton: Button? = null
    private val history = ArrayDeque<String>()
    private val pendingAudio = ArrayDeque<ByteArray>()
    private var audioConsumerJob: Job? = null

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    fun show() {
        if (closed || root != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !Settings.canDrawOverlays(activity)) {
            throw IllegalStateException("Allow Oreshnik to display over other apps before opening the floating assistant.")
        }
        val darkMode = isOreshnikDarkMode(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.interview_overlay_background))
                cornerRadius = dp(if (darkMode) 28 else 22).toFloat()
            }
            elevation = dp(if (darkMode) 4 else 12).toFloat()
            setPadding(dp(14), dp(8), dp(14), dp(12))
            if (darkMode) clipToOutline = true
        }
        root = card

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = "AI Interview Assistant"
            textSize = 15f
            setTextColor(ContextCompat.getColor(activity, R.color.interview_overlay_primary_text))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(4), dp(10), dp(4), dp(10))
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val close: View = if (darkMode) {
            oreshnikModalIconContainer(activity, R.drawable.ic_close, sizeDp = 40, description = "Close").apply {
                setOnClickListener { close() }
            }
        } else {
            TextView(activity).apply {
                text = "×"
                textSize = 26f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(activity, R.color.interview_overlay_primary_text))
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { close() }
            }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(40), dp(42)))
        header.setOnTouchListener { _, event -> handleDrag(event) }
        card.addView(header)

        val modeGroup = RadioGroup(activity).apply {
            orientation = RadioGroup.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val audioRadio = RadioButton(activity).apply {
            id = View.generateViewId()
            text = "Audio"
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.interview_overlay_primary_text))
            buttonTintList = if (darkMode) {
                ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(
                        ContextCompat.getColor(activity, R.color.accent_blue),
                        ContextCompat.getColor(activity, R.color.interview_overlay_secondary_text)
                    )
                )
            } else ContextCompat.getColorStateList(activity, android.R.color.holo_blue_light)
        }
        val visualRadio = RadioButton(activity).apply {
            id = View.generateViewId()
            text = "Visual"
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.interview_overlay_primary_text))
            buttonTintList = ContextCompat.getColorStateList(activity, android.R.color.holo_blue_light)
        }
        modeGroup.addView(audioRadio, RadioGroup.LayoutParams(0, -2, 1f))
        modeGroup.addView(visualRadio, RadioGroup.LayoutParams(0, -2, 1f))
        modeGroup.check(if (mode == Mode.AUDIO) audioRadio.id else visualRadio.id)
        modeGroup.setOnCheckedChangeListener { _, checked ->
            val next = if (checked == audioRadio.id) Mode.AUDIO else Mode.VISUAL
            if (next != mode) {
                stopCapture()
                mode = next
                setStatus(if (next == Mode.AUDIO) "Audio mode selected. Start to listen." else "Visual mode selected. Start to inspect the visible screen.")
            }
        }
        card.addView(modeGroup)

        statusText = TextView(activity).apply {
            text = "Ready · choose Audio or Visual, then Start"
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.interview_overlay_secondary_text))
            setPadding(dp(4), dp(5), dp(4), dp(8))
        }
        card.addView(statusText)

        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.interview_overlay_inner_surface))
                cornerRadius = dp(if (darkMode) 18 else 14).toFloat()
            }
            if (darkMode) clipToOutline = true
        }
        resultText = TextView(activity).apply {
            text = "Live transcript and suggestions will appear here."
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.interview_overlay_body_text))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        scroll.addView(resultText)
        card.addView(scroll, LinearLayout.LayoutParams(-1, dp(240)))

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        startButton = Button(activity).apply {
            text = "Start"
            if (darkMode) {
                isAllCaps = false
                minHeight = dp(48)
            }
            setOnClickListener { if (capturing) stopCapture() else startCapture() }
        }
        controls.addView(startButton, LinearLayout.LayoutParams(0, dp(if (darkMode) 48 else 44), 1f))
        val copy = Button(activity).apply {
            text = "Copy"
            if (darkMode) {
                isAllCaps = false
                minHeight = dp(48)
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.modal_button_secondary_background)
                )
                setTextColor(ContextCompat.getColor(activity, R.color.modal_button_secondary_text))
            }
            setOnClickListener {
                val text = history.joinToString("\n\n")
                if (text.isNotBlank()) {
                    activity.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Interview assistant notes", text))
                    setStatus("Interview notes copied.")
                }
            }
        }
        controls.addView(copy, LinearLayout.LayoutParams(0, dp(if (darkMode) 48 else 44), 1f).apply { marginStart = dp(6) })
        val stop = Button(activity).apply {
            text = "End"
            if (darkMode) {
                isAllCaps = false
                minHeight = dp(48)
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.modal_icon_danger_background)
                )
                setTextColor(ContextCompat.getColor(activity, R.color.danger_red))
            }
            setOnClickListener { close() }
        }
        controls.addView(stop, LinearLayout.LayoutParams(0, dp(if (darkMode) 48 else 44), 1f).apply { marginStart = dp(6) })
        card.addView(controls)

        val params = WindowManager.LayoutParams(
            minOf(dp(360), activity.resources.displayMetrics.widthPixels - dp(24)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(72)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        layoutParams = params
        windowManager.addView(card, params)
        AppFileLogger.functionEvent("InterviewAssistant", "show", "SUCCESS", "initialMode=$mode")
    }

    private fun handleDrag(event: MotionEvent): Boolean {
        val params = layoutParams ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragX = event.rawX
                dragY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - dragX).toInt()
                val dy = (event.rawY - dragY).toInt()
                params.x = (params.x - dx).coerceAtLeast(0)
                params.y = (params.y + dy).coerceAtLeast(0)
                dragX = event.rawX
                dragY = event.rawY
                root?.let { view -> runCatching { windowManager.updateViewLayout(view, params) } }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return true
        }
        return false
    }

    private var dragX = 0f
    private var dragY = 0f

    private fun startCapture() {
        if (closed || capturing) return
        if (mode == Mode.AUDIO) {
            if (!audioAllowed()) {
                setStatus("Enable Live microphone analysis in Oreshnik Settings first.")
                return
            }
            InterviewAudioCaptureService.onAudioChunk = { chunk ->
                enqueueAudioChunk(chunk)
            }
            InterviewAudioCaptureService.onCaptureError = { message ->
                if (!closed) {
                    stopCapture()
                    setStatus("Microphone stopped: $message")
                }
            }
            capturing = true
            startButton?.text = "Pause"
            setStatus("Listening via microphone · 4-second segments · use only with everyone’s consent")
            try {
                InterviewAudioCaptureService.start(activity)
                AppFileLogger.functionEvent("InterviewAssistant", "startAudio", "SUCCESS")
            } catch (error: Exception) {
                capturing = false
                startButton?.text = "Start"
                InterviewAudioCaptureService.stop(activity)
                setStatus("Could not start microphone: ${error.message.orEmpty().take(120)}")
            }
        } else {
            if (!visualAllowed()) {
                setStatus("Enable Live screen observation in Oreshnik Settings first.")
                return
            }
            capturing = true
            startButton?.text = "Pause"
            setStatus("Observing only the currently visible screen · 5-second interval")
            visualJob = scope.launch {
                while (capturing && !closed) {
                    if (!busy.get()) {
                        val card = root
                        card?.visibility = View.INVISIBLE
                        delay(180L)
                        try {
                            analyzeChunk("visual") { analyzeScreen() }
                        } finally {
                            card?.visibility = View.VISIBLE
                        }
                    }
                    delay(VISUAL_INTERVAL_MS)
                }
            }
            AppFileLogger.functionEvent("InterviewAssistant", "startVisual", "SUCCESS")
        }
    }

    /**
     * Model inference may take longer than the four-second microphone capture window.
     * Keep a short FIFO so those segments are processed sequentially instead of silently
     * dropping every chunk while the previous provider request is in flight.
     */
    private fun enqueueAudioChunk(chunk: ByteArray) {
        if (!capturing || mode != Mode.AUDIO || closed) return
        if (pendingAudio.size >= MAX_PENDING_AUDIO_CHUNKS) {
            pendingAudio.removeFirst()
            AppFileLogger.warn(
                "InterviewAssistant",
                "Audio inference backlog reached $MAX_PENDING_AUDIO_CHUNKS chunks; discarded the oldest queued segment."
            )
            setStatus("Audio analysis is behind live capture. Keeping the newest segments…")
        }
        pendingAudio.addLast(chunk)
        if (audioConsumerJob?.isActive == true) return
        audioConsumerJob = scope.launch {
            while (capturing && mode == Mode.AUDIO && !closed && pendingAudio.isNotEmpty()) {
                val next = pendingAudio.removeFirst()
                analyzeChunk("audio") { analyzeAudio(next) }
            }
            audioConsumerJob = null
        }
    }

    private suspend fun analyzeChunk(kind: String, operation: suspend () -> String) {
        if (!busy.compareAndSet(false, true)) return
        setStatus(if (kind == "audio") "Transcribing and analyzing speech…" else "Analyzing the visible screen…")
        try {
            val result = operation().trim()
            if (result.isNotBlank()) {
                history.addLast(result)
                while (history.size > MAX_HISTORY_ITEMS) history.removeFirst()
                resultText?.text = history.joinToString("\n\n────────────────\n\n")
                setStatus(if (kind == "audio") "Live audio analysis updated." else "Visible-screen analysis updated.")
                AppFileLogger.functionEvent("InterviewAssistant", "analysis", "SUCCESS",
                    "mode=$kind chars=${result.length}")
            } else {
                setStatus("No clear speech or readable content detected. Still monitoring.")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            setStatus("Analysis failed: ${error.message.orEmpty().take(160)}")
            AppFileLogger.warn("InterviewAssistant", "$kind analysis failed (${error.javaClass.simpleName}).")
        } finally {
            busy.set(false)
        }
    }

    private fun stopCapture() {
        if (!capturing && visualJob == null) return
        capturing = false
        visualJob?.cancel()
        visualJob = null
        audioConsumerJob?.cancel()
        audioConsumerJob = null
        pendingAudio.clear()
        InterviewAudioCaptureService.stop(activity)
        startButton?.text = "Start"
        setStatus("Capture paused. Select a mode and Start to resume.")
        AppFileLogger.functionEvent("InterviewAssistant", "stopCapture", "STOPPED", "mode=$mode")
    }

    /** Re-check the current mode after an individual Settings permission is switched off. */
    fun permissionsChanged() {
        if (mode == Mode.AUDIO && !audioAllowed()) {
            stopCapture()
            setStatus("Audio mode is disabled in Settings. Switch to Visual or re-enable Audio.")
        } else if (mode == Mode.VISUAL && !visualAllowed()) {
            stopCapture()
            setStatus("Visual mode is disabled in Settings. Switch to Audio or re-enable Visual.")
        }
    }

    private fun setStatus(value: String) {
        statusText?.text = value
    }

    fun close() {
        if (closed) return
        closed = true
        stopCapture()
        runCatching { root?.let(windowManager::removeView) }
        root = null
        layoutParams = null
        scope.coroutineContext[Job]?.cancel()
        onClosed()
        AppFileLogger.functionEvent("InterviewAssistant", "close", "CLOSED")
    }

    companion object {
        private const val VISUAL_INTERVAL_MS = 5_000L
        private const val MAX_HISTORY_ITEMS = 10
        private const val MAX_PENDING_AUDIO_CHUNKS = 3
    }
}
