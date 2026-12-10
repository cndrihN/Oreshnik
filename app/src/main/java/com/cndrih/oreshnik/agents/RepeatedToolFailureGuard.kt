package com.cndrih.oreshnik.agents

/**
 * Stops an agent task from burning model rounds by repeating the same deterministic tool failure.
 *
 * Failure sequences are tracked per tool. A successful/different tool must not erase another
 * tool's failure history; only a success/reset for that same tool (or an explicit global reset)
 * clears its sequence.
 */
internal class RepeatedToolFailureGuard(
    val maxConsecutiveIdenticalFailures: Int = DEFAULT_MAX_CONSECUTIVE_IDENTICAL_FAILURES
) {
    private data class FailureState(val signature: String, val count: Int)
    private val failuresByTool = mutableMapOf<String, FailureState>()

    init {
        require(maxConsecutiveIdenticalFailures >= 1) {
            "The repeated-tool-failure limit must be at least one."
        }
    }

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
        const val DEFAULT_MAX_CONSECUTIVE_IDENTICAL_FAILURES = 3
        private const val MAX_SIGNATURE_OUTPUT_CHARS = 500
        private val GENERIC_FAILURE_CODES = setOf("command_failed", "execution_failed")
    }
}
