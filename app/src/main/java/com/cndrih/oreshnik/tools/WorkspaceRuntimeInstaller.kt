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

    fun installBundled(onProgress: ((String, Int, Int, Long) -> Unit)? = null): String {
        AppFileLogger.info("RuntimeInstaller", "Starting bundled runtime validation and extraction")
        val abi = Build.SUPPORTED_ABIS.firstOrNull { candidate ->
            runCatching { app.assets.list("runtimes/$candidate")?.isNotEmpty() == true }.getOrDefault(false)
        } ?: return "No native runtime bundle for ABI " + Build.SUPPORTED_ABIS.joinToString() + ". Python/pip/grep remain available."
        val assetPath = "runtimes/$abi"
        val manifest = runCatching {
            app.assets.open("$assetPath/manifest.txt").bufferedReader().use { it.readText().trim() }
        }.getOrElse { throw IOException("Bundled runtime manifest is missing for $abi", it) }
        require(manifest.isNotBlank()) { "Bundled runtime manifest is empty" }

        val hasRadare2Assets = app.assets.list("$assetPath/radare2")?.contains("r2.tar.gz") == true
        val hasKotlinAssets = app.assets.list("kotlin")?.contains("kotlin-compiler.zip") == true
        val kotlinManifest = "ORESHNIK-KOTLIN-CLI-2.4.21"
        val kotlinMarker = File(root, ".kotlin-cli-installed")
        val kotlinHome = File(root, "kotlin/kotlinc")
        val kotlinReady = !hasKotlinAssets || (
            kotlinMarker.isFile && kotlinMarker.readText() == kotlinManifest &&
                File(kotlinHome, "lib/kotlin-compiler.jar").isFile &&
                File(kotlinHome, "bin/kotlinc").isFile &&
                File(kotlinHome, "bin/kotlin").isFile
        )
        val hasSecurityToolsAsset = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && app.assets.list("")?.contains("security-tools.zip") == true
        val securityToolsMarker = File(root, ".security-tools-installed")
        val securityToolsRoot = File(root, "security-tools")
        val securityToolsManifest = "ORESHNIK-HEADLESS-TOOLS-2026-11-29-v2"
        val nativeLibraryDirectory = File(app.applicationInfo.nativeLibraryDir)
        val securityNativeExecutables = listOf("frida-server", "nuclei", "httpx", "subfinder", "gobuster", "ffuf")
        val securityToolsReady = !hasSecurityToolsAsset || (
            securityToolsMarker.isFile && securityToolsMarker.readText() == securityToolsManifest &&
                File(securityToolsRoot, "rizin/bin/rizin").isFile &&
                File(nativeLibraryDirectory, "libexec_sec_rizin.so").canExecute() &&
                securityNativeExecutables.all { File(securityToolsRoot, "bin/$it").isFile &&
                    File(nativeLibraryDirectory, "libexec_sec_$it.so").canExecute() } &&
                File(securityToolsRoot, "reverse/smali.jar").isFile &&
                File(securityToolsRoot, "reverse/baksmali.jar").isFile &&
                File(securityToolsRoot, "python/sqlmap/sqlmap.py").isFile &&
                File(securityToolsRoot, "python/dirsearch/dirsearch.py").isFile
        )
        val radare2Manifest = if (hasRadare2Assets) app.assets.open("$assetPath/radare2/manifest.txt").bufferedReader().use { it.readText().trim() } else "not-bundled"
        val installManifest = manifest + "\nradare2=" + radare2Manifest
        val decompilerBundlePresent = app.assets.list("decompilers")?.contains("decompilers.zip") == true
        val decompilerManifest = if (decompilerBundlePresent) {
            app.assets.open("decompilers/manifest.txt").bufferedReader().use { it.readText().trim() }
        } else "not-bundled"
        val decompilerMarker = File(root, ".decompilers-installed")
        val decompilerRoot = File(root, "decompilers")
        val decompilerReady = !decompilerBundlePresent || (
            decompilerMarker.isFile && decompilerMarker.readText() == decompilerManifest &&
                File(decompilerRoot, "jadx/bin/jadx").isFile &&
                File(decompilerRoot, "apktool/apktool_3.0.3.jar").isFile &&
                File(nativeLibraryDirectory, "libjava_exec.so").canExecute() &&
                File(decompilerRoot, "$javaRuntimeDirectoryName/bin/java").let { javaHomeLauncher ->
                    javaHomeLauncher.isFile && runCatching {
                        javaHomeLauncher.canonicalFile == File(nativeLibraryDirectory, "libjava_exec.so").canonicalFile
                    }.getOrDefault(false)
                } &&
                File(decompilerRoot, "$javaRuntimeDirectoryName/bin/oreshnik-java-wrapper").let { wrapper ->
                    wrapper.isFile && runCatching { wrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1") }.getOrDefault(false)
                } &&
                File(decompilerRoot, "$javaRuntimeDirectoryName/lib/server/libjvm.so").isFile &&
                File(decompilerRoot, "$javaRuntimeDirectoryName/lib/libc++_shared.so").isFile &&
                File(decompilerRoot, "$javaRuntimeDirectoryName/lib/modules").isFile
        )
        val marker = File(root, ".bundled-runtime-$abi")
        val radare2Marker = File(root, ".radare2-installed")
        val phpIni = File(root, "php/php.ini")
        val composerPhar = File(root, "composer/composer.phar")
        val hasNodeAsset = app.assets.list("$assetPath/node")?.isNotEmpty() == true
        val hasNetworkAssets = app.assets.list("$assetPath/network/bin")?.isNotEmpty() == true
        val networkBin = File(root, "network/bin")
        val networkTools = listOf("ssh", "sftp", "scp", "curl", "smb2-ls", "smb2-cp")
        val networkReady = !hasNetworkAssets || networkTools.all {
            File(networkBin, it).isFile && File(nativeLibraryDirectory, "libexec_net_$it.so").canExecute()
        }
        val nodeBinary = File(app.applicationInfo.nativeLibraryDir, "libnode_exec.so")
        val nodeReady = !hasNodeAsset || (nodeBinary.isFile && nodeBinary.canExecute() &&
            File(root, "node/lib/node_modules/npm/bin/npm-cli.js").isFile)
        val r2Binary = File(nativeLibraryDirectory, "libexec_r2.so")
        val radare2Ready = !hasRadare2Assets || (radare2Marker.isFile && radare2Marker.readText() == radare2Manifest &&
            r2Binary.isFile && r2Binary.canExecute() && File(app.filesDir, "libs/libc++_shared.so").isFile &&
            File(app.filesDir, "r2work/radare2/plugins").isDirectory)
        if (marker.isFile && marker.readText() == installManifest && phpIni.isFile && composerPhar.isFile && nodeReady && networkReady && radare2Ready && decompilerReady && securityToolsReady && kotlinReady) {
            onProgress?.invoke("Workspace runtimes already extracted", 1, 1, 0L)
            AppFileLogger.info("RuntimeInstaller", "Bundled runtimes already installed for $abi")
            return "Bundled runtimes already installed for $abi: $manifest"
        }

        val staging = File(app.cacheDir, "runtime-assets-$abi").apply { deleteRecursively(); mkdirs() }
        try {
            val totalFiles = countAssetFiles(assetPath).coerceAtLeast(1)
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var extractedFiles = 0
            copyAssetTree(assetPath, staging) { relative ->
                extractedFiles++
                val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                val eta = (totalFiles - extractedFiles).coerceAtLeast(0) * (elapsed / extractedFiles.coerceAtLeast(1))
                onProgress?.invoke(relative, extractedFiles, totalFiles, eta)
            }
            listOf("node", "php", "composer", "network", "radare2").forEach { folder ->
                val staged = File(staging, folder)
                if (staged.exists()) {
                    val destination = File(root, folder)
                    if (destination.exists()) destination.deleteRecursively()
                    if (!staged.renameTo(destination)) {
                        staged.copyRecursively(destination, overwrite = true)
                        staged.deleteRecursively()
                    }
                }
            }
            if (hasNodeAsset) {
                val executable = File(app.applicationInfo.nativeLibraryDir, "libnode_exec.so")
                require(executable.isFile && executable.canExecute()) {
                    "Android did not extract the bundled Node.js executable with execute permission"
                }
                require(File(root, "node/lib/node_modules/npm/bin/npm-cli.js").isFile) { "Bundled npm package is incomplete" }
                require(File(root, "node/lib/node_modules/npm/bin/npx-cli.js").isFile) { "Bundled npx package is incomplete" }
            }
            if (hasNetworkAssets) {
                require(networkBin.isDirectory) { "Bundled network tools folder is missing" }
                networkBin.listFiles()?.filter { it.isFile }?.forEach { binary ->
                    binary.setReadable(true, false)
                    binary.setExecutable(true, false)
                }
                val missingNetworkTools = networkTools.filterNot { File(networkBin, it).isFile && File(networkBin, it).canExecute() }
                require(missingNetworkTools.isEmpty()) { "Bundled network tools are incomplete: " + missingNetworkTools.joinToString() }
            }
            if (hasRadare2Assets) installRadare2(File(root, "radare2"), radare2Manifest, onProgress)
            if (hasSecurityToolsAsset) installSecurityTools(securityToolsManifest, onProgress)
            if (decompilerBundlePresent) installDecompilerBundle(decompilerManifest, onProgress)
            if (hasKotlinAssets) installKotlinBundle(kotlinManifest, onProgress)
            require(phpIni.isFile) { "Bundled PHP configuration is missing" }
            require(composerPhar.isFile) { "Bundled Composer PHAR is missing" }
            val temp = File(root, "php/tmp").apply { mkdirs() }
            val modifiedIni = phpIni.readText()
                .replace(Regex("(?m)^date\\.timezone\\s*=.*$"), "date.timezone=UTC")
                .replace(Regex("(?m)^upload_tmp_dir\\s*=.*$"), "upload_tmp_dir = \"" + temp.absolutePath + "\"")
                .replace(Regex("(?m)^session\\.save_path\\s*=.*$"), "session.save_path = \"" + temp.absolutePath + "\"")
                .replace(Regex("(?m)^sys_temp_dir\\s*=.*$"), "sys_temp_dir = \"" + temp.absolutePath + "\"")
            phpIni.writeText(modifiedIni)
            marker.writeText(installManifest)
            AppFileLogger.info("RuntimeInstaller", "Installed APK-bundled runtimes for $abi: $installManifest")
            return "Installed APK-bundled runtimes for $abi: $installManifest"
        } catch (error: Exception) {
            AppFileLogger.error("RuntimeInstaller", "Bundled runtime installation failed for $abi", error)
            throw IOException("Bundled runtime installation failed: " + (error.message ?: error.javaClass.simpleName), error)
        } finally {
            staging.deleteRecursively()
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
        archiveUri: Uri? = null
    ) {
        val marker = File(root, ".decompilers-installed")
        val destination = File(root, "decompilers")
        val jadxLauncher = File(destination, "jadx/bin/jadx")
        val apktoolJar = File(destination, "apktool/apktool_3.0.3.jar")
        val javaHome = File(destination, javaRuntimeDirectoryName)
        val javaHomeLauncher = File(javaHome, "bin/java")
        val javaSmokeWrapper = File(javaHome, "bin/oreshnik-java-wrapper")
        val nativeLibraryDirectory = File(app.applicationInfo.nativeLibraryDir)
        val javaLauncher = File(nativeLibraryDirectory, "libjava_exec.so")
        val javaNativeSharedCpp = File(nativeLibraryDirectory, "libc++_shared.so")
        val javaVm = File(javaHome, "lib/server/libjvm.so")
        val javaSharedCpp = File(javaHome, "lib/libc++_shared.so")
        if (archiveUri == null && marker.isFile && marker.readText() == manifest &&
            jadxLauncher.isFile && apktoolJar.isFile && javaLauncher.isFile && javaLauncher.canExecute() &&
            javaHomeLauncher.isFile && runCatching { javaHomeLauncher.canonicalFile == javaLauncher.canonicalFile }.getOrDefault(false) &&
            javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1") &&
            javaNativeSharedCpp.isFile && javaNativeSharedCpp.length() > 0L &&
            javaVm.isFile && javaSharedCpp.isFile && File(javaHome, "lib/modules").isFile) {
            return
        }

        val archive = File(app.cacheDir, "oreshnik-decompilers.zip")
        val staging = File(app.cacheDir, "oreshnik-decompilers-extract").apply {
            deleteRecursively()
            mkdirs()
        }
        val backup = File(app.cacheDir, "oreshnik-decompilers-backup")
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

            require(File(staging, "jadx/bin/jadx").isFile) {
                "JADX distribution is missing jadx/bin/jadx"
            }
            require(File(staging, "apktool/apktool_3.0.3.jar").isFile) {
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
            // The executable is loaded by Android's dynamic linker before java.main starts.
            // Keep libc++_shared.so beside libjava_exec.so in nativeLibraryDir, not only in
            // the writable runtime directory. This avoids relying on a child ProcessBuilder
            // environment variable to resolve the launcher's DT_NEEDED dependency.
            require(javaNativeSharedCpp.isFile && javaNativeSharedCpp.length() > 0L) {
                "This APK is missing libc++_shared.so beside libjava_exec.so in nativeLibraryDir. " +
                    "Rebuild with both OpenJDK runtime libraries packaged under jniLibs for this ABI."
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
            require(jadxLauncher.isFile && apktoolJar.isFile && javaLauncher.isFile && javaVm.isFile && javaSharedCpp.isFile) {
                "Java runtime or decompiler distributions could not be installed"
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
            // Some Android OpenJDK launchers re-exec JAVA_HOME/bin/java. Keep that expected
            // path, but point it at the APK-extracted executable because filesDir may be noexec.
            runCatching { Os.remove(javaHomeLauncher.absolutePath) }
            Os.symlink(javaLauncher.absolutePath, javaHomeLauncher.absolutePath)
            require(javaHomeLauncher.isFile && javaHomeLauncher.canonicalFile == javaLauncher.canonicalFile) {
                "Could not link JAVA_HOME/bin/java to the executable launcher in nativeLibraryDir"
            }
            // Keep bin/java as the nativeLibraryDir executable for PATH-based child tools,
            // and provide an explicit shell wrapper for the smoke test. Android can read a
            // script from filesDir through /system/bin/sh even when filesDir is mounted noexec.
            javaSmokeWrapper.writeText(
                buildString {
                    appendLine("#!/system/bin/sh")
                    appendLine("# ORESHNIK_JAVA_WRAPPER_V1")
                    appendLine("JAVA_HOME='${javaHome.absolutePath}'")
                    appendLine("NATIVE_LIBRARY_DIR='${nativeLibraryDirectory.absolutePath}'")
                    appendLine("export JAVA_HOME")
                    appendLine("export LD_LIBRARY_PATH=\"\\$NATIVE_LIBRARY_DIR:\\$JAVA_HOME/lib:\\$JAVA_HOME/lib/server:\\$JAVA_HOME/lib/jli:\\${LD_LIBRARY_PATH:-}\"")
                    appendLine("exec \"\\$JAVA_HOME/bin/java\" \"\\$@\"")
                }
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}NATIVE_LIBRARY_DIR:${'
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}JAVA_HOME/lib:${'
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}JAVA_HOME/lib/server:${'
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}JAVA_HOME/lib/jli:${'
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}{LD_LIBRARY_PATH:-}"
exec "${'
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}JAVA_HOME/bin/java" "${'
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
}@"
"""
            )
            javaSmokeWrapper.setReadable(true, false)
            require(javaSmokeWrapper.isFile && javaSmokeWrapper.readText().contains("ORESHNIK_JAVA_WRAPPER_V1")) {
                "Could not create the OpenJDK shell wrapper for the Android smoke test"
            }
            val launcherMode = Os.stat(javaLauncher.absolutePath).st_mode
            require((launcherMode and 0x49) != 0) {
                "Android did not mark the packaged Java launcher executable (mode=" +
                    Integer.toOctalString(launcherMode and 0x1ff) + ")"
            }
            val javaSmokeLog = File(app.cacheDir, "oreshnik-java-smoke-test.txt")
            val javaLibraryPath = listOf(
                nativeLibraryDirectory.absolutePath,
                javaHome.resolve("lib").path,
                javaHome.resolve("lib/server").path,
                javaHome.resolve("lib/jli").path,
                System.getenv("LD_LIBRARY_PATH").orEmpty()
            ).filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)
            val javaSmoke = try {
                ProcessBuilder("/system/bin/sh", javaSmokeWrapper.absolutePath, "-version")
                    .directory(javaHome)
                    .redirectErrorStream(true)
                    .redirectOutput(javaSmokeLog)
                    .apply {
                        environment()["JAVA_HOME"] = javaHome.absolutePath
                        environment()["TMPDIR"] = app.cacheDir.absolutePath
                        environment()["LD_LIBRARY_PATH"] = javaLibraryPath
                    }
                    .start()
            } catch (startError: IOException) {
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 shell wrapper could not start from ${javaSmokeWrapper.absolutePath}; native launcher=${javaLauncher.absolutePath}. " +
                        "The APK must include libc++_shared.so beside libjava_exec.so in ${nativeLibraryDirectory.absolutePath}. " +
                        "JAVA_HOME=${javaHome.absolutePath}",
                    startError
                )
            }
            val javaFinished = javaSmoke.waitFor(30, TimeUnit.SECONDS)
            if (!javaFinished) {
                javaSmoke.destroyForcibly()
                javaSmokeLog.delete()
                throw IOException(
                    "Android OpenJDK 21 smoke test timed out. Wrapper=${javaSmokeWrapper.absolutePath}; launcher=${javaLauncher.absolutePath}; " +
                        "nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath"
                )
            }
            val javaVersionOutput = javaSmokeLog.takeIf { it.isFile }?.readText().orEmpty()
            javaSmokeLog.delete()
            val javaExitCode = javaSmoke.exitValue()
            if (javaExitCode != 0 || !javaVersionOutput.contains("version \"21")) {
                val lowerOutput = javaVersionOutput.lowercase()
                val linkerHint = when {
                    lowerOutput.contains("libc++_shared.so") ->
                        "The dynamic linker could not resolve libc++_shared.so. The wrapper adds nativeLibraryDir and JAVA_HOME/lib to LD_LIBRARY_PATH; verify both ABI copies are packaged."
                    lowerOutput.contains("permission denied") ->
                        "Android denied execution of the native Java launcher. Verify libjava_exec.so is extracted with executable permissions; do not execute a launcher from filesDir."
                    else -> "Check the Android linker output and the packaged native runtime libraries."
                }
                throw IOException(
                    "Android OpenJDK 21 smoke test failed (exit=$javaExitCode). $linkerHint " +
                        "Launcher=${javaLauncher.absolutePath}; nativeLibraryDir=${nativeLibraryDirectory.absolutePath}; " +
                        "JAVA_HOME=${javaHome.absolutePath}; LD_LIBRARY_PATH=$javaLibraryPath. " +
                        "Output: ${javaVersionOutput.take(1200)}"
                )
            }
            marker.writeText(manifest)
            backup.deleteRecursively()
            AppFileLogger.info("JavaRuntimeInstaller", "OpenJDK 21 on-device smoke test passed; installed Java, JADX 1.5.7 and Apktool 3.0.3 to ${destination.absolutePath}")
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
            if (destination.exists()) destination.deleteRecursively()
            if (!staging.renameTo(destination)) {
                staging.copyRecursively(destination, overwrite = true)
                staging.deleteRecursively()
            }
            required.forEach { relative ->
                require(File(destination, relative).isFile) { "Installed security tool is missing: $relative" }
            }
            marker.writeText(manifest)
            AppFileLogger.info("SecurityToolsInstaller", "Installed headless reverse-engineering and security tools into ${destination.absolutePath}")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
        marker.delete()
        r2Root.deleteRecursively()
        pluginRoot.deleteRecursively()
        libraryRoot.deleteRecursively()
        val total = countTarEntries(core) + countTarEntries(plugins)
        var completed = 0
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            extractRadare2Tar(core, app.filesDir) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 core: $name", completed, total, eta)
            }
            extractRadare2Tar(plugins, pluginRoot) { name ->
                completed++
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val eta = (total - completed).coerceAtLeast(0) * (elapsed / completed.coerceAtLeast(1))
                onProgress?.invoke("Radare2 plugins: $name", completed, total, eta)
            }
            libraryRoot.mkdirs()
            libcxx.copyTo(File(libraryRoot, "libc++_shared.so"), overwrite = true)
            config.parentFile?.mkdirs()
            if (configBackup.isFile) configBackup.copyTo(config, overwrite = true)
            else config.writeText(
                "e scr.interactive = false\ne r2ghidra.sleighhome = " +
                    File(pluginRoot, "plugins/r2ghidra_sleigh").absolutePath + "\n"
            )
            require(binary.isFile && packagedR2.isFile && packagedR2.canExecute()) {
                "Radare2 launcher is missing from APK native-library storage or the runtime data was not extracted"
            }
            require(File(pluginRoot, "plugins").isDirectory) { "Radare2 decompiler plugins were not extracted" }
            require(File(libraryRoot, "libc++_shared.so").isFile) { "Radare2 C++ runtime library is missing" }
            marker.writeText(manifest)
            configBackup.delete()
            AppFileLogger.info("Radare2", "Installed Radare2 6.2.6 with r2ghidra/r2dec plugins")
        } catch (error: Exception) {
            marker.delete()
            r2Root.deleteRecursively()
            pluginRoot.deleteRecursively()
            if (configBackup.isFile) {
                config.parentFile?.mkdirs()
                configBackup.copyTo(config, overwrite = true)
            }
            AppFileLogger.error("Radare2", "Radare2 installation failed", error)
            throw IOException("Radare2 installation failed: " + (error.message ?: error.javaClass.simpleName), error)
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
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            val stagedKotlin = File(staging, "kotlinc")
            val targetKotlin = File(destination, "kotlinc")
            if (!stagedKotlin.renameTo(targetKotlin)) stagedKotlin.copyRecursively(targetKotlin, overwrite = true)
            marker.writeText(manifest)
            AppFileLogger.info("RuntimeInstaller", "Installed standalone Kotlin CLI 2.4.21")
        } catch (error: Exception) {
            marker.delete()
            destination.deleteRecursively()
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
