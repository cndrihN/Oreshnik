package com.cndrih.oreshnik.agents

/**
 * Tracks consecutive failures independently for each tool so recovery hints can become more
 * specific without imposing a fixed retry cutoff. The task's overall step budget and Stop action
 * remain the resource/cancellation boundaries.
 */
internal class RepeatedToolFailureGuard {
    private data class FailureState(val signature: String, val count: Int)
    private val failuresByTool = mutableMapOf<String, FailureState>()

    fun recordFailure(
        toolName: String,
        failureOutput: String,
        failureCode: String? = null
    ): Int {
        val normalizedTool = toolName.trim().lowercase()
        val normalizedCode = failureCode.orEmpty().trim().lowercase()
        val normalizedOutput = failureOutput
            .lineSequence()
            .firstOrNull()
            .orEmpty()
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_SIGNATURE_OUTPUT_CHARS)

        if (normalizedTool.isBlank() || (normalizedCode.isBlank() && normalizedOutput.isBlank())) {
            reset(normalizedTool)
            return 0
        }

        val signatureDetail = if (normalizedCode.isNotBlank() && normalizedCode !in GENERIC_FAILURE_CODES) {
            "code=$normalizedCode"
        } else {
            "code=$normalizedCode|message=$normalizedOutput"
        }
        val previous = failuresByTool[normalizedTool]
        val count = if (previous?.signature == signatureDetail) previous.count + 1 else 1
        failuresByTool[normalizedTool] = FailureState(signatureDetail, count)
        return count
    }

    /** Reset one tool's sequence; null/blank deliberately resets all task-scoped sequences. */
    fun reset(toolName: String? = null) {
        val normalizedTool = toolName?.trim()?.lowercase()
        if (normalizedTool.isNullOrBlank()) failuresByTool.clear()
        else failuresByTool.remove(normalizedTool)
    }

    companion object {
        private const val MAX_SIGNATURE_OUTPUT_CHARS = 500
        private val GENERIC_FAILURE_CODES = setOf("command_failed", "execution_failed")
    }
}
