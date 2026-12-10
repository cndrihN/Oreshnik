package com.cndrih.oreshnik.tools

import android.content.Context
import android.os.Build
import android.system.Os
import com.cndrih.oreshnik.AppFileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Downloads and installs one additional Android executable after the caller obtains the normal
 * in-app approval. The install is private to Oreshnik, SHA-256 checked, path-confined, ABI checked
 * and executed with explicit probe arguments before it becomes visible to Workspace commands.
 */
class WorkspaceToolInstallTool(context: Context) : AgentTool {
    private val app = context.applicationContext
    private val store = WorkspaceInstalledToolStore(app)

    override val descriptor = ToolDescriptor(
        id = "workspace_tool_install",
        name = "Install an additional Workspace command",
        description = "Download and install a missing Android/Android-Bionic command into Oreshnik's private runtimes/custom-tools folder. Every install requires explicit user approval. Supply name, version, official HTTPS release URL, exact SHA-256 checksum, archive_format (raw, zip or tar.gz), executable_path (relative path inside archive; for raw files use the downloaded filename), and test_args (non-empty array such as [\"--version\"]). Oreshnik verifies the URL domain and final redirect, download size, SHA-256, archive traversal/link safety, Android ABI, executable path and the actual probe exit code before registering the command. Never install binaries into a project folder or from an untrusted/shortened URL.",
        permissionLabel = "Download and install an additional executable into Oreshnik's private runtime folder",
        requiresNetwork = true
    )

    override suspend fun execute(request: ToolRequest): ToolResult = withContext(Dispatchers.IO) {
        var staging: File? = null
        var downloaded: File? = null
        try {
            currentCoroutineContext().ensureActive()
            val name = request.arguments["name"].orEmpty().trim()
            val version = request.arguments["version"].orEmpty().trim()
            val urlText = request.arguments["url"].orEmpty().trim()
            val digestExpected = request.arguments["sha256"].orEmpty().trim().lowercase()
            val format = request.arguments["archive_format"].orEmpty().trim().lowercase()
            val executablePathRaw = request.arguments["executable_path"].orEmpty().trim()
            val testArgs = parseTestArgs(request.arguments["test_args"].orEmpty())

            require(COMMAND_NAME.matches(name)) { "Tool name must be a simple command name (letters, numbers, dot, underscore or hyphen)." }
            require(version.isNotBlank() && VERSION.matches(version)) { "Provide a simple version label (letters, numbers, dot, underscore, plus or hyphen)." }
            require(digestExpected.matches(SHA256)) { "A valid 64-character SHA-256 checksum is required." }
            require(format in ARCHIVE_FORMATS) { "archive_format must be raw, zip or tar.gz." }
            require(testArgs.isNotEmpty()) { "Provide harmless test_args, for example [\"--version\"]. The executable is not registered without a successful probe." }

            val releaseUrl = validateOfficialHttpsUrl(urlText)
            val executablePath = normalizeRelativePath(
                executablePathRaw.ifBlank { if (format == "raw") name else "bin/" + name }
            )
            val toolRoot = store.root
            val stagingRoot = File(toolRoot, ".staging-" + UUID.randomUUID())
            staging = stagingRoot
            require(stagingRoot.mkdirs() || stagingRoot.isDirectory) { "Unable to create private runtime staging folder." }

            val tempDownload = File(app.cacheDir, "oreshnik-tool-" + UUID.randomUUID() + ".part")
            downloaded = tempDownload
            val actualDigest = downloadAndHash(releaseUrl, tempDownload, request)
            require(MessageDigest.isEqual(actualDigest.toByteArray(Charsets.US_ASCII), digestExpected.toByteArray(Charsets.US_ASCII))) {
                "SHA-256 mismatch. The downloaded bytes do not match the supplied release checksum; nothing was installed."
            }
            AppFileLogger.info("WorkspaceToolInstall", "Verified download checksum for command=" + name + " bytes=" + tempDownload.length())

            when (format) {
                "raw" -> {
                    val target = resolveInside(stagingRoot, executablePath)
                    target.parentFile?.let { require(it.mkdirs() || it.isDirectory) { "Unable to create executable folder." } }
                    tempDownload.copyTo(target, overwrite = false)
                }
                "zip" -> extractZip(tempDownload, stagingRoot)
                "tar.gz" -> extractTarGz(tempDownload, stagingRoot)
            }

            currentCoroutineContext().ensureActive()
            val executable = resolveInside(stagingRoot, executablePath)
            require(executable.isFile) {
                "The executable_path '" + executablePath + "' was not found in the downloaded release. Nothing was installed."
            }
            validateAndroidExecutable(executable)
            try {
                Os.chmod(executable.absolutePath, EXECUTABLE_MODE)
            } catch (error: Exception) {
                throw IOException("Unable to mark the downloaded command executable.", error)
            }
            require(executable.canExecute()) { "The downloaded file is not executable on this Android device." }

            request.onProgress?.invoke(ToolProgressUpdate(
                "Testing downloaded command",
                name + " " + version + " · running the supplied harmless probe",
                newOperation = true
            ))
            val probe = runProbe(executable, testArgs, stagingRoot)
            require(probe.first) {
                "The downloaded command failed its required probe (exit " + probe.second.first + "): " +
                    probe.second.second + ". It was not registered."
            }

            val installParent = File(toolRoot, name)
            require(installParent.mkdirs() || installParent.isDirectory) { "Unable to create private install folder." }
            val installDirectory = File(installParent, version + "-" + digestExpected.take(12))
            if (installDirectory.exists()) {
                require(installDirectory.deleteRecursively()) { "Unable to replace a previous staged install of this exact version." }
            }
            check(stagingRoot.renameTo(installDirectory)) {
                "The tested executable could not be published atomically to the private runtime folder."
            }
            staging = null
            store.register(name, version, digestExpected, installDirectory, executablePath)
            val registered = store.resolve(name)
            require(registered != null) { "The installed command was not resolvable after registration." }

            request.onProgress?.invoke(ToolProgressUpdate(
                "Additional command installed",
                name + " · " + Build.SUPPORTED_ABIS.firstOrNull().orEmpty() + " · verified and tested",
                completedUnits = 1,
                totalUnits = 1
            ))
            ToolResult(
                true,
                "Installed and tested '" + name + "' (" + version + ") for Android ABI " +
                    (Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown") + ". SHA-256 verified. Executable: " +
                    registered.absolutePath + ". The command is now available through workspace_command_run as command=" +
                    name + ". The project workspace was not changed."
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppFileLogger.warn("WorkspaceToolInstall", "Additional command installation failed.", error)
            ToolResult(false, error.message ?: "The additional command could not be installed.", "tool_install_failed")
        } finally {
            downloaded?.let { runCatching { it.delete() } }
            staging?.let { runCatching { if (it.exists()) it.deleteRecursively() } }
        }
    }

    private fun parseTestArgs(raw: String): List<String> {
        val array = runCatching { JSONArray(raw) }.getOrElse {
            throw IllegalArgumentException("test_args must be a JSON array of individual strings.")
        }
        require(array.length() in 1..24) { "test_args must contain between 1 and 24 arguments." }
        return (0 until array.length()).map { index ->
            val value = array.opt(index)
            require(value is String && value.length <= 500 && value.none { it.code == 0 }) {
                "Every test_args value must be a string of at most 500 characters."
            }
            value
        }
    }

    private fun validateOfficialHttpsUrl(value: String): URL {
        val parsed = URL(value)
        require(parsed.protocol.equals("https", ignoreCase = true) && parsed.userInfo == null) {
            "Only direct HTTPS release URLs without embedded credentials are allowed."
        }
        require(isOfficialHost(parsed.host)) {
            "The download host is not on Oreshnik's official release allow-list."
        }
        return parsed
    }

    private fun isOfficialHost(hostValue: String): Boolean {
        val host = hostValue.lowercase().trimEnd('.')
        return host == "github.com" || host.endsWith(".github.com") ||
            host == "githubusercontent.com" || host.endsWith(".githubusercontent.com") ||
            host in setOf(
                "dl.google.com",
                "storage.googleapis.com",
                "nodejs.org",
                "go.dev",
                "static.rust-lang.org",
                "download.oracle.com",
                "repo.maven.apache.org",
                "releases.hashicorp.com"
            )
    }

    private suspend fun downloadAndHash(initialUrl: URL, destination: File, request: ToolRequest): String {
        var currentUrl = initialUrl
        for (redirectCount in 0..MAX_REDIRECTS) {
            require(currentUrl.protocol.equals("https", ignoreCase = true) && isOfficialHost(currentUrl.host)) {
                "Every download and redirect must remain on an official HTTPS release host."
            }
            val connection = currentUrl.openConnection() as? HttpURLConnection
                ?: throw IOException("The release URL did not produce an HTTP connection.")
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.setRequestProperty("User-Agent", "Oreshnik-Workspace-Tool-Installer/1")
                connection.connect()
                val responseCode = connection.responseCode
                if (responseCode in 300..399) {
                    require(redirectCount < MAX_REDIRECTS) { "The release URL exceeded the redirect limit." }
                    val location = connection.getHeaderField("Location")
                        ?: throw IOException("The release server returned a redirect without a Location header.")
                    val redirected = URL(currentUrl, location)
                    require(redirected.protocol.equals("https", ignoreCase = true) && isOfficialHost(redirected.host)) {
                        "The release redirected outside Oreshnik's official HTTPS host allow-list."
                    }
                    currentUrl = redirected
                    continue
                }
                require(responseCode in 200..299) { "Release server returned HTTP " + responseCode + "." }
                val declaredSize = connection.contentLengthLong
                require(declaredSize <= MAX_DOWNLOAD_BYTES) {
                    "The release exceeds Oreshnik's 128 MB download limit."
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                connection.inputStream.use { input ->
                    BufferedInputStream(input).use { buffered ->
                        BufferedOutputStream(FileOutputStream(destination)).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = buffered.read(buffer)
                                if (read < 0) break
                                total += read
                                require(total <= MAX_DOWNLOAD_BYTES) {
                                    "The downloaded release exceeds Oreshnik's size limit."
                                }
                                digest.update(buffer, 0, read)
                                output.write(buffer, 0, read)
                                request.onProgress?.invoke(ToolProgressUpdate(
                                    "Downloading additional command",
                                    destination.name.take(80),
                                    total,
                                    declaredSize.takeIf { it > 0 },
                                    newOperation = total == read.toLong()
                                ))
                            }
                            output.flush()
                        }
                    }
                }
                require(total > 0) { "The release server returned an empty file." }
                return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("The release redirect limit was exceeded.")
    }

    private fun extractZip(archive: File, stagingRoot: File) {
        var totalExpanded = 0L
        var entries = 0
        ZipArchiveInputStream(BufferedInputStream(FileInputStream(archive))).use { input ->
            while (true) {
                val entry = input.nextZipEntry ?: break
                entries++
                require(entries <= MAX_ARCHIVE_ENTRIES) { "The release archive contains too many entries." }
                require(!entry.isUnixSymlink) { "Symbolic links are not permitted in downloaded tool archives." }
                val target = resolveInside(stagingRoot, normalizeRelativePath(entry.name))
                if (entry.isDirectory) {
                    require(target.mkdirs() || target.isDirectory) { "Unable to create an archive directory." }
                } else {
                    val parent = target.parentFile ?: throw IOException("Archive entry has no parent folder.")
                    require(parent.mkdirs() || parent.isDirectory) { "Unable to create an archive output folder." }
                    val remaining = MAX_EXPANDED_BYTES - totalExpanded
                    require(remaining > 0) { "The expanded tool archive is too large." }
                    totalExpanded += copyBounded(input, target, remaining)
                }
            }
        }
    }

    private fun extractTarGz(archive: File, stagingRoot: File) {
        var totalExpanded = 0L
        var entries = 0
        TarArchiveInputStream(GZIPInputStream(BufferedInputStream(FileInputStream(archive)))).use { input ->
            while (true) {
                val entry: TarArchiveEntry = input.nextTarEntry ?: break
                entries++
                require(entries <= MAX_ARCHIVE_ENTRIES) { "The release archive contains too many entries." }
                require(!entry.isSymbolicLink && !entry.isLink) {
                    "Symbolic and hard links are not permitted in downloaded tool archives."
                }
                require(entry.isDirectory || entry.isFile) { "Special device and socket entries are not permitted in tool archives." }
                val target = resolveInside(stagingRoot, normalizeRelativePath(entry.name))
                if (entry.isDirectory) {
                    require(target.mkdirs() || target.isDirectory) { "Unable to create an archive directory." }
                } else {
                    val parent = target.parentFile ?: throw IOException("Archive entry has no parent folder.")
                    require(parent.mkdirs() || parent.isDirectory) { "Unable to create an archive output folder." }
                    val remaining = MAX_EXPANDED_BYTES - totalExpanded
                    require(remaining > 0 && entry.size <= remaining) { "The expanded tool archive is too large." }
                    totalExpanded += copyBounded(input, target, remaining)
                }
            }
        }
    }

    private fun copyBounded(input: InputStream, target: File, limit: Long): Long {
        var written = 0L
        FileOutputStream(target).use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                written += read
                require(written <= limit) { "The expanded tool archive exceeds Oreshnik's size limit." }
                output.write(buffer, 0, read)
            }
            output.fd.sync()
        }
        return written
    }

    private fun normalizeRelativePath(pathValue: String): String {
        require(pathValue.isNotBlank() && !pathValue.startsWith("/") && !pathValue.contains('\\')) {
            "Archive and executable paths must be relative."
        }
        val rawSegments = pathValue.split('/').filter { it.isNotBlank() }
        require(rawSegments.none { it == ".." }) {
            "Archive path contains an invalid traversal segment."
        }
        val segments = rawSegments.filterNot { it == "." }
        require(segments.isNotEmpty()) {
            "Archive path must identify a file or directory inside the runtime folder."
        }
        require(segments.size <= 32 && segments.all { it.length <= 200 && !it.contains(':') }) {
            "Archive path contains an invalid or excessively long component."
        }
        return segments.joinToString("/")
    }

    private fun resolveInside(base: File, relative: String): File {
        val target = File(base, normalizeRelativePath(relative)).canonicalFile
        require(target.toPath().startsWith(base.canonicalFile.toPath()) && target != base.canonicalFile) {
            "Archive entry escapes the private staging directory."
        }
        return target
    }

    private fun validateAndroidExecutable(file: File) {
        FileInputStream(file).use { input ->
            val header = ByteArray(20)
            val count = input.read(header)
            require(count >= 4) { "The selected executable is empty or truncated." }
            val isElf = header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
            if (!isElf) {
                val prefix = header.copyOf(minOf(count, header.size)).toString(Charsets.UTF_8)
                require(prefix.startsWith("#!/system/bin/sh") || prefix.startsWith("#!/system/bin/env")) {
                    "The selected file is not an Android ELF executable or an approved Android shell script."
                }
                return
            }
            require(count >= 20) { "The ELF header is truncated." }
            require(header[5].toInt() == 1) { "Only little-endian Android executables are supported." }
            val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
            val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val expectedMachine = when (primaryAbi) {
                "arm64-v8a" -> 183
                "x86_64" -> 62
                "armeabi-v7a" -> 40
                else -> throw IllegalArgumentException("Unsupported Android ABI: " + primaryAbi)
            }
            require(machine == expectedMachine) {
                "The binary architecture does not match this device's primary ABI (" + primaryAbi + ")."
            }
        }
    }

    private fun runProbe(executable: File, args: List<String>, directory: File): Pair<Boolean, Pair<Int, String>> {
        val output = File(app.cacheDir, "oreshnik-tool-probe-" + UUID.randomUUID() + ".log")
        var process: Process? = null
        try {
            val path = (listOf(executable.parentFile?.absolutePath.orEmpty()) +
                store.executableDirectories().map { it.absolutePath } +
                System.getenv("PATH").orEmpty().split(File.pathSeparator))
                .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val libraryPath = (listOf(File(directory, "lib").absolutePath, executable.parentFile?.absolutePath.orEmpty()) +
                store.libraryDirectories().map { it.absolutePath } +
                System.getenv("LD_LIBRARY_PATH").orEmpty().split(File.pathSeparator))
                .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            process = ProcessBuilder(listOf(executable.absolutePath) + args)
                .directory(directory)
                .redirectErrorStream(true)
                .redirectOutput(output)
                .apply {
                    environment()["HOME"] = File(app.filesDir, "runtime-home").absolutePath
                    environment()["TMPDIR"] = app.cacheDir.absolutePath
                    environment()["PATH"] = path
                    environment()["LD_LIBRARY_PATH"] = libraryPath
                }
                .start()
            val finished = process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false to (124 to "Probe timed out after " + PROBE_TIMEOUT_SECONDS + " seconds.")
            }
            val exit = process.exitValue()
            val outputText = if (output.isFile) output.readText().take(MAX_PROBE_OUTPUT_CHARS) else ""
            return (exit == 0) to (exit to outputText.ifBlank { "No probe output." })
        } finally {
            process?.let { if (it.isAlive) it.destroyForcibly() }
            runCatching { output.delete() }
        }
    }

    companion object {
        private const val MAX_DOWNLOAD_BYTES = 128L * 1024L * 1024L
        private const val MAX_EXPANDED_BYTES = 256L * 1024L * 1024L
        private const val MAX_ARCHIVE_ENTRIES = 12_000
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val MAX_REDIRECTS = 5
        private const val PROBE_TIMEOUT_SECONDS = 25L
        private const val MAX_PROBE_OUTPUT_CHARS = 4_000
        private const val EXECUTABLE_MODE = 493 // 0755
        private val COMMAND_NAME = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$")
        private val VERSION = Regex("^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}$")
        private val SHA256 = Regex("^[a-fA-F0-9]{64}$")
        private val ARCHIVE_FORMATS = setOf("raw", "zip", "tar.gz")
    }
}
