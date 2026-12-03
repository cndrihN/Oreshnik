package com.cndrih.oreshnik

import android.app.Application
import android.util.Log
import android.os.SystemClock
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import com.cndrih.oreshnik.data.AgentTaskFollowUpGate
import com.cndrih.oreshnik.data.ChatSubmissionGate
import com.cndrih.oreshnik.mcp.McpSdkConnectionManager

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

    /** Structured per-function events. Details must never contain prompts, media payloads or credentials. */
    fun functionEvent(component: String, function: String, phase: String, details: String = "") {
        val suffix = details.takeIf { it.isNotBlank() }?.let { " details=${it.take(500)}" }.orEmpty()
        info(component, "function=${function.take(120)} phase=${phase.take(24)}$suffix")
    }

    /**
     * Records entry, success, cancellation and uncaught failure for a synchronous feature operation.
     * Inline keeps existing early returns working when a screen/navigation function is wrapped.
     */
    inline fun <T> trace(
        component: String,
        function: String,
        details: String = "",
        block: () -> T
    ): T {
        val startedAt = SystemClock.elapsedRealtime()
        functionEvent(component, function, "START", details)
        try {
            val result = block()
            functionEvent(component, function, "SUCCESS", "durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            return result
        } catch (cancelled: java.util.concurrent.CancellationException) {
            functionEvent(component, function, "CANCELLED", "durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            throw cancelled
        } catch (failure: Throwable) {
            functionEvent(component, function, "FAILED", "durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            error(component, "function=$function failed", failure)
            throw failure
        }
    }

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
                val line = "${stamp.get().format(Date())} [${level}] [${component.take(80)}] [${Thread.currentThread().name}] ${safeMessage}${detail}"
                val priority = when (level) {
                    "ERROR" -> Log.ERROR
                    "WARN" -> Log.WARN
                    else -> Log.INFO
                }
                Log.println(priority, TAG, line)
                file.appendText(line + "\n")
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
    /** MCP SDK clients live at process scope so account sessions survive Activity recreation. */
    internal val mcpSdkConnectionManager: McpSdkConnectionManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        McpSdkConnectionManager()
    }

    /** Agent work is process-scoped rather than Activity-scoped so it can continue while the UI is backgrounded. */
    val agentTaskScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile var activeAgentTask: Job? = null
    @Volatile var activeAgentRunId: String? = null
    @Volatile var activeAgentPlaceholderTimestamp: Long? = null
    @Volatile var activeAgentSessionId: String? = null
    @Volatile var activeAgentIncognito: Boolean = false

    /** Shared, synchronized follow-up and composer idempotency gates for the process-scoped task. */
    internal val agentTaskFollowUpGate = AgentTaskFollowUpGate()
    internal val chatSubmissionGate = ChatSubmissionGate()

    private var lastChatMessageTimestamp: Long = 0L

    /** Message timestamps are also the persisted extras/placeholder keys; never reuse one in-process. */
    @Synchronized
    fun nextChatMessageTimestamp(): Long {
        val now = System.currentTimeMillis()
        lastChatMessageTimestamp = maxOf(now, lastChatMessageTimestamp + 1L)
        return lastChatMessageTimestamp
    }

    @Volatile private var foregroundActivity: WeakReference<MainActivity>? = null

    @Synchronized
    fun attachForegroundActivity(activity: MainActivity) {
        foregroundActivity = WeakReference(activity)
        reportUiForeground(true)
    }

    @Synchronized
    fun detachForegroundActivity(activity: MainActivity) {
        if (foregroundActivity?.get() === activity) {
            foregroundActivity = null
            reportUiForeground(false)
        }
    }

    fun refreshForegroundChat() {
        val activity = foregroundActivity?.get() ?: return
        activity.runOnUiThread { activity.refreshActiveConversationIfIdle() }
    }

    @Volatile var isUiForeground: Boolean = false
        private set
    @Volatile private var foregroundGate: CompletableDeferred<Unit> = CompletableDeferred()

    @Synchronized
    fun reportUiForeground(foreground: Boolean) {
        isUiForeground = foreground
        if (foreground) {
            foregroundGate.complete(Unit)
        } else if (foregroundGate.isCompleted) {
            foregroundGate = CompletableDeferred()
        }
    }

    suspend fun awaitUiForeground() {
        if (!isUiForeground) foregroundGate.await()
    }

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
