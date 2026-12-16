package com.cndrih.oreshnik.tools

import android.content.Context
import com.cndrih.oreshnik.AppFileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Process-lifetime coordinator for automatic bundled runtime setup.
 *
 * MainActivity is recreated for light/dark mode changes. This coordinator is intentionally
 * independent of any Activity lifecycle so extraction continues across those recreations
 * without starting a second installer. A process death during "running" is resumed on the
 * next launch. A recorded failure is left for the explicit Ubuntu Linux runtime Settings.
 */
object RuntimeInstallCoordinator {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var activeVersion: String? = null

    fun ensureInstalled(context: Context, buildVersion: String) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("agent_settings", Context.MODE_PRIVATE)
        synchronized(lock) {
            val ubuntu = UbuntuRuntimeManager(app)
            if (prefs.getString("runtime_install_success_version", "").orEmpty() == buildVersion &&
                ubuntu.isInstalled()) return
            if (activeJob?.isActive == true && activeVersion == buildVersion) return

            val attempted = prefs.getString("runtime_install_attempt_version", "").orEmpty()
            val state = prefs.getString("runtime_install_state", "").orEmpty()
            // A previous failed attempt needs an explicit user retry. A stale "running" state
            // means the OS killed the process mid-extraction, so safely resume this build once.
            if (attempted == buildVersion && state != "running") return

            prefs.edit()
                .putString("runtime_install_attempt_version", buildVersion)
                .putString("runtime_install_state", "running")
                .apply()
            activeVersion = buildVersion
            activeJob = scope.launch {
                try {
                    check(ubuntu.isBundledPayloadPresent()) {
                        "Ubuntu runtime OBB is missing. Install the complete Oreshnik XAPK so its APK and OBB are installed together."
                    }
                    val ubuntuResult = ubuntu.installBundled()
                    check(ubuntu.isInstalled()) {
                        "Ubuntu runtime extraction did not complete successfully."
                    }
                    val androidRuntimeResult = WorkspaceRuntimeInstaller(app).installBundled()
                    val result = "$ubuntuResult; $androidRuntimeResult"
                    prefs.edit()
                        .putString("runtime_install_success_version", buildVersion)
                        .putString("runtime_install_state", "complete")
                        .apply()
                    AppFileLogger.info("RuntimeInstaller", "Automatic runtime setup completed for $buildVersion: $result")
                } catch (error: Exception) {
                    prefs.edit().putString("runtime_install_state", "failed").apply()
                    AppFileLogger.error("RuntimeInstaller", "Automatic bundled runtime setup failed for $buildVersion; open Settings > Ubuntu Linux runtime to retry preparation", error)
                } finally {
                    synchronized(lock) {
                        if (activeVersion == buildVersion) {
                            activeJob = null
                            activeVersion = null
                        }
                    }
                }
            }
        }
    }
}
