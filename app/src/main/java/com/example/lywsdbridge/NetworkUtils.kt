package com.example.lywsdbridge

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {
    fun currentLanIpv4(): String? {
        val interfaces = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        }.getOrNull().orEmpty()

        val candidates = interfaces
            .filter { networkInterface ->
                runCatching {
                    networkInterface.isUp && !networkInterface.isLoopback
                }.getOrDefault(false)
            }
            .flatMap { networkInterface ->
                Collections.list(networkInterface.inetAddresses).map { address ->
                    networkInterface.name to address
                }
            }
            .filter { (_, address) ->
                address is Inet4Address &&
                    !address.isLoopbackAddress &&
                    !address.isLinkLocalAddress &&
                    address.isSiteLocalAddress
            }

        val preferredPrefixes = listOf("wlan", "wifi", "ap", "swlan", "eth")
        val preferred = candidates.firstOrNull { (name, _) ->
            preferredPrefixes.any { prefix -> name.startsWith(prefix, ignoreCase = true) }
        }

        return (preferred ?: candidates.firstOrNull())?.second?.hostAddress
    }

    fun latestApiUrl(): String {
        val host = currentLanIpv4() ?: "127.0.0.1"
        return "http://$host:${AppConfig.HTTP_PORT}/api/latest"
    }

    fun healthApiUrl(): String {
        val host = currentLanIpv4() ?: "127.0.0.1"
        return "http://$host:${AppConfig.HTTP_PORT}/api/health"
    }
}
