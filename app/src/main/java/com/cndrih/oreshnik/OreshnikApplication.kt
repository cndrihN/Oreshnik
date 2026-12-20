package com.cndrih.oreshnik

import android.app.Application
import android.util.Log
import android.os.SystemClock
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.cndrih.oreshnik.data.AdaptiveResourceManager
import androidx.room.Room
import com.cndrih.oreshnik.data.AgentDatabase
import com.cndrih.oreshnik.data.ConversationSessionStore
import com.cndrih.oreshnik.data.RoomStoreMirror
import com.cndrih.oreshnik.data.MIGRATION_1_2
import com.cndrih.oreshnik.data.MIGRATION_2_3
import com.cndrih.oreshnik.data.AgentTaskFollowUpGate
import com.cndrih.oreshnik.data.ChatSubmissionGate
import com.cndrih.oreshnik.data.AgentTaskProgress
import com.cndrih.oreshnik.data.ChatMessage
import com.cndrih.oreshnik.data.TaskRun
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import com.cndrih.oreshnik.mcp.McpSdkConnectionManager

/** App-private diagnostics. Credentials and authorization headers are redacted before persistence. */
object AppFileLogger {
    private const val TAG = "OreshnikFileLog"
    private const val MAX_FILE_BYTES = 1024 * 1024
    private const val MAX_TOTAL_BYTES = 16L * 1024L * 1024L
    private const val KEEP_DAYS = 7
    @Volatile private var directory: File? = null
    private val lock = Any()
    private const val WRITER_THREAD = "OreshnikLogWriter"
    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(8192),
        { task -> Thread(task, WRITER_THREAD).apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    @Volatile private var cachedDay: String? = null
    @Volatile private var cachedLogFile: File? = null
    private val stamp = ThreadLocal.withInitial<SimpleDateFormat> { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }
    private val dayStamp = ThreadLocal.withInitial<SimpleDateFormat> { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    private val controlCharacterRegex = Regex("[\\u0000-\\u001f\\u007f]")
    private val privateKeyRegex = Regex("""(?is)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----""")
    private val credentialUrlRegex = Regex("""(?i)(https?://)[^/@:\s]+:[^/@\s]+@""")
    private val commandSecretRegex = Regex("""(?i)(--?(?:password|passwd|token|api-key|secret|authorization)\s+)[^\s]+""")
    private val headerSecretRegex = Regex("""(?im)^\s*([\w-]*(?:authorization|proxy-authorization|cookie|set-cookie|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|password|passwd|secret|private[_-]?key)[\w-]*\s*:\s*)[^\r\n]*""")
    private val assignmentSecretRegex = Regex("""(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|authorization|proxy-authorization|cookie|password|passwd|secret|private[_-]?key)(\s*[=:]\s*)([^\s,;&]+)""")
    private val querySecretRegex = Regex("""(?i)([?&](?:access_token|refresh_token|token|api_key|key|password|secret)=)[^&\s]+""")
    private val bearerRegex = Regex("""(?i)Bearer\s+[A-Za-z0-9._~+/-]+=*""")
    private val jsonSecretRegex = Regex("""(?i)(["']?[A-Za-z0-9_.-]*(?:api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|authorization|proxy[_-]?authorization|password|passwd|secret|token|cookie|private[_-]?key)[A-Za-z0-9_.-]*["']?\s*:\s*["']?)([^"'\r\n,;}]+)(["']?)""")
    private val providerKeyRegex = Regex("""(?i)(?<![A-Za-z0-9])(?:nvapi-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{30,}|sk-(?:proj-)?[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{12,})(?![A-Za-z0-9])""")

    fun initialize(filesDir: File) {
        synchronized(lock) {
            directory = File(filesDir, "logs").apply { mkdirs() }
            cachedDay = null
            cachedLogFile = null
        }
        enqueue {
            synchronized(lock) {
                pruneOldLogs()
                appendLineLocked("INFO", "Application", "Diagnostic logging initialized", null, "main")
            }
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

    /** Safe, bounded text for diagnostic/event metadata. Never pass prompts, response bodies or media payloads. */
    fun redactForDiagnostics(value: String, maxChars: Int = 2_000): String =
        redact(value).take(maxChars.coerceIn(0, 20_000))

    /** Record chat timeline transitions while intentionally omitting private note/reasoning bodies. */
    fun chatStep(runId: String?, kind: String, label: String) {
        val safeLabel = when (kind) {
            "note" -> "note content omitted chars=${label.length}"
            "source" -> "source captured"
            "web" -> label.substringBefore('"').trim().take(90)
            "tool", "model" -> redactForDiagnostics(label, 160)
            else -> redactForDiagnostics("$kind event", 100)
        }
        functionEvent("ChatTimeline", "step", "EVENT",
            "runId=${runId?.take(8).orEmpty().ifBlank { "pending" }} kind=${kind.take(20)} label=$safeLabel")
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

    fun latestText(maxLines: Int = 600): String {
        flushPendingWrites()
        return synchronized(lock) {
            val dir = directory ?: return@synchronized "Diagnostic logging is not initialized."
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
                ?.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name }).orEmpty()
            if (files.isEmpty()) return@synchronized "No diagnostic entries yet."
            files.flatMap { file -> runCatching { file.readLines() }.getOrDefault(emptyList()) }
                .takeLast(maxLines.coerceAtLeast(0)).joinToString("\n")
        }
    }

    fun latestFile(): File? {
        flushPendingWrites()
        return synchronized(lock) {
            directory?.listFiles { f -> f.isFile && f.name.endsWith(".txt") }?.maxByOrNull { it.lastModified() }
        }
    }

    private fun enqueue(task: () -> Unit) {
        runCatching { writer.execute { task() } }
            .onFailure { Log.e(TAG, "Unable to queue diagnostic log entry", it) }
    }

    private fun flushPendingWrites() {
        if (Thread.currentThread().name == WRITER_THREAD) return
        runCatching { writer.submit(Runnable {}).get(5, TimeUnit.SECONDS) }
            .onFailure { Log.w(TAG, "Diagnostic log flush did not complete within five seconds", it) }
    }

    private fun write(level: String, component: String, message: String, error: Throwable?) {
        if (directory == null) return
        val sourceThread = Thread.currentThread().name
        enqueue {
            synchronized(lock) {
                appendLineLocked(level, component, message, error, sourceThread)
            }
        }
    }

    private fun appendLineLocked(
        level: String,
        component: String,
        message: String,
        error: Throwable?,
        sourceThread: String
    ) {
        val dir = directory ?: return
        runCatching {
            dir.mkdirs()
            val day = dayStamp.get().format(Date())
            val prefix = "oreshnik-" + day
            val cached = cachedLogFile
            val file = if (cachedDay == day && cached != null && cached.isFile && cached.length() < MAX_FILE_BYTES) {
                cached
            } else {
                val latestDayFile = dir.listFiles { candidate ->
                    candidate.isFile && candidate.name.startsWith(prefix) && candidate.name.endsWith(".txt")
                }?.maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
                val nextFile = if (latestDayFile != null && latestDayFile.length() < MAX_FILE_BYTES) {
                    latestDayFile
                } else {
                    var suffix = System.currentTimeMillis()
                    var candidate = File(dir, "$prefix-$suffix.txt")
                    while (candidate.exists()) {
                        suffix++
                        candidate = File(dir, "$prefix-$suffix.txt")
                    }
                    candidate
                }
                cachedDay = day
                cachedLogFile = nextFile
                nextFile
            }
            val safeMessage = escapeLogField(redact(message))
            val detail = error?.let { " | stack=" + escapeLogField(redact(Log.getStackTraceString(it))) }.orEmpty()
            val safeComponent = escapeLogField(redact(component).take(80))
            val safeThread = escapeLogField(sourceThread)
            val line = stamp.get().format(Date()) + " [" + level + "] [" + safeComponent + "] [" +
                safeThread + "] " + safeMessage + detail
            val priority = when (level) {
                "ERROR" -> Log.ERROR
                "WARN" -> Log.WARN
                else -> Log.INFO
            }
            Log.println(priority, TAG, line)
            file.appendText(line + "\n")
            if (file.length() >= MAX_FILE_BYTES) {
                cachedDay = null
                cachedLogFile = null
            }
        }.onFailure { Log.e(TAG, "Unable to persist diagnostic log", it) }
    }

    private fun escapeLogField(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
        .replace(controlCharacterRegex) { match ->
            "\\u%04x".format(match.value[0].code)
        }

    private fun redact(value: String): String = value
        .replace(
            privateKeyRegex,
            "[REDACTED PRIVATE KEY]"
        )
        .replace(
            credentialUrlRegex,
            "$1[REDACTED]@"
        )
        .replace(
            commandSecretRegex,
            "$1[REDACTED]"
        )
        .replace(
            headerSecretRegex,
            "$1[REDACTED]"
        )
        .replace(
            assignmentSecretRegex,
            "$1$2[REDACTED]"
        )
        .replace(querySecretRegex, "$1[REDACTED]")
        .replace(bearerRegex, "Bearer [REDACTED]")
        .replace(
            jsonSecretRegex,
            "$1[REDACTED]$3"
        )
        .replace(
            providerKeyRegex,
            "[REDACTED API KEY]"
        )

    private fun pruneOldLogs() {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 60L * 60L * 1000L
        val files = directory?.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        files.filter { it.lastModified() < cutoff }.forEach { it.delete() }
        var retainedBytes = files.filter { it.exists() }.sumOf { it.length() }
        files.filter { it.exists() }.sortedBy { it.lastModified() }.forEach { file ->
            if (retainedBytes > MAX_TOTAL_BYTES) {
                retainedBytes -= file.length()
                file.delete()
            }
        }
    }
}

class OreshnikApplication : Application() {
    /**
     * Conversation storage is process-scoped. Agent tasks can outlive MainActivity, so Activity
     * recreation must reuse the same Room connection and serialized stores instead of racing
     * duplicate Activity-owned instances against the same transcript.
     */
    internal val agentDatabase: AgentDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Room.databaseBuilder(applicationContext, AgentDatabase::class.java, "ai_cn_agent.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
    }
    internal val roomStoreMirror: RoomStoreMirror by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        RoomStoreMirror(agentDatabase)
    }
    internal val conversationSessionStore: ConversationSessionStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ConversationSessionStore(applicationContext, roomStoreMirror)
    }
    internal val taskRunStore: com.cndrih.oreshnik.data.TaskRunStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        com.cndrih.oreshnik.data.TaskRunStore(applicationContext, roomStoreMirror)
    }
    /** MCP SDK clients live at process scope so account sessions survive Activity recreation. */
    internal val mcpSdkConnectionManager: McpSdkConnectionManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        McpSdkConnectionManager()
    }

    /** Shared system-memory policy used by build and decompile child processes. */
    val adaptiveResourceManager: AdaptiveResourceManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AdaptiveResourceManager(this)
    }

    /** Durable run history is shared, while live execution state is isolated per conversation. */
    private val _taskRuns = MutableStateFlow<List<TaskRun>>(emptyList())
    val taskRuns: StateFlow<List<TaskRun>> = _taskRuns.asStateFlow()
    internal val taskRunWriteMutex = Mutex()
    private val agentRecoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agentTaskRegistry = AgentTaskRegistry(AgentTaskRegistry.DEFAULT_MAX_CONCURRENT)
    private val idleFollowUpGate = AgentTaskFollowUpGate()

    @Volatile private var visibleConversationKey: String? = null

    internal fun publishTaskRuns(snapshot: List<TaskRun>) {
        _taskRuns.value = snapshot.sortedByDescending { it.startedAt }.take(50)
    }

    private fun executionKey(sessionId: String?, incognito: Boolean): String =
        if (incognito) AgentTaskExecutionState.INCOGNITO_KEY else "session:${sessionId.orEmpty()}"

    /** Called whenever Chat navigation selects a conversation. */
    internal fun setVisibleConversation(sessionId: String?, incognito: Boolean) {
        val key = executionKey(sessionId, incognito)
        visibleConversationKey = key
        val progress = agentTaskRegistry.find(key)?.progress
        foregroundActivity?.get()?.let { activity ->
            activity.runOnUiThread {
                if (visibleConversationKey == key) activity.renderAgentProgress(progress)
            }
        }
    }

    /** Task coroutine context takes precedence over the selected conversation. */
    internal fun currentAgentExecution(): AgentTaskExecutionState? =
        AgentTaskExecutionContext.current() ?: visibleConversationKey?.let(agentTaskRegistry::find)

    internal fun isAgentExecutionVisible(execution: AgentTaskExecutionState): Boolean =
        visibleConversationKey == execution.key

    internal val maxConcurrentAgentTasks: Int
        get() = agentTaskRegistry.maxConcurrent

    /** Returns the conversation key used to isolate task state for a chat. */
    internal fun conversationKey(sessionId: String?, incognito: Boolean): String =
        executionKey(sessionId, incognito)

    /**
     * Explains why a new task cannot start in this conversation, or null when it can.
     * Kept separate from registration so the UI can reject a submission before mutating the
     * transcript with a user message and placeholder.
     */
    internal fun taskStartRejection(sessionId: String?, incognito: Boolean): AgentTaskRegistration? {
        val key = executionKey(sessionId, incognito)
        agentTaskRegistry.find(key)?.let { return AgentTaskRegistration.ConversationBusy(it) }
        if (agentTaskRegistry.registeredCount() >= agentTaskRegistry.maxConcurrent) {
            return AgentTaskRegistration.CapacityReached(
                agentTaskRegistry.registeredCount(),
                agentTaskRegistry.maxConcurrent
            )
        }
        return null
    }

    /** Register one independent task for a conversation. A task in another chat is unaffected. */
    internal fun createAgentExecution(
        sessionId: String?,
        incognito: Boolean,
        placeholderTimestamp: Long
    ): AgentTaskExecutionState {
        val execution = AgentTaskExecutionState(sessionId, incognito, placeholderTimestamp)
        return when (val result = agentTaskRegistry.tryRegister(execution)) {
            is AgentTaskRegistration.Started -> result.execution
            is AgentTaskRegistration.ConversationBusy ->
                throw IllegalStateException("A task is already running in this conversation.")
            is AgentTaskRegistration.CapacityReached ->
                throw IllegalStateException(
                    "Up to ${result.maxConcurrent} tasks can run at once. Wait for one to finish."
                )
        }
    }

    /** Index the task's stable run id so cancellation and recovery can resolve it without UI state. */
    internal fun bindAgentRunId(execution: AgentTaskExecutionState, runId: String?) {
        agentTaskRegistry.bindRunId(execution, runId)
    }

    internal fun findAgentExecutionByRunId(runId: String): AgentTaskExecutionState? =
        agentTaskRegistry.findByRunId(runId)

    internal fun removeAgentExecution(execution: AgentTaskExecutionState) {
        agentTaskRegistry.remove(execution)
    }

    internal fun hasActiveAgentTasks(): Boolean = agentTaskRegistry.hasActive()

    /** Number of tasks registered in this process, including one that is being started. */
    internal fun activeAgentTaskCount(): Int = agentTaskRegistry.registeredCount()

    internal fun activeAgentTaskPlaceholders(): Set<Long> = agentTaskRegistry.activePlaceholders()

    internal fun cancelActiveAgentTasks(reason: String) {
        agentTaskRegistry.cancelActive(reason)
    }

    /** Cancels a single task by run id; other conversations' tasks are unaffected. */
    internal fun cancelAgentTask(runId: String, reason: String): Boolean =
        agentTaskRegistry.cancel(runId, reason)

    /** App-level exception recovery is tied to the coroutine's task, never the selected chat. */
    val agentTaskScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { coroutineContext, failure ->
            if (failure !is CancellationException) {
                AppFileLogger.error("AgentCoroutine", "Uncaught process-scoped agent coroutine failure", failure)
                val failedExecution = coroutineContext[AgentTaskContextElement]?.state
                val runId = failedExecution?.runId
                if (failedExecution != null && !runId.isNullOrBlank()) {
                    val safeDetail = AppFileLogger.redactForDiagnostics(
                        failure.message ?: failure.javaClass.simpleName,
                        500
                    )
                    agentRecoveryScope.launch {
                        val failedRun = runCatching {
                            taskRunStore.failUnexpectedInRoom(runId, safeDetail)
                        }.onFailure { recoveryError ->
                            AppFileLogger.error("AgentCoroutine", "Could not persist unexpected task failure.", recoveryError)
                        }.getOrNull()
                        if (failedRun != null) {
                            withContext(Dispatchers.Main.immediate) {
                                failedExecution.job?.cancel(CancellationException("Agent task failed unexpectedly."))
                                clearAgentProgress(failedExecution.placeholderTimestamp)
                                failedExecution.followUpGate.closeAndDrain()
                                removeAgentExecution(failedExecution)
                                if (!hasActiveAgentTasks()) {
                                    com.cndrih.oreshnik.notifications.AgentTaskForegroundService.stop(applicationContext)
                                }
                                refreshForegroundChat()
                            }
                        }
                    }
                }
            }
        }
    )

    /** Compatibility accessors resolve the coroutine task first, then the visible conversation. */
    var activeAgentTask: Job?
        get() = currentAgentExecution()?.job
        set(value) { currentAgentExecution()?.job = value }

    var activeAgentRunId: String?
        get() = currentAgentExecution()?.runId
        set(value) { currentAgentExecution()?.runId = value }

    var activeAgentPlaceholderTimestamp: Long?
        get() = currentAgentExecution()?.placeholderTimestamp
        set(value) { currentAgentExecution()?.placeholderTimestamp = value ?: 0L }

    var activeAgentSessionId: String?
        get() = currentAgentExecution()?.sessionId
        set(value) { currentAgentExecution()?.sessionId = value }

    var activeAgentIncognito: Boolean
        get() = currentAgentExecution()?.incognito ?: false
        set(value) { currentAgentExecution()?.incognito = value }

    val activeAgentProgress: AgentTaskProgress?
        get() = currentAgentExecution()?.progress

    /** Publish progress to the exact task that owns the placeholder. */
    @Synchronized
    fun updateAgentProgress(
        placeholderTimestamp: Long,
        title: String,
        detail: String = "",
        completedUnits: Long? = null,
        totalUnits: Long? = null,
        etaMillis: Long? = null,
        newOperation: Boolean = false
    ) {
        val execution = AgentTaskExecutionContext.current()
            ?: agentTaskRegistry.snapshot().firstOrNull { it.placeholderTimestamp == placeholderTimestamp }
            ?: return
        if (execution.placeholderTimestamp != placeholderTimestamp) return
        val now = SystemClock.elapsedRealtime()
        val previous = if (newOperation) null else execution.progress?.takeIf {
            it.placeholderTimestamp == placeholderTimestamp && it.title == title
        }
        val startedAt = previous?.startedAtElapsedRealtime ?: now
        val measuredPercent = if (completedUnits != null && totalUnits != null && totalUnits > 0L) {
            ((completedUnits.coerceAtLeast(0L).toDouble() / totalUnits.toDouble()) * 100.0)
                .toInt().coerceIn(0, 100)
        } else null
        val percent = measuredPercent?.let { current ->
            maxOf(current, previous?.percent ?: current)
        } ?: previous?.percent
        val elapsed = (now - startedAt).coerceAtLeast(0L)
        val estimatedRemaining = etaMillis?.takeIf { it > 0L }
            ?: percent?.takeIf { it in 1..98 }?.let { value ->
                ((elapsed.toDouble() / value) * (100 - value)).toLong().coerceAtLeast(0L)
            }
        val snapshot = AgentTaskProgress(
            placeholderTimestamp = placeholderTimestamp,
            title = title.take(100),
            detail = detail.take(180),
            percent = percent,
            etaMillis = estimatedRemaining,
            startedAtElapsedRealtime = startedAt,
            updatedAtElapsedRealtime = now
        )
        execution.progress = snapshot
        if (previous == null || previous.percent != snapshot.percent ||
            previous.detail != snapshot.detail || now - execution.lastProgressDiagnosticAt >= 5_000L
        ) {
            execution.lastProgressDiagnosticAt = now
            AppFileLogger.functionEvent(
                "AgentProgress", "update", "VISIBLE",
                "title=${snapshot.title} percent=${snapshot.percent ?: "indeterminate"} " +
                    "etaAvailable=${snapshot.etaMillis != null} elapsedMs=$elapsed"
            )
        }
        if (isAgentExecutionVisible(execution)) {
            foregroundActivity?.get()?.let { activity ->
                activity.runOnUiThread {
                    if (isAgentExecutionVisible(execution)) activity.renderAgentProgress(snapshot)
                }
            }
        }
    }

    @Synchronized
    fun clearAgentProgress(placeholderTimestamp: Long) {
        val execution = AgentTaskExecutionContext.current()
            ?: agentTaskRegistry.snapshot().firstOrNull { it.placeholderTimestamp == placeholderTimestamp }
            ?: return
        val current = execution.progress
        if (current?.placeholderTimestamp != placeholderTimestamp) return
        execution.progress = null
        AppFileLogger.functionEvent("AgentProgress", "clear", "COMPLETE", "elapsedMs=" +
            (SystemClock.elapsedRealtime() - current.startedAtElapsedRealtime).coerceAtLeast(0L))
        if (isAgentExecutionVisible(execution)) {
            foregroundActivity?.get()?.let { activity ->
                activity.runOnUiThread {
                    if (isAgentExecutionVisible(execution)) activity.renderAgentProgress(null)
                }
            }
        }
    }

    internal val agentTaskFollowUpGate: AgentTaskFollowUpGate
        get() = currentAgentExecution()?.followUpGate ?: idleFollowUpGate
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

    fun refreshForegroundChat(
        taskSessionId: String?,
        taskWasIncognito: Boolean,
        completedTaskMessages: List<ChatMessage>,
        placeholderTimestamp: Long
    ) {
        val activity = foregroundActivity?.get() ?: return
        // The process-scoped task owns the final transcript snapshot. Pass it to the foreground
        // Activity so it can reconcile the exact placeholder even for ephemeral incognito chats.
        val completedSnapshot = completedTaskMessages.toList()
        activity.runOnUiThread {
            activity.onAgentTaskFinished(
                taskSessionId,
                taskWasIncognito,
                completedSnapshot,
                placeholderTimestamp
            )
        }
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        adaptiveResourceManager.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        adaptiveResourceManager.onLowMemory()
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
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "CREATED",
                    "restoring=${savedInstanceState != null}")
            }
            override fun onActivityStarted(activity: android.app.Activity) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "STARTED")
            }
            override fun onActivityResumed(activity: android.app.Activity) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "RESUMED")
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "PAUSED")
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "STOPPED")
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "SAVE_STATE")
            }
            override fun onActivityDestroyed(activity: android.app.Activity) {
                AppFileLogger.functionEvent("Lifecycle", activity.javaClass.simpleName, "DESTROYED",
                    "finishing=${activity.isFinishing} changingConfig=${activity.isChangingConfigurations}")
            }
        })
        AppFileLogger.info("Application", "Oreshnik application process initialized")
    }
}
