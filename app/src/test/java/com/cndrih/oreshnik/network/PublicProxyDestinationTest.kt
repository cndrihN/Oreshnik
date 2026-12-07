package com.cndrih.oreshnik.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicProxyDestinationTest {
    @Test
    fun hostnamePrefixesAreNeverInterpretedAsIpv6Ranges() {
        assertFalse(isLocalProxyDestinationHost("fcm.googleapis.com"))
        assertFalse(isLocalProxyDestinationHost("fdroid.org"))
        assertFalse(isLocalProxyDestinationHost("fc-cache.example.net"))
    }

    @Test
    fun recognizesPrivateIpv4AndIpv6Literals() {
        listOf(
            "127.0.0.1",
            "10.1.2.3",
            "172.16.1.1",
            "172.30.4.5",
            "172.31.255.254",
            "192.168.1.1",
            "169.254.1.10",
            "::1",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1"
        ).forEach { host ->
            assertTrue("$host should bypass an upstream proxy", isLocalProxyDestinationHost(host))
        }
    }

    @Test
    fun doesNotTreatPublicAddressesOrNonPrivate172RangeAsLocal() {
        listOf(
            "8.8.8.8",
            "172.15.1.1",
            "172.32.1.1",
            "2001:4860:4860::8888",
            "2606:4700:4700::1111"
        ).forEach { host ->
            assertFalse("$host must continue to use the configured proxy", isLocalProxyDestinationHost(host))
        }
    }
}
