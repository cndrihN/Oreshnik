package com.cndrih.oreshnik.tools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class InstalledWorkspaceTool(
    val name: String,
    val version: String,
    val sha256: String,
    val installDirectory: File,
    val executable: File
)

/**
 * Registry for user-approved, checksum-verified additional binaries.
 * Executables are deliberately kept outside the project workspace in app-private runtime storage.
 */
class WorkspaceInstalledToolStore(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("workspace_installed_tools_v1", Context.MODE_PRIVATE)

    val root: File = File(app.filesDir, "runtimes/custom-tools").canonicalFile.apply { mkdirs() }

    @Synchronized
    fun register(
        name: String,
        version: String,
        sha256: String,
        installDirectory: File,
        executableRelativePath: String
    ) {
        validateCommandName(name)
        require(SHA256.matches(sha256)) { "A 64-character SHA-256 digest is required." }
        val directory = installDirectory.canonicalFile
        require(isInsideRoot(directory) && directory.isDirectory) {
            "The installed tool directory must be inside Oreshnik's private custom-tools runtime folder."
        }
        val executable = resolveRelative(directory, executableRelativePath)
        require(isInside(directory, executable) && executable.isFile && executable.canExecute()) {
            "The installed executable is missing, non-executable or outside its private install folder."
        }
        val records = readRecords().filterNot { it.optString("name") == name }.toMutableList()
        records += JSONObject()
            .put("name", name)
            .put("version", version)
            .put("sha256", sha256.lowercase())
            .put("install_directory", directory.relativeTo(root).invariantSeparatorsPath)
            .put("executable", executable.relativeTo(directory).invariantSeparatorsPath)
        check(preferences.edit().putString(KEY_TOOLS, JSONArray(records).toString()).commit()) {
            "Unable to save the installed tool registry."
        }
    }

    fun resolve(name: String): File? {
        if (!COMMAND_NAME.matches(name)) return null
        val record = readRecords().firstOrNull { it.optString("name") == name } ?: return null
        val directory = resolveRelative(root, record.optString("install_directory")).canonicalFile
        if (!isInsideRoot(directory) || !directory.isDirectory) return null
        val executable = resolveRelative(directory, record.optString("executable")).canonicalFile
        if (!isInside(directory, executable) || !executable.isFile || !executable.canExecute()) return null
        return executable
    }

    fun listCommandNames(): List<String> = readRecords()
        .map { it.optString("name") }
        .filter { COMMAND_NAME.matches(it) }
        .filter { resolve(it) != null }
        .distinct()
        .sorted()

    fun executableDirectories(): List<File> = readRecords().mapNotNull { record ->
        val name = record.optString("name")
        val executable = resolve(name) ?: return@mapNotNull null
        executable.parentFile?.takeIf { it.isDirectory }
    }.distinctBy { it.absolutePath }

    fun libraryDirectories(): List<File> = readRecords().mapNotNull { record ->
        val directory = resolveRelative(root, record.optString("install_directory")).canonicalFile
        if (!isInsideRoot(directory)) return@mapNotNull null
        File(directory, "lib").takeIf { it.isDirectory }
    }.distinctBy { it.absolutePath }

    private fun readRecords(): List<JSONObject> = runCatching {
        val array = JSONArray(preferences.getString(KEY_TOOLS, "[]"))
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }.getOrDefault(emptyList())

    private fun validateCommandName(name: String) {
        require(COMMAND_NAME.matches(name)) {
            "Tool name must be a simple command name containing only letters, numbers, dot, underscore or hyphen."
        }
        require(!WorkspaceCommandTool.isReservedCommandName(name)) {
            "The name '" + name + "' is reserved by Android/Oreshnik or an existing Workspace command and cannot be overridden."
        }
    }

    private fun resolveRelative(base: File, path: String): File {
        require(path.isNotBlank() && !path.startsWith("/") && !path.contains('\\')) {
            "Only relative runtime paths are allowed."
        }
        val target = File(base, path).canonicalFile
        require(isInside(base.canonicalFile, target)) { "Runtime path escapes its install directory." }
        return target
    }

    private fun isInsideRoot(file: File): Boolean = isInside(root, file)
    private fun isInside(base: File, target: File): Boolean {
        val basePath = base.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        return targetPath.startsWith(basePath) && targetPath != basePath
    }

    companion object {
        private const val KEY_TOOLS = "tools_json"
        private val COMMAND_NAME = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$")
        private val SHA256 = Regex("^[a-fA-F0-9]{64}$")
    }
}
