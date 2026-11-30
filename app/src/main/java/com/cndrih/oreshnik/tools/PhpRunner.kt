package com.cndrih.oreshnik.tools

/** JNI bridge to the APK-bundled PHP 8.4 embed runtime. */
class PhpRunner {
    external fun runPhpFile(path: String, iniPath: String, workingDirectory: String, homeDirectory: String, arguments: Array<String>): String

    companion object {
        init {
            System.loadLibrary("native-lib")
        }
    }
}
