package com.cndrih.oreshnik.tools

import com.cndrih.oreshnik.AppFileLogger

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import java.io.File
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Installs runtimes shipped inside the APK. No file picker, network download, or Termux setup is required. */
class WorkspaceRuntimeInstaller(context: Context) {
    private val app = context.applicationContext
    val root = File(app.filesDir, "runtimes").apply { mkdirs() }
    private val javaRuntimeDirectoryName = if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") {
        "java-21-openjdk-x86_64"
    } else {
        "java-21-openjdk"
    }

    /**
     * Installs only the pieces required by a Java-backed command. This deliberately avoids
     * coupling Java/Kotlin to unrelated Node, PHP, SSH, network or security runtime installation.
     */
    fun installJavaRuntime(
        command: String,
        onProgress: ((String, Int, Int, Long) -> Unit)? = null
    ): String {
        val supportedCommands = setOf("java", "jadx", "apktool", "smali", "baksmali", "dexdump", "kotlinc", "kotlin")
        require(command in supportedCommands) { "Unsupported Java runtime command: $command" }

        val decompilerAssets = app.assets.list("decompilers").orEmpty()
        require(decompilerAssets.contains("decompilers.zip") && decompilerAssets.contains("manifest.txt")) {
            "The APK does not contain the OpenJDK 21/JADX/Apktool runtime bundle for this build."
        }
        val decompilerManifest = app.assets.open("decompilers/manifest.txt")
            .bufferedReader().use { it.readText().trim() }
        require(decompilerManifest.isNotBlank()) { "OpenJDK runtime manifest is empty." }

        // Extract Java-dependent command payloads before the OpenJDK smoke test. If
        // Android denies the launcher, the compiler/JARs remain installed and diagnosable.
        if (command in setOf("smali", "baksmali", "dexdump")) {
            require(Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
                app.assets.list("")?.contains("security-tools.zip") == true) {
                "$command requires the Android ARM64 Smali/Baksmali bundle, which is not packaged for this ABI."
            }
            installSecurityTools("ORESHNIK-HEADLESS-TOOLS-2026-11-29-v2", onProgress)
        }
        if (command in setOf("kotlinc", "kotlin")) {
            require(app.assets.list("kotlin")?.contains("kotlin-compiler.zip") == true) {
                "The APK does not contain the Kotlin CLI compiler bundle."
            }
            installKotlinBundle("ORESHNIK-KOTLIN-CLI-2.4.21", onProgress)
        }

        installDecompilerBundle(decompilerManifest, onProgress, requiredCommand = command)
        val launcher = File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so")
        require(launcher.isFile && launcher.canExecute()) {
            "OpenJDK 21 launcher is not executable in Android's extracted native library directory: " +
                launcher.absolutePath + ". Reinstall the APK with android:extractNativeLibs=true and the matching ABI launcher."
        }
        return "OpenJDK 21 is installed and its APK-extracted launcher is ready for $command."
    }

    /**
     * Install only the runtime family needed by a command. A Java/JADX failure must never
     * gate Node, PHP, Composer, network tools, Radare2 or the standalone security bundle.
     */
    fun installRuntimeForCommand(
        command: String,
        onProgress: ((String, Int, Int, Long) -> Unit)? = null
    ): String {
        cleanupAbortedRuntimeDebris()
        if (command in setOf("java", "jadx", "apktool", "smali", "baksmali", "dexdump", "kotlinc", "kotlin")) {
            return installJavaRuntime(command, onProgress)
        }
        val abi = resolveRuntimeAbi()
        val assetPath = "runtimes/$abi"
        return when {
            command in setOf("r2", "radare2") -> installRadare2Bundle(assetPath, onProgress)
            command in setOf("rizin", "rz-bin", "rz-asm", "rz-hash", "rz-find", "rz-diff", "rz-sign", "rz-ax",
                "binsider", "frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf",
                "sqlmap", "dirsearch", "wafw00f", "commix", "xsstrike", "smali", "baksmali", "dexdump") ->
                installSecurityBundle(onProgress)
            command in setOf("node", "npm", "npx") -> {
                val nodePayloads = when (command) {
                    "npm" -> listOf("lib/node_modules/npm/bin/npm-cli.js")
                    "npx" -> listOf("lib/node_modules/npm/bin/npx-cli.js")
                    else -> emptyList()
                }
                installRuntimeDirectory(assetPath, "node", ".node-installed", nodePayloads, onProgress)
                val launcher = File(app.applicationInfo.nativeLibraryDir, "libnode_exec.so")
                require(launcher.isFile && launcher.canExecute()) {
                    "Node.js APK-native launcher is not executable for this ABI: ${launcher.absolutePath}. Reinstall the ABI-matched APK; filesDir executables are blocked by Android SELinux."
                }
                "Node.js/npm runtime data is installed; execution uses the APK-extracted native launcher."
            }
            command == "php" -> {
                installRuntimeDirectory(assetPath, "php", ".php-installed", listOf("php.ini"), onProgress)
                configurePhpRuntime()
                require(File(app.applicationInfo.nativeLibraryDir, "libphp.so").isFile &&
                    File(app.applicationInfo.nativeLibraryDir, "libnative-lib.so").isFile) {
                    "Embedded PHP native libraries are missing from the APK for this ABI."
                }
                "Embedded PHP runtime data is installed."
            }
            command == "composer" -> {
                installRuntimeForCommand("php", onProgress)
                installRuntimeDirectory(assetPath, "composer", ".composer-installed",
                    listOf("composer.phar"), onProgress)
                "Composer PHAR and its embedded PHP runtime are installed."
            }
            command in setOf("ssh", "sftp", "scp", "curl", "ftp", "smb2-ls", "smb2-cp") ->
                installNetworkBundle(assetPath, onProgress, command)
            else -> "No additional app-private runtime data is required for $command."
        }
    }

    /**
     * Manual full extraction is deliberately best-effort: each runtime is committed or rolled
     * back independently. A failure in one optional bundle is reported but does not abort the
     * remaining installations.
     */
    fun installBundled(onProgress: ((String, Int, Int, Long) -> Unit)? = null): String {
        val abi = resolveRuntimeAbi()
        val assetPath = "runtimes/$abi"
        val runtimeManifest = readRuntimeManifest(assetPath)
        cleanupAbortedRuntimeDebris()

        val succeeded = mutableListOf<String>()
        val failed = mutableListOf<String>()
        fun attempt(label: String, action: () -> String) {
            try {
                succeeded += "$label: ${action()}"
            } catch (error: Exception) {
                failed += "$label: ${error.message ?: error.javaClass.simpleName}"
                AppFileLogger.error("RuntimeInstaller", "Independent $label installation failed; other bundles will continue", error)
            }
        }

        if (app.assets.list("$assetPath/node").orEmpty().isNotEmpty()) attempt("Node.js") {
            installRuntimeForCommand("node", onProgress)
        }
        if (app.assets.list("$assetPath/php").orEmpty().isNotEmpty()) attempt("PHP") {
            installRuntimeForCommand("php", onProgress)
        }
        if (app.assets.list("$assetPath/composer").orEmpty().isNotEmpty()) attempt("Composer") {
            installRuntimeForCommand("composer", onProgress)
        }
        if (app.assets.list("$assetPath/network").orEmpty().isNotEmpty()) attempt("Network tools") {
            installNetworkBundle(assetPath, onProgress)
        }
        if (app.assets.list("$assetPath/radare2").orEmpty().isNotEmpty()) attempt("Radare2") {
            installRadare2Bundle(assetPath, onProgress)
        }
        if (Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
            app.assets.list("").orEmpty().contains("security-tools.zip")) attempt("Security/reverse-engineering tools") {
            installSecurityBundle(onProgress)
        }
        if (app.assets.list("kotlin").orEmpty().contains("kotlin-compiler.zip")) attempt("Kotlin CLI data") {
            installKotlinBundle("ORESHNIK-KOTLIN-CLI-2.4.21", onProgress)
            "Kotlin compiler data extracted independently of Java execution."
        }
        if (app.assets.list("decompilers").orEmpty().contains("decompilers.zip")) attempt("OpenJDK/JADX/Apktool") {
            val manifest = app.assets.open("decompilers/manifest.txt").bufferedReader().use { it.readText().trim() }
            installDecompilerBundle(manifest, onProgress)
            "OpenJDK 21 and Java-backed tools verified."
        }

        val summary = buildString {
            appendLine("Independent runtime installation for $abi ($runtimeManifest)")
            succeeded.forEach { appendLine("PASS · $it") }
            failed.forEach { appendLine("WARN · $it") }
            appendLine("Stale incomplete managed runtime directories were cleaned only when required payloads were absent.")
        }
        return if (failed.isEmpty()) "OK: $summary" else "PARTIAL: $summary"
    }

    private fun resolveRuntimeAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull { candidate ->
            runCatching { app.assets.list("runtimes/$candidate")?.isNotEmpty() == true }.getOrDefault(false)
        } ?: throw IOException("No bundled runtime data for supported ABI(s): ${Build.SUPPORTED_ABIS.joinToString()}. Python/grep built-ins remain available.")

    private fun readRuntimeManifest(assetPath: String): String =
        app.assets.open("$assetPath/manifest.txt").bufferedReader().use { it.readText().trim() }
            .also { require(it.isNotBlank()) { "Bundled runtime manifest is empty for $assetPath." } }

    private fun installRuntimeDirectory(
        assetPath: String,
        folder: String,
        markerName: String,
        requiredFiles: List<String>,
        onProgress: ((String, Int, Int, Long) -> Unit)?
    ) {
        require(folder in setOf("node", "php", "composer", "network")) { "Unsupported managed runtime folder: $folder" }
        val marker = File(root, markerName)
        val version = readRuntimeManifest(assetPath) + ":" + folder
        val destination = File(root, folder)
        if (marker.isFile && marker.readText() == version && destination.isDirectory &&
            requiredFiles.all { File(destination, it).isFile } &&
            (folder != "network" || File(destination, "lib").isDirectory)) return

        val source = "$assetPath/$folder"
        require(app.assets.list(source).orEmpty().isNotEmpty()) { "The APK does not contain the $folder runtime data for $assetPath." }
        val staging = File(app.cacheDir, "runtime-$folder-stage").apply { deleteRecursively(); mkdirs() }
        val backup = File(app.cacheDir, "runtime-$folder-backup")
        try {
            val total = countAssetFiles(source).coerceAtLeast(1)
            var completed = 0
            val startedAt = android.os.SystemClock.elapsedRealtime()
            copyAssetTree(source, staging) { relative ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                val remaining = (total - completed).coerceAtLeast(0)
                onProgress?.invoke("$folder: $relative", completed, total,
                    remaining * (elapsed / completed.coerceAtLeast(1)))
            }
            require(requiredFiles.all { File(staging, it).isFile }) {
                "The $folder runtime bundle is incomplete: " +
                    requiredFiles.filterNot { File(staging, it).isFile }.joinToString()
            }
            if (folder == "network") {
                val bin = File(staging, "bin")
                require(bin.isDirectory && File(staging, "lib").isDirectory) {
                    "Network runtime must include both bin/ and lib/."
                }
                bin.listFiles()?.filter { it.isFile }?.forEach {
                    it.setReadable(true, false)
                    it.setExecutable(true, false)
                }
            }

            val previousMarker = marker.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
            replaceDirectoryAtomically(
                staging = staging,
                destination = destination,
                backup = backup,
                verifyInstalled = {
                    require(requiredFiles.all { File(destination, it).isFile }) {
                        "Installed $folder runtime failed post-install verification."
                    }
                    if (folder == "network") require(File(destination, "lib").isDirectory) {
                        "Installed network runtime is missing its shared-library directory."
                    }
                },
                commitMarker = { marker.writeText(version) },
                rollbackMarker = {
                    if (previousMarker != null) marker.writeText(previousMarker) else marker.delete()
                }
            )
        } finally {
            // A backup that could not be restored must remain available for recovery.
            staging.deleteRecursively()
        }
    }

    private fun configurePhpRuntime() {
        val phpIni = File(root, "php/php.ini")
        require(phpIni.isFile) { "Bundled PHP configuration is missing." }
        val temp = File(root, "php/tmp").apply { mkdirs() }
        val modifiedIni = phpIni.readText()
            .replace(Regex("(?m)^date\\.timezone\\s*=.*$"), "date.timezone=UTC")
            .replace(Regex("(?m)^upload_tmp_dir\\s*=.*$"), "upload_tmp_dir = \"${temp.absolutePath}\"")
            .replace(Regex("(?m)^session\\.save_path\\s*=.*$"), "session.save_path = \"${temp.absolutePath}\"")
            .replace(Regex("(?m)^sys_temp_dir\\s*=.*$"), "sys_temp_dir = \"${temp.absolutePath}\"")
        phpIni.writeText(modifiedIni)
    }

    private fun installNetworkBundle(
        assetPath: String,
        onProgress: ((String, Int, Int, Long) -> Unit)?,
        requestedCommand: String? = null
    ): String {
        val tools = listOf("ssh", "sftp", "scp", "curl", "smb2-ls", "smb2-cp")
        val requestedPayload = requestedCommand?.let { if (it == "ftp") "curl" else it }
        val requiredPayloads = (if (requestedPayload == null) tools else listOf(requestedPayload))
            .map { "bin/$it" }
        installRuntimeDirectory(assetPath, "network", ".network-installed",
            requiredPayloads, onProgress)
        val nativeDir = File(app.applicationInfo.nativeLibraryDir)
        val checks = if (requestedCommand == null) tools else listOf(requestedCommand)
        val missing = checks.filterNot { command ->
            val nativeName = if (command == "ftp") "curl" else command
            File(nativeDir, "libexec_net_$nativeName.so").let { it.isFile && it.canExecute() }
        }
        require(missing.isEmpty()) {
            "The requested network APK-native launcher is unavailable for this ABI: ${missing.joinToString()}. Reinstall the matching APK; app_data_file executables cannot bypass SELinux."
        }
        return "Network tool data extracted. Each APK-native launcher is validated independently when that command is requested."
    }

    private fun installSecurityBundle(onProgress: ((String, Int, Int, Long) -> Unit)?): String {
        val manifest = "ORESHNIK-HEADLESS-TOOLS-2026-11-29-v2"
        installSecurityTools(manifest, onProgress)
        // Validate each requested command in WorkspaceCommandTool.resolve(); one missing
        // optional APK-native launcher must not block unrelated security tools.
        return "Headless security and reverse-engineering data extracted; launchers are checked per command."
    }

    private fun installRadare2Bundle(
        assetPath: String,
        onProgress: ((String, Int, Int, Long) -> Unit)?
    ): String {
        val source = "$assetPath/radare2"
        require(app.assets.list(source).orEmpty().contains("r2.tar.gz") &&
            app.assets.list(source).orEmpty().contains("r2dir.tar.gz") &&
            app.assets.list(source).orEmpty().contains("manifest.txt")) {
            "Radare2 bundle is not packaged for this ABI."
        }
        val manifest = app.assets.open("$source/manifest.txt").bufferedReader().use { it.readText().trim() }
        val staging = File(app.cacheDir, "runtime-radare2-assets").apply { deleteRecursively(); mkdirs() }
        try {
            copyAssetTree(source, staging) { name -> onProgress?.invoke("Radare2 bundle: $name", 0, 1, 0L) }
            installRadare2(staging, manifest, onProgress)
            return "Radare2 and plugin data extracted and verified."
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun cleanupAbortedRuntimeDebris() {
        val managed = listOf(
            "node" to listOf("lib/node_modules/npm/bin/npm-cli.js", "lib/node_modules/npm/bin/npx-cli.js"),
            "php" to listOf("php.ini"),
            "composer" to listOf("composer.phar"),
            "network" to listOf("bin/ssh", "bin/curl", "lib")
        )
        managed.forEach { (folder, required) ->
            val directory = File(root, folder)
            if (directory.exists() && required.any { !File(directory, it).exists() }) {
                directory.deleteRecursively()
                File(root, ".$folder-installed").delete()
            }
        }
        val recoveryTargets = listOf(
            Triple("node", "runtime-node-backup", listOf("lib/node_modules/npm/bin/npm-cli.js", "lib/node_modules/npm/bin/npx-cli.js")),
            Triple("php", "runtime-php-backup", listOf("php.ini")),
            Triple("composer", "runtime-composer-backup", listOf("composer.phar")),
            Triple("network", "runtime-network-backup", listOf("bin/ssh", "bin/curl", "lib")),
            Triple("security-tools", "oreshnik-security-tools-backup", listOf("rizin/bin/rizin", "reverse/smali.jar", "bin/httpx")),
            Triple("kotlin", "oreshnik-kotlin-backup", listOf("kotlinc/lib/kotlin-compiler.jar", "kotlinc/bin/kotlinc"))
        )
        recoveryTargets.forEach { (folder, backupName, required) ->
            val destination = File(root, folder)
            val backup = File(app.cacheDir, backupName)
            val destinationIsValid = required.all { File(destination, it).isFile }
            if (!destinationIsValid && backup.exists()) {
                destination.deleteRecursively()
                if (!backup.renameTo(destination)) {
                    backup.copyRecursively(destination, overwrite = true)
                }
            } else if (destinationIsValid) {
                backup.deleteRecursively()
            }
        }
        val radare2Targets = listOf(
            Triple(File(app.filesDir, "radare2"), File(app.cacheDir, "radare2-install-backup"), listOf("bin/r2")),
            Triple(File(app.filesDir, "r2work/radare2"), File(app.cacheDir, "radare2-plugin-backup"), listOf("plugins")),
            Triple(File(app.filesDir, "libs"), File(app.cacheDir, "radare2-libs-backup"), listOf("libc++_shared.so"))
        )
        radare2Targets.forEach { (destination, backup, required) ->
            val destinationIsValid = required.all { File(destination, it).exists() }
            if (!destinationIsValid && backup.exists()) {
                destination.deleteRecursively()
                if (!backup.renameTo(destination)) backup.copyRecursively(destination, overwrite = true)
            } else if (destinationIsValid) {
                backup.deleteRecursively()
            } else if (destination.exists()) {
                destination.deleteRecursively()
            }
        }
        listOf(
            "runtime-assets-${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
            "runtime-node-stage", "runtime-php-stage", "runtime-composer-stage", "runtime-network-stage",
            "runtime-radare2-assets", "radare2-install-stage"
        ).forEach { File(app.cacheDir, it).deleteRecursively() }
        val emptyHome = File(app.filesDir, "runtime-home")
        if (emptyHome.isDirectory && emptyHome.listFiles().isNullOrEmpty()) emptyHome.delete()
    }

    private fun replaceDirectoryAtomically(
        staging: File,
        destination: File,
        backup: File,
        verifyInstalled: () -> Unit,
        commitMarker: () -> Unit,
        rollbackMarker: () -> Unit
    ) {
        backup.deleteRecursively()
        val hadPreviousInstall = destination.exists()
        if (hadPreviousInstall) {
            require(destination.renameTo(backup)) {
                "Could not preserve the previous runtime at ${destination.absolutePath} before replacement."
            }
        }
        try {
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            verifyInstalled()
            commitMarker()
            backup.deleteRecursively()
        } catch (error: Exception) {
            destination.deleteRecursively()
            if (hadPreviousInstall && backup.exists()) {
                if (!backup.renameTo(destination)) {
                    backup.copyRecursively(destination, overwrite = true)
                }
            }
            rollbackMarker()
            throw error
        }
    }

    /** Save the bundled decompiler ZIP through Android's Storage Access Framework. */
    fun exportDecompilerArchive(destination: Uri) {
        val output = app.contentResolver.openOutputStream(destination, "wt")
            ?: throw IOException("Android could not open the selected ZIP destination")
        output.buffered().use { stream ->
            app.assets.open("decompilers/decompilers.zip").use { input -> input.copyTo(stream) }
        }
    }

    /** Import a previously saved decompiler ZIP and install it using the same safe extractor. */
    fun importDecompilerArchive(source: Uri, onProgress: ((String, Int, Int, Long) -> Unit)? = null): String {
        val manifest = app.assets.open("decompilers/manifest.txt").bufferedReader().use { it.readText().trim() }
        require(manifest.isNotBlank()) { "Bundled decompiler manifest is missing or empty" }
        installDecompilerBundle(manifest, onProgress, source)
        return "Imported and verified OpenJDK 21, JADX and Apktool into " + File(root, "decompilers").absolutePath
    }

    /**
     * Extracts runtime data into app-private storage. The executable Java launcher is packaged
     * as libjava_exec.so in APK nativeLibraryDir because Android may deny execve from filesDir.
     */
    private fun installDecompilerBundle(
        manifest: String,
        onProgress: ((String, Int, Int, Long) -> Unit)?,
        archiveUri: Uri? = null,
        requiredCommand: String? = null
    ) {
        val marker = File(root, ".decompilers-installed")
        val destination = File(root, "decompilers")
        val jadxLauncher = File(destination, "jadx/bin/jadx")
        val apktoolJar = File(destination, "apktool/apktool_3.0.3.jar")
        val javaHome = File(destination, javaRuntimeDirectoryName)
        val javaLauncher = File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so")
        val javaVm = File(javaHome, "lib/server/libjvm.so")
        val javaSharedCpp = File(javaHome, "lib/libc++_shared.so")
        val backup = File(app.cacheDir, "oreshnik-decompilers-backup")
        val requireJadx = requiredCommand == null || requiredCommand == "jadx"
        val requireApktool = requiredCommand == null || requiredCommand == "apktool"
        val installedIsValid = marker.isFile && runCatching { marker.readText() == manifest }.getOrDefault(false) &&
            (!requireJadx || jadxLauncher.isFile) && (!requireApktool || apktoolJar.isFile) &&
            javaLauncher.isFile && javaLauncher.canExecute() && javaVm.isFile &&
            javaSharedCpp.isFile && File(javaHome, "lib/modules").isFile
        if (backup.exists()) {
            if (!installedIsValid) {
                destination.deleteRecursively()
                if (!backup.renameTo(destination)) backup.copyRecursively(destination, overwrite = true)
            } else {
                backup.deleteRecursively()
            }
        }
        if (archiveUri == null && installedIsValid) return

        val archive = File(app.cacheDir, "oreshnik-decompilers.zip")
        val staging = File(app.cacheDir, "oreshnik-decompilers-extract").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val archiveInput = if (archiveUri == null) {
                app.assets.open("decompilers/decompilers.zip")
            } else {
                app.contentResolver.openInputStream(archiveUri)
                    ?: throw IOException("Android could not read the selected decompiler ZIP")
            }
            archiveInput.use { input ->
                archive.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            ZipFile(archive).use { zip ->
                val entries = mutableListOf<ZipEntry>()
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) {
                    entries += enumeration.nextElement()
                }
                require(entries.isNotEmpty()) { "JADX/Apktool archive is empty" }
                require(entries.size <= 50000) { "JADX/Apktool archive contains too many entries" }
                // JADX + Apktool + the Android/Bionic OpenJDK runtime exceed the old
                // 350 MiB ceiling. Bound the archive safely at 2 GiB and preflight
                // available storage before writing any extracted files.
                val extractionLimit = 2L * 1024L * 1024L * 1024L
                val declaredBytes = entries.filterNot { it.isDirectory }.sumOf { it.size.coerceAtLeast(0L) }
                require(declaredBytes in 1..extractionLimit) {
                    "Decompiler archive expands to ${declaredBytes / (1024L * 1024L)} MiB; supported maximum is 2048 MiB"
                }
                require(staging.usableSpace >= declaredBytes + archive.length() + 64L * 1024L * 1024L) {
                    "Not enough free storage for JADX/Apktool and Java extraction"
                }
                var extractedBytes = 0L
                val startedAt = android.os.SystemClock.elapsedRealtime()
                entries.forEachIndexed { index, entry ->
                    val name = entry.name.replace('\\', '/')
                    val segments = name.split('/')
                    require(name.isNotBlank() && !name.startsWith("/") &&
                        !name.matches(Regex("^[A-Za-z]:.*")) && segments.none { it == ".." }) {
                        "Unsafe decompiler archive entry: $name"
                    }
                    val output = File(staging, name).canonicalFile
                    val base = staging.canonicalFile
                    require(output.path == base.path || output.path.startsWith(base.path + File.separator)) {
                        "Decompiler archive entry escapes extraction directory: $name"
                    }
                    if (entry.isDirectory) {
                        output.mkdirs()
                    } else {
                        output.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            output.outputStream().buffered().use { stream ->
                                val buffer = ByteArray(32 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    extractedBytes += count
                                    require(extractedBytes <= extractionLimit) {
                                        "Decompiler archive exceeds the 2048 MiB safety limit"
                                    }
                                    stream.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    val remaining = entries.size - index - 1
                    val eta = remaining.coerceAtLeast(0) * (elapsed / (index + 1).coerceAtLeast(1))
                    onProgress?.invoke("Decompiler tools: $name", index + 1, entries.size, eta)
                }
            }

            if (requireJadx) require(File(staging, "jadx/bin/jadx").isFile) {
                "JADX distribution is missing jadx/bin/jadx"
            }
            if (requireApktool) require(File(staging, "apktool/apktool_3.0.3.jar").isFile) {
                "Apktool distribution is missing apktool/apktool_3.0.3.jar"
            }
            val stagedJavaHome = File(staging, javaRuntimeDirectoryName)
            val stagedJava = File(stagedJavaHome, "bin/java")
            val stagedJvm = File(stagedJavaHome, "lib/server/libjvm.so")
            val stagedSharedCpp = File(stagedJavaHome, "lib/libc++_shared.so")
            require(stagedJava.isFile && stagedJvm.isFile && File(stagedJavaHome, "lib/modules").isFile) {
                "Android OpenJDK 21 runtime is incomplete (java launcher, libjvm, or modules missing)"
            }
            require(stagedSharedCpp.isFile && stagedSharedCpp.length() > 0L) {
                "Android OpenJDK 21 launcher dependency libc++_shared.so is missing from the decompiler bundle"
            }
            val releaseInfo = File(stagedJavaHome, "release").takeIf { it.isFile }?.readText().orEmpty()
            require(releaseInfo.contains("JAVA_VERSION=\"21") && releaseInfo.contains("java.desktop")) {
                "Bundled Android Java runtime is not OpenJDK 21 with java.desktop support"
            }
            // Keep the previous runtime intact until the new archive passes its smoke test.
            backup.deleteRecursively()
            val hadPreviousInstall = destination.exists()
            if (hadPreviousInstall) {
                require(destination.renameTo(backup)) {
                    "Could not move the existing decompiler runtime aside for a safe update"
                }
            }
            try {
                if (!staging.renameTo(destination)) {
                    staging.copyRecursively(destination, overwrite = true)
                    staging.deleteRecursively()
                }
            } catch (replaceError: Exception) {
                destination.deleteRecursively()
                if (hadPreviousInstall) backup.renameTo(destination)
                throw replaceError
            }
            require(javaLauncher.isFile && javaVm.isFile && javaSharedCpp.isFile &&
                (!requireJadx || jadxLauncher.isFile) && (!requireApktool || apktoolJar.isFile)) {
                "The requested Java runtime or command payload could not be installed"
            }
            // ZIP extraction does not preserve POSIX mode bits. Runtime data stays in
            // filesDir and only needs read/search permission; the actual executable is
            // APK-extracted into nativeLibraryDir and must already be executable there.
            javaHome.walkTopDown().forEach { file ->
                if (file.isDirectory) {
                    file.setReadable(true, false)
                    Os.chmod(file.absolutePath, 0x1ed)
                } else {
                    file.setReadable(true, false)
                }
            }
            require(javaLauncher.isFile && javaLauncher.canExecute()) {
                "This APK is missing its executable Java launcher. Install a build that packages libjava_exec.so under app/src/main/jniLibs for this device ABI."
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaSmoke = try {
                ProcessBuilder(javaLauncher.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = listOf(
                            app.applicationInfo.nativeLibraryDir,
                            javaHome.resolve("lib").path,
                            javaHome.resolve("lib/server").path,
                            javaHome.resolve("lib/jli").path,
                            System.getenv("LD_LIBRARY_PATH").orEmpty()
                        ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
                    }
                    .start()
            } catch (error: IOException) {
                val mode = runCatching {
                    Integer.toOctalString(Os.stat(javaLauncher.absolutePath).st_mode and 0x1ff)
                }.getOrDefault("unknown")
                throw IOException(
                    "Android refused to execute the APK-extracted OpenJDK launcher at " +
                        javaLauncher.absolutePath + " (mode=$mode, nativeLibraryDir=" +
                        app.applicationInfo.nativeLibraryDir + "). The launcher must be extracted by Android " +
                        "as an executable native library; filesDir may be mounted noexec. Verify " +
                        "android:extractNativeLibs=true and the ABI-matched libjava_exec.so in the installed APK.",
                    error
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                throw IOException("Android OpenJDK 21 smoke test timed out")
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            require(javaSmoke.exitValue() == 0 && javaVersionOutput.contains("version \"21")) {
                "Android OpenJDK 21 failed its on-device smoke test: " + javaVersionOutput.take(1200)
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed requested payload for ${requiredCommand ?: "full decompiler bundle"} in ${destination.absolutePath}")
        } catch (error: Exception) {
            // Restore the last known-good runtime if a re-import or update fails.
            if (backup.exists()) {
                destination.deleteRecursively()
                if (!backup.renameTo(destination)) backup.copyRecursively(destination, overwrite = true)
            } else {
                destination.deleteRecursively()
            }
            AppFileLogger.error("DecompilerInstaller", "JADX/Apktool extraction failed", error)
            throw IOException("JADX/Apktool extraction failed: " + (error.message ?: error.javaClass.simpleName), error)
        } finally {
            archive.delete()
            staging.deleteRecursively()
        }
    }

    /** Installs the headless reverse-engineering and security-tool bundle into app-private storage. */
    private fun installSecurityTools(manifest: String, onProgress: ((String, Int, Int, Long) -> Unit)?) {
        val marker = File(root, ".security-tools-installed")
        val destination = File(root, "security-tools")
        // Match the archive layout produced by .github/scripts/bundle-headless-tools.sh.
        // Rizin is installed under rizin/bin; Binsider is intentionally source-only on Android
        // because its upstream TUI requires desktop clipboard APIs and no Android binary is bundled.
        val required = listOf(
            "rizin/bin/rizin",
            "bin/frida-server", "bin/nuclei", "bin/httpx", "bin/subfinder", "bin/gobuster", "bin/ffuf",
            "reverse/smali.jar", "reverse/baksmali.jar",
            "python/sqlmap/sqlmap.py", "python/dirsearch/dirsearch.py"
        )
        if (marker.isFile && marker.readText() == manifest && required.all { File(destination, it).isFile }) return

        val archive = File(app.cacheDir, "oreshnik-security-tools.zip")
        val staging = File(app.cacheDir, "oreshnik-security-tools-extract").apply {
            deleteRecursively()
            mkdirs()
        }
        val backup = File(app.cacheDir, "oreshnik-security-tools-backup")
        val previousMarker = marker.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        try {
            app.assets.open("security-tools.zip").use { input ->
                archive.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            ZipFile(archive).use { zip ->
                val entries = mutableListOf<ZipEntry>()
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) entries += enumeration.nextElement()
                require(entries.isNotEmpty() && entries.size <= 100000) { "Security tools archive is empty or contains too many entries" }
                var extractedBytes = 0L
                val startedAt = android.os.SystemClock.elapsedRealtime()
                entries.forEachIndexed { index, entry ->
                    val name = entry.name.replace('\\', '/')
                    val segments = name.split('/')
                    require(name.isNotBlank() && !name.startsWith("/") &&
                        !name.matches(Regex("^[A-Za-z]:.*")) && segments.none { it == ".." }) {
                        "Unsafe security tools archive entry: $name"
                    }
                    val output = File(staging, name).canonicalFile
                    val base = staging.canonicalFile
                    require(output.path == base.path || output.path.startsWith(base.path + File.separator)) {
                        "Security tools archive entry escapes extraction directory: $name"
                    }
                    if (entry.isDirectory) output.mkdirs() else {
                        output.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            output.outputStream().buffered().use { stream ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    extractedBytes += count
                                    require(extractedBytes <= 1400L * 1024L * 1024L) {
                                        "Security tools archive exceeds the 1.4 GiB extraction limit"
                                    }
                                    stream.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    val remaining = entries.size - index - 1
                    onProgress?.invoke("Security tools: $name", index + 1, entries.size,
                        remaining.coerceAtLeast(0) * (elapsed / (index + 1).coerceAtLeast(1)))
                }
            }
            require(required.all { File(staging, it).isFile }) {
                "Headless security tools archive is incomplete: " +
                    required.filterNot { File(staging, it).isFile }.joinToString()
            }
            val bin = File(staging, "bin")
            bin.listFiles()?.filter { it.isFile }?.forEach { file ->
                file.setReadable(true, false)
                file.setExecutable(true, true)
            }
            File(staging, "rizin/bin").takeIf { it.isDirectory }?.walkTopDown()
                ?.filter { it.isFile }?.forEach { file ->
                    file.setReadable(true, false)
                    file.setExecutable(true, true)
                }
            replaceDirectoryAtomically(
                staging = staging,
                destination = destination,
                backup = backup,
                verifyInstalled = {
                    required.forEach { relative ->
                        require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
                    }
                },
                commitMarker = { marker.writeText(manifest) },
                rollbackMarker = {
                    if (previousMarker != null) marker.writeText(previousMarker) else marker.delete()
                }
            )
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            AppFileLogger.error("SecurityToolsInstaller", "Headless security tools extraction failed", error)
            throw IOException("Headless security tools extraction failed: " +
                (error.message ?: error.javaClass.simpleName), error)
        } finally {
            archive.delete()
            staging.deleteRecursively()
        }
    }

    private fun installRadare2(bundle: File, manifest: String, onProgress: ((String, Int, Int, Long) -> Unit)?) {
        val core = File(bundle, "r2.tar.gz")
        val plugins = File(bundle, "r2dir.tar.gz")
        val libcxx = File(bundle, "libs/libc++_shared.so")
        require(core.isFile && plugins.isFile && libcxx.isFile) { "Radare2 bundle is incomplete" }

        val marker = File(root, ".radare2-installed")
        val r2Root = File(app.filesDir, "radare2")
        val pluginRoot = File(app.filesDir, "r2work/radare2")
        val libraryRoot = File(app.filesDir, "libs")
        val binary = File(r2Root, "bin/r2")
        val packagedR2 = File(app.applicationInfo.nativeLibraryDir, "libexec_r2.so")
        if (marker.isFile && marker.readText() == manifest && binary.isFile && packagedR2.canExecute() &&
            File(libraryRoot, "libc++_shared.so").isFile && File(pluginRoot, "plugins").isDirectory) return

        val config = File(r2Root, "bin/.radare2rc")
        val configBackup = File(app.filesDir, ".radare2rc-refresh")
        if (!configBackup.isFile && config.isFile) config.copyTo(configBackup, overwrite = true)

        val stageRoot = File(app.cacheDir, "radare2-install-stage").apply { deleteRecursively(); mkdirs() }
        val stagedFilesRoot = File(stageRoot, "files")
        val stagedPluginRoot = File(stageRoot, "plugins")
        val stagedLibraryRoot = File(stageRoot, "libs")
        val backups = mapOf(
            r2Root to File(app.cacheDir, "radare2-install-backup"),
            pluginRoot to File(app.cacheDir, "radare2-plugin-backup"),
            libraryRoot to File(app.cacheDir, "radare2-libs-backup")
        )
        val previousMarker = marker.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        val previousDestinations = mutableSetOf<File>()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, stagedFilesRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, stagedPluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }

            val stagedR2Root = File(stagedFilesRoot, "radare2")
            require(File(stagedR2Root, "bin/r2").isFile) { "Radare2 archive is missing radare2/bin/r2." }
            require(File(stagedPluginRoot, "plugins").isDirectory) { "Radare2 plugin archive is missing plugins/." }
            stagedLibraryRoot.mkdirs()
            libcxx.copyTo(File(stagedLibraryRoot, "libc++_shared.so"), overwrite = true)

            backups.values.forEach { it.deleteRecursively() }
            val installingDestinations = mutableSetOf<File>()
            fun moveOrCopy(source: File, destination: File) {
                destination.parentFile?.mkdirs()
                installingDestinations += destination
                if (!source.renameTo(destination)) {
                    source.copyRecursively(destination, overwrite = true)
                    source.deleteRecursively()
                }
            }
            try {
                backups.forEach { (destination, backup) ->
                    if (destination.exists()) {
                        require(destination.renameTo(backup)) {
                            "Could not preserve the existing Radare2 directory: ${destination.absolutePath}"
                        }
                        previousDestinations += destination
                    }
                }
                moveOrCopy(stagedR2Root, r2Root)
                moveOrCopy(stagedPluginRoot, pluginRoot)
                moveOrCopy(stagedLibraryRoot, libraryRoot)

                config.parentFile?.mkdirs()
                if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
                else config.writeText(
                    "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                        File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
                )
                require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                    "Radare2 APK-native launcher or extracted data is unavailable."
                }
                require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
                require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
                marker.writeText(manifest)
                backups.values.forEach { it.deleteRecursively() }
                configBackup.delete()
                AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
            } catch (error: Exception) {
                installingDestinations.forEach { it.deleteRecursively() }
                previousDestinations.forEach { destination ->
                    val backup = backups.getValue(destination)
                    if (backup.exists()) {
                        if (!backup.renameTo(destination)) backup.copyRecursively(destination, overwrite = true)
                    }
                }
                if (previousMarker != null) marker.writeText(previousMarker) else marker.delete()
                if (configBackup.isFile) {
                    config.parentFile?.mkdirs()
                    configBackup.copyTo(config, overwrite = true)
                }
                throw error
            }
        } catch (error: Exception) {
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
        } finally {
            stageRoot.deleteRecursively()
        }
    }

    /** Installs the standalone Kotlin compiler once per bundled compiler version. */
    private fun installKotlinBundle(manifest: String, onProgress: ((String, Int, Int, Long) -> Unit)?) {
        val marker = File(root, ".kotlin-cli-installed")
        val destination = File(root, "kotlin")
        val kotlinHome = File(destination, "kotlinc")
        if (marker.isFile && marker.readText() == manifest &&
            File(kotlinHome, "lib/kotlin-compiler.jar").isFile &&
            File(kotlinHome, "bin/kotlinc").isFile &&
            File(kotlinHome, "bin/kotlin").isFile) return

        val archive = File(app.cacheDir, "oreshnik-kotlin-compiler.zip")
        val staging = File(app.cacheDir, "oreshnik-kotlin-extract").apply { deleteRecursively(); mkdirs() }
        val backup = File(app.cacheDir, "oreshnik-kotlin-backup")
        val previousMarker = marker.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        try {
            app.assets.open("kotlin/kotlin-compiler.zip").use { input ->
                archive.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            ZipFile(archive).use { zip ->
                val entries = mutableListOf<ZipEntry>()
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) entries += enumeration.nextElement()
                require(entries.isNotEmpty() && entries.size <= 60000) { "Kotlin compiler archive is empty or contains too many entries" }
                val extractionLimit = 768L * 1024L * 1024L
                val declaredBytes = entries.filterNot { it.isDirectory }.sumOf { it.size.coerceAtLeast(0L) }
                require(declaredBytes in 1..extractionLimit) {
                    "Kotlin compiler archive expands to ${declaredBytes / (1024L * 1024L)} MiB; supported maximum is 768 MiB"
                }
                require(staging.usableSpace >= declaredBytes + archive.length() + 64L * 1024L * 1024L) {
                    "Not enough free storage for the Kotlin compiler runtime"
                }
                val started = android.os.SystemClock.elapsedRealtime()
                var extracted = 0L
                entries.forEachIndexed { index, entry ->
                    val name = entry.name.replace('\\', '/')
                    val segments = name.split('/')
                    require(name.isNotBlank() && !name.startsWith("/") &&
                        !name.matches(Regex("^[A-Za-z]:.*")) && segments.none { it == ".." }) {
                        "Unsafe Kotlin compiler archive entry: $name"
                    }
                    val output = File(staging, name).canonicalFile
                    val base = staging.canonicalFile
                    require(output.path == base.path || output.path.startsWith(base.path + File.separator)) {
                        "Kotlin compiler archive entry escapes extraction directory: $name"
                    }
                    if (entry.isDirectory) {
                        output.mkdirs()
                    } else {
                        output.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            output.outputStream().buffered().use { stream ->
                                val buffer = ByteArray(32 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    extracted += count
                                    require(extracted <= extractionLimit) { "Kotlin compiler archive exceeds the 768 MiB safety limit" }
                                    stream.write(buffer, 0, count)
                                }
                            }
                        }
                        if (name.startsWith("kotlinc/bin/")) {
                            output.setReadable(true, false)
                            output.setExecutable(true, false)
                        }
                    }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    val remaining = entries.size - index - 1
                    val eta = remaining.coerceAtLeast(0) * (elapsed / (index + 1).coerceAtLeast(1))
                    onProgress?.invoke("Kotlin CLI: $name", index + 1, entries.size, eta)
                }
            }
            val stagedHome = File(staging, "kotlinc")
            require(File(stagedHome, "lib/kotlin-compiler.jar").isFile &&
                File(stagedHome, "bin/kotlinc").isFile && File(stagedHome, "bin/kotlin").isFile) {
                "Kotlin compiler distribution is incomplete (compiler JAR or CLI launchers missing)"
            }
            replaceDirectoryAtomically(
                staging = staging,
                destination = destination,
                backup = backup,
                verifyInstalled = {
                    val installed = File(destination, "kotlinc")
                    require(File(installed, "lib/kotlin-compiler.jar").isFile &&
                        File(installed, "bin/kotlinc").isFile && File(installed, "bin/kotlin").isFile) {
                        "Installed Kotlin CLI failed post-install verification."
                    }
                },
                commitMarker = { marker.writeText(manifest) },
                rollbackMarker = {
                    if (previousMarker != null) marker.writeText(previousMarker) else marker.delete()
                }
            )
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            AppFileLogger.error("RuntimeInstaller", "Kotlin CLI installation failed", error)
            throw IOException("Kotlin CLI installation failed: ${error.message ?: error.javaClass.simpleName}", error)
        } finally {
            staging.deleteRecursively()
            archive.delete()
        }
    }

    private fun countTarEntries(archive: File): Int {
        var count = 0
        TarArchiveInputStream(GZIPInputStream(FileInputStream(archive))).use { tar ->
            while (tar.nextEntry != null) count++
        }
        return count.coerceAtLeast(1)
    }

    private fun extractRadare2Tar(archive: File, destination: File, onEntry: (String) -> Unit) {
        val base = destination.canonicalFile
        destination.mkdirs()
        TarArchiveInputStream(GZIPInputStream(FileInputStream(archive))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                val name = entry.name
                val segments = name.split('/')
                require(name.isNotBlank() && !name.startsWith("/") && segments.none { it == ".." }) {
                    "Unsafe Radare2 archive entry: $name"
                }
                val output = File(destination, name).canonicalFile
                require(output.path == base.path || output.path.startsWith(base.path + File.separator)) {
                    "Radare2 archive entry escapes destination: $name"
                }
                if (entry.isDirectory) {
                    output.mkdirs()
                    if (entry.mode > 0) Os.chmod(output.absolutePath, entry.mode and 0x1ff)
                } else if (entry.isSymbolicLink) {
                    val linkName = entry.linkName
                    val target = File(output.parentFile, linkName).canonicalFile
                    require(!linkName.startsWith("/") && linkName.split('/').none { it == ".." } &&
                        (target.path == base.path || target.path.startsWith(base.path + File.separator))) {
                        "Unsafe Radare2 symbolic link: $name -> $linkName"
                    }
                    output.parentFile?.mkdirs()
                    if (output.exists()) output.delete()
                    Os.symlink(linkName, output.absolutePath)
                } else {
                    require(!entry.isLink) { "Radare2 archive hard links are not supported: $name" }
                    output.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(output)).use { tar.copyTo(it) }
                    if (entry.mode > 0) Os.chmod(output.absolutePath, entry.mode and 0x1ff)
                }
                onEntry(name)
            }
        }
    }

    private fun countAssetFiles(path: String): Int {
        val children = app.assets.list(path).orEmpty()
        if (children.isEmpty()) return 1
        return children.sumOf { countAssetFiles(path + "/" + it) }
    }

    private fun copyAssetTree(assetPath: String, destination: File, onFile: (String) -> Unit) {
        val children = app.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            destination.parentFile?.mkdirs()
            app.assets.open(assetPath).use { input -> destination.outputStream().use { output -> input.copyTo(output) } }
            if (assetPath.contains("/bin/")) {
                destination.setReadable(true, false)
                destination.setExecutable(true, false)
            }
            onFile(assetPath.substringAfterLast('/'))
            return
        }
        destination.mkdirs()
        children.forEach { child -> copyAssetTree(assetPath + "/" + child, File(destination, child), onFile) }
    }
}
