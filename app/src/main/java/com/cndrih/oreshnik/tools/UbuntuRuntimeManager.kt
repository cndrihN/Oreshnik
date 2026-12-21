package com.cndrih.oreshnik.tools

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import com.cndrih.oreshnik.AppFileLogger
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/**
 * Owns the bundled Ubuntu userspace and its Android PRoot bridge.
 *
 * The XAPK carries the OBB. The OBB is treated as an immutable distribution archive;
 * executable files are prepared once in app-private storage and never executed in-place
 * from shared expansion storage.
 */
internal class UbuntuRuntimeManager(context: Context) {
    private val app = context.applicationContext
    val rootfs: File = File(app.filesDir, "runtimes/ubuntu")
    private val marker = File(rootfs, ".oreshnik-runtime-ready")
    private val nativeLibraryDirectory = File(app.applicationInfo.nativeLibraryDir)
    private val proot = File(nativeLibraryDirectory, "libproot_exec.so")
    private val prootLoader = File(nativeLibraryDirectory, "libproot-loader.so")
    private val resolverFile = File(app.cacheDir, "ubuntu-resolv.conf")
    val persistentLogDirectory: File = File(app.filesDir, "logs/ubuntu").apply { mkdirs() }
    val androidSdkRoot: File = File(rootfs, "opt/android-sdk")
    private val devShmDirectory: File = File(app.cacheDir, "ubuntu-dev-shm").apply {
        mkdirs()
        runCatching { Os.chmod(absolutePath, 0x3ff) }
    }
    // Supply readable PRoot-visible overflow IDs so Glycin can probe bwrap safely.
    private val prootCompatDirectory: File = File(app.cacheDir, "proot-compat").apply { mkdirs() }
    private val overflowUidFile: File = File(prootCompatDirectory, "overflowuid").apply {
        if (!isFile || readText() != "65534\n") writeText("65534\n")
        runCatching { Os.chmod(absolutePath, 0x1a4) }
    }
    private val overflowGidFile: File = File(prootCompatDirectory, "overflowgid").apply {
        if (!isFile || readText() != "65534\n") writeText("65534\n")
        runCatching { Os.chmod(absolutePath, 0x1a4) }
    }
    private val sha256Pattern = Regex("[a-f0-9]{64}")

    private fun obbFiles(): List<File> {
        // Android expansion files are limited to main + patch. Both files contain
        // consecutive bytes of one gzip/tar stream and are verified as one archive.
        @Suppress("DEPRECATION")
        val versionCode = app.packageManager.getPackageInfo(app.packageName, 0).versionCode
        val parts = app.assets.open("ubuntu-runtime.properties").bufferedReader().useLines { lines ->
            lines.firstOrNull { it.startsWith("archive_parts=") }
                ?.substringAfter('=')
                ?.toIntOrNull()
        } ?: 1 // Backward-compatible with older one-file runtime bundles.
        require(parts in 1..2) { "The bundled Ubuntu runtime declares an unsupported OBB part count: $parts." }
        val main = File(app.obbDir, "main.$versionCode.${app.packageName}.obb")
        val patch = File(app.obbDir, "patch.$versionCode.${app.packageName}.obb")
        return if (parts == 1) listOf(main) else listOf(main, patch)
    }

    private fun combinedObbInputStream(files: List<File>): SequenceInputStream =
        SequenceInputStream(Collections.enumeration(files.map(::FileInputStream)))

    private fun expectedSha256(): String {
        val value = app.assets.open("ubuntu-runtime.sha256").bufferedReader().use { it.readText() }
            .trim().substringBefore(' ').lowercase(Locale.ROOT)
        require(sha256Pattern.matches(value)) { "The bundled Ubuntu runtime checksum is invalid." }
        return value
    }

    fun isBundledPayloadPresent(): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
            runCatching { obbFiles().all { it.isFile && it.length() > 0L } && expectedSha256().isNotBlank() }.getOrDefault(false)

    private fun installedRuntimeSha256(): String? =
        runCatching { if (marker.isFile) marker.readText().trim() else null }.getOrNull()
            ?.takeIf { sha256Pattern.matches(it) }

    fun hasBundledRuntimeUpdate(): Boolean {
        val installed = installedRuntimeSha256() ?: return false
        val bundled = runCatching { expectedSha256() }.getOrNull() ?: return false
        return installed != bundled
    }

    fun isInstalled(): Boolean = installedRuntimeSha256() != null &&
        File(rootfs, "usr/bin/env").isFile &&
        File(rootfs, "usr/bin/python3").let { it.isFile || Files.isSymbolicLink(it.toPath()) } &&
        File(rootfs, "bin/bash").let { it.isFile || Files.isSymbolicLink(it.toPath()) } &&
        proot.isFile && proot.canExecute() && prootLoader.isFile && prootLoader.canExecute()

    fun installBundled(onProgress: ((String, Int, Int, Long) -> Unit)? = null): String {
        require(Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a") {
            "The bundled Ubuntu userspace currently supports Android ARM64 devices only."
        }
        require(proot.isFile && proot.canExecute()) {
            "The Android PRoot executable is missing from the APK native-library directory."
        }
        require(prootLoader.isFile && prootLoader.canExecute()) {
            "The Android PRoot loader is missing from the APK native-library directory."
        }

        synchronized(INSTALL_MONITOR) {
            val expected = expectedSha256()
            if (isInstalled()) {
                if (!hasBundledRuntimeUpdate()) {
                    onProgress?.invoke("Ubuntu runtime already prepared", 1, 1, 0L)
                    return "Ubuntu ARM64 runtime is already prepared and ready."
                }
                onProgress?.invoke("New Ubuntu base available; keeping installed packages and SDK", 1, 1, 0L)
                AppFileLogger.warn("UbuntuRuntime", "A newer Ubuntu base is bundled; automatic replacement was skipped to preserve user-installed packages and SDKs.")
                return "Your existing Ubuntu runtime and its APT, pip and Android SDK changes were preserved. A newer base is available, but it was not applied because replacing the root filesystem would erase those changes."
            }
            require(!rootfs.exists()) {
                "An existing Ubuntu root filesystem could not be validated. It was left untouched to protect installed packages and user data."
            }

            val archives = obbFiles()
            require(archives.all { it.isFile && it.length() > 0L }) {
                "One or more Ubuntu runtime OBB expansion files are missing. Install the complete Oreshnik XAPK so its APK and main/patch OBB files are installed together."
            }
            val archiveBytes = archives.sumOf { it.length() }

            val runtimeParent = rootfs.parentFile ?: error("Ubuntu runtime parent directory is unavailable.")
            runtimeParent.mkdirs()
            val declaredExpandedBytes = runCatching {
                app.assets.open("ubuntu-runtime.properties").bufferedReader().useLines { lines ->
                    lines.firstOrNull { it.startsWith("expanded_bytes=") }
                        ?.substringAfter('=')
                        ?.toLongOrNull()
                }
            }.getOrNull()
            // OBB data has already been placed by the XAPK installer, so it is
            // already reflected in usableSpace. Reserve space for the extracted
            // private rootfs plus a safety margin rather than double-counting OBB.
            val requiredBytes = declaredExpandedBytes?.let { (it * 12L / 10L) }
                ?: (archiveBytes * 5L)
            require(runtimeParent.usableSpace >= requiredBytes) {
                "Not enough private storage to prepare Ubuntu. Required approximately ${requiredBytes / (1024 * 1024)} MiB; available ${runtimeParent.usableSpace / (1024 * 1024)} MiB."
            }

            val staging = File(runtimeParent, "ubuntu.installing").apply {
                deleteRecursively()
                mkdirs()
            }
            val startNanos = System.nanoTime()
            val extractedBytes = AtomicLong(0L)
            var entries = 0
            val maxExpandedBytes = 12L * 1024L * 1024L * 1024L
            val maxEntries = 250_000
            val rootPath = staging.toPath().toAbsolutePath().normalize()
            val directoryModes = mutableListOf<Pair<File, Int>>()
            try {
                val archiveDigest = MessageDigest.getInstance("SHA-256")
                val digestingInput = DigestInputStream(combinedObbInputStream(archives), archiveDigest)
                val gzipInput = GZIPInputStream(BufferedInputStream(digestingInput, 128 * 1024), 128 * 1024)
                TarArchiveInputStream(gzipInput).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        entries++
                        require(entries <= maxEntries) { "Ubuntu OBB contains too many filesystem entries." }
                        val rawName = entry.name.replace('\\', '/').removePrefix("./").trimEnd('/')
                        if (rawName.isBlank()) continue
                        val relative = java.nio.file.Paths.get(rawName).normalize()
                        require(!relative.isAbsolute && relative.none { it.toString() == ".." }) {
                            "Unsafe Ubuntu runtime archive path: ${entry.name}"
                        }
                        val outputPath = rootPath.resolve(relative).normalize()
                        require(outputPath.startsWith(rootPath)) {
                            "Ubuntu runtime archive entry escapes its destination: ${entry.name}"
                        }
                        val output = outputPath.toFile()
                        requireNoSymlinkParents(rootPath, outputPath.parent)

                        when {
                            entry.isDirectory -> {
                                output.mkdirs()
                                directoryModes += output to (entry.mode and 0x1ff)
                            }
                            entry.isSymbolicLink -> {
                                val linkName = entry.linkName.replace('\\', '/')
                                if (!linkName.startsWith('/')) {
                                    val resolvedLink = outputPath.parent.resolve(linkName).normalize()
                                    require(resolvedLink.startsWith(rootPath)) {
                                        "Ubuntu runtime symbolic link escapes its root: ${entry.name} -> $linkName"
                                    }
                                }
                                output.parentFile?.mkdirs()
                                if (Files.exists(outputPath) || Files.isSymbolicLink(outputPath)) Files.delete(outputPath)
                                Os.symlink(linkName, output.absolutePath)
                            }
                            entry.isLink -> {
                                val linkName = entry.linkName.replace('\\', '/')
                                val targetRelative = java.nio.file.Paths.get(linkName.removePrefix("./")).normalize()
                                require(!targetRelative.isAbsolute && targetRelative.none { it.toString() == ".." }) {
                                    "Unsafe Ubuntu runtime hard link: ${entry.name} -> $linkName"
                                }
                                val target = rootPath.resolve(targetRelative).normalize()
                                require(target.startsWith(rootPath) && Files.isRegularFile(target)) {
                                    "Ubuntu runtime hard-link target is unavailable: ${entry.name} -> $linkName"
                                }
                                output.parentFile?.mkdirs()
                                Os.link(target.toString(), output.absolutePath)
                            }
                            entry.isFile -> {
                                output.parentFile?.mkdirs()
                                require(!Files.isSymbolicLink(outputPath)) {
                                    "Ubuntu archive attempts to replace an existing symbolic link: ${entry.name}"
                                }
                                FileOutputStream(output).use { stream ->
                                    val buffer = ByteArray(64 * 1024)
                                    var lastProgressBytes = extractedBytes.get()
                                    while (true) {
                                        val count = tar.read(buffer)
                                        if (count < 0) break
                                        val total = extractedBytes.addAndGet(count.toLong())
                                        require(total <= maxExpandedBytes) {
                                            "Ubuntu runtime expands beyond the supported 12 GiB safety limit."
                                        }
                                        stream.write(buffer, 0, count)
                                        if (total - lastProgressBytes >= 32L * 1024L * 1024L) {
                                            val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
                                            val estimatedTotal = maxOf(total, archiveBytes * 3L)
                                            val eta = ((estimatedTotal - total).coerceAtLeast(0L) * elapsedMs / total)
                                                .coerceAtMost(86_400_000L)
                                            onProgress?.invoke("Extracting ${entry.name} (${total / (1024L * 1024L)} MiB)", entries, maxEntries, eta)
                                            lastProgressBytes = total
                                        }
                                    }
                                }
                                Os.chmod(output.absolutePath, entry.mode and 0x1ff)
                            }
                            else -> throw IOException("Unsupported special file in Ubuntu runtime: ${entry.name}")
                        }

                        if (entries % 250 == 0) {
                            val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
                            val bytes = extractedBytes.get()
                            val estimatedTotal = maxOf(bytes, archiveBytes * 3L)
                            val eta = if (bytes > 0) ((estimatedTotal - bytes).coerceAtLeast(0L) * elapsedMs / bytes).coerceAtMost(86_400_000L) else 0L
                            onProgress?.invoke(entry.name, entries, maxEntries, eta)
                        }
                    }
                    // Tar can stop at its end marker before gzip reaches EOF. Drain the
                    // compressed stream so the digest covers every OBB byte and its trailer.
                    val drainBuffer = ByteArray(128 * 1024)
                    while (gzipInput.read(drainBuffer) != -1) { }
                }
                val actual = archiveDigest.digest().joinToString("") { "%02x".format(it) }
                require(actual == expected) {
                    "Ubuntu runtime OBB integrity check failed. Expected $expected but received $actual."
                }

                directoryModes.asReversed().forEach { (directory, mode) ->
                    if (directory.isDirectory && mode != 0) Os.chmod(directory.absolutePath, mode)
                }
                val tmp = File(staging, "tmp")
                tmp.mkdirs()
                Os.chmod(tmp.absolutePath, 0x3ff) // 01777
                File(staging, "root").mkdirs()
                File(staging, "root/.cache").mkdirs()
                File(staging, "root/.local").mkdirs()

                require(File(staging, "usr/bin/env").isFile &&
                    (File(staging, "usr/bin/python3").isFile || Files.isSymbolicLink(File(staging, "usr/bin/python3").toPath())) &&
                    (File(staging, "bin/bash").isFile || Files.isSymbolicLink(File(staging, "bin/bash").toPath()))) {
                    "Ubuntu root filesystem is incomplete; required shell, env or Python files are missing."
                }

                // Write the integrity marker before activation so the new runtime is never
                // visible as ready until every extraction and permission step has completed.
                File(staging, ".oreshnik-runtime-ready").writeText(expected)
                if (!staging.renameTo(rootfs)) {
                    throw IOException("Unable to activate the newly extracted Ubuntu runtime.")
                }
                onProgress?.invoke("Ubuntu ARM64 runtime prepared", entries, entries, 0L)
                AppFileLogger.info(
                    "UbuntuRuntime",
                    "Prepared Ubuntu ARM64 userspace: archiveBytes=$archiveBytes obbParts=${archives.size} extractedBytes=${extractedBytes.get()} entries=$entries sha256=$expected"
                )
                return "Ubuntu ARM64 runtime installed and verified. Extracted ${extractedBytes.get() / (1024 * 1024)} MiB across $entries entries."
            } catch (error: Exception) {
                staging.deleteRecursively()
                AppFileLogger.error("UbuntuRuntime", "Ubuntu runtime extraction failed", error)
                throw IOException("Unable to prepare the bundled Ubuntu runtime: ${error.message ?: error.javaClass.simpleName}", error)
            }
        }
    }

    fun prootExecutable(): File = proot

    /** Discover SDK executables from their native package directories, without manager-created PATH symlinks. */
    private fun androidSdkCommandDirectories(): List<File> {
        val directories = mutableListOf(
            File(androidSdkRoot, "platform-tools"),
            File(androidSdkRoot, "cmdline-tools/latest/bin")
        )
        File(androidSdkRoot, "build-tools").listFiles().orEmpty()
            .filter { it.isDirectory }
            .sortedByDescending { it.name }
            .forEach(directories::add)
        File(androidSdkRoot, "ndk").listFiles().orEmpty()
            .filter { it.isDirectory }
            .sortedByDescending { it.name }
            .forEach { ndk ->
                directories += ndk
                directories += File(ndk, "toolchains/llvm/prebuilt/linux-aarch64/bin")
            }
        File(androidSdkRoot, "cmake").listFiles().orEmpty()
            .filter { it.isDirectory }
            .sortedByDescending { it.name }
            .forEach { cmake -> directories += File(cmake, "bin") }
        return directories.filter { it.isDirectory }.distinctBy { it.canonicalPath }
    }

    private fun androidSdkLibraryDirectories(): List<File> {
        val directories = mutableListOf(File(androidSdkRoot, "platform-tools/lib64"))
        File(androidSdkRoot, "build-tools").listFiles().orEmpty()
            .filter { it.isDirectory }
            .forEach { directories += File(it, "lib64") }
        File(androidSdkRoot, "ndk").listFiles().orEmpty()
            .filter { it.isDirectory }
            .forEach { directories += File(it, "toolchains/llvm/prebuilt/linux-aarch64/lib64") }
        return directories.filter { it.isDirectory }.distinctBy { it.canonicalPath }
    }

    private fun androidSdkGuestPath(directory: File): String {
        val relative = androidSdkRoot.toPath().toAbsolutePath().normalize()
            .relativize(directory.toPath().toAbsolutePath().normalize())
        return "/opt/android-sdk/" + relative.joinToString("/") { it.toString() }
    }

    fun availableCommandNames(limit: Int = 400): List<String> {
        if (!isInstalled()) return emptyList()
        val names = linkedSetOf<String>()
        val commandDirectories = listOf("usr/local/bin", "usr/local/sbin", "usr/bin", "usr/sbin", "bin", "sbin")
            .map { File(rootfs, it) } + androidSdkCommandDirectories()
        commandDirectories.forEach { directory ->
            directory.listFiles().orEmpty().forEach { file ->
                if (file.name.matches(Regex("[A-Za-z0-9_.+@-]{1,96}")) &&
                    (file.isFile || runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false))) {
                    names += file.name
                }
            }
        }
        return names.sorted().take(limit)
    }

    fun isPackageManagerMutation(command: String, args: List<String>): Boolean {
        val aptMutationVerbs = setOf(
            "update", "upgrade", "full-upgrade", "dist-upgrade", "install", "reinstall",
            "remove", "purge", "autoremove", "autoclean", "clean"
        )
        val dpkgActions = setOf("-i", "--install", "-r", "--remove", "-P", "--purge", "--unpack", "--configure")
        val normalized = args.map { it.trim().lowercase(Locale.ROOT) }
        return when (command) {
            "apt", "apt-get" -> normalized.any { it in aptMutationVerbs }
            "dpkg" -> normalized.any { it in dpkgActions }
            "pip", "pip3" -> normalized.any { it in setOf("install", "uninstall") }
            "npm" -> normalized.any { it in setOf("install", "uninstall", "update", "ci", "link") }
            "composer" -> normalized.firstOrNull() in setOf("install", "update", "require", "remove", "global")
            "go" -> normalized.firstOrNull() in setOf("install", "clean", "get")
            "cargo" -> normalized.firstOrNull() in setOf("install", "remove", "update", "uninstall", "add")
            "rustup" -> normalized.firstOrNull() in setOf("install", "update", "uninstall", "default", "toolchain", "target")
            "sdkmanager" -> normalized.any { it.startsWith("platforms;") || it.startsWith("build-tools;") ||
                it.startsWith("platform-tools;") || it.startsWith("ndk;") || it in setOf("--update", "--uninstall") }
            "python", "python3" -> normalized.take(2).let { it.size == 2 && it[0] == "-m" && it[1] in setOf("pip", "pip3") } &&
                normalized.drop(2).any { it in setOf("install", "uninstall") }
            "bash", "sh" -> {
                val script = args.joinToString(" ")
                Regex("""(?i)\bapt(?:-get)?\s+(?:update|upgrade|full-upgrade|dist-upgrade|install|reinstall|remove|purge|autoremove|autoclean|clean)\b|\bdpkg\s+(?:-i|--install|-r|--remove|-P|--purge|--unpack|--configure)\b|\bpip3?\s+(?:install|uninstall)\b|\bpython3?\s+-m\s+pip3?\s+(?:install|uninstall)\b""")
                    .containsMatchIn(script)
            }
            else -> false
        }
    }

    /** Resolve commands case-insensitively but return the real on-disk spelling.
     * Ubuntu paths are case-sensitive; some upstream packages ship capitalized binaries
     * (for example TigerVNC's Xtigervnc).
     */
    fun resolveCommandName(command: String): String? {
        if (!isInstalled() || !command.matches(Regex("[A-Za-z0-9_.+@-]{1,96}"))) return null
        val locations = listOf("usr/local/bin", "usr/local/sbin", "usr/bin", "usr/sbin", "bin", "sbin")
            .map { File(rootfs, it) } + androidSdkCommandDirectories()
        fun exists(file: File): Boolean = file.isFile ||
            runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        for (directory in locations) {
            val entries = directory.listFiles().orEmpty()
            entries.firstOrNull { it.name == command && exists(it) }?.let { return it.name }
            entries.firstOrNull { it.name.equals(command, ignoreCase = true) && exists(it) }?.let { return it.name }
        }
        return null
    }

    fun isCommandAvailable(command: String): Boolean = resolveCommandName(command) != null

    fun commandArguments(command: String, args: List<String>, project: File): List<String> {
        require(isInstalled()) { "Ubuntu is not prepared. Run workspace_command capabilities to initialize it." }
        val resolvedCommand = resolveCommandName(command)
            ?: error("Ubuntu command '$command' is not installed.")
        refreshResolverFile()
        val guestArgs = args.map { argument ->
            argument.replace(project.canonicalPath, "/workspace")
        }
        persistentLogDirectory.mkdirs()
        val sdkPath = androidSdkCommandDirectories().map(::androidSdkGuestPath)
        val path = (
            listOf(
                "/workspace/.venv/bin",
                "/workspace/node_modules/.bin",
                "/workspace/vendor/bin",
                "/opt/oreshnik-python-tools/bin"
            ) + sdkPath + listOf(
                "/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin"
            )
        ).joinToString(":")
        val javaHome = "/usr/lib/jvm/java-21-openjdk-arm64"
        val deviceBindings = mutableListOf<String>()
        listOf("/dev/random", "/dev/pts", "/dev/ptmx", "/dev/tty").forEach { device ->
            if (File(device).exists()) deviceBindings += listOf("-b", "$device:$device")
        }
        devShmDirectory.mkdirs()
        runCatching { Os.chmod(devShmDirectory.absolutePath, 0x3ff) }
        deviceBindings += listOf("-b", devShmDirectory.canonicalPath + ":/dev/shm")
        val sdkLibraryPath = (
            androidSdkLibraryDirectories().map(::androidSdkGuestPath) +
                listOf("$javaHome/lib", "$javaHome/lib/server", "$javaHome/lib/jli")
        ).joinToString(":")
        return listOf(
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", rootfs.absolutePath,
            "-b", "/dev/null:/dev/null",
            "-b", "/dev/zero:/dev/zero",
            "-b", "/dev/urandom:/dev/urandom",
            "-b", "/proc:/proc",
            "-b", overflowUidFile.absolutePath + ":/proc/sys/kernel/overflowuid",
            "-b", overflowGidFile.absolutePath + ":/proc/sys/kernel/overflowgid"
        ) + deviceBindings + listOf(
            "-b", resolverFile.absolutePath + ":/etc/resolv.conf",
            "-b", persistentLogDirectory.canonicalPath + ":/var/log/oreshnik",
            "-b", project.canonicalPath + ":/workspace",
            "-w", "/workspace",
            "/usr/bin/env",
            "HOME=/root",
            "USER=root",
            "LOGNAME=root",
            "TMPDIR=/tmp",
            "PATH=$path",
            "LANG=C.UTF-8",
            "TERM=dumb",
            "DEBIAN_FRONTEND=noninteractive",
            "APT_LISTCHANGES_FRONTEND=none",
            "JAVA_HOME=$javaHome",
            "JDK_HOME=$javaHome",
            "ANDROID_HOME=/opt/android-sdk",
            "ANDROID_SDK_ROOT=/opt/android-sdk",
            "ANDROID_USER_HOME=/root/.android",
            "GRADLE_USER_HOME=/root/.gradle",
            "CARGO_HOME=/root/.cargo",
            "RUSTUP_HOME=/root/.rustup",
            "COMPOSER_HOME=/root/.composer",
            "npm_config_cache=/root/.npm",
            "LD_LIBRARY_PATH=$sdkLibraryPath",
            resolvedCommand
        ) + guestArgs
    }

    fun configureProot(processBuilder: ProcessBuilder) {
        // Every concurrent PRoot process needs private scratch space. A long-lived
        // XFCE session must not share socket aliases or temporary files with one-off
        // workspace commands running against the same Ubuntu rootfs.
        val tempRoot = File(app.cacheDir, "proot-tmp").apply { mkdirs() }.canonicalFile
        val tempDirectory = File(tempRoot, "session-${UUID.randomUUID()}")
        check(tempDirectory.mkdirs()) { "Unable to create an isolated PRoot temporary directory." }
        runCatching { Os.chmod(tempDirectory.absolutePath, 0x1c0) } // 0700
        processBuilder.environment()["PROOT_LOADER"] = prootLoader.absolutePath
        processBuilder.environment()["PROOT_TMP_DIR"] = tempDirectory.absolutePath
        processBuilder.environment().remove("LD_LIBRARY_PATH")
        processBuilder.environment().remove("LD_PRELOAD")
        listOf("JAVA_HOME", "JDK_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "COMPOSER_HOME",
            "npm_config_cache", "npm_package_config_node_gyp_nodedir", "RZ_PREFIX", "R2_PREFIX",
            "R2_LIBR_PLUGINS", "R2_LIBDIR", "R2_DATDIR", "ORESHNIK_NDK_HOME", "ANDROID_SYSROOT")
            .forEach { processBuilder.environment().remove(it) }
    }

    fun cleanupProotTempDirectory(processBuilder: ProcessBuilder) {
        val root = File(app.cacheDir, "proot-tmp").canonicalFile
        val configured = processBuilder.environment()["PROOT_TMP_DIR"] ?: return
        val directory = runCatching { File(configured).canonicalFile }.getOrNull() ?: return
        // Only remove a session directory created directly under our private root.
        if (directory.parentFile == root && directory.name.startsWith("session-")) {
            runCatching { directory.deleteRecursively() }
                .onFailure {
                    AppFileLogger.warn("UbuntuRuntime", "Unable to clean PRoot temporary directory: ${it.message}")
                }
        }
    }

    fun invalidateCommandInventory() {
        // The inventory checks normal Ubuntu bins and the small set of installed SDK package bins.
        // Newly installed command-line tools become discoverable immediately under /opt/android-sdk.
        AppFileLogger.info("UbuntuRuntime", "Ubuntu command inventory refreshed after package operation.")
    }

    fun runtimeDescription(): String {
        if (!isInstalled()) return "Ubuntu ARM64: not prepared; install the complete XAPK to provide its OBB."
        val release = File(rootfs, "etc/os-release").takeIf { it.isFile }?.readLines()
            ?.firstOrNull { it.startsWith("PRETTY_NAME=") }?.substringAfter('=')?.trim('"')
            ?: "Ubuntu ARM64"
        val python = if (isCommandAvailable("python3")) "Python: available" else "Python: missing"
        val packageTools = listOf("apt", "apt-get", "apt-cache", "dpkg", "dpkg-query", "pip", "pip3")
            .filter(::isCommandAvailable)
        val security = listOf("jadx", "apktool", "smali", "baksmali", "rizin", "radare2",
            "nuclei", "httpx", "subfinder", "gobuster", "ffuf", "sqlmap", "dirsearch",
            "wafw00f", "commix", "xsstrike").filter(::isCommandAvailable)
        val primaryRuntimes = listOf(
            "php" to "PHP 8.4", "composer" to "Composer", "node" to "Node.js",
            "npm" to "npm", "go" to "Go", "rustc" to "Rust", "cargo" to "Cargo",
            "java" to "OpenJDK 21", "gradle" to "Gradle", "kotlinc" to "Kotlin CLI",
            "clang" to "Clang", "smbclient" to "SMB client", "adb" to "ADB"
        ).filter { isCommandAvailable(it.first) }.map { it.second }
        val sdkManagerAvailable = isCommandAvailable("sdkmanager")
        val adbAvailable = isCommandAvailable("adb")
        val aapt2Available = isCommandAvailable("aapt2")
        val platforms = File(androidSdkRoot, "platforms").listFiles().orEmpty()
            .filter { File(it, "android.jar").isFile }.map { it.name }.sorted()
        val buildTools = File(androidSdkRoot, "build-tools").listFiles().orEmpty()
            .filter { File(it, "aapt2").isFile }.map { it.name }.sorted()
        val ndkVersions = File(androidSdkRoot, "ndk").listFiles().orEmpty()
            .filter { File(it, "source.properties").isFile }.map { it.name }.sorted()
        val sdkStatus = when {
            sdkManagerAvailable && adbAvailable && aapt2Available && platforms.isNotEmpty() && buildTools.isNotEmpty() ->
                "ready · platforms=${platforms.joinToString()} · build-tools=${buildTools.joinToString()} · NDK=${ndkVersions.joinToString().ifBlank { "not installed" }}"
            sdkManagerAvailable || adbAvailable || aapt2Available || platforms.isNotEmpty() || buildTools.isNotEmpty() ->
                "partially installed · sdkmanager=${sdkManagerAvailable} · adb=${adbAvailable} · aapt2=${aapt2Available} · platforms=${platforms.joinToString().ifBlank { "none" }} · build-tools=${buildTools.joinToString().ifBlank { "none" }} · NDK=${ndkVersions.joinToString().ifBlank { "none" }}"
            else -> "not installed yet · ask the AI model to download Google's Linux command-line tools and install the required packages inside Ubuntu"
        }
        return buildString {
            appendLine("$release · ARM64 userspace via PRoot")
            appendLine(python)
            appendLine("Ubuntu package management: ${packageTools.joinToString(", ").ifBlank { "APT not available" }}")
            appendLine("Ubuntu runtimes: ${primaryRuntimes.joinToString(", ").ifBlank { "runtime packages still installing" }}")
            appendLine("Ubuntu Android SDK / NDK (/opt/android-sdk): $sdkStatus")
            if (hasBundledRuntimeUpdate()) appendLine("Ubuntu base update: available; current APT, pip and SDK installations have been kept intact.")
            appendLine("APK/reverse-engineering/web-scanning tools: ${security.joinToString(", ").ifBlank { "installable from Ubuntu package sources" }}")
            appendLine("Persistent Linux logs: /var/log/oreshnik (stored in Oreshnik private app storage)")
            appendLine("APT, pip, npm, Composer, Go and Cargo installations persist across Oreshnik restarts.")
            append("Ubuntu shares Android's kernel; it is a PRoot userspace and does not run systemd or replace Android's OS.")
        }
    }

    private fun refreshResolverFile() {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = connectivity?.activeNetwork
        val servers = network?.let { connectivity.getLinkProperties(it)?.dnsServers }.orEmpty()
            .filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
            .mapNotNull { it.hostAddress }
        val content = servers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
            .joinToString("\n") { "nameserver $it" } + "\n"
        if (!resolverFile.isFile || resolverFile.readText() != content) resolverFile.writeText(content)
    }

    private fun requireNoSymlinkParents(root: Path, parent: Path?) {
        if (parent == null) return
        var current = root
        val relative = root.relativize(parent.normalize())
        for (segment in relative) {
            current = current.resolve(segment)
            if (Files.exists(current) && Files.isSymbolicLink(current)) {
                throw IOException("Ubuntu archive places an entry beneath a symbolic-link directory: $current")
            }
        }
    }


    companion object {
        private val INSTALL_MONITOR = Any()
    }

}
