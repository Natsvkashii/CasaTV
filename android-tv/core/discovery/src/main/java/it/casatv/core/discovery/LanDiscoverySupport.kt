package it.casatv.core.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import okhttp3.Request

/** Shared LAN discovery utilities for Android TV and Android Mobile clients. */
object LanDiscoverySupport {
    const val CASATV_MDNS_SERVICE_TYPE = "_casatv._tcp."
    const val CASATV_DEFAULT_PORT = 8787

    fun formatHostForUrl(rawHost: String): String {
        return if (rawHost.contains(':') && !rawHost.startsWith("[")) {
            "[$rawHost]"
        } else {
            rawHost
        }
    }

    fun parseHostPort(url: String, defaultPort: Int = CASATV_DEFAULT_PORT): Pair<String, Int>? {
        val clean = url.removePrefix("http://").removePrefix("https://").substringBefore('/')
        val parts = clean.split(':')
        val host = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return null
        val port = parts.getOrNull(1)?.toIntOrNull() ?: defaultPort
        return host to port
    }

    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun localLanIpv4Addresses(): List<String> {
        val hosts = linkedSetOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.takeIf { it.isNotBlank() }?.let { hosts.add(it) }
                    }
                }
            }
        }
        return hosts.toList()
    }

    fun localPrivateIpv4(): String? {
        return localLanIpv4Addresses().firstOrNull { host ->
            host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")
        }
    }

    fun localLanIpv4Prefixes(): List<String> {
        val prefixes = linkedSetOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split('.')
                        if (parts.size == 4) {
                            prefixes.add("${parts[0]}.${parts[1]}.${parts[2]}")
                        }
                    }
                }
            }
        }
        return prefixes.toList()
    }

    fun probeHealth(client: OkHttpClient, host: String, port: Int, job: Job? = null): Boolean {
        return try {
            val req = Request.Builder().url("http://${formatHostForUrl(host)}:$port/healthz").build()
            val call = client.newCall(req)
            val handle = job?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) return false
                    val body = resp.body?.string().orEmpty()
                    body.contains("\"ok\":true", ignoreCase = true) ||
                        body.contains("CasaTV", ignoreCase = true)
                }
            } finally {
                handle?.dispose()
            }
        } catch (_: Exception) {
            false
        }
    }
}
