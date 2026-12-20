package com.cndrih.oreshnik.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHttpExceptionStreamRejectionTest {
    @Test
    fun explicitStreamParameterRejectionEnablesNonStreamingFallback() {
        val error = ProviderHttpException(
            400,
            """{"error":{"message":"Unsupported parameter","param":"stream","code":"unsupported_parameter"}}"""
        )

        assertTrue(error.explicitlyRejectsStreamParameter())
    }

    @Test
    fun unrelatedErrorsDoNotEnableNonStreamingFallback() {
        val upstreamError = ProviderHttpException(502, """{"error":{"message":"upstream stream closed"}}""")
        val otherParameter = ProviderHttpException(
            400,
            """{"error":{"message":"Unsupported parameter","param":"reasoning_effort"}}"""
        )
        val messageOnly = ProviderHttpException(
            400,
            """{"error":{"message":"This endpoint does not support streaming"}}"""
        )

        assertFalse(upstreamError.explicitlyRejectsStreamParameter())
        assertFalse(otherParameter.explicitlyRejectsStreamParameter())
        assertFalse(messageOnly.explicitlyRejectsStreamParameter())
    }
}
