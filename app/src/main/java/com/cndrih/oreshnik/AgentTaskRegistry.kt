package com.cndrih.oreshnik

import kotlinx.coroutines.CancellationException

/** Outcome of registering a new task with the process-scoped coordinator. */
internal sealed class AgentTaskRegistration {
    data class Started(val execution: AgentTaskExecutionState) : AgentTaskRegistration()
    data class ConversationBusy(val execution: AgentTaskExecutionState) : AgentTaskRegistration()
    data class CapacityReached(val activeTasks: Int, val maxConcurrent: Int) : AgentTaskRegistration()
}

/**
 * Process-scoped coordinator for concurrent agent tasks.
 *
 * Every execution belongs to exactly one conversation key (a session id, or the incognito key)
 * and only one task may run per conversation. Independent conversations may run concurrently up
 * to [maxConcurrent]. Registered tasks are also indexed by their stable task run id, so callers
 * can resolve task ownership without consulting whichever chat the UI currently displays.
 */
internal class AgentTaskRegistry(val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT) {
    private val executionsByConversation = LinkedHashMap<String, AgentTaskExecutionState>()
    private val executionsByRunId = HashMap<String, AgentTaskExecutionState>()

    @Synchronized
    fun tryRegister(execution: AgentTaskExecutionState): AgentTaskRegistration {
        val existing = executionsByConversation[execution.key]
        if (existing != null && existing !== execution) {
            return AgentTaskRegistration.ConversationBusy(existing)
        }
        if (executionsByConversation.size >= maxConcurrent) {
            return AgentTaskRegistration.CapacityReached(executionsByConversation.size, maxConcurrent)
        }
        executionsByConversation[execution.key] = execution
        execution.runId?.takeIf { it.isNotBlank() }?.let { executionsByRunId[it] = execution }
        return AgentTaskRegistration.Started(execution)
    }

    @Synchronized
    fun bindRunId(execution: AgentTaskExecutionState, runId: String?) {
        val previous = execution.runId
        if (!previous.isNullOrBlank() && executionsByRunId[previous] === execution) {
            executionsByRunId.remove(previous)
        }
        execution.runId = runId
        if (!runId.isNullOrBlank()) executionsByRunId[runId] = execution
    }

    @Synchronized
    fun remove(execution: AgentTaskExecutionState): Boolean {
        val current = executionsByConversation[execution.key]
        if (current !== execution) return false
        executionsByConversation.remove(execution.key)
        val runId = execution.runId
        if (!runId.isNullOrBlank() && executionsByRunId[runId] === execution) {
            executionsByRunId.remove(runId)
        }
        return true
    }

    @Synchronized
    fun find(key: String): AgentTaskExecutionState? = executionsByConversation[key]

    @Synchronized
    fun findByRunId(runId: String): AgentTaskExecutionState? = executionsByRunId[runId]

    @Synchronized
    fun snapshot(): List<AgentTaskExecutionState> = executionsByConversation.values.toList()

    @Synchronized
    fun registeredCount(): Int = executionsByConversation.size

    @Synchronized
    fun activeCount(): Int = executionsByConversation.values.count { it.job?.isActive == true }

    @Synchronized
    fun hasActive(): Boolean = executionsByConversation.values.any { it.job?.isActive == true }

    @Synchronized
    fun activePlaceholders(): Set<Long> = executionsByConversation.values
        .filter { it.job?.isActive == true }
        .mapNotNull { it.placeholderTimestamp.takeIf { stamp -> stamp > 0L } }
        .toSet()

    @Synchronized
    fun cancelActive(reason: String) {
        executionsByConversation.values.forEach { execution ->
            execution.job?.takeIf { it.isActive }?.cancel(CancellationException(reason))
        }
    }

    /** Cancels exactly the task identified by its run id; other tasks keep running. */
    @Synchronized
    fun cancel(runId: String, reason: String): Boolean {
        val execution = executionsByRunId[runId] ?: return false
        val job = execution.job ?: return false
        if (!job.isActive) return false
        job.cancel(CancellationException(reason))
        return true
    }

    @Synchronized
    fun clear() {
        executionsByConversation.clear()
        executionsByRunId.clear()
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 3
    }
}
