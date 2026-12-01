package com.cndrih.oreshnik.mcp

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Receives the app-private OAuth redirect and hands it to MainActivity for state validation. */
class McpOAuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callback = intent?.data
        if (callback != null &&
            callback.scheme == "com.cndrih.oreshnik" &&
            callback.host == "oauth" &&
            callback.path == "/callback"
        ) {
            val forward = Intent(this, com.cndrih.oreshnik.MainActivity::class.java).apply {
                action = ACTION_MCP_OAUTH_CALLBACK
                putExtra(EXTRA_MCP_OAUTH_CALLBACK_URI, callback.toString())
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(forward)
        }
        finish()
    }

    companion object {
        const val ACTION_MCP_OAUTH_CALLBACK = "com.cndrih.oreshnik.MCP_OAUTH_CALLBACK"
        const val EXTRA_MCP_OAUTH_CALLBACK_URI = "mcp_oauth_callback_uri"
    }
}
