package com.cndrih.oreshnik

import android.app.Application
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** App-private diagnostics. Credentials and authorization headers are redacted before persistence. */
object AppFileLogger {
    private const val TAG = "OreshnikFileLog"
    private const val MAX_FILE_BYTES = 1024 * 1024
    private const val KEEP_DAYS = 7
    @Volatile private var directory: File? = null
    private val lock = Any()
    private val stamp = ThreadLocal.withInitial<SimpleDateFormat> { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }

    fun initialize(filesDir: File) {
        synchronized(lock) {
            directory = File(filesDir, "logs").apply { mkdirs() }
            pruneOldLogs()
            info("Application", "Diagnostic logging initialized")
        }
    }

    fun info(component: String, message: String) = write("INFO", component, message, null)
    fun warn(component: String, message: String, error: Throwable? = null) = write("WARN", component, message, error)
    fun error(component: String, message: String, error: Throwable? = null) = write("ERROR", component, message, error)

    fun latestText(maxLines: Int = 600): String = synchronized(lock) {
        val dir = directory ?: return@synchronized "Diagnostic logging is not initialized."
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) return@synchronized "No diagnostic entries yet."
        files.flatMap { file -> runCatching { file.readLines() }.getOrDefault(emptyList()) }
            .takeLast(maxLines).joinToString("\n")
    }

    fun latestFile(): File? = synchronized(lock) {
        directory?.listFiles { f -> f.isFile && f.name.endsWith(".txt") }?.maxByOrNull { it.lastModified() }
    }

    private fun write(level: String, component: String, message: String, error: Throwable?) {
        synchronized(lock) {
            val dir = directory ?: return
            runCatching {
                dir.mkdirs()
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                var file = File(dir, "oreshnik-$day.txt")
                if (file.exists() && file.length() >= MAX_FILE_BYTES) file = File(dir, "oreshnik-$day-${System.currentTimeMillis()}.txt")
                val safeMessage = redact(message)
                val detail = error?.let { "\n" + Log.getStackTraceString(it) }?.let(::redact).orEmpty()
                file.appendText("${stamp.get().format(Date())} [${level}] [${component.take(80)}] [${Thread.currentThread().name}] ${safeMessage}${detail}\n")
            }.onFailure { Log.e(TAG, "Unable to persist diagnostic log", it) }
        }
    }

    private fun redact(value: String): String = value
        .replace(
            Regex("""(?im)^\s*([\w-]*(?:authorization|proxy-authorization|cookie|set-cookie|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|passwd|secret|private[_-]?key)[\w-]*\s*:\s*)[^\r\n]*"""),
            "$1[REDACTED]"
        )
        .replace(
            Regex("""(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|authorization|proxy-authorization|cookie|password|passwd|secret|private[_-]?key)(\s*[=:]\s*)([^\s,;&]+)"""),
            "$1$2[REDACTED]"
        )
        .replace(Regex("""(?i)([?&](?:access_token|refresh_token|token|api_key|key|password|secret)=)[^&\s]+"""), "$1[REDACTED]")
        .replace(Regex("""(?i)Bearer\s+[A-Za-z0-9._~+/-]+=*"""), "Bearer [REDACTED]")

    private fun pruneOldLogs() {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 60L * 60L * 1000L
        directory?.listFiles { f -> f.isFile && f.name.endsWith(".txt") }?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
    }
}

class OreshnikApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Install the global crash handler before app logging and services are initialized.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            AppFileLogger.error("UncaughtException", "Fatal uncaught error on thread ${thread.name}", throwable)
            previous?.uncaughtException(thread, throwable)
        }
        runCatching { AppFileLogger.initialize(filesDir) }
            .onFailure { android.util.Log.e("Oreshnik", "Could not initialize private diagnostic logs", it) }
        AppFileLogger.info("Application", "Oreshnik application process initialized")
    }
}
