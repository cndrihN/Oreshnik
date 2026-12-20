package com.cndrih.oreshnik.tools

import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.cndrih.oreshnik.AppFileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

/**
 * Installs the Linux/AArch64 Android developer-toolchain component into Oreshnik's
 * one persistent Ubuntu PRoot rootfs. It never creates or manages another runtime.
 *
 * The checksum-pinned ZIP is only a transfer format. It is staged temporarily at
 * /var/cache/oreshnik inside the same Ubuntu rootfs, extracted to /opt/android-sdk,
 * then deleted after verification. All installed tools run through Ubuntu's PATH.
 */
class AndroidSdkManager(context: Context) {
    private val app = context.applicationContext
    private val ubuntu = UbuntuRuntimeManager(app)
    val sdkRoot: File get() = File(ubuntu.rootfs, "opt/android-sdk")
    private val archive = File(ubuntu.rootfs, "var/cache/oreshnik/android-sdk-linux-$SDK_BUNDLE_VERSION.zip")
    private val downloadUrl = "https://github.com/kaspersigi/android-sdk-linux-aarch64/releases/download/$SDK_BUNDLE_VERSION/android-sdk-linux.zip"

    data class Status(
        val installed: Boolean,
        val message: String,
        val root: File,
        val platforms: List<String>,
        val missing: List<String>,
        val nativeNdkSupported: Boolean = true
    )

    fun status(): Status {
        if (BuildAbi.isUnsupported(app)) {
            return Status(false, "The Linux AArch64 Android SDK is available only on ARM64 devices.", sdkRoot, emptyList(),
                listOf("ARM64 Android device required"), nativeNdkSupported = false)
        }
        if (!ubuntu.isInstalled()) {
            return Status(false, "Ubuntu runtime is not prepared. Install the complete Oreshnik XAPK first.", sdkRoot,
                emptyList(), listOf("Ubuntu runtime not prepared"), nativeNdkSupported = false)
        }
        val missing = mutableListOf<String>()
        val platform = File(sdkRoot, "platforms/android-36/android.jar")
        if (!platform.isFile || platform.length() == 0L) missing += "Android Platform 36"
        val buildTools = File(sdkRoot, "build-tools/36.0.0")
        listOf("aapt", "aapt2", "aidl", "zipalign", "apksigner", "d8").forEach { name ->
            val executable = File(buildTools, name)
            if (!hasExecutableMode(executable)) missing += "Build Tools $name"
        }
        val adb = File(sdkRoot, "platform-tools/adb")
        val fastboot = File(sdkRoot, "platform-tools/fastboot")
        if (!isAarch64Elf(adb)) missing += "ARM64 adb"
        if (!isAarch64Elf(fastboot)) missing += "ARM64 fastboot"
        val ndkRoot = File(sdkRoot, "ndk/$NDK_VERSION")
        if (!File(ndkRoot, "source.properties").isFile) missing += "Android NDK $NDK_VERSION"
        val clang = File(ndkRoot, "toolchains/llvm/prebuilt/linux-aarch64/bin/clang")
        val clangxx = File(ndkRoot, "toolchains/llvm/prebuilt/linux-aarch64/bin/clang++")
        if (!isAarch64Elf(clang)) missing += "ARM64 NDK Clang"
        if (!isAarch64Elf(clangxx)) missing += "ARM64 NDK Clang++"
        if (!File(sdkRoot, "cmdline-tools/latest/bin/sdkmanager").isFile) missing += "Android SDK command-line tools"
        if (!File(sdkRoot, "platform-tools/source.properties").isFile) missing += "Platform Tools metadata"
        val ready = missing.isEmpty() && markerMatches()
        val message = if (ready) {
            "Ready · Android 36 · Build Tools 36.0.0 · Platform Tools package 37.0.1 (ADB/fastboot source 37.0.0) · NDK $NDK_VERSION · CMake 4.1.2 · Linux AArch64"
        } else {
            "Not installed / incomplete · " + (if (missing.isEmpty()) listOf("SDK integrity marker") else missing).joinToString()
        }
        return Status(ready, message, sdkRoot, if (platform.isFile) listOf("36") else emptyList(), missing)
    }

    suspend fun installOrUpdate(onProgress: ((String, Long, Long) -> Unit)? = null): Status =
        withContext(Dispatchers.IO) {
            require(!BuildAbi.isUnsupported(app)) {
                "The Ubuntu Linux/AArch64 Android developer toolchain is supported on ARM64 Android devices only."
            }
            require(ubuntu.isInstalled()) {
                "Prepare the existing Ubuntu Linux rootfs before adding its Android developer-toolchain component."
            }
            if (status().installed) {
                // Repair executable bits and guest-relative command links for SDKs installed
                // by earlier app versions. In particular, the NDK launcher calls build/ndk-build.
                // An already-complete SDK needs no download or extraction, so it must not be
                // blocked by the free-space guard below (the installed SDK itself consumes
                // that space on a reused runtime).
                prepareRequiredExecutables(sdkRoot)
                normalizeNdkClangEntrypoints(sdkRoot)
                installCommandLinks()
                configureGradleAapt2()
                return@withContext status()
            }

            // Only a fresh install needs room for the archive, its expanded tree and headroom.
            val requiredFreeBytes = SDK_ARCHIVE_BYTES + SDK_EXPANDED_ESTIMATE_BYTES + 512L * 1024L * 1024L
            require(ubuntu.rootfs.usableSpace >= requiredFreeBytes) {
                "Ubuntu needs approximately ${requiredFreeBytes / (1024 * 1024 * 1024)} GiB free to add the Android developer-toolchain component. Available: ${ubuntu.rootfs.usableSpace / (1024 * 1024 * 1024)} GiB."
            }

            if (!archive.isFile || archive.length() != SDK_ARCHIVE_BYTES || sha256(archive) != SDK_SHA256) {
                archive.parentFile?.mkdirs()
                archive.delete()
                downloadArchive(onProgress)
            }
            require(archive.length() == SDK_ARCHIVE_BYTES && sha256(archive) == SDK_SHA256) {
                "The Ubuntu Android toolchain transfer archive failed its SHA-256 integrity check."
            }

            val opt = File(ubuntu.rootfs, "opt").apply { mkdirs() }
            val staging = File(opt, "android-sdk.installing-${UUID.randomUUID()}").apply { mkdirs() }
            val backup = File(opt, "android-sdk.previous")
            val stageRoot = staging.toPath().toAbsolutePath().normalize()
            val directoryModes = mutableListOf<Pair<File, Int>>()
            var entries = 0
            var extracted = 0L
            try {
                ZipArchiveInputStream(BufferedInputStream(FileInputStream(archive), 128 * 1024)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        entries++
                        require(entries <= MAX_ENTRIES) { "Android SDK archive contains too many entries." }
                        val rawName = entry.name.replace('\\', '/').removePrefix("./")
                        val relative = java.nio.file.Paths.get(rawName).normalize()
                        require(!relative.isAbsolute && relative.none { it.toString() == ".." }) {
                            "Unsafe Android SDK archive path: ${entry.name}"
                        }
                        val target = stageRoot.resolve(relative).normalize()
                        require(target.startsWith(stageRoot)) {
                            "Android SDK archive entry escapes the install directory: ${entry.name}"
                        }
                        requireNoSymlinkParents(stageRoot, target.parent)
                        val output = target.toFile()
                        when {
                            entry.isDirectory -> {
                                output.mkdirs()
                                directoryModes += output to (entry.unixMode and 0x1ff)
                            }
                            entry.isUnixSymlink -> {
                                val linkTarget = zip.readBytes().toString(Charsets.UTF_8).trim()
                                require(linkTarget.isNotBlank() && !linkTarget.startsWith('/')) {
                                    "Unsafe absolute/empty Android SDK symlink: ${entry.name}"
                                }
                                val resolved = target.parent.resolve(linkTarget).normalize()
                                require(resolved.startsWith(stageRoot)) {
                                    "Android SDK symlink escapes the install directory: ${entry.name}"
                                }
                                output.parentFile?.mkdirs()
                                Os.symlink(linkTarget, output.absolutePath)
                            }
                            else -> {
                                output.parentFile?.mkdirs()
                                FileOutputStream(output).use { stream ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val count = zip.read(buffer)
                                        if (count < 0) break
                                        extracted += count.toLong()
                                        require(extracted <= SDK_MAX_EXPANDED_BYTES) {
                                            "Android SDK archive exceeds the 8 GiB expanded-size safety limit."
                                        }
                                        stream.write(buffer, 0, count)
                                    }
                                }
                                val mode = entry.unixMode and 0x1ff
                                Os.chmod(output.absolutePath, if (mode == 0) 0x1a4 else mode)
                            }
                        }
                        if (entries % 500 == 0) {
                            onProgress?.invoke("Extracting Android SDK · ${entry.name}", extracted, SDK_EXPANDED_ESTIMATE_BYTES)
                        }
                    }
                }
                directoryModes.asReversed().forEach { (directory, mode) ->
                    if (directory.isDirectory && mode != 0) Os.chmod(directory.absolutePath, mode)
                }
                val stagedSdk = File(staging, "sdk")
                require(stagedSdk.isDirectory) {
                    "Android SDK archive did not contain its top-level sdk directory."
                }
                prepareRequiredExecutables(stagedSdk)
                normalizeNdkClangEntrypoints(stagedSdk)
                require(validateRequiredFiles(stagedSdk)) {
                    "The Android SDK archive did not contain the required ARM64 platform/build-tools/NDK files."
                }
                File(stagedSdk, ".oreshnik-sdk-ready").writeText(SDK_SHA256)
                if (backup.exists()) backup.deleteRecursively()
                val hadPrevious = sdkRoot.exists()
                if (hadPrevious && !sdkRoot.renameTo(backup)) {
                    throw IOException("Unable to preserve the previous Android SDK for rollback.")
                }
                if (!stagedSdk.renameTo(sdkRoot)) {
                    if (backup.exists()) backup.renameTo(sdkRoot)
                    throw IOException("Unable to activate the new Android SDK.")
                }
                backup.deleteRecursively()
                installCommandLinks()
                configureGradleAapt2()
                val checked = status()
                require(checked.installed) {
                    "Ubuntu Android developer-toolchain component was extracted but verification failed: ${checked.missing.joinToString()}"
                }
                AppFileLogger.info("AndroidSdk", "Installed Ubuntu Linux ARM64 developer toolchain component $SDK_BUNDLE_VERSION at ${sdkRoot.absolutePath}")
                onProgress?.invoke("Android SDK and NDK installed", extracted, extracted)
                checked
            } catch (error: Exception) {
                staging.deleteRecursively()
                if (!sdkRoot.exists() && backup.exists()) {
                    backup.renameTo(sdkRoot)
                }
                AppFileLogger.error("AndroidSdk", "Android SDK install/update failed", error)
                throw IOException("Ubuntu Android developer-toolchain setup failed: ${error.message ?: error.javaClass.simpleName}", error)
            } finally {
                if (backup.exists() && status().installed) backup.deleteRecursively()
                staging.deleteRecursively()
                // Keep only the installed toolchain component in this Ubuntu rootfs; the
                // verified 1+ GiB ZIP is a transient transfer file and is removed.
                if (status().installed) archive.delete()
            }
        }

    fun configureGradleAapt2() {
        if (!status().installed) return
        val gradleHome = File(ubuntu.rootfs, "root/.gradle").apply { mkdirs() }
        val properties = File(gradleHome, "gradle.properties")
        val key = "android.aapt2FromMavenOverride"
        val setting = "$key=/opt/android-sdk/build-tools/36.0.0/aapt2"
        val existing = properties.takeIf { it.isFile }?.readLines().orEmpty()
        val updated = existing.filterNot { it.substringBefore('=').trim() == key } + setting
        properties.writeText(updated.joinToString("\n", postfix = "\n"))
    }

    private fun installCommandLinks() {
        val bin = File(ubuntu.rootfs, "usr/local/bin").apply { mkdirs() }
        val links = linkedMapOf(
            "adb" to "platform-tools/adb",
            "fastboot" to "platform-tools/fastboot",
            "sdkmanager" to "cmdline-tools/latest/bin/sdkmanager",
            "avdmanager" to "cmdline-tools/latest/bin/avdmanager",
            "aapt" to "build-tools/36.0.0/aapt",
            "aapt2" to "build-tools/36.0.0/aapt2",
            "aidl" to "build-tools/36.0.0/aidl",
            "zipalign" to "build-tools/36.0.0/zipalign",
            "apksigner" to "build-tools/36.0.0/apksigner",
            "d8" to "build-tools/36.0.0/d8",
            "clang" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/clang",
            "clang++" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/clang++",
            "llvm-ar" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-ar",
            "llvm-ranlib" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-ranlib",
            "llvm-strip" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-strip",
            "llvm-objcopy" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-objcopy",
            "llvm-objdump" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-objdump",
            "llvm-readelf" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-readelf",
            "llvm-nm" to "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/llvm-nm",
            "cmake" to "cmake/4.1.2/bin/cmake",
            "ninja" to "cmake/4.1.2/bin/ninja"
        )
        links.forEach { (name, relative) ->
            val source = File(sdkRoot, relative)
            if (!source.exists()) return@forEach
            val target = File(bin, name)
            runCatching {
                if (target.exists() || Files.isSymbolicLink(target.toPath())) Files.delete(target.toPath())
                // Store a relative link from /usr/local/bin into this same Ubuntu rootfs.
                // Host-side /data/data/... paths are not valid paths inside the PRoot guest.
                val guestRelativeTarget = bin.toPath().toAbsolutePath().normalize()
                    .relativize(source.toPath().toAbsolutePath().normalize()).toString()
                Os.symlink(guestRelativeTarget, target.absolutePath)
            }.onFailure { AppFileLogger.warn("AndroidSdk", "Unable to create Ubuntu SDK PATH link for $name", it) }
        }

        // ndk-build is a shell launcher that resolves its sibling build/ directory
        // relative to $0. A symlink under /usr/local/bin changes $0 and makes it
        // look for /usr/local/bin/build/ndk-build. Use a wrapper that execs the
        // canonical launcher path inside Ubuntu so its own relative lookup works.
        val ndkBuildLauncher = File(sdkRoot, "ndk/$NDK_VERSION/ndk-build")
        val ndkBuildCommand = File(bin, "ndk-build")
        runCatching {
            if (ndkBuildCommand.exists() || Files.isSymbolicLink(ndkBuildCommand.toPath())) {
                Files.delete(ndkBuildCommand.toPath())
            }
            require(ndkBuildLauncher.isFile) {
                "Android NDK launcher is missing: ${ndkBuildLauncher.absolutePath}"
            }
            val ndkBuildGuestPath = "/opt/android-sdk/ndk/$NDK_VERSION/ndk-build"
            ndkBuildCommand.writeText(
                """
                #!/bin/sh
                set -eu
                if [ ! -x "$ndkBuildGuestPath" ]; then
                    printf 'Android NDK launcher not found: %s\n' "$ndkBuildGuestPath" >&2
                    exit 127
                fi
                exec "$ndkBuildGuestPath" "${'$'}@"
                """.trimIndent() + "\n"
            )
            Os.chmod(ndkBuildCommand.absolutePath, 0x1ed) // 0755
        }.onFailure {
            AppFileLogger.warn("AndroidSdk", "Unable to install the Ubuntu ndk-build command wrapper", it)
        }

    }

    /**
     * Some Android app-private filesystems report File.canExecute() as false for paths
     * that PRoot executes from the Ubuntu rootfs. Validate the actual Unix permission
     * bits instead; the PRoot command smoke tests prove execution under the guest ABI.
     */
    private fun hasExecutableMode(file: File): Boolean {
        if (!file.isFile) return false
        return runCatching {
            val mode = Os.stat(file.canonicalPath).st_mode
            (mode and (OsConstants.S_IXUSR or OsConstants.S_IXGRP or OsConstants.S_IXOTH)) != 0
        }.getOrDefault(false)
    }

    /**
     * SDK ZIP extraction must retain executable permission bits for native tools and
     * launcher scripts. Normalize the required entrypoints after extraction so a ZIP
     * producer or filesystem that drops those bits cannot leave a half-installed SDK.
     */
    private fun prepareRequiredExecutables(root: File) {
        val required = listOf(
            "build-tools/36.0.0/aapt",
            "build-tools/36.0.0/aapt2",
            "build-tools/36.0.0/aidl",
            "build-tools/36.0.0/zipalign",
            "build-tools/36.0.0/apksigner",
            "build-tools/36.0.0/d8",
            "platform-tools/adb",
            "platform-tools/fastboot",
            "cmdline-tools/latest/bin/sdkmanager",
            "cmdline-tools/latest/bin/avdmanager",
            "ndk/$NDK_VERSION/ndk-build",
            "ndk/$NDK_VERSION/build/ndk-build",
            "ndk/$NDK_VERSION/prebuilt/linux-aarch64/bin/make",
            "cmake/3.22.1/bin/cmake",
            "cmake/3.22.1/bin/ninja",
            "cmake/4.1.2/bin/cmake",
            "cmake/4.1.2/bin/ninja"
        )
        val canonicalRoot = root.canonicalFile.toPath()
        required.forEach { relative ->
            val entry = File(root, relative)
            require(entry.isFile) { "Android SDK is missing required executable: $relative" }
            val resolved = entry.canonicalFile
            require(resolved.toPath().startsWith(canonicalRoot)) {
                "Android SDK executable resolves outside the SDK root: $relative"
            }
            Os.chmod(resolved.absolutePath, 0x1ed) // 0755
        }
    }

    private fun validateRequiredFiles(root: File): Boolean {
        val required = listOf(
            "platform-tools/adb", "platform-tools/fastboot", "platform-tools/source.properties",
            "platforms/android-36/android.jar",
            "build-tools/36.0.0/aapt", "build-tools/36.0.0/aapt2",
            "build-tools/36.0.0/aidl", "build-tools/36.0.0/zipalign",
            "build-tools/36.0.0/apksigner", "build-tools/36.0.0/d8",
            "cmdline-tools/latest/bin/sdkmanager", "cmdline-tools/latest/bin/avdmanager",
            "ndk/$NDK_VERSION/source.properties", "ndk/$NDK_VERSION/ndk-build",
            "ndk/$NDK_VERSION/prebuilt/linux-aarch64/bin/make",
            "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/clang",
            "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/clang++",
            "cmake/3.22.1/bin/cmake", "cmake/3.22.1/bin/ninja",
            "cmake/4.1.2/bin/cmake", "cmake/4.1.2/bin/ninja"
        )
        return required.all { File(root, it).isFile }
    }

    private fun markerMatches(): Boolean =
        File(sdkRoot, ".oreshnik-sdk-ready").takeIf { it.isFile }?.readText()?.trim() == SDK_SHA256 &&
            validateRequiredFiles(sdkRoot) &&
            isAarch64Elf(File(sdkRoot, "platform-tools/adb")) &&
            isAarch64Elf(File(sdkRoot, "build-tools/36.0.0/aapt2")) &&
            isAarch64Elf(File(sdkRoot, "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin/clang"))

    private fun downloadArchive(onProgress: ((String, Long, Long) -> Unit)?) {
        val partial = File(archive.parentFile, archive.name + ".part")
        partial.delete()
        val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Oreshnik-Android-SDK-Installer")
        }
        try {
            connection.connect()
            require(connection.responseCode in 200..299) {
                "Android SDK download returned HTTP ${connection.responseCode}."
            }
            val total = connection.contentLengthLong.takeIf { it > 0L } ?: SDK_ARCHIVE_BYTES
            require(total <= MAX_DOWNLOAD_BYTES) { "Android SDK download exceeded its expected size limit." }
            connection.inputStream.buffered(128 * 1024).use { input ->
                FileOutputStream(partial).buffered(128 * 1024).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var received = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count.toLong()
                        require(received <= SDK_ARCHIVE_BYTES) { "Android SDK download is larger than the pinned release asset." }
                        output.write(buffer, 0, count)
                        if (received % (4L * 1024L * 1024L) < count) {
                            onProgress?.invoke("Downloading Android SDK · ${received / (1024 * 1024)} MiB", received, total)
                        }
                    }
                    output.flush()
                    require(received == SDK_ARCHIVE_BYTES) {
                        "Android SDK download size mismatch: expected $SDK_ARCHIVE_BYTES bytes, got $received."
                    }
                }
            }
            require(sha256(partial) == SDK_SHA256) { "Android SDK archive SHA-256 verification failed." }
            if (archive.exists()) archive.delete()
            require(partial.renameTo(archive)) { "Unable to finalize the downloaded Android SDK archive." }
        } finally {
            connection.disconnect()
            partial.delete()
        }
    }

    /**
     * The community r30 package retains Google's versioned Clang driver layout.
     * Some Android app-private filesystems do not consistently resolve the
     * two public symlink entrypoints during Java canonical-path inspection.
     * Validate the versioned ELF itself, then recreate only broken/non-ELF
     * clang/clang++ aliases as relative links inside the staged SDK.
     */
    private fun normalizeNdkClangEntrypoints(root: File) {
        val bin = File(root, "ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-aarch64/bin")
        require(bin.isDirectory) { "Android NDK Clang bin directory is missing: $bin" }

        val candidates = (
            listOf(File(bin, "clang-21")) +
                bin.listFiles().orEmpty().filter { it.name.startsWith("clang-21.") } +
                listOf(File(bin, "clang"))
            ).distinctBy { it.absolutePath }
        val compiler = candidates.firstOrNull { isAarch64Elf(it) }
        if (compiler == null) {
            val details = candidates.joinToString("; ") { candidate ->
                val link = runCatching { Files.readSymbolicLink(candidate.toPath()).toString() }
                    .getOrDefault("<not-a-symlink>")
                val canonical = runCatching { candidate.canonicalPath }.getOrDefault("<unresolved>")
                "${candidate.name}(exists=${candidate.exists()}, file=${candidate.isFile}, link=$link, canonical=$canonical)"
            }
            throw IllegalArgumentException(
                "The NDK r30 AArch64 Clang driver ELF is missing or invalid. Checked: $details"
            )
        }

        val canonicalCompiler = compiler.toPath().toRealPath()
        require(canonicalCompiler.startsWith(root.canonicalFile.toPath())) {
            "The NDK Clang compiler resolves outside the staged SDK: $canonicalCompiler"
        }
        Os.chmod(canonicalCompiler.toString(), 0x1ed)

        listOf("clang", "clang++").forEach { name ->
            val entrypoint = File(bin, name)
            if (!isAarch64Elf(entrypoint)) {
                require(!entrypoint.isDirectory || Files.isSymbolicLink(entrypoint.toPath())) {
                    "Refusing to replace an NDK Clang directory: $entrypoint"
                }
                Files.deleteIfExists(entrypoint.toPath())
                Os.symlink(compiler.name, entrypoint.absolutePath)
            }
            require(isAarch64Elf(entrypoint)) {
                "NDK Clang entrypoint is not a valid ARM64 ELF after normalization: $entrypoint"
            }
        }
    }

    private fun isAarch64Elf(file: File): Boolean {
        if (!Files.isRegularFile(file.toPath())) return false
        return runCatching {
            val realPath = file.toPath().toRealPath()
            Files.newInputStream(realPath).use { input ->
                val header = ByteArray(20)
                var offset = 0
                while (offset < header.size) {
                    val count = input.read(header, offset, header.size - offset)
                    if (count < 0) return false
                    offset += count
                }
                val machine = (header[18].toInt() and 0xff) or
                    ((header[19].toInt() and 0xff) shl 8)
                header[0] == 0x7f.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte() &&
                    header[4] == 2.toByte() && // ELFCLASS64
                    header[5] == 1.toByte() && // ELFDATA2LSB
                    machine == 183 // EM_AARCH64
            }
        }.getOrDefault(false)
    }

    private fun requireNoSymlinkParents(root: Path, parent: Path?) {
        if (parent == null) return
        var current = root
        for (segment in root.relativize(parent.normalize())) {
            current = current.resolve(segment)
            require(!Files.isSymbolicLink(current)) {
                "Android SDK archive contains an entry below a symlink directory: $current"
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val SDK_BUNDLE_VERSION = "v1.0.12"
        const val SDK_ARCHIVE_BYTES = 1_075_905_410L
        const val SDK_EXPANDED_ESTIMATE_BYTES = 4L * 1024L * 1024L * 1024L
        const val SDK_MAX_EXPANDED_BYTES = 8L * 1024L * 1024L * 1024L
        const val SDK_SHA256 = "23f7a657cf12db907b82c6b743ea93ddb84b0e1fe96a680a6a2287587f78a9de"
        const val NDK_VERSION = "30.0.16248370"
        private const val MAX_ENTRIES = 250_000
        private const val MAX_DOWNLOAD_BYTES = 1_200_000_000L
    }
}

/** The Linux AArch64 SDK and NDK archive is not compatible with x86_64-only Android devices. */
private object BuildAbi {
    fun isUnsupported(context: Context): Boolean =
        android.os.Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a"
}
