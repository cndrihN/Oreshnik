package com.cndrih.oreshnik.tools

/**
 * Bounded, non-interactive stdin forwarding for supervised workspace processes.
 * Closing the pipe after writing is important: tools such as Python reading "-" need EOF.
 */
internal object WorkspaceCommandInput {
    const val MAX_STDIN_BYTES = 1024 * 1024

    fun encode(input: String?): ByteArray {
        val bytes = input.orEmpty().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_STDIN_BYTES) {
            "Standard input is ${bytes.size} bytes; the maximum supported input is 1 MiB."
        }
        return bytes
    }

    fun writeAndClose(process: Process, bytes: ByteArray) {
        require(bytes.size <= MAX_STDIN_BYTES) {
            "Standard input is ${bytes.size} bytes; the maximum supported input is 1 MiB."
        }
        process.outputStream.use { output ->
            if (bytes.isNotEmpty()) {
                output.write(bytes)
                output.flush()
            }
        }
    }
}
