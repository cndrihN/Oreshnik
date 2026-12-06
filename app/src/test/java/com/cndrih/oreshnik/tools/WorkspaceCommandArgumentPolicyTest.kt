package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceCommandArgumentPolicyTest {
    @Test
    fun jadxHelpAndVersionDoNotNeedInputFiles() {
        assertTrue(WorkspaceCommandArgumentPolicy.isJadxInformationalInvocation(listOf("--version")))
        assertTrue(WorkspaceCommandArgumentPolicy.isJadxInformationalInvocation(listOf("--help")))
        assertTrue(!WorkspaceCommandArgumentPolicy.isJadxInformationalInvocation(listOf("--version", "app.apk")))
    }

    @Test
    fun smaliToolsExplainTheirRequiredSubcommand() {
        assertTrue(WorkspaceCommandArgumentPolicy.missingSmaliSubcommand("smali", listOf("-v", "-o", "/dev/null"))!!.contains("assemble"))
        assertTrue(WorkspaceCommandArgumentPolicy.missingSmaliSubcommand("baksmali", listOf("-o", "out"))!!.contains("disassemble"))
        assertNull(WorkspaceCommandArgumentPolicy.missingSmaliSubcommand("smali", listOf("assemble", "classes.dex")))
        assertNull(WorkspaceCommandArgumentPolicy.missingSmaliSubcommand("baksmali", listOf("--version")))
    }

    @Test
    fun builtinGrepHasUsefulVersionAndHelpOutput() {
        assertTrue(WorkspaceCommandArgumentPolicy.grepInformationalOutput(listOf("-V"))!!.contains("version"))
        assertTrue(WorkspaceCommandArgumentPolicy.grepInformationalOutput(listOf("--help"))!!.startsWith("Usage: grep"))
        assertNull(WorkspaceCommandArgumentPolicy.grepInformationalOutput(listOf("-n", "pattern")))
    }

    @Test
    fun batchTopUsesNonInteractiveHtopAndPreservesOtherCalls() {
        assertTrue(WorkspaceCommandArgumentPolicy.shouldUseHtopForBatchTop("top", listOf("-b", "-n", "1")))
        assertTrue(!WorkspaceCommandArgumentPolicy.shouldUseHtopForBatchTop("top", emptyList()))
        assertTrue(!WorkspaceCommandArgumentPolicy.shouldUseHtopForBatchTop("htop", listOf("-b")))
    }

    @Test
    fun pmapSilentFailureGetsActionableRecoveryText() {
        assertTrue(WorkspaceCommandArgumentPolicy.pmapFailureMessage(42, "")!!.contains("proc-maps"))
        assertNull(WorkspaceCommandArgumentPolicy.pmapFailureMessage(42, "permission denied"))
    }
}
