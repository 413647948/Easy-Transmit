package io.easytransmit.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** One IPv4 network this phone is on. `shared` marks a network the phone itself provides. */
internal data class LocalNetwork(val host: String, val prefix: Int, val shared: Boolean) {
    val cidr get() = "$host/$prefix"

    fun contains(address: String): Boolean {
        val own = ipv4(host) ?: return false
        val other = ipv4(address.substringBefore(':')) ?: return false
        val mask = -1 shl (32 - prefix)
        return own and mask == other and mask
    }
}

private fun ipv4(text: String): Int? {
    val parts = text.split('.')
    if (parts.size != 4) return null
    return parts.fold(0) { value, part ->
        val octet = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        (value shl 8) or octet
    }
}

private fun isLocalIpv4(host: String): Boolean {
    val value = ipv4(host) ?: return false
    return value ushr 24 == 10 || value ushr 20 == 0xac1 || value ushr 16 == 0xc0a8 || value ushr 16 == 0xa9fe
}

// Wi-Fi, hotspot, USB tethering, Bluetooth tethering and Ethernet across vendors.
// Cellular, VPN and other internal interfaces never match.
private val lanInterface = Regex("""^(wlan|swlan|softap|ap|wigig|wifi|ml_|p2p|rndis|ncm|usb|eth|bt-pan|bridge|br)[\w.-]*$""")
private val tetherOnly = Regex("""^(swlan|softap|ap|rndis|ncm|usb|bt-pan)[\w.-]*$""")
private val otherInterface = Regex("""^(lo|rmnet|r_rmnet|rev_rmnet|ccmni|ccinet|v4-|clat|seth|sipa|wwan|pdp|radio|umts|gprs|tun|tap|ppp|ipsec|xfrm|wg|ifb|dummy|sit|gre|erspan|ip6|ip_vti|bond|docker|veth|oem|epdg|vowifi).*""")

/**
 * Classify an interface. `upstream` holds the interfaces of networks the phone
 * joined as a client, or null when that is unknown. A LAN interface outside
 * that set is one the phone serves, such as the system hotspot.
 */
internal fun classify(name: String, host: String, prefix: Int, upstream: Set<String>?): LocalNetwork? {
    if (!isLocalIpv4(host) || prefix !in 8..30) return null
    if (!lanInterface.matches(name)) {
        // Vendors rename the hotspot interface; accept an unfamiliar one the phone did not join.
        val unfamiliar = upstream != null && name !in upstream && !otherInterface.matches(name) && prefix >= 16
        return if (unfamiliar) LocalNetwork(host, prefix, true) else null
    }
    val shared = tetherOnly.matches(name) || (upstream != null && name !in upstream && !name.startsWith("eth"))
    return LocalNetwork(host, prefix, shared)
}

internal fun lanPermitted(context: Context) = Build.VERSION.SDK_INT < 37 ||
    context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

/** Current local networks, the phone's own hotspot first. */
@Suppress("DEPRECATION")
internal fun localNetworks(context: Context): List<LocalNetwork> {
    val upstream = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
        manager.allNetworks.filter { network ->
            val caps = manager.getNetworkCapabilities(network)
            // Newer systems may list tethered networks too; those offer no internet.
            caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.mapNotNull { manager.getLinkProperties(it)?.interfaceName }.toSet()
    }.getOrNull()
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
    return interfaces.flatMap { link ->
        runCatching {
            if (!link.isUp || link.isLoopback || link.isPointToPoint) emptyList()
            else link.interfaceAddresses.mapNotNull { entry ->
                val host = (entry.address as? Inet4Address)?.hostAddress ?: return@mapNotNull null
                classify(link.name, host, entry.networkPrefixLength.toInt(), upstream)
            }
        }.getOrDefault(emptyList())
    }.distinct().sortedByDescending { it.shared }
}

/** Every interface that is up, for diagnosing networks that were not recognised. */
@Suppress("DEPRECATION")
internal fun describeInterfaces(context: Context): String = runCatching {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val upstream = manager?.allNetworks.orEmpty().mapNotNull { manager?.getLinkProperties(it)?.interfaceName }
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }
        .joinToString("; ") { link ->
            val v4 = link.interfaceAddresses.filter { it.address is Inet4Address }
                .joinToString(",") { "${it.address.hostAddress}/${it.networkPrefixLength}" }
            "${link.name}[${v4.ifEmpty { "-" }}]${if (link.name in upstream) "*" else ""}"
        }
}.getOrElse { "unavailable: ${Diagnostics.describe(it)}" }

/** Look for the paired Mac through system service discovery, which covers ordinary Wi-Fi. */
internal suspend fun browseMac(context: Context, fingerprint: String): List<String> {
    val prefix = fingerprint.take(16).lowercase()
    if (!prefix.matches(Regex("[0-9a-f]{16}"))) return emptyList()
    val nsd = context.applicationContext.getSystemService(NsdManager::class.java) ?: return emptyList()
    return MacSearch(nsd, prefix).search()
}

@Suppress("DEPRECATION")
private class MacSearch(private val nsd: NsdManager, prefix: String) : NsdManager.DiscoveryListener {
    private val name = Regex("""Easy-Transmit-$prefix(?: \([0-9]+\))?""")
    private val main = Handler(Looper.getMainLooper())
    private val result = CompletableDeferred<List<String>>()
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    suspend fun search(): List<String> {
        try {
            nsd.discoverServices("_easytransmit._tcp.", NsdManager.PROTOCOL_DNS_SD, this)
        } catch (e: RuntimeException) {
            Diagnostics.warn("discovery", "nsd unavailable", e)
            return emptyList()
        }
        try {
            return withTimeoutOrNull(10_000) { result.await() }.orEmpty()
        } finally {
            result.cancel()
            if (Build.VERSION.SDK_INT >= 34 && resolving) {
                try {
                    nsd.stopServiceResolution(resolver)
                } catch (_: RuntimeException) {
                    // A callback may already have completed on the NSD thread.
                }
            }
            try {
                nsd.stopServiceDiscovery(this)
            } catch (_: RuntimeException) {
                // The framework also unregisters listeners on startup failure.
            }
        }
    }

    override fun onServiceFound(info: NsdServiceInfo) {
        if (!name.matches(info.serviceName)) return
        main.post {
            if (result.isActive) {
                waiting.addLast(info)
                resolveNext()
            }
        }
    }

    private fun resolveNext() {
        while (result.isActive && !resolving && waiting.isNotEmpty()) {
            try {
                nsd.resolveService(waiting.removeFirst(), resolver)
                resolving = true
            } catch (_: RuntimeException) {
                // An instance can disappear between discovery and resolution.
            }
        }
    }

    // NSD keys outstanding operations by listener identity, including discovery.
    private val resolver = object : NsdManager.ResolveListener {
        override fun onServiceResolved(info: NsdServiceInfo) {
            main.post {
                resolving = false
                if (!result.isActive) return@post
                val hosts = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                val addresses = hosts.filterIsInstance<Inet4Address>()
                    .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress }
                    .map { "${it.hostAddress}:${info.port}" }.distinct()
                if (addresses.isNotEmpty() && info.port in 1..65535 && name.matches(info.serviceName)) {
                    result.complete(addresses)
                } else resolveNext()
            }
        }

        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
            Diagnostics.warn("discovery", "nsd failed to resolve: $errorCode")
            main.post {
                resolving = false
                resolveNext()
            }
        }
    }

    override fun onServiceLost(info: NsdServiceInfo) {
        main.post { waiting.removeAll { it.serviceName == info.serviceName } }
    }

    override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
        Diagnostics.warn("discovery", "nsd failed to start: $errorCode")
        result.complete(emptyList())
    }

    override fun onDiscoveryStarted(type: String) = Unit
    override fun onDiscoveryStopped(type: String) = Unit
    override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
}
