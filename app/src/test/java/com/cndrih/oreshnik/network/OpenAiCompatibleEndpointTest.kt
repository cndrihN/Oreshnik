package com.cndrih.oreshnik.network

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenAiCompatibleEndpointTest {
    @Test
    fun baseUrlWithCustomVersionedPrefixIsPreserved() {
        assertEquals(
            "https://api.example.com/proxy/v2/chat/completions",
            resolveOpenAiCompatibleEndpoint("https://api.example.com/proxy/v2", "chat/completions")
        )
    }

    @Test
    fun appendsV1ToUnversionedHosts() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            resolveOpenAiCompatibleEndpoint("https://api.example.com", "chat/completions")
        )
    }

    @Test
    fun keepsExistingV1Prefix() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            resolveOpenAiCompatibleEndpoint("https://api.example.com/v1/", "/chat/completions")
        )
    }

    @Test
    fun keepsGeminiV1BetaOpenAiPrefix() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            resolveOpenAiCompatibleEndpoint(
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "chat/completions"
            )
        )
    }

    @Test
    fun keepsZaiV4Prefix() {
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            resolveOpenAiCompatibleEndpoint("https://open.bigmodel.cn/api/paas/v4", "chat/completions")
        )
    }
}
