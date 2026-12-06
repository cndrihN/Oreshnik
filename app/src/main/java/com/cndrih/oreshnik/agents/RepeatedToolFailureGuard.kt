package com.cndrih.oreshnik.agents

/**
 * Stops an agent task from burning model rounds by repeating the exact same failed tool call.
 *
 * The signature uses the tool name and a bounded, whitespace-normalized prefix of the tool
 * failure. Successful or non-error calls reset the counter from the caller.
 */
internal class RepeatedToolFailureGuard(
    val maxConsecutiveIdenticalFailures: Int = DEFAULT_MAX_CONSECUTIVE_IDENTICAL_FAILURES
) {
    private var lastSignature: String? = null
    private var consecutiveFailures = 0

    init {
        require(maxConsecutiveIdenticalFailures >= 1) {
            "The repeated-tool-failure limit must be at least one."
        }
    }

    fun recordFailure(toolName: String, failureOutput: String): Int {
        val normalizedTool = toolName.trim().lowercase()
        val normalizedOutput = failureOutput
            .lineSequence()
            .take(4)
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_SIGNATURE_OUTPUT_CHARS)

        if (normalizedTool.isBlank() || normalizedOutput.isBlank()) {
            reset()
            return 0
        }

        val signature = "$normalizedTool\\u001f$normalizedOutput"
        if (signature == lastSignature) {
            consecutiveFailures++
        } else {
            lastSignature = signature
            consecutiveFailures = 1
        }
        return consecutiveFailures
    }

    fun reset() {
        lastSignature = null
        consecutiveFailures = 0
    }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_IDENTICAL_FAILURES = 3
        private const val MAX_SIGNATURE_OUTPUT_CHARS = 500
    }
}
