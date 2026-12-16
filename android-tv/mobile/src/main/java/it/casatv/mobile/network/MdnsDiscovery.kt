package it.casatv.mobile.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import it.casatv.core.discovery.LanDiscoverySupport
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

data class DiscoveredServer(
    val name: String,
    val host: String,
    val port: Int,
) {
    val baseUrl: String get() = "http://${LanDiscoverySupport.formatHostForUrl(host)}:$port"
}

class MdnsDiscovery(private val context: Context) {

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .build()

    fun isOnWifi(): Boolean = LanDiscoverySupport.isOnWifi(context)

    suspend fun discoverFirst(lastKnownUrl: String? = null, timeoutMs: Long = 3500L): DiscoveredServer? =
        withContext(Dispatchers.IO) {
            // 1. Always probe same-device Server (127.0.0.1) & local host interfaces first
            val selfHosts = (listOf("127.0.0.1") + LanDiscoverySupport.localLanIpv4Addresses()).distinct()
            for (host in selfHosts) {
                if (LanDiscoverySupport.probeHealth(probeClient, host, LanDiscoverySupport.CASATV_DEFAULT_PORT)) {
                    return@withContext DiscoveredServer("CasaTV Server", host, LanDiscoverySupport.CASATV_DEFAULT_PORT)
                }
            }

            if (!isOnWifi()) return@withContext null

            // 2. Fast check of last known server URL on current Wi-Fi
            if (!lastKnownUrl.isNullOrBlank()) {
                val parsed = LanDiscoverySupport.parseHostPort(lastKnownUrl)
                if (parsed != null && LanDiscoverySupport.probeHealth(probeClient, parsed.first, parsed.second)) {
                    return@withContext DiscoveredServer("CasaTV Server", parsed.first, parsed.second)
                }
            }

            // 3. Try NSD (_casatv._tcp.) and subnet scan fallback
            val nsd = withTimeoutOrNull(timeoutMs) { discoverViaNsd() }
            if (nsd != null) return@withContext nsd

            scanLocalSubnet(LanDiscoverySupport.CASATV_DEFAULT_PORT)
        }

    private suspend fun discoverViaNsd(): DiscoveredServer? = suspendCancellableCoroutine { cont ->
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            if (cont.isActive) cont.resume(null)
            return@suspendCancellableCoroutine
        }

        val finished = AtomicBoolean(false)
        val nsdLock = Any()
        val listener = object : NsdManager.DiscoveryListener {
            private val self = this
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                synchronized(nsdLock) {
                    if (finished.get()) return
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = resolved.host?.hostAddress ?: return
                            val port = resolved.port.takeIf { it > 0 } ?: LanDiscoverySupport.CASATV_DEFAULT_PORT
                            val won = synchronized(nsdLock) { finished.compareAndSet(false, true) }
                            if (!won) return
                            runCatching { nsdManager.stopServiceDiscovery(self) }
                            if (cont.isActive) {
                                cont.resume(DiscoveredServer(resolved.serviceName ?: "CasaTV", host, port))
                            }
                        }
                    })
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                val won = synchronized(nsdLock) { finished.compareAndSet(false, true) }
                if (won && cont.isActive) {
                    cont.resume(null)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        runCatching {
            nsdManager.discoverServices(
                LanDiscoverySupport.CASATV_MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
        }.onFailure {
            val won = synchronized(nsdLock) { finished.compareAndSet(false, true) }
            if (won && cont.isActive) cont.resume(null)
        }

        cont.invokeOnCancellation {
            synchronized(nsdLock) { finished.set(true) }
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
    }

    private suspend fun scanLocalSubnet(port: Int): DiscoveredServer? = coroutineScope {
        val prefixes = LanDiscoverySupport.localLanIpv4Prefixes()
        for (prefix in prefixes) {
            val candidates = (1..254).map { hostByte -> "$prefix.$hostByte" }
            for (chunk in candidates.chunked(32)) {
                val found = chunk.map { ip ->
                    async {
                        val job = kotlin.coroutines.coroutineContext[Job]
                        if (LanDiscoverySupport.probeHealth(probeClient, ip, port, job)) {
                            DiscoveredServer("CasaTV Server", ip, port)
                        } else {
                            null
                        }
                    }
                }.awaitAll().firstOrNull { it != null }
                if (found != null) return@coroutineScope found
            }
        }
        null
    }
}
