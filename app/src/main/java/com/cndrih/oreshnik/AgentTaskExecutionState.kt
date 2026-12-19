package com.cndrih.oreshnik

import android.widget.LinearLayout
import android.widget.TextView
import com.cndrih.oreshnik.data.AgentTaskFollowUpGate
import com.cndrih.oreshnik.data.AgentTaskProgress
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Mutable execution/UI state for one conversation turn. It is never shared with another
 * conversation; the coroutine context element keeps helper access stable across dispatcher hops.
 */
internal class AgentTaskExecutionState(
    @Volatile var sessionId: String?,
    @Volatile var incognito: Boolean,
    @Volatile var placeholderTimestamp: Long
) {
    val key: String = if (incognito) INCOGNITO_KEY else "session:${sessionId.orEmpty()}"
    val followUpGate = AgentTaskFollowUpGate()
    val liveSteps: MutableList<String> = CopyOnWriteArrayList()
    val streamBuffer = StringBuilder()

    @Volatile var job: Job? = null
    @Volatile var runId: String? = null
    @Volatile var liveStartedAt: Long = 0L
    @Volatile var liveStepLabel: TextView? = null
    @Volatile var liveSheetRefresh: (() -> Unit)? = null
    @Volatile var liveAnswer: LinearLayout? = null
    @Volatile var progress: AgentTaskProgress? = null
    @Volatile var lastProgressDiagnosticAt: Long = 0L

    companion object {
        const val INCOGNITO_KEY = "incognito"
    }
}

/** Per-coroutine task pointer, propagated across kotlinx.coroutines dispatcher changes. */
internal object AgentTaskExecutionContext {
    private val local = ThreadLocal<AgentTaskExecutionState?>()

    fun current(): AgentTaskExecutionState? = local.get()

    fun install(state: AgentTaskExecutionState?): AgentTaskExecutionState? {
        val previous = local.get()
        if (state == null) local.remove() else local.set(state)
        return previous
    }
}

internal class AgentTaskContextElement(
    val state: AgentTaskExecutionState
) : ThreadContextElement<AgentTaskExecutionState?>,
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgentTaskContextElement>

    override fun updateThreadContext(context: CoroutineContext): AgentTaskExecutionState? =
        AgentTaskExecutionContext.install(state)

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: AgentTaskExecutionState?
    ) {
        AgentTaskExecutionContext.install(oldState)
    }
}
