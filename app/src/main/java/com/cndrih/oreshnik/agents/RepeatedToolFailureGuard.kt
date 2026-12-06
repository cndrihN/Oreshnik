package com.cndrih.oreshnik.agents

/**
 * Stops an agent task from burning model rounds by repeating the same deterministic tool failure.
 *
 * Structured domain errors use their stable error code, so changing paths or diagnostic detail
 * does not reset the guard. Generic process failures still include the normalized first output
 * line so unrelated command errors are not treated as identical.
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
            reset()
            return 0
        }

        val signatureDetail = if (normalizedCode.isNotBlank() && normalizedCode !in GENERIC_FAILURE_CODES) {
            "code=$normalizedCode"
        } else {
            "code=$normalizedCode|message=$normalizedOutput"
        }
        val signature = "$normalizedTool|$signatureDetail"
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
        private val GENERIC_FAILURE_CODES = setOf("command_failed", "execution_failed")
    }
}
