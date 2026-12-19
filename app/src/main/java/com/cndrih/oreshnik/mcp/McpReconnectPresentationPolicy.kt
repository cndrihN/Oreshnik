package com.cndrih.oreshnik.mcp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Startup restores saved MCP sessions for tool availability, not to navigate the user.
 * Automatic reconnect results must never replace the current screen or show connection dialogs.
 */
internal object McpReconnectPresentationPolicy {
    fun shouldPresentConnectionUi(automaticReconnect: Boolean): Boolean = !automaticReconnect

    fun shouldAttemptAutomaticReconnect(
        profileEnabled: Boolean,
        accountConnected: Boolean,
        hasValidatedInternet: Boolean
    ): Boolean = profileEnabled && accountConnected && hasValidatedInternet

    fun hasValidatedInternet(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
