package com.cndrih.oreshnik.tools

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Xml
import com.cndrih.oreshnik.AppFileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Installs official Android platform data and Java build tools into app-private storage.
 * Linux-host binaries are replaced by APK-packaged Android/Bionic executables.
 * GitHub Actions uses the official Android NDK r30 (30.0.16248370) to cross-compile native artifacts
 * for arm64-v8a and x86_64. Linux-host NDK compiler/CMake executables are not Android/Bionic tools;
 * arbitrary workspace externalNativeBuild builds remain desktop-CI operations.
 */
class AndroidSdkManager(context: Context) {
    private val app = context.applicationContext
    val sdkRoot = File(app.filesDir, "android-sdk")
    private val buildToolsVersion = "36.0.0"
    private val platforms = listOf("35", "36")
    private val nativeTools = listOf("aapt", "aapt2", "aidl", "zipalign", "split-select", "javac")
    private val javaRuntimeDirectoryName = if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") {
        "java-21-openjdk-x86_64"
    } else {
        "java-21-openjdk"
    }
    private val javaHome = File(app.filesDir, "runtimes/decompilers/" + javaRuntimeDirectoryName)
    private val maxExpandedBytes = 1024L * 1024L * 1024L

    data class Status(
        val installed: Boolean,
        val message: String,
        val root: File,
        val platforms: List<String>,
        val missing: List<String>,
        val nativeNdkSupported: Boolean = false
    )

    private data class PackageArchive(
        val path: String,
        val url: String,
        val checksumType: String,
        val checksum: String,
        val size: Long
    )

    fun status(): Status {
        refreshNativeToolLinks()
        val missing = mutableListOf<String>()
        val installedPlatforms = platforms.filter { api ->
            val jar = File(sdkRoot, "platforms/android-" + api + "/android.jar")
            jar.isFile && jar.length() > 0L
        }
        (platforms - installedPlatforms.toSet()).forEach { missing += "Android API " + it + " android.jar" }
        val buildTools = File(sdkRoot, "build-tools/" + buildToolsVersion)
        nativeTools.filterNot { name ->
            val executable = File(buildTools, name)
            executable.isFile && executable.canExecute()
        }.forEach { missing += "Bionic " + it }
        if (!File(buildTools, "source.properties").isFile) missing += "Build Tools source.properties"
        listOf("lib/apksigner.jar", "lib/d8.jar", "lib/ecj.jar").filterNot {
            File(buildTools, it).isFile && File(buildTools, it).length() > 0L
        }.forEach { missing += it }
        nativeTools.filterNot { name ->
            val executable = File(app.applicationInfo.nativeLibraryDir, "libexec_android_" + name + ".so")
            executable.isFile && executable.canExecute()
        }.forEach { missing += "APK native tool " + it }
        if (Build.VERSION.SDK_INT < 30) missing += "Android 11/API 30 or newer"
        val ready = missing.isEmpty()
        return Status(
            ready,
            if (ready) "Ready · Android APIs " + installedPlatforms.joinToString() +
                " · Build Tools " + buildToolsVersion + " · Bionic tools verified"
            else "Incomplete · " + missing.joinToString(),
            sdkRoot,
            installedPlatforms,
            missing,
            nativeNdkSupported = false
        )
    }

    suspend fun installOrRepair(onProgress: ((String, Long, Long) -> Unit)? = null): Status =
        withContext(Dispatchers.IO) {
            require(Build.VERSION.SDK_INT >= 30) {
                "The Android/Bionic SDK executables require Android 11 (API 30) or newer."
            }
            val abi = Build.SUPPORTED_ABIS.firstOrNull()
            require(abi == "arm64-v8a" || abi == "x86_64") {
                "No Android SDK toolchain is packaged for this device ABI: " + Build.SUPPORTED_ABIS.joinToString()
            }
            nativeTools.forEach { name ->
                val bundled = File(app.applicationInfo.nativeLibraryDir, "libexec_android_" + name + ".so")
                require(bundled.isFile && bundled.canExecute()) {
                    "This APK is missing verified Android/Bionic " + name + " for " + abi +
                        ". Rebuild Oreshnik with the Android SDK native-tool bundle."
                }
            }
            val stage = File(app.cacheDir, "oreshnik-sdk-stage-" + UUID.randomUUID()).apply {
                deleteRecursively()
                mkdirs()
            }
            val backup = File(app.cacheDir, "oreshnik-sdk-backup-" + UUID.randomUUID()).apply { mkdirs() }
            val downloads = File(app.cacheDir, "oreshnik-sdk-downloads").apply { mkdirs() }
            val changed = mutableListOf<Triple<File, File, Boolean>>()
            try {
                val metadata = File(app.cacheDir, "android-sdk-repository.xml")
                onProgress?.invoke("Reading official Android SDK package metadata", 0L, 0L)
                download(URL(REPOSITORY_URL), metadata, null)

                val wanted = platforms.map { "platforms;android-" + it } + "build-tools;" + buildToolsVersion
                wanted.forEachIndexed { index, packagePath ->
                    val pkg = findPackage(metadata, packagePath)
                        ?: throw IOException("Google SDK repository does not offer Linux package " + packagePath + ".")
                    val sizeLimit = if (packagePath.startsWith("platforms;")) 512L * 1024L * 1024L else 256L * 1024L * 1024L
                    require(pkg.size in 1..sizeLimit) { "Unexpected Android SDK archive size for " + packagePath }
                    val archive = File(downloads, pkg.url.substringAfterLast('/'))
                    if (!archive.isFile || !checkDigest(archive, pkg.checksumType, pkg.checksum)) {
                        archive.delete()
                        download(URL(REPOSITORY_BASE + pkg.url), archive) { received, total ->
                            onProgress?.invoke("Downloading " + packagePath, received, total)
                        }
                    }
                    require(checkDigest(archive, pkg.checksumType, pkg.checksum)) {
                        "Checksum verification failed for " + packagePath
                    }
                    val extracted = File(stage, "package-" + index).apply { mkdirs() }
                    extractZip(archive, extracted) { done, total ->
                        onProgress?.invoke("Extracting " + packagePath, done, total)
                    }
                    if (packagePath.startsWith("platforms;")) {
                        val api = packagePath.substringAfter("android-")
                        val source = findDir(extracted, "android.jar")
                            ?: throw IOException(packagePath + " archive does not contain android.jar.")
                        val target = File(stage, "sdk/platforms/android-" + api)
                        target.parentFile?.mkdirs()
                        moveDirectory(source, target)
                    } else {
                        val source = findDir(extracted, "source.properties", "lib/apksigner.jar")
                            ?: throw IOException("Build Tools archive is missing source.properties or apksigner.jar.")
                        val target = File(stage, "sdk/build-tools/" + buildToolsVersion)
                        target.parentFile?.mkdirs()
                        moveDirectory(source, target)
                    }
                    extracted.deleteRecursively()
                }

                val stagedRoot = File(stage, "sdk")
                val stagedBuildTools = File(stagedRoot, "build-tools/" + buildToolsVersion)
                require(File(stagedBuildTools, "lib/apksigner.jar").isFile &&
                    File(stagedBuildTools, "lib/d8.jar").isFile) {
                    "Build Tools is missing apksigner.jar or d8.jar."
                }
                val ecjAsset = File(app.cacheDir, "oreshnik-ecj.jar")
                app.assets.open("android-sdk-tools/ecj.jar").use { input ->
                    FileOutputStream(ecjAsset).use { output -> input.copyTo(output) }
                }
                require(ecjAsset.isFile && ecjAsset.length() > 0L) {
                    "The APK is missing the bundled Eclipse Java compiler (ECJ)."
                }
                File(stagedBuildTools, "lib").mkdirs()
                ecjAsset.copyTo(File(stagedBuildTools, "lib/ecj.jar"), overwrite = true)
                ecjAsset.delete()
                platforms.forEach { api ->
                    require(File(stagedRoot, "platforms/android-" + api + "/android.jar").isFile) {
                        "Android API " + api + " did not extract a valid android.jar."
                    }
                }

                nativeTools.forEach { name ->
                    val bundled = File(app.applicationInfo.nativeLibraryDir, "libexec_android_" + name + ".so")
                    val link = File(stagedBuildTools, name)
                    if (link.exists() || java.nio.file.Files.isSymbolicLink(link.toPath())) link.delete()
                    Os.symlink(bundled.absolutePath, link.absolutePath)
                    require(link.isFile && link.canExecute()) { "Could not stage Android/Bionic " + name + " into SDK." }
                }
                File(stagedBuildTools, "oreshnik-native-tools.txt").writeText(
                    "Oreshnik Android/Bionic tools\nABI=" + abi + "\nAPI=30+\n" +
                        "aapt,aapt2,aidl,zipalign,split-select,javac are APK-extracted Android ELF executables.\n" +
                        "javac uses Eclipse Compiler for Java 3.46.100 with the bundled Android Java 21 runtime.\n" +
                        "NDK compilers and CMake host executables are not included in the on-device SDK.\n"
                )
                verifyNativeToolLaunches(stagedRoot)

                val targets = listOf(
                    File(sdkRoot, "platforms/android-35"),
                    File(sdkRoot, "platforms/android-36"),
                    File(sdkRoot, "build-tools/" + buildToolsVersion)
                )
                val sources = listOf(
                    File(stagedRoot, "platforms/android-35"),
                    File(stagedRoot, "platforms/android-36"),
                    stagedBuildTools
                )
                sdkRoot.mkdirs()
                targets.zip(sources).forEachIndexed { index, pair ->
                    val target = pair.first
                    val source = pair.second
                    val old = File(backup, index.toString())
                    val hadOld = target.exists()
                    if (hadOld) {
                        target.parentFile?.mkdirs()
                        require(target.renameTo(old)) { "Unable to back up existing SDK folder " + target.name }
                    }
                    changed += Triple(target, old, hadOld)
                    target.parentFile?.mkdirs()
                    runCatching { moveDirectory(source, target) }.getOrElse {
                        throw IOException("Unable to install SDK folder " + target.name, it)
                    }
                }

                configureGradleAapt2()
                val checked = status()
                require(checked.installed) { "SDK verification failed: " + checked.missing.joinToString() }
                AppFileLogger.info("AndroidSdk", "Installed verified SDK at " + sdkRoot.absolutePath)
                checked
            } catch (error: Exception) {
                changed.asReversed().forEach { change ->
                    val target = change.first
                    val old = change.second
                    val hadOld = change.third
                    target.deleteRecursively()
                    if (hadOld && old.exists()) old.renameTo(target)
                }
                AppFileLogger.error("AndroidSdk", "Android SDK install failed", error)
                throw IOException("Android SDK installation failed: " +
                    (error.message ?: error.javaClass.simpleName), error)
            } finally {
                stage.deleteRecursively()
                backup.deleteRecursively()
            }
        }

    /**
     * APK nativeLibraryDir changes across package updates. Repoint the private SDK's
     * executable symlinks to the current APK-extracted Bionic tools before reporting ready.
     */
    private fun refreshNativeToolLinks() {
        val buildTools = File(sdkRoot, "build-tools/" + buildToolsVersion)
        if (!buildTools.isDirectory) return
        nativeTools.forEach { name ->
            val source = File(app.applicationInfo.nativeLibraryDir, "libexec_android_" + name + ".so")
            val target = File(buildTools, name)
            if (source.isFile && source.canExecute()) {
                val current = runCatching { target.canonicalFile }.getOrNull()
                val expected = runCatching { source.canonicalFile }.getOrNull()
                if (current != expected) {
                    runCatching {
                        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
                        Os.symlink(source.absolutePath, target.absolutePath)
                    }
                }
            }
        }
    }

    private fun moveDirectory(source: File, target: File) {
        target.parentFile?.let { require(it.exists() || it.mkdirs()) { "Unable to create SDK destination parent" } }
        if (source.renameTo(target)) return
        source.copyRecursively(target, overwrite = true)
        require(source.deleteRecursively()) { "SDK staging directory could not be removed after copy" }
    }

    /** Execute each APK-extracted Bionic SDK tool once before trusting the SDK bundle. */
    private fun verifyNativeToolLaunches(sdkRootForSmokeTest: File) {
        require(File(javaHome, "bin/java").isFile && File(javaHome, "lib/modules").isFile &&
            File(app.applicationInfo.nativeLibraryDir, "libjava_exec.so").canExecute()) {
            "Android Java 21 runtime is missing. Run the bundled workspace runtime setup before installing the Android SDK."
        }
        val args = mapOf(
            "aapt" to listOf("version"),
            "aapt2" to listOf("version"),
            "aidl" to listOf("--version"),
            "zipalign" to listOf("-h"),
            "split-select" to listOf("--help"),
            "javac" to listOf("-version")
        )
        args.forEach { (name, arguments) ->
            val executable = File(app.applicationInfo.nativeLibraryDir, "libexec_android_" + name + ".so")
            val output = File(app.cacheDir, "android-sdk-" + name + "-smoke.txt")
            output.delete()
            val process = try {
                ProcessBuilder(listOf(executable.absolutePath) + arguments)
                    .redirectErrorStream(true)
                    .redirectOutput(output)
                    .apply {
                        if (name == "javac") {
                            environment()["JAVA_HOME"] = javaHome.absolutePath
                            environment()["ANDROID_HOME"] = sdkRootForSmokeTest.absolutePath
                            environment()["LD_LIBRARY_PATH"] = listOf(
                                app.applicationInfo.nativeLibraryDir,
                                javaHome.resolve("lib").absolutePath,
                                javaHome.resolve("lib/server").absolutePath,
                                javaHome.resolve("lib/jli").absolutePath,
                                environment()["LD_LIBRARY_PATH"].orEmpty()
                            ).filter { it.isNotBlank() }.joinToString(File.pathSeparator)
                            environment()["TMPDIR"] = app.cacheDir.absolutePath
                        }
                    }
                    .start()
            } catch (error: IOException) {
                throw IOException("Android/Bionic " + name + " could not start: " +
                    (error.message ?: error.javaClass.simpleName), error)
            }
            try {
                require(process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    "Android/Bionic " + name + " did not complete its startup check within 15 seconds."
                }
                val log = output.takeIf { it.isFile }?.readText().orEmpty()
                val lower = log.lowercase()
                require(!lower.contains("error while loading shared libraries") &&
                    !lower.contains("cannot link executable") &&
                    !lower.contains("library not found") &&
                    !lower.contains("permission denied")) {
                    "Android/Bionic " + name + " failed its runtime linker check: " + log.take(1200)
                }
                require(process.exitValue() in 0..2) {
                    "Android/Bionic " + name + " failed to start (exit " + process.exitValue() + "): " + log.take(1200)
                }
                require(log.isNotBlank()) {
                    "Android/Bionic " + name + " started but produced no version/help output; refusing to mark the SDK verified."
                }
                AppFileLogger.info("AndroidSdk", "Android/Bionic " + name + " launch check passed: " +
                    log.lineSequence().firstOrNull().orEmpty())
            } finally {
                output.delete()
            }
        }
    }

    fun configureGradleAapt2() {
        val gradleHome = File(app.filesDir, "gradle-user-home").apply { mkdirs() }
        val properties = File(gradleHome, "gradle.properties")
        val existing = if (properties.isFile) properties.readLines() else emptyList()
        val lines = existing.filterNot {
            it.trimStart().startsWith("android.aapt2FromMavenOverride=")
        } + ("android.aapt2FromMavenOverride=" +
            File(sdkRoot, "build-tools/" + buildToolsVersion + "/aapt2").absolutePath)
        properties.writeText(lines.filter { it.isNotBlank() }.joinToString("\n") + "\n")
    }

    private fun findPackage(xml: File, wanted: String): PackageArchive? {
        val parser = Xml.newPullParser()
        BufferedInputStream(FileInputStream(xml)).use { input ->
            parser.setInput(input, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "remotePackage" &&
                    parser.getAttributeValue(null, "path") == wanted) {
                    var archiveOpen = false
                    var host: String? = null
                    var url: String? = null
                    var checksumType: String? = null
                    var checksum: String? = null
                    var size = 0L
                    while (parser.next().also { event = it } != XmlPullParser.END_DOCUMENT) {
                        if (event == XmlPullParser.START_TAG) {
                            when (parser.name) {
                                "archive" -> {
                                    archiveOpen = true
                                    host = null
                                    url = null
                                    checksumType = null
                                    checksum = null
                                    size = 0L
                                }
                                "host-os" -> host = parser.nextText().trim()
                                "url" -> url = parser.nextText().trim()
                                "size" -> size = parser.nextText().trim().toLongOrNull() ?: 0L
                                "checksum" -> {
                                    checksumType = parser.getAttributeValue(null, "type")?.lowercase()
                                    checksum = parser.nextText().trim().lowercase()
                                }
                            }
                        } else if (event == XmlPullParser.END_TAG) {
                            if (parser.name == "archive" && archiveOpen) {
                                if ((host == null || host == "linux") && !url.isNullOrBlank() &&
                                    !checksum.isNullOrBlank() && checksumType in setOf("sha1", "sha256")) {
                                    return PackageArchive(wanted, url!!, checksumType!!, checksum!!, size)
                                }
                                archiveOpen = false
                            }
                            if (parser.name == "remotePackage") return null
                        }
                    }
                    return null
                }
                event = parser.next()
            }
        }
        return null
    }

    private fun download(url: URL, destination: File, progress: ((Long, Long) -> Unit)?) {
        val connection = url.openConnection() as HttpURLConnection
        val temporary = File(destination.parentFile, destination.name + ".part")
        try {
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Oreshnik-Android-SDK-Installer/1.0")
            connection.connect()
            require(connection.responseCode in 200..299) {
                "HTTP " + connection.responseCode + " downloading Android SDK package."
            }
            val total = connection.contentLengthLong
            FileOutputStream(temporary).buffered().use { output ->
                BufferedInputStream(connection.inputStream).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        require(copied <= 768L * 1024L * 1024L) {
                            "Android SDK download exceeded the 768 MiB safety limit."
                        }
                        output.write(buffer, 0, count)
                        progress?.invoke(copied, total)
                    }
                    require(total <= 0L || copied == total) {
                        "Incomplete Android SDK download: " + copied + "/" + total + " bytes."
                    }
                }
            }
            require(temporary.isFile && temporary.length() > 0L) { "Android SDK download was empty." }
            destination.parentFile?.mkdirs()
            temporary.copyTo(destination, overwrite = true)
        } finally {
            connection.disconnect()
            temporary.delete()
        }
    }

    private fun checkDigest(file: File, type: String, expected: String): Boolean {
        if (!file.isFile) return false
        val digest = MessageDigest.getInstance(if (type == "sha1") "SHA-1" else "SHA-256")
        BufferedInputStream(FileInputStream(file)).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        return actual.equals(expected, ignoreCase = true)
    }

    private fun extractZip(
        archive: File,
        destination: File,
        progress: (Long, Long) -> Unit
    ) {
        var expanded = 0L
        var index = 0L
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            val count = zip.size().toLong().coerceAtLeast(1L)
            require(count <= 100_000L) { "Android SDK archive contains too many entries." }
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                index++
                val name = entry.name.replace('\\', '/')
                val parts = name.split('/')
                require(name.isNotBlank() && !name.startsWith("/") &&
                    !name.matches(Regex("^[A-Za-z]:.*")) && parts.none { it == ".." }) {
                    "Unsafe Android SDK archive entry: " + name
                }
                val output = File(destination, name).canonicalFile
                val base = destination.canonicalFile
                require(output.path == base.path || output.path.startsWith(base.path + File.separator)) {
                    "Android SDK archive entry escapes staging directory."
                }
                if (entry.isDirectory) {
                    output.mkdirs()
                } else {
                    output.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(output).buffered().use { stream ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val bytes = input.read(buffer)
                                if (bytes < 0) break
                                expanded += bytes
                                require(expanded <= maxExpandedBytes) {
                                    "Android SDK archive exceeds the 1 GiB expanded-size limit."
                                }
                                stream.write(buffer, 0, bytes)
                            }
                        }
                    }
                }
                progress(index, count)
            }
        }
    }

    private fun findDir(root: File, vararg requiredFiles: String): File? {
        val queue = ArrayDeque<File>()
        queue.add(root)
        var scanned = 0
        while (queue.isNotEmpty() && scanned++ < 20_000) {
            val current = queue.removeFirst()
            if (requiredFiles.all { File(current, it).isFile }) return current
            current.listFiles()?.filter { it.isDirectory }?.forEach(queue::addLast)
        }
        return null
    }

    companion object {
        private const val REPOSITORY_URL = "https://dl.google.com/android/repository/repository2-3.xml"
        private const val REPOSITORY_BASE = "https://dl.google.com/android/repository/"

        fun isCompleteSdk(root: File): Boolean {
            if (Build.VERSION.SDK_INT < 30) return false
            val buildTools = File(root, "build-tools/36.0.0")
            val native = listOf("aapt", "aapt2", "aidl", "zipalign", "split-select", "javac").all { name ->
                File(buildTools, name).let { it.isFile && it.canExecute() }
            }
            val hasPlatforms = listOf("35", "36").all { api ->
                File(root, "platforms/android-" + api + "/android.jar").let {
                    it.isFile && it.length() > 0L
                }
            }
            val buildToolsMetadata = File(buildTools, "source.properties").isFile
            val javaCompiler = File(buildTools, "lib/ecj.jar").let { it.isFile && it.length() > 0L }
            val javacLauncher = File(buildTools, "javac").let { it.isFile && it.canExecute() }
            return native && javaCompiler && javacLauncher && hasPlatforms && buildToolsMetadata &&
                File(buildTools, "lib/apksigner.jar").isFile &&
                File(buildTools, "lib/d8.jar").isFile
        }
    }
}
