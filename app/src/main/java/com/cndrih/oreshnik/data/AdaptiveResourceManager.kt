package com.cndrih.oreshnik.data

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Process
import com.cndrih.oreshnik.AppFileLogger
import com.cndrih.oreshnik.ui.FaviconLoader
import com.cndrih.oreshnik.ui.RemotePreviewLoader
import kotlin.math.min

/**
 * Uses Android's memory-pressure signals to adapt Oreshnik's own build/decompile child processes.
 *
 * Android does not grant ordinary applications authority to force-stop unrelated apps. This class
 * therefore never kills other packages. It keeps Oreshnik responsive by trimming disposable app
 * caches and reducing compiler/decompiler parallelism when the system or this process is pressured.
 */
class AdaptiveResourceManager(context: Context) : ComponentCallbacks2 {
    private val app = context.applicationContext
    private val preferences = AgentPreferences(app)
    private val activityManager = app.getSystemService(ActivityManager::class.java)

    data class Snapshot(
        val availableBytes: Long,
        val totalBytes: Long,
        val systemThresholdBytes: Long,
        val systemLowMemory: Boolean,
        val appPssKb: Int,
        val appHeapUsedBytes: Long,
        val appHeapMaxBytes: Long,
        val appHeapPressure: Boolean,
        val constrained: Boolean,
        val recommendedWorkers: Int
    )

    fun snapshot(): Snapshot {
        val info = ActivityManager.MemoryInfo()
        runCatching { activityManager?.getMemoryInfo(info) }
        val runtime = Runtime.getRuntime()
        val heapUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val heapMax = runtime.maxMemory().coerceAtLeast(1L)
        val heapPressure = heapUsed >= heapMax * APP_HEAP_PRESSURE_PERCENT / 100L
        val pss = runCatching {
            activityManager?.getProcessMemoryInfo(intArrayOf(Process.myPid()))?.firstOrNull()?.totalPss
        }.getOrNull() ?: 0
        val workers = ResourcePressurePolicy.recommendedWorkers(
            cpuCount = runtime.availableProcessors(),
            availableMemoryBytes = info.availMem,
            memoryThresholdBytes = info.threshold,
            systemLowMemory = info.lowMemory,
            appHeapPressure = heapPressure
        )
        val constrained = ResourcePressurePolicy.isConstrained(
            availableMemoryBytes = info.availMem,
            memoryThresholdBytes = info.threshold,
            systemLowMemory = info.lowMemory,
            appHeapPressure = heapPressure
        )
        return Snapshot(
            availableBytes = info.availMem.coerceAtLeast(0L),
            totalBytes = info.totalMem.coerceAtLeast(0L),
            systemThresholdBytes = info.threshold.coerceAtLeast(0L),
            systemLowMemory = info.lowMemory,
            appPssKb = pss,
            appHeapUsedBytes = heapUsed,
            appHeapMaxBytes = heapMax,
            appHeapPressure = heapPressure,
            constrained = constrained,
            recommendedWorkers = workers
        )
    }

    /**
     * Applies conservative concurrency hints to a known build/decompile child process.
     * Returns null when automatic management is disabled or the command is not resource-heavy.
     */
    fun configureChildProcess(
        environment: MutableMap<String, String>,
        command: String,
        commandArguments: List<String> = emptyList(),
        forceHeavyTask: Boolean = false
    ): Int? {
        if (!preferences.autoResourceManagementEnabled) return null
        val normalized = command.substringAfterLast('/').lowercase()
        if (!forceHeavyTask && normalized !in HEAVY_COMMANDS) return null

        val state = snapshot()
        val workers = state.recommendedWorkers
        environment["MAKEFLAGS"] = "-j$workers"
        environment["CMAKE_BUILD_PARALLEL_LEVEL"] = workers.toString()
        environment["CARGO_BUILD_JOBS"] = workers.toString()
        environment["RAYON_NUM_THREADS"] = workers.toString()
        environment["GOMAXPROCS"] = workers.toString()
        environment["ORESHNIK_RECOMMENDED_WORKERS"] = workers.toString()
        environment["ORESHNIK_MEMORY_MODE"] = if (state.constrained) "constrained" else "adaptive"

        val javaWorkload = forceHeavyTask || normalized in JVM_COMMANDS
        if (javaWorkload) {
            appendOption(environment, "JAVA_TOOL_OPTIONS", "-XX:ActiveProcessorCount=$workers")
            appendOption(environment, "GRADLE_OPTS", "-Dorg.gradle.workers.max=$workers")
            if (state.constrained) {
                appendOption(environment, "GRADLE_OPTS", "-Dorg.gradle.parallel=false")
            }
        }

        if (state.constrained) trimDisposableCaches("preflight:$normalized")
        AppFileLogger.functionEvent(
            "ResourceManager",
            "configureChildProcess",
            "ADAPTED",
            "command=$normalized args=${commandArguments.size} workers=$workers constrained=${state.constrained} " +
                "availableMb=${state.availableBytes / MIB} thresholdMb=${state.systemThresholdBytes / MIB} " +
                "appPssMb=${state.appPssKb / 1024} heapUsedMb=${state.appHeapUsedBytes / MIB} " +
                "heapMaxMb=${state.appHeapMaxBytes / MIB}"
        )
        return workers
    }

    override fun onTrimMemory(level: Int) {
        if (!preferences.autoResourceManagementEnabled) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            trimDisposableCaches("android-trim-level:$level")
        }
    }

    override fun onLowMemory() {
        if (preferences.autoResourceManagementEnabled) trimDisposableCaches("android-low-memory")
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    private fun trimDisposableCaches(reason: String) {
        val before = snapshot()
        FaviconLoader.clearMemoryCache()
        RemotePreviewLoader.clearMemoryCache()
        AppFileLogger.functionEvent(
            "ResourceManager",
            "trimDisposableCaches",
            "RELEASED",
            "reason=$reason availableMb=${before.availableBytes / MIB} appPssMb=${before.appPssKb / 1024}"
        )
    }

    private fun appendOption(environment: MutableMap<String, String>, key: String, option: String) {
        val current = environment[key].orEmpty()
        if (!current.contains(option.substringBefore('='))) {
            environment[key] = listOf(current, option).filter { it.isNotBlank() }.joinToString(" ")
        }
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val APP_HEAP_PRESSURE_PERCENT = 78L
        val HEAVY_COMMANDS = setOf(
            "jadx", "apktool", "smali", "baksmali", "dexdump", "java", "javac", "kotlinc", "gradle",
            "clang", "clang++", "gcc", "g++", "make", "cmake", "ninja", "cargo", "rustc", "go",
            "rizin", "rz-bin", "radare2", "r2"
        )
        val JVM_COMMANDS = setOf(
            "jadx", "apktool", "smali", "baksmali", "dexdump", "java", "javac", "kotlinc", "gradle"
        )
    }
}

/** Pure policy so memory-pressure thresholds and worker selection can be unit tested. */
internal object ResourcePressurePolicy {
    private const val MIB = 1024L * 1024L
    private const val MIN_RESERVE_BYTES = 256L * MIB
    private const val EXTRA_HEADROOM_BYTES = 256L * MIB
    private const val MEMORY_PER_WORKER_BYTES = 768L * MIB
    private const val MAX_WORKERS = 4

    fun isConstrained(
        availableMemoryBytes: Long,
        memoryThresholdBytes: Long,
        systemLowMemory: Boolean,
        appHeapPressure: Boolean
    ): Boolean {
        val baseline = maxOf(memoryThresholdBytes.coerceAtLeast(0L), MIN_RESERVE_BYTES)
        return systemLowMemory || appHeapPressure ||
            availableMemoryBytes < baseline + EXTRA_HEADROOM_BYTES
    }

    fun recommendedWorkers(
        cpuCount: Int,
        availableMemoryBytes: Long,
        memoryThresholdBytes: Long,
        systemLowMemory: Boolean,
        appHeapPressure: Boolean
    ): Int {
        if (isConstrained(availableMemoryBytes, memoryThresholdBytes, systemLowMemory, appHeapPressure)) {
            return 1
        }
        val memoryWorkers = (availableMemoryBytes / MEMORY_PER_WORKER_BYTES).toInt().coerceAtLeast(1)
        return min(cpuCount.coerceAtLeast(1), min(memoryWorkers, MAX_WORKERS)).coerceAtLeast(1)
    }
}
