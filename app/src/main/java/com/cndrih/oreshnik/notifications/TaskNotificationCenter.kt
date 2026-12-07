package com.cndrih.oreshnik.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.MainActivity
import com.cndrih.oreshnik.R

/** Posts concise, privacy-safe status notifications while Oreshnik is not in the foreground. */
class TaskNotificationCenter(private val context: Context) {
    companion object {
        private const val CHANNEL_ID = "oreshnik_task_updates"
        private const val CHANNEL_NAME = "Agent task updates"
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Task completion, failures and actions that need your attention"
                }
            )
        }
    }

    private val runtimeProgressId = 740002

    fun runtimeProgress(detail: String, done: Int, total: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            context, runtimeProgressId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val safeTotal = total.coerceAtLeast(1)
        val percent = ((done.coerceAtLeast(0) * 100L) / safeTotal).toInt().coerceIn(0, 100)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_oreshnik_monochrome)
            .setContentTitle("Preparing Oreshnik workspace")
            .setContentText(detail.take(180))
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail.take(500)))
            .setProgress(100, percent, false)
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(runtimeProgressId, notification) }
    }

    fun runtimeFinished(success: Boolean, detail: String) {
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(runtimeProgressId)
        post(
            id = runtimeProgressId,
            title = if (success) "Workspace setup complete" else "Workspace setup failed",
            detail = detail.take(300),
            ongoing = false,
            priority = NotificationCompat.PRIORITY_DEFAULT
        )
    }

    fun actionNeeded(title: String, detail: String) = post(
        id = 740001,
        title = title,
        detail = detail,
        ongoing = true,
        priority = NotificationCompat.PRIORITY_HIGH
    )

    fun taskFinished(taskId: String, status: String, detail: String) {
        val (title, message) = when (status) {
            "completed" -> "Task completed" to "Oreshnik finished the requested task."
            "failed" -> "Task failed" to "Oreshnik needs your attention. Open the app to inspect the error."
            "cancelled" -> "Task stopped" to "The agent task was cancelled."
            else -> "Task updated" to "Open Oreshnik to review the latest task status."
        }
        post(taskId.hashCode(), title, message, ongoing = false, priority = NotificationCompat.PRIORITY_DEFAULT)
    }

    private fun post(id: Int, title: String, detail: String, ongoing: Boolean, priority: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            context, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(pending)
            .setAutoCancel(!ongoing)
            .setOngoing(ongoing)
            .setPriority(priority)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }

    fun clearActionNeeded() {
        NotificationManagerCompat.from(context).cancel(740001)
    }
}
