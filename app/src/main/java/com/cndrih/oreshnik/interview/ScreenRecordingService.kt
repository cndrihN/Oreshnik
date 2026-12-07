package com.cndrih.oreshnik.interview

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records the visible device display only after the user approves Android's MediaProjection
 * system dialog for this individual session. The service records video without microphone audio.
 * Output is stored in Oreshnik's app-specific Movies folder.
 */
class ScreenRecordingService : Service() {
    private val finishing = AtomicBoolean(false)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        AppFileLogger.functionEvent("ScreenRecording", "serviceCreate", "START")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finishRecording("user_stop")
            return START_NOT_STICKY
        }
        if (isRecording) return START_NOT_STICKY
        if (!getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean("ai_screen_recording_enabled", false)
        ) {
            AppFileLogger.warn("ScreenRecording", "MediaProjection start rejected: screen-recording Settings switch is off.")
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != android.app.Activity.RESULT_OK || resultData == null) {
            AppFileLogger.warn("ScreenRecording", "MediaProjection start rejected: system consent result is missing.")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            startRecording(resultCode, resultData)
        } catch (error: Exception) {
            AppFileLogger.error("ScreenRecording", "Screen recording could not start", error)
            finishRecording("start_failed")
        }
        return START_NOT_STICKY
    }

    private fun startRecording(resultCode: Int, resultData: Intent) {
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val activeProjection = projectionManager.getMediaProjection(resultCode, resultData)
            ?: error("Android did not provide a MediaProjection session.")
        projection = activeProjection

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = (metrics.widthPixels.coerceAtMost(MAX_WIDTH_PX) / 2) * 2
        val height = (metrics.heightPixels.coerceAtMost(MAX_HEIGHT_PX) / 2) * 2
        require(width >= 320 && height >= 320) { "The current display size is too small to record." }

        val movies = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: error("App-specific Movies storage is unavailable.")
        val folder = File(movies, "Oreshnik").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(folder, "ScreenRecording-$stamp.mp4")
        outputFile = file

        val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        recorder = mediaRecorder
        mediaRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mediaRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        mediaRecorder.setVideoSize(width, height)
        mediaRecorder.setVideoFrameRate(FRAME_RATE)
        mediaRecorder.setVideoEncodingBitRate(BIT_RATE)
        mediaRecorder.setOutputFile(file.absolutePath)
        mediaRecorder.prepare()

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                AppFileLogger.info("ScreenRecording", "Android MediaProjection ended the active screen capture session.")
                finishRecording("projection_stopped")
            }
        }
        projectionCallback = callback
        activeProjection.registerCallback(callback, android.os.Handler(mainLooper))
        display = activeProjection.createVirtualDisplay(
            "OreshnikScreenRecording",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mediaRecorder.surface,
            null,
            android.os.Handler(mainLooper)
        )
        mediaRecorder.start()
        isRecording = true
        AppFileLogger.functionEvent(
            "ScreenRecording", "startRecording", "SUCCESS",
            "width=$width height=$height fps=$FRAME_RATE output=${file.name}"
        )
    }

    private fun finishRecording(reason: String) {
        if (!finishing.compareAndSet(false, true)) return
        isRecording = false
        runCatching { display?.release() }
        display = null
        val localRecorder = recorder
        recorder = null
        if (localRecorder != null) {
            val stopResult = runCatching { localRecorder.stop() }
            runCatching { localRecorder.reset() }
            runCatching { localRecorder.release() }
            if (stopResult.isFailure) {
                outputFile?.delete()
                AppFileLogger.warn("ScreenRecording", "Discarded incomplete screen recording after stop failure.")
            }
        }
        val localProjection = projection
        projection = null
        projectionCallback?.let { callback -> runCatching { localProjection?.unregisterCallback(callback) } }
        projectionCallback = null
        runCatching { localProjection?.stop() }
        val saved = outputFile?.takeIf { it.isFile && it.length() > MIN_VALID_FILE_BYTES }
        if (saved != null) {
            lastRecordingPath = saved.absolutePath
            getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAST_RECORDING, saved.absolutePath)
                .apply()
            AppFileLogger.functionEvent(
                "ScreenRecording", "finishRecording", "SAVED",
                "reason=$reason bytes=${saved.length()} filename=${saved.name}"
            )
        } else {
            outputFile?.delete()
            AppFileLogger.functionEvent("ScreenRecording", "finishRecording", "EMPTY",
                "reason=$reason")
        }
        outputFile = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "AI screen recording", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Visible while Oreshnik records the screen after Android's consent prompt."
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
            this, NOTIFICATION_ID, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = Intent(this, ScreenRecordingService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, NOTIFICATION_ID + 1, stop,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Oreshnik screen recording is active")
            .setContentText("Android screen capture is active. Tap Stop to finish and save the MP4.")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_media_pause, "Stop recording", stopPending)
            .build()
    }

    override fun onDestroy() {
        finishRecording("service_destroyed")
        AppFileLogger.functionEvent("ScreenRecording", "serviceDestroy", "STOPPED")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "oreshnik_screen_recording"
        private const val NOTIFICATION_ID = 740212
        private const val ACTION_STOP = "com.cndrih.oreshnik.interview.STOP_SCREEN_RECORDING"
        private const val EXTRA_RESULT_CODE = "projection_result_code"
        private const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val PREFERENCES = "agent_settings"
        private const val KEY_LAST_RECORDING = "ai_last_screen_recording"
        private const val MAX_WIDTH_PX = 1920
        private const val MAX_HEIGHT_PX = 1920
        private const val FRAME_RATE = 24
        private const val BIT_RATE = 4_000_000
        private const val MIN_VALID_FILE_BYTES = 8_192L

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var lastRecordingPath: String? = null
            private set

        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val app = context.applicationContext
            val intent = Intent(app, ScreenRecordingService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            ContextCompat.startForegroundService(app, intent)
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(Intent(context.applicationContext, ScreenRecordingService::class.java))
        }

        fun lastRecording(context: Context): File? {
            val path = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getString(KEY_LAST_RECORDING, null) ?: return null
            return File(path).takeIf { it.isFile && it.length() > MIN_VALID_FILE_BYTES }
        }
    }
}
