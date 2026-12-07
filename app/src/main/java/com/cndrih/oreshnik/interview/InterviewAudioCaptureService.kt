package com.cndrih.oreshnik.interview

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Captures short microphone-only PCM chunks for an explicitly user-started interview session.
 *
 * This service does not request CAPTURE_AUDIO_OUTPUT or VOICE_CALL sources and cannot intercept
 * private cellular/WhatsApp call streams. To hear the other participant, route a call to
 * speakerphone or an external speaker so the sound is audible to the microphone. Audio chunks
 * are passed in memory to the floating assistant and are not written to disk.
 */
class InterviewAudioCaptureService : Service() {
    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var captureThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        AppFileLogger.functionEvent("InterviewAudio", "serviceCreate", "START")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (running.get()) return START_NOT_STICKY
        val settings = getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
        if (!settings.getBoolean("ai_interview_assistant_enabled", false) ||
            !settings.getBoolean("ai_interview_audio_enabled", false)
        ) {
            AppFileLogger.warn("InterviewAudio", "Microphone capture rejected: interview and audio Settings switches must both be enabled.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AppFileLogger.warn("InterviewAudio", "Microphone service rejected start: RECORD_AUDIO permission is not granted.")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            startCapture()
        } catch (error: Exception) {
            AppFileLogger.error("InterviewAudio", "Unable to start foreground microphone capture", error)
            stopCapture()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture() {
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        require(minimum > 0) { "Android reported an unsupported 16 kHz microphone format." }
        val bufferSize = maxOf(minimum * 2, SAMPLE_RATE_HZ * 2)
        val audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .build()
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            error("Android could not initialize the microphone recorder.")
        }
        recorder = audioRecord
        audioRecord.startRecording()
        check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            "Android did not start the microphone capture."
        }
        running.set(true)
        captureThread = thread(name = "OreshnikInterviewMic", isDaemon = true) {
            captureLoop(audioRecord)
        }
        AppFileLogger.functionEvent(
            "InterviewAudio", "captureStart", "SUCCESS",
            "sampleRate=$SAMPLE_RATE_HZ channels=1 chunkSeconds=$CHUNK_SECONDS"
        )
    }

    private fun captureLoop(audioRecord: AudioRecord) {
        val bytesPerChunk = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE * CHUNK_SECONDS
        val readBuffer = ByteArray(8 * 1024)
        val chunk = ByteArrayOutputStream(bytesPerChunk)
        var totalChunks = 0
        try {
            while (running.get()) {
                val count = audioRecord.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                if (count > 0) {
                    val accepted = minOf(count, bytesPerChunk - chunk.size())
                    chunk.write(readBuffer, 0, accepted)
                    if (chunk.size() >= bytesPerChunk) {
                        val payload = chunk.toByteArray()
                        chunk.reset()
                        totalChunks++
                        AppFileLogger.functionEvent("InterviewAudio", "audioChunk", "READY",
                            "sequence=$totalChunks bytes=${payload.size}")
                        mainHandler.post {
                            if (running.get()) onAudioChunk?.invoke(payload)
                        }
                    }
                } else if (count == AudioRecord.ERROR_DEAD_OBJECT || count == AudioRecord.ERROR_INVALID_OPERATION) {
                    throw IllegalStateException("Android microphone capture stopped (AudioRecord code $count).")
                } else if (count < 0) {
                    AppFileLogger.warn("InterviewAudio", "AudioRecord returned code $count.")
                }
            }
        } catch (error: Exception) {
            if (running.get()) {
                AppFileLogger.error("InterviewAudio", "Microphone capture loop failed", error)
                mainHandler.post { onCaptureError?.invoke(error.message ?: "Microphone capture failed.") }
            }
        } finally {
            running.set(false)
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            if (recorder === audioRecord) recorder = null
            mainHandler.post {
                AppFileLogger.functionEvent("InterviewAudio", "captureLoop", "STOPPED", "chunks=$totalChunks")
                stopSelf()
            }
        }
    }

    private fun stopCapture() {
        running.set(false)
        val activeRecorder = recorder
        recorder = null
        runCatching { activeRecorder?.stop() }
        captureThread?.interrupt()
        captureThread = null
        onAudioChunk = null
        onCaptureError = null
        AppFileLogger.functionEvent("InterviewAudio", "captureStop", "STOPPED")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Live interview microphone", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Visible while Oreshnik is listening for a user-started interview session."
                    setShowBadge(false)
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, NOTIFICATION_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = Intent(this, InterviewAudioCaptureService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, NOTIFICATION_ID + 1, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Oreshnik interview assistant is listening")
            .setContentText("Microphone audio is being analyzed live. Tap Stop to end capture.")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_media_pause, "Stop listening", stopPending)
            .build()
    }

    override fun onDestroy() {
        stopCapture()
        AppFileLogger.functionEvent("InterviewAudio", "serviceDestroy", "STOPPED")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "oreshnik_interview_microphone"
        private const val NOTIFICATION_ID = 740211
        private const val ACTION_STOP = "com.cndrih.oreshnik.interview.STOP_AUDIO_CAPTURE"
        private const val SAMPLE_RATE_HZ = 16_000
        private const val BYTES_PER_SAMPLE = 2
        private const val CHUNK_SECONDS = 4

        @Volatile var onAudioChunk: ((ByteArray) -> Unit)? = null
        @Volatile var onCaptureError: ((String) -> Unit)? = null

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context.applicationContext, InterviewAudioCaptureService::class.java)
            )
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(
                Intent(context.applicationContext, InterviewAudioCaptureService::class.java)
            )
            onAudioChunk = null
            onCaptureError = null
        }
    }
}
