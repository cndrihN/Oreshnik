package com.cndrih.oreshnik.voice

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.ui.isOreshnikDarkMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Animated bars driven by the microphone level (listening) or a synthetic pulse (thinking / speaking). */
class WaveformView(context: Context) : View(context) {
    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING }

    var mode = Mode.IDLE
    var level = 0f
    private var smooth = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.accent_coral) }
    private val rect = RectF()
    private val bars = 9

    override fun onDraw(canvas: Canvas) {
        val t = System.currentTimeMillis() / 1000.0
        val target = when (mode) {
            Mode.LISTENING -> level
            Mode.SPEAKING -> 0.55f + 0.35f * sin(t * 5.0).toFloat()
            Mode.THINKING -> 0.25f + 0.1f * sin(t * 3.0).toFloat()
            Mode.IDLE -> 0.1f
        }
        smooth += (target - smooth) * 0.2f
        val barWidth = width / (bars * 2f)
        val maxHeight = height * 0.9f
        for (i in 0 until bars) {
            val wave = abs(sin(t * (2.2 + i * 0.35) + i * PI / 3)).toFloat()
            val envelope = 1f - abs(i - (bars - 1) / 2f) / bars
            val h = (maxHeight * (0.12f + smooth.coerceIn(0f, 1f) * wave * envelope * 1.4f)).coerceIn(barWidth, maxHeight)
            val cx = barWidth * (1 + 2 * i) + barWidth / 2f
            rect.set(cx - barWidth / 2f, (height - h) / 2f, cx + barWidth / 2f, (height + h) / 2f)
            canvas.drawRoundRect(rect, barWidth / 2f, barWidth / 2f, paint)
        }
        postInvalidateOnAnimation()
    }
}

/**
 * Hands-free voice conversation: on-device speech recognition -> the active OpenAI-compatible model -> text-to-speech,
 * looping until the user closes the screen. Works with any provider because only the chat completion call leaves the device.
 */
class VoiceModeController(
    private val activity: AppCompatActivity,
    private val askModel: suspend (String) -> String,
    private val onTurn: (userText: String, reply: String) -> Unit,
    private val onClosed: () -> Unit,
    private val canContinue: () -> Boolean = { true }
) {
    private val handler = Handler(Looper.getMainLooper())
    private val dialog = Dialog(activity, R.style.Theme_AICN_VoiceDialog)
    private val wave = WaveformView(activity)
    private val status = TextView(activity)
    private val transcript = TextView(activity)
    private lateinit var muteButton: ImageView
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var job: Job? = null
    private var muted = false
    private var closed = false
    private var errors = 0
    private var speaking = false
    // SpeechRecognizer can deliver duplicate onResults callbacks for one listening cycle.
    // Keep the result locked until TTS finishes (or voice mode closes) before listening again.
    private var handlingUtterance = false

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    fun show() {
        if (closed) return
        if (!canContinue()) {
            close()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            android.widget.Toast.makeText(activity, "Speech recognition isn't available on this device", android.widget.Toast.LENGTH_LONG).show()
            close()
            return
        }
        buildUi()
        dialog.setOnDismissListener { cleanup() }
        dialog.show()
        tts = TextToSpeech(activity) { code ->
            ttsReady = code == TextToSpeech.SUCCESS
            if (ttsReady) tts?.language = Locale.getDefault()
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId == "last") handler.post {
                    speaking = false
                    handlingUtterance = false
                    startListening()
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handler.post {
                    speaking = false
                    handlingUtterance = false
                    startListening()
                }
            }
        })
        recognizer = SpeechRecognizer.createSpeechRecognizer(activity).also { it.setRecognitionListener(listener) }
        startListening()
    }

    private fun buildUi() {
        val darkMode = isOreshnikDarkMode(activity)
        val bg = activity.getColor(if (darkMode) R.color.modal_dialog_background else R.color.app_background)
        val primary = activity.getColor(R.color.text_primary)
        val secondary = activity.getColor(R.color.text_secondary)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(bg))
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            statusBarColor = bg
            navigationBarColor = bg
        }
        val root = FrameLayout(activity).apply { setBackgroundColor(bg) }
        root.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_close)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            if (darkMode) {
                imageTintList = android.content.res.ColorStateList.valueOf(activity.getColor(R.color.modal_icon_tint))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(activity.getColor(R.color.modal_icon_background))
                }
            }
            setOnClickListener { close() }
        }, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.START).apply { topMargin = dp(36); marginStart = dp(12) })

        val center = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        wave.setOnClickListener {
            // Tap while the model is speaking to interrupt and talk again.
            if (speaking) {
                tts?.stop()
                speaking = false
                handlingUtterance = false
                startListening()
            }
        }
        center.addView(wave, LinearLayout.LayoutParams(dp(220), dp(150)))
        status.apply { textSize = 26f; typeface = Typeface.SERIF; setTextColor(primary); gravity = Gravity.CENTER; setPadding(0, dp(24), 0, dp(8)) }
        center.addView(status, LinearLayout.LayoutParams(-1, -2))
        transcript.apply { textSize = 16f; setTextColor(secondary); gravity = Gravity.CENTER; maxLines = 5; setLineSpacing(dp(3).toFloat(), 1f) }
        center.addView(transcript, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(32); marginEnd = dp(32) })
        root.addView(center, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        val bottom = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        muteButton = ImageView(activity).apply {
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(activity.getColor(R.color.icon_circle)) }
            setOnClickListener { toggleMute() }
        }
        bottom.addView(muteButton, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(32) })
        bottom.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = android.content.res.ColorStateList.valueOf(activity.getColor(R.color.send_button_text))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(activity.getColor(R.color.send_button)) }
            setOnClickListener { close() }
        }, LinearLayout.LayoutParams(dp(64), dp(64)))
        root.addView(bottom, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(56) })
        dialog.setContentView(root)
    }

    private fun setState(mode: WaveformView.Mode, text: String) {
        wave.mode = mode
        status.text = text
        wave.invalidate()
    }

    private fun toggleMute() {
        muted = !muted
        muteButton.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        if (muted) {
            recognizer?.cancel()
            setState(WaveformView.Mode.IDLE, "Mic muted")
        } else if (!speaking && job?.isActive != true) startListening()
    }

    private fun startListening() {
        if (closed || muted) return
        if (!canContinue()) {
            close()
            return
        }
        if (handlingUtterance || job?.isActive == true || speaking) return
        val r = recognizer ?: return
        setState(WaveformView.Mode.LISTENING, "Listening…")
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
        }
        runCatching { r.startListening(intent) }.onFailure {
            handler.postDelayed({ startListening() }, 800)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() { errors = 0 }
        override fun onRmsChanged(rmsdB: Float) { wave.level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { wave.level = 0f }
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { transcript.text = it }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onResults(results: Bundle?) {
            if (closed || handlingUtterance || job?.isActive == true) return
            if (!canContinue()) {
                close()
                return
            }
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            if (text.isBlank()) { startListening(); return }
            handlingUtterance = true
            AppFileLogger.functionEvent("Voice", "recognitionResult", "ACCEPTED", "chars=${text.length}")
            handleUtterance(text)
        }
        override fun onError(error: Int) {
            if (closed || muted || speaking || handlingUtterance || job?.isActive == true) return
            if (!canContinue()) {
                close()
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> handler.postDelayed({ startListening() }, 250)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> { recognizer?.cancel(); handler.postDelayed({ startListening() }, 600) }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> setState(WaveformView.Mode.IDLE, "Microphone permission needed")
                else -> {
                    if (++errors > 3) setState(WaveformView.Mode.IDLE, "Speech recognition unavailable (code $error)")
                    else handler.postDelayed({ startListening() }, 1000)
                }
            }
        }
    }

    private fun handleUtterance(text: String) {
        if (!canContinue()) {
            handlingUtterance = false
            close()
            return
        }
        transcript.text = text
        setState(WaveformView.Mode.THINKING, "Thinking…")
        job = activity.lifecycleScope.launch {
            val reply = try {
                askModel(text).ifBlank { "I didn't get a response from the model." }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                "Sorry, the model request failed. ${e.message.orEmpty().take(120)}"
            }
            if (closed) return@launch
            if (!canContinue()) {
                handlingUtterance = false
                close()
                return@launch
            }
            onTurn(text, reply)
            transcript.text = reply
            speak(reply)
        }
    }

    private fun speak(reply: String) {
        val engine = tts
        val spoken = reply
            .replace(Regex("(?s)```.*?```"), " code block omitted. ")
            .replace(Regex("[*_#`>|~]"), "")
            .replace(Regex("\\[(.*?)]\\(.*?\\)"), "$1")
            .replace(Regex("\\s+"), " ").trim()
        if (engine == null || !ttsReady || spoken.isBlank()) {
            handlingUtterance = false
            startListening()
            return
        }
        speaking = true
        setState(WaveformView.Mode.SPEAKING, "Speaking… (tap to interrupt)")
        val chunks = spoken.chunked(3000)
        chunks.forEachIndexed { i, chunk ->
            engine.speak(chunk, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, if (i == chunks.lastIndex) "last" else "part$i")
        }
    }

    fun close() {
        if (dialog.isShowing) dialog.dismiss() else cleanup()
    }

    private fun cleanup() {
        if (closed) return
        closed = true
        handlingUtterance = false
        handler.removeCallbacksAndMessages(null)
        job?.cancel()
        runCatching { recognizer?.cancel(); recognizer?.destroy() }
        runCatching { tts?.stop(); tts?.shutdown() }
        recognizer = null
        tts = null
        onClosed()
    }
}
