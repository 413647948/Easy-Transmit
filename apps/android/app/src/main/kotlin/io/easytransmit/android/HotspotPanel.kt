package io.easytransmit.android

import android.Manifest.permission
import android.app.Application
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.WifiManager.LocalOnlyHotspotCallback
import android.net.wifi.WifiManager.LocalOnlyHotspotReservation
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.AndroidViewModel

@Composable
internal fun HotspotPanel() {
    val activity = LocalActivity.current as ComponentActivity
    val model = remember(activity) { activity.viewModels<HotspotModel>().value }
    var open by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        model.start()
    }
    val network = model.network
    TextButton(onClick = { open = true }) {
        Text(when {
            network != null -> "热点已开"
            model.requested -> "开启中…"
            else -> "热点"
        })
    }
    if (!open) return

    // Never save the password or its visibility in the activity's saved state.
    var reveal by remember(network) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { open = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("本地热点") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("让 Mac 直接连接这部手机。热点不提供互联网，开启时可能会断开当前 Wi-Fi。")
                when {
                    network != null -> {
                        Text("在 Mac 的 Wi-Fi 菜单中加入以下网络：")
                        Text("名称：${network.ssid}", fontFamily = FontFamily.Monospace)
                        Text(if (reveal) "口令：${network.password}" else "口令：••••••••",
                            fontFamily = FontFamily.Monospace)
                        TextButton(onClick = { reveal = !reveal }) {
                            Text(if (reveal) "隐藏口令" else "显示口令")
                        }
                        Text("在 Mac 上开始监听，再回到手机刷新或手动填写 Mac 地址。关闭弹窗不会停止热点，传输结束后请手动停止。")
                    }
                    model.requested -> Text("正在开启热点…")
                    Build.VERSION.SDK_INT < 33 -> Text("此系统要求开启定位服务并允许精确位置。应用不会读取你的位置。")
                    else -> Text("开启热点需要允许访问附近的设备。")
                }
                model.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (model.requested) {
                TextButton(onClick = { model.stop() }) {
                    Text(if (network == null) "取消开启" else "停止热点")
                }
            } else {
                Button(onClick = {
                    if (model.permitted()) model.start()
                    else request.launch(when {
                        Build.VERSION.SDK_INT >= 33 -> arrayOf(permission.NEARBY_WIFI_DEVICES)
                        Build.VERSION.SDK_INT >= 31 -> arrayOf(permission.ACCESS_COARSE_LOCATION,
                            permission.ACCESS_FINE_LOCATION)
                        else -> arrayOf(permission.ACCESS_FINE_LOCATION)
                    })
                }) { Text("开启热点") }
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("关闭") } }
    )
}

internal class HotspotModel(app: Application) : AndroidViewModel(app) {
    class Network(val ssid: String, val password: String)

    private val main = Handler(Looper.getMainLooper())
    private val wifi = app.getSystemService(WifiManager::class.java)
    private var callback by mutableStateOf<LocalOnlyHotspotCallback?>(null)
    private var reservation: LocalOnlyHotspotReservation? = null
    private val timeout = Runnable { stop("开启超时，请稍后重试") }
    val requested get() = callback != null
    var network by mutableStateOf<Network?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun permitted(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 33) permission.NEARBY_WIFI_DEVICES
            else permission.ACCESS_FINE_LOCATION
        return getApplication<Application>().checkSelfPermission(needed) == PackageManager.PERMISSION_GRANTED
    }

    fun start() {
        if (requested) return
        if (wifi == null) return stop("此设备不支持 Wi-Fi 热点")
        if (!permitted()) return stop(if (Build.VERSION.SDK_INT >= 33) "请在系统设置中允许访问附近的设备"
            else "请在系统设置中允许精确位置")

        val listener = object : LocalOnlyHotspotCallback() {
            override fun onStarted(value: LocalOnlyHotspotReservation) {
                // Cancellation can precede the first callback; no reservation exists to close then.
                if (callback !== this) {
                    value.close()
                    return
                }
                main.removeCallbacks(timeout)
                reservation = value
                network = runCatching { value.credentials() }.getOrNull()
                if (network == null) stop("无法获取安全热点的名称或口令，已停止热点")
            }

            override fun onStopped() {
                if (callback === this) stop("系统已停止热点")
            }

            override fun onFailed(reason: Int) {
                if (callback !== this) return
                stop(when (reason) {
                    ERROR_NO_CHANNEL -> "没有可用的 Wi-Fi 信道，请稍后重试"
                    ERROR_INCOMPATIBLE_MODE -> "请先关闭系统个人热点或其他 Wi-Fi 共享"
                    ERROR_TETHERING_DISALLOWED -> "设备策略不允许开启热点"
                    else -> "无法开启热点，请检查 Wi-Fi 后重试"
                })
            }
        }
        error = null
        callback = listener
        main.postDelayed(timeout, 30_000)
        try {
            wifi.startLocalOnlyHotspot(listener, main)
        } catch (_: SecurityException) {
            stop(if (Build.VERSION.SDK_INT >= 33) "请检查附近设备权限和系统热点限制"
                else "请开启系统定位服务并允许精确位置")
        } catch (_: RuntimeException) {
            stop("热点暂不可用，请稍后重试")
        }
    }

    fun stop(message: String? = null) {
        main.removeCallbacks(timeout)
        callback = null
        network = null
        error = message
        reservation?.close()
        reservation = null
    }

    override fun onCleared() = stop()

    @Suppress("DEPRECATION")
    private fun LocalOnlyHotspotReservation.credentials(): Network? {
        val (ssid, password) = if (Build.VERSION.SDK_INT >= 30) {
            val config = softApConfiguration
            // WifiSsid.getUtf8Text() is hidden. Public APIs are getBytes() and the quoted toString().
            val name = if (Build.VERSION.SDK_INT >= 33) {
                config.wifiSsid?.bytes?.decodeToString(throwOnInvalidSequence = true)
            } else {
                config.ssid
            }
            name to config.passphrase
        } else {
            val config = wifiConfiguration ?: return null
            config.SSID?.removeSurrounding("\"") to config.preSharedKey?.removeSurrounding("\"")
        }
        if (ssid.isNullOrEmpty() || password.isNullOrEmpty()) return null
        return Network(ssid, password)
    }
}
