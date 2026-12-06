package dev.kmedrano.remote.protocol.apple

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Finds the Companion port of the Apple TV at a given IP via mDNS (`_companion-link._tcp`). */
internal object CompanionDiscovery {
    private const val SERVICE_TYPE = "_companion-link._tcp"
    private const val TIMEOUT_MS = 6_000L

    // shortcut: 49153 is the usual Companion port; used when mDNS finds nothing (flaky on some
    // phones). Add a manual port field if a device ever uses something else.
    private const val FALLBACK_PORT = 49153

    suspend fun resolvePort(context: Context, host: String): Int {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return FALLBACK_PORT
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { found.trySend(info) }
            override fun onStartDiscoveryFailed(type: String, code: Int) { found.close() }
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                // iPhones, iPads and Macs advertise this service too, so match on the address.
                for (info in found) {
                    val resolved = resolve(nsd, info) ?: continue
                    if (addresses(resolved).any { it == host }) return@withTimeoutOrNull resolved.port
                }
                null
            } ?: FALLBACK_PORT
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    @Suppress("DEPRECATION") // resolveService/host still work; the API 34 replacements need minSdk 34
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { cont ->
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) { if (cont.isActive) cont.resume(null) }
                override fun onServiceResolved(info: NsdServiceInfo) { if (cont.isActive) cont.resume(info) }
            })
        }

    @Suppress("DEPRECATION")
    private fun addresses(info: NsdServiceInfo): List<String> =
        if (Build.VERSION.SDK_INT >= 34) info.hostAddresses.mapNotNull { it.hostAddress }
        else listOfNotNull(info.host?.hostAddress)
}
