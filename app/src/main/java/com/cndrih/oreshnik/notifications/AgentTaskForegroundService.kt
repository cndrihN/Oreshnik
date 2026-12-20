package com.cndrih.oreshnik.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.OreshnikApplication
import kotlinx.coroutines.CancellationException

/**
 * Keeps the process important while an AI task is running after the Activity is backgrounded
 * or its task card is removed from Recents. It deliberately does not own model/task state:
 * the process-scoped agent coroutine is the source of truth.
 */
class AgentTaskForegroundService : Service() {
    private var taskWakeLock: PowerManager.WakeLock? = null
    override fun onCreate() {
        super.onCreate()
        AppFileLogger.functionEvent("AgentTaskService", "onCreate", "START")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "AI task in progress", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows while Oreshnik is processing an AI request in the background."
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppFileLogger.functionEvent("AgentTaskService", "onStartCommand", "START",
            "action=${intent?.action?.substringAfterLast('.') ?: "start"} startId=$startId")
        if (intent?.action == ACTION_STOP) {
            AppFileLogger.info("AgentTaskService", "Stop action received")
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseTaskWakeLock()
            stopSelf()
            return START_NOT_STICKY
        }
        acquireTaskWakeLock()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            this, NOTIFICATION_ID, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val activeTasks = (application as? OreshnikApplication)?.activeAgentTaskCount()?.coerceAtLeast(1) ?: 1
        val title = if (activeTasks > 1) {
            getString(R.string.agent_task_service_title_multiple, activeTasks)
        } else {
            getString(R.string.agent_task_service_title)
        }
        val text = if (activeTasks > 1) {
            getString(R.string.agent_task_service_text_multiple)
        } else {
            getString(R.string.agent_task_service_text)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireTaskWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        val lock = taskWakeLock ?: power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Oreshnik:AgentTask").also {
            it.setReferenceCounted(false)
            taskWakeLock = it
        }
        if (!lock.isHeld) {
            // A hard ceiling avoids a stuck service holding the CPU awake indefinitely.
            runCatching { lock.acquire(6L * 60L * 60L * 1000L) }
                .onSuccess { AppFileLogger.info("AgentTaskService", "Task wake lock acquired with six-hour safety timeout") }
                .onFailure { AppFileLogger.error("AgentTaskService", "Unable to acquire task wake lock", it) }
        }
    }

    private fun releaseTaskWakeLock() {
        runCatching { taskWakeLock?.takeIf { it.isHeld }?.release() }
        taskWakeLock = null
    }

    /** Android 15+ dataSync timeouts require the service to stop within the system grace period. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppFileLogger.error(
            "AgentTaskService",
            "Android dataSync foreground-service time budget expired; cancelling the active task"
        )
        (application as? OreshnikApplication)?.cancelActiveAgentTasks(
            "Android dataSync foreground-service time budget expired"
        )
        releaseTaskWakeLock()
        stopSelf(startId)
    }

    override fun onDestroy() {
        AppFileLogger.functionEvent("AgentTaskService", "onDestroy", "STOPPED")
        releaseTaskWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "oreshnik_agent_task"
        private const val NOTIFICATION_ID = 740101
        private const val ACTION_STOP = "com.cndrih.oreshnik.STOP_AGENT_TASK"

        fun start(context: Context) {
            val intent = Intent(context, AgentTaskForegroundService::class.java)
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(Intent(context, AgentTaskForegroundService::class.java))
        }
    }
}
