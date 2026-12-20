package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSecurityTargetPolicyTest {
    private val scopes = listOf("example.com", "192.0.2.10")

    @Test
    fun gobusterIgnoresSubcommandThreadsAndWordlistButValidatesUrl() {
        assertEquals(
            "scan.example.com",
            WorkspaceSecurityTargetPolicy.validate(
                "gobuster",
                listOf("dir", "-t", "50", "-w", "words.txt", "-u", "https://scan.example.com/admin"),
                scopes
            )
        )
    }

    @Test
    fun equalsFormTargetFlagsAreParsedAndChecked() {
        assertEquals(
            "scan.example.com",
            WorkspaceSecurityTargetPolicy.validate(
                "ffuf",
                listOf("-u=https://scan.example.com/FUZZ", "-w", "words.txt"),
                scopes
            )
        )
    }

    @Test
    fun nucleiAndHttpxTargetAliasesAreRecognized() {
        assertEquals("scan.example.com", WorkspaceSecurityTargetPolicy.validate(
            "nuclei", listOf("-target=https://scan.example.com"), scopes
        ))
        assertEquals("192.0.2.10", WorkspaceSecurityTargetPolicy.validate(
            "httpx", listOf("-u", "192.0.2.10", "-t", "50"), scopes
        ))
    }

    @Test
    fun subfinderUsesDomainFlagAndWafw00fUsesItsDocumentedPositionalUrl() {
        assertEquals("scan.example.com", WorkspaceSecurityTargetPolicy.validate(
            "subfinder", listOf("-d=scan.example.com", "-silent"), scopes
        ))
        assertEquals("scan.example.com", WorkspaceSecurityTargetPolicy.validate(
            "wafw00f", listOf("https://scan.example.com"), scopes
        ))
    }

    @Test
    fun bareWordsAndFileNamesDoNotCountAsTargets() {
        val failure = runCatching {
            WorkspaceSecurityTargetPolicy.validate(
                "gobuster", listOf("dir", "-t", "50", "words.txt"), scopes
            )
        }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("exactly one target"))
    }

    @Test
    fun equalsFormOutOfScopeUrlIsRejected() {
        val failure = runCatching {
            WorkspaceSecurityTargetPolicy.validate(
                "gobuster", listOf("dir", "--url=https://outside.invalid"), scopes
            )
        }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("outside the user-configured authorized scope"))
    }

    @Test
    fun multipleTargetFlagsAndBulkListsAreRejected() {
        val multiple = runCatching {
            WorkspaceSecurityTargetPolicy.validate(
                "ffuf", listOf("-u", "https://scan.example.com", "-u", "https://other.example.com"), scopes
            )
        }.exceptionOrNull()
        assertTrue(multiple?.message.orEmpty().contains("exactly one target"))

        listOf(
            listOf("-dL", "targets.txt"),
            listOf("-dl", "targets.txt"),
            listOf("--domain-list", "targets.txt")
        ).forEach { arguments ->
            val bulk = runCatching {
                WorkspaceSecurityTargetPolicy.validate("subfinder", arguments, scopes)
            }.exceptionOrNull()
            assertTrue(bulk?.message.orEmpty().contains("Bulk target lists"))
        }
    }

    @Test
    fun sqlmapDangerousAliasesAndEqualsFormsAreRejected() {
        listOf("-a", "--os-cmd=id", "--sql-query=SELECT%201").forEach { argument ->
            val failure = runCatching {
                WorkspaceSecurityTargetPolicy.validate(
                    "sqlmap", listOf("-u", "https://scan.example.com", argument), scopes
                )
            }.exceptionOrNull()
            assertTrue("$argument should be blocked", failure?.message.orEmpty().contains("Data extraction"))
        }
    }

    @Test
    fun niktoHostFlagUsesTheSameAuthorizedTargetScopeGate() {
        assertEquals("scan.example.com", WorkspaceSecurityTargetPolicy.validate(
            "nikto", listOf("-h", "https://scan.example.com"), scopes
        ))
        val blocked = runCatching {
            WorkspaceSecurityTargetPolicy.validate(
                "nikto", listOf("-h", "https://outside.invalid"), scopes
            )
        }.exceptionOrNull()
        assertTrue(blocked?.message.orEmpty().contains("outside the user-configured authorized scope"))
    }

    @Test
    fun sshHostValidatorRejectsLeadingHyphensAndMalformedLabels() {
        assertTrue(WorkspaceSecurityTargetPolicy.isValidSshTargetHost("user@scan.example.com"))
        assertTrue(!WorkspaceSecurityTargetPolicy.isValidSshTargetHost("-oProxyCommand=bad"))
        assertTrue(!WorkspaceSecurityTargetPolicy.isValidSshTargetHost("user@-host.example.com"))
    }

    @Test
    fun helpAndVersionFlagsDoNotRequireTargetScope() {
        listOf("nuclei", "httpx", "subfinder", "gobuster", "ffuf", "sqlmap", "dirsearch").forEach { command ->
            assertTrue(WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, listOf("-version")))
            assertTrue(WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, listOf("--help")))
            assertTrue(WorkspaceSecurityTargetPolicy.isInformationalInvocation(command, listOf("-h")))
        }
    }

    @Test
    fun informationalExemptionDoesNotApplyWhenAnyTargetOrOtherOptionIsPresent() {
        assertTrue(!WorkspaceSecurityTargetPolicy.isInformationalInvocation(
            "nuclei", listOf("-version", "-target", "https://example.com")
        ))
        assertTrue(!WorkspaceSecurityTargetPolicy.isInformationalInvocation(
            "httpx", listOf("-u", "https://example.com")
        ))
        assertTrue(!WorkspaceSecurityTargetPolicy.isInformationalInvocation("nuclei", emptyList()))
        assertTrue(!WorkspaceSecurityTargetPolicy.isInformationalInvocation("curl", listOf("--help")))
    }
}
