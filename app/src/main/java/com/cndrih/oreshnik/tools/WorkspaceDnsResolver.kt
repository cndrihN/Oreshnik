package com.cndrih.oreshnik.tools

/**
 * dig does not automatically use Android's per-network resolver configuration on every
 * Android/Bionic build. Android exposes the active network's resolver list through
 * ConnectivityManager/LinkProperties; pass the first usable address explicitly when needed.
 */
internal object WorkspaceDnsResolver {
    private val informationalFlags = setOf("-h", "--help", "-v", "--version", "-version")

    fun withSystemResolver(args: List<String>, dnsServers: List<String>): List<String> {
        if (args.any { it.startsWith("@") }) return args
        if (args.any { it.trim().lowercase() in informationalFlags }) return args
        val resolver = dnsServers.asSequence()
            .map { it.trim().substringBefore('%') }
            .firstOrNull { it.isNotBlank() && !it.contains('/') && !it.contains(' ') }
            ?: return args
        return listOf("@$resolver") + args
    }
}
