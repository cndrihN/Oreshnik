package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceDnsResolverTest {
    @Test
    fun addsActiveNetworkResolverWhenDigDoesNotSpecifyOne() {
        assertEquals(
            listOf("@192.0.2.53", "example.com", "+short"),
            WorkspaceDnsResolver.withSystemResolver(
                listOf("example.com", "+short"),
                listOf("192.0.2.53", "2001:4860:4860::8888")
            )
        )
    }

    @Test
    fun preservesAnExplicitUserSelectedResolver() {
        val args = listOf("@1.1.1.1", "example.com")
        assertEquals(args, WorkspaceDnsResolver.withSystemResolver(args, listOf("192.0.2.53")))
    }

    @Test
    fun doesNotChangeHelpOrVersionInvocations() {
        assertEquals(listOf("-v"), WorkspaceDnsResolver.withSystemResolver(listOf("-v"), listOf("192.0.2.53")))
        assertEquals(listOf("--help"), WorkspaceDnsResolver.withSystemResolver(listOf("--help"), listOf("192.0.2.53")))
    }

    @Test
    fun leavesArgumentsAloneWhenAndroidHasNoResolver() {
        val args = listOf("example.com")
        assertEquals(args, WorkspaceDnsResolver.withSystemResolver(args, emptyList()))
    }

    @Test
    fun preservesAnInterfaceZoneOnLinkLocalIpv6Resolver() {
        assertEquals(
            listOf("@fe80::1%wlan0", "example.com"),
            WorkspaceDnsResolver.withSystemResolver(listOf("example.com"), listOf("fe80::1%wlan0"))
        )
    }
}
