package com.cndrih.oreshnik.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class UbuntuApkReverseEngineeringEndToEndTest {
    @Test
    fun ubuntuBuildsAndReversesAnApkFixtureWithRealAndroidTools() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ubuntu = UbuntuRuntimeManager(context)
        assertTrue("The Oracle XAPK must include the Ubuntu ARM64 rootfs.", ubuntu.isBundledPayloadPresent())
        if (!ubuntu.isInstalled()) ubuntu.installBundled()
        assertTrue("Ubuntu ARM64 userspace did not install.", ubuntu.isInstalled())

        val sdkStatus = AndroidSdkManager(context).installOrUpdate()
        assertTrue("Ubuntu Android SDK/NDK component failed verification: ${sdkStatus.message}", sdkStatus.installed)
        val sdk = sdkStatus.root
        val androidJar = File(sdk, "platforms/android-36/android.jar")
        assertTrue("The Android Platform 36 android.jar is missing from Ubuntu.", androidJar.isFile)
        assertTrue("The Android Build Tools aapt2 binary is missing.", File(sdk, "build-tools/36.0.0/aapt2").canExecute())

        val access = WorkspaceFolderAccess(context)
        assertTrue("The test must use Oreshnik's private workspace.", !access.isExternalSelected)
        val project = File(access.root, ".oreshnik-apk-re-smoke-" + System.nanoTime()).apply { mkdirs() }
        val smaliFile = File(project, "smali-src/com/oreshnik/fixture/Smoke.smali")
        smaliFile.parentFile?.mkdirs()
        smaliFile.writeText(
            """
            .class public Lcom/oreshnik/fixture/Smoke;
            .super Ljava/lang/Object;

            .method public static marker()Ljava/lang/String;
                .registers 1
                const-string v0, "ORESHNIK_APK_RE_SMOKE"
                return-object v0
            .end method
            """.trimIndent() + "\n"
        )
        val valuesDirectory = File(project, "res/values").apply { mkdirs() }
        File(valuesDirectory, "strings.xml").writeText(
            """
            <resources>
                <string name="app_name">Oreshnik APK Tool Fixture</string>
            </resources>
            """.trimIndent() + "\n"
        )
        File(project, "AndroidManifest.xml").writeText(
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="com.oreshnik.fixture">
                <uses-sdk android:minSdkVersion="23" android:targetSdkVersion="36" />
                <application android:label="@string/app_name" android:hasCode="true" />
            </manifest>
            """.trimIndent()
        )

        try {
            val tool = WorkspaceCommandTool(context, access)
            suspend fun run(command: String, args: List<String>, timeout: Long = 120): String {
                val result = tool.execute(
                    ToolRequest(
                        arguments = mapOf(
                            "action" to "run",
                            "project" to project.name,
                            "command" to command,
                            "args" to JSONArray(args).toString(),
                            "timeout_seconds" to timeout.toString()
                        )
                    )
                )
                assertTrue("$command failed: ${result.output.take(1400)}", result.success)
                return result.output
            }

            run("aapt2", listOf("compile", "--dir", "res", "-o", "compiled-res.zip"))
            run(
                "aapt2",
                listOf(
                    "link", "-o", "Oreshnik-apk-tool-fixture.apk",
                    "--manifest", "AndroidManifest.xml",
                    "-I", "/opt/android-sdk/platforms/android-36/android.jar",
                    "--auto-add-overlay",
                    "-R", "compiled-res.zip",
                    "--min-sdk-version", "23",
                    "--target-sdk-version", "36",
                    "--version-code", "1",
                    "--version-name", "1.0"
                )
            )
            assertTrue("aapt2 did not create a valid APK fixture.", File(project, "Oreshnik-apk-tool-fixture.apk").length() > 0L)

            run("smali", listOf("assemble", "smali-src", "-o", "classes.dex"))
            assertTrue("smali did not emit classes.dex.", File(project, "classes.dex").length() > 0L)
            run("zip", listOf("-q", "Oreshnik-apk-tool-fixture.apk", "classes.dex"))
            val badging = run("aapt2", listOf("dump", "badging", "Oreshnik-apk-tool-fixture.apk"))
            assertTrue("The generated APK does not retain its named resource package.",
                badging.contains("package: name='com.oreshnik.fixture'"))
            assertTrue("The generated APK is not recognized as the expected package.",
                File(project, "Oreshnik-apk-tool-fixture.apk").length() > 0L)

            run("jadx", listOf("-d", "jadx-output", "Oreshnik-apk-tool-fixture.apk"), 180)
            val decompiledJava = File(project, "jadx-output/sources/com/oreshnik/fixture/Smoke.java")
            assertTrue("JADX did not decompile the fixture class.", decompiledJava.isFile &&
                decompiledJava.readText().contains("ORESHNIK_APK_RE_SMOKE"))

            run("apktool", listOf("d", "-f", "Oreshnik-apk-tool-fixture.apk", "-o", "apktool-output"), 180)
            assertTrue("Apktool did not decode the Android manifest.",
                File(project, "apktool-output/AndroidManifest.xml").isFile)

            run("baksmali", listOf("disassemble", "classes.dex", "-o", "baksmali-output"))
            val decodedSmali = File(project, "baksmali-output/com/oreshnik/fixture/Smoke.smali")
            assertTrue("Baksmali did not disassemble the DEX class.",
                decodedSmali.isFile && decodedSmali.readText().contains("ORESHNIK_APK_RE_SMOKE"))

            run("smali", listOf("assemble", "baksmali-output", "-o", "reassembled.dex"))
            assertTrue("smali could not reassemble the DEX output from baksmali.",
                File(project, "reassembled.dex").length() > 0L)

            val dexDump = run("dexdump", listOf("classes.dex"))
            assertTrue("dexdump did not inspect the DEX fixture.", dexDump.isNotBlank())
            val radare = run("radare2", listOf("-q", "-c", "iI", "classes.dex"), 60)
            assertTrue("Radare2 did not inspect the DEX fixture.", radare.isNotBlank())

            run("apktool", listOf(
                "b", "apktool-output",
                "--aapt", "/opt/android-sdk/build-tools/36.0.0/aapt2",
                "-o", "apktool-rebuilt.apk"
            ), 180)
            assertTrue("Apktool did not rebuild the decoded APK.",
                File(project, "apktool-rebuilt.apk").isFile && File(project, "apktool-rebuilt.apk").length() > 0L)
        } finally {
            project.deleteRecursively()
        }
    }
}
