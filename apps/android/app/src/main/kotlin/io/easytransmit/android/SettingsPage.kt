package io.easytransmit.android

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ColumnScope.SettingsPage(model: TransferModel, permissions: Permissions, close: () -> Unit) {
    val context = LocalContext.current
    var advanced by rememberSaveable { mutableStateOf(false) }
    var forgetting by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf(model.address) }
    val logs = rememberLauncherForActivityResult(CreateDocument("text/plain"), model::exportDiagnostics)
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    BackHandler(onBack = close)
    PageHeader("设置", close)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card {
            Title("设备")
            if (model.peers.isEmpty()) Hint("还没有已配对的设备")
            model.peers.forEach { mac ->
                val current = mac.fingerprint == model.peerPrint
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !current) {
                        model.selectMac(mac.fingerprint)
                        close()
                    },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Glyph(R.drawable.ic_laptop, null)
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(mac.label)
                        Text(
                            if (current && model.connected) "当前对话 · 已连接" else if (current) "当前对话" else "点按打开对话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (current) {
                        TextButton(onClick = { model.reconnect(); close() }, enabled = !model.closing) { Text("重新连接") }
                    }
                }
            }
            if (model.trusted) {
                TextButton(onClick = { forgetting = true }, contentPadding = PaddingValues(0.dp)) {
                    Text("忘记当前 Mac", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Card {
            Title("剪切板")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("共享剪切板", style = MaterialTheme.typography.bodyLarge)
                    Hint("打开后，这台手机复制的文字会同步到 Mac，Mac 复制的文字也会写入手机剪切板。手机只能在 Easy-Transmit 窗口处于前台时读取新复制的内容。")
                }
                Switch(checked = model.clipboardSharing, onCheckedChange = model::updateClipboardSharing)
            }
        }
        Card {
            Title("权限")
            PermissionRow(if (Build.VERSION.SDK_INT >= 30) "所有文件访问权限" else "存储权限",
                "用于在应用内浏览和选择文件", model.canBrowse, permissions.storage)
            PermissionRow("相机", "用于扫描配对二维码", model.cameraAllowed, permissions.camera)
            if (Build.VERSION.SDK_INT >= 37) PermissionRow("局域网", "用于查找和连接 Mac", model.lanAllowed, permissions.lan)
        }
        Card {
            Title("诊断")
            Hint("日志记录查找设备、连接、传输和权限的步骤与错误，不包含聊天内容、文件内容和密钥。")
            FilledTonalButton(onClick = {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                try {
                    logs.launch("Easy-Transmit-log-$stamp.txt")
                } catch (e: RuntimeException) {
                    Diagnostics.warn("app", "cannot open save dialog", e)
                    model.notice = "无法打开保存位置"
                }
            }) { Text("导出诊断日志") }
        }
        Card {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { advanced = !advanced },
                verticalAlignment = Alignment.CenterVertically) {
                Title("高级设置", Modifier.weight(1f))
                Glyph(R.drawable.ic_expand, if (advanced) "收起" else "展开", modifier = Modifier.rotate(if (advanced) 180f else 0f))
            }
            if (advanced) {
                if (model.trusted) {
                    Label("手动填写地址")
                    Hint("找不到 Mac 时，填写 Mac「设置 → 高级设置」里的本机地址。")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Field(address, { address = it.take(80) }, "如 192.168.43.20", Modifier.weight(1f),
                            keyboard = KeyboardType.Uri)
                        Button(onClick = {
                            if (!model.lanAllowed && !isLoopback(address)) permissions.lan()
                            else {
                                model.address = address
                                model.connect()
                                close()
                            }
                        }, enabled = address.isNotBlank() && !model.closing) { Text("连接") }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Label("USB 连接")
                    Hint("用数据线连接 Mac，打开 USB 调试，并在 Mac 的「高级设置」里打开「通过 USB 连接」。")
                    OutlinedButton(onClick = { model.connectUsb(); close() }, enabled = !model.closing) {
                        Text("通过 USB 连接")
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Label("Mac 指纹")
                    Fingerprint(model.peerPrint)
                }
                Label("本机指纹")
                Fingerprint(model.localPrint)
            }
        }
        Text("Easy-Transmit $version", Modifier.align(Alignment.CenterHorizontally),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (forgetting) {
        AlertDialog(
            onDismissRequest = { forgetting = false },
            title = { Text("忘记当前这台 Mac？") },
            text = { Text("下次连接需要重新扫码配对，待发送的文件会被清除。已收到的文件会保留。") },
            confirmButton = {
                TextButton(onClick = { model.forget(); forgetting = false; close() }) { Text("忘记") }
            },
            dismissButton = { TextButton(onClick = { forgetting = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun Title(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

@Composable
private fun Label(text: String) = Text(text, style = MaterialTheme.typography.titleSmall)

@Composable
private fun PermissionRow(name: String, purpose: String, allowed: Boolean, grant: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            Text(purpose, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (allowed) Text("已开启", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        else TextButton(onClick = grant) { Text("去开启") }
    }
}
