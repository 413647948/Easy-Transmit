package io.easytransmit.android

import android.Manifest
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import java.net.Inet4Address
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun NearbyMac(fingerprint: String, onAddress: (String) -> Unit) {
    val prefix = fingerprint.take(16).lowercase()
    if (!prefix.matches(Regex("[0-9a-f]{16}"))) return
    val context = LocalContext.current
    fun permitted() = Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(
        Manifest.permission.ACCESS_LOCAL_NETWORK
    ) == PackageManager.PERMISSION_GRANTED

    var refresh by remember(fingerprint) { mutableIntStateOf(0) }
    var addresses by remember(fingerprint, refresh) { mutableStateOf(emptyList<String>()) }
    var status by remember(fingerprint, refresh) { mutableStateOf("正在查找附近的 Mac…") }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) refresh++ else status = "未获局域网权限，可手动填写地址"
    }
    LaunchedEffect(fingerprint, refresh) {
        if (!permitted()) {
            status = "允许访问局域网后可查找附近的 Mac"
            return@LaunchedEffect
        }
        val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
        addresses = nsd?.let { MacSearch(it, prefix).search() }.orEmpty()
        status = if (addresses.isEmpty()) "未找到 Mac，可手动填写地址"
        else "选择地址，连接时仍会验证 Mac 身份"
    }

    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = {
                if (Build.VERSION.SDK_INT >= 37 && !permitted()) {
                    permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                } else refresh++
            }) { Text(if (permitted()) "刷新" else "允许查找") }
        }
        addresses.forEach { address ->
            TextButton(onClick = { onAddress(address) }) { Text("使用 $address") }
        }
    }
}

// One bounded search per refresh. Older NSD implementations only allow one resolution at a time.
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
        } catch (_: RuntimeException) {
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
        result.complete(emptyList())
    }

    override fun onDiscoveryStarted(type: String) = Unit
    override fun onDiscoveryStopped(type: String) = Unit
    override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
}
