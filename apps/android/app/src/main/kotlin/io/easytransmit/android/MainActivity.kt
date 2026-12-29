package io.easytransmit.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val model by viewModels<TransferModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(primary = Color(0xff73dfca), onPrimary = Color(0xff00382f),
                    primaryContainer = Color(0xff124e46), onPrimaryContainer = Color(0xffb2f6e7))
            } else {
                lightColorScheme(primary = Color(0xff00695c), primaryContainer = Color(0xffccf5e9),
                    onPrimaryContainer = Color(0xff00483f), background = Color(0xfff5f8f7))
            }
            MaterialTheme(colorScheme = colors) { App(model) }
        }
    }
}

@Composable
private fun App(model: TransferModel) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) model.connect() else model.notice = "需要局域网权限才能连接 Mac，请在系统设置中允许"
    }
    val open = rememberLauncherForActivityResult(OpenDocument()) { it?.let(model::sendFile) }
    val save = rememberLauncherForActivityResult(CreateDocument("application/octet-stream"), model::export)
    val export: (String) -> Unit = { name ->
        model.exportName = name
        save.launch(safeName(name))
    }
    var showInbox by rememberSaveable { mutableStateOf(false) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.safeDrawingPadding().imePadding().wrapContentWidth()
                .widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Easy-Transmit", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                TextButton(onClick = { showInbox = true }) {
                    Text(if (model.exporting) "正在导出…" else "收件箱 · ${model.inbox.size}")
                }
            }
            model.notice?.let { message ->
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { model.notice = null }) { Text("关闭") }
                    }
                }
            }
            when {
                model.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                model.active -> Conversation(model, { open.launch(arrayOf("*/*")) }, export)
                model.localCode.isNotEmpty() -> Pairing(model) {
                    if (Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission(
                            Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    } else model.connect()
                }
            }
        }
    }
    if (showInbox) {
        AlertDialog(
            onDismissRequest = { showInbox = false },
            title = { Text("收件箱") },
            text = {
                if (model.inbox.isEmpty()) Text("收到的文件会保存在这里，可选择导出到系统。")
                else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    items(model.inbox) { name ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(safeName(name), Modifier.weight(1f), maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { export(name) }, enabled = !model.exporting) {
                                Text("导出")
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showInbox = false }) { Text("完成") } }
        )
    }
}

@Composable
private fun Pairing(model: TransferModel, connect: () -> Unit) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var verifying by remember { mutableStateOf<String?>(null) }
    var forgetting by remember { mutableStateOf(false) }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(if (model.trusted) "连接受信任的 Mac" else "与 Mac 配对",
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("让 Mac 在同一局域网内开始监听。双方核对指纹后，连接期间会自动接收文件。",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            value = model.address, onValueChange = { model.address = it.take(80) },
            label = { Text("Mac 地址") }, placeholder = { Text("192.168.1.23:7357") },
            supportingText = { Text("只输入 IPv4 地址时，默认使用端口 7357") },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("本机指纹", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    TextButton(onClick = {
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Easy-Transmit", model.localCode))
                        model.notice = "已复制本机配对码，请在 Mac 上粘贴"
                    }) { Text("复制本机配对码") }
                }
                Fingerprint(model.localPrint)
            }
        }
        if (!model.trusted) {
            OutlinedTextField(
                value = model.peerCode, onValueChange = model::changeCode,
                label = { Text("Mac 配对码") }, modifier = Modifier.fillMaxWidth(),
                minLines = 2, maxLines = 3,
                trailingIcon = {
                    TextButton(onClick = {
                        val text = clipboard?.primaryClip?.getItemAt(0)?.text
                        if (text.isNullOrBlank()) model.notice = "剪贴板中没有配对码"
                        else model.changeCode(text.toString())
                    }) { Text("粘贴") }
                }
            )
            Button(onClick = { verifying = model.peerPrint }, enabled = model.peerPrint.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()) { Text("核对 Mac 指纹") }
        } else {
            Text("已信任 · Mac 指纹", fontWeight = FontWeight.Bold)
            Fingerprint(model.peerPrint)
            Button(onClick = connect, enabled = model.address.isNotBlank(),
                modifier = Modifier.fillMaxWidth()) { Text("连接 Mac") }
            TextButton(onClick = { forgetting = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text("忘记此设备", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    verifying?.let { fingerprint ->
        AlertDialog(
            onDismissRequest = { verifying = null },
            title = { Text("核对 Mac 指纹") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("请与 Mac 屏幕上的本机指纹逐字核对。")
                    Fingerprint(fingerprint)
                    Text("仅在完全一致时信任。连接后会自动接收这台 Mac 的文件。")
                }
            },
            confirmButton = {
                Button(onClick = { model.setTrust(fingerprint); verifying = null }) { Text("一致，信任此设备") }
            },
            dismissButton = { TextButton(onClick = { verifying = null }) { Text("取消") } }
        )
    }
    if (forgetting) {
        AlertDialog(
            onDismissRequest = { forgetting = false },
            title = { Text("忘记这台 Mac？") },
            text = { Text("下次连接需要重新配对。已收到的文件会保留。") },
            confirmButton = {
                TextButton(onClick = { model.setTrust(null); forgetting = false }) { Text("忘记") }
            },
            dismissButton = { TextButton(onClick = { forgetting = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun Fingerprint(value: String) {
    SelectionContainer {
        Text(value.chunked(8).joinToString(" "), fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ColumnScope.Conversation(model: TransferModel, pick: () -> Unit, export: (String) -> Unit) {
    val ready = model.connected && !model.closing
    Row(verticalAlignment = Alignment.CenterVertically) {
        val status = when {
            model.closing -> "正在断开"
            ready -> "已连接"
            else -> "连接中"
        }
        Text("$status · ${model.address}", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
        TextButton(onClick = model::disconnect, enabled = !model.closing) { Text("断开") }
    }
    if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (model.messages.isEmpty()) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Text(if (ready) "可以互发消息和文件了" else "请稍候…", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 10.dp)) {
            items(model.messages) { message ->
                Box(Modifier.fillMaxWidth(), contentAlignment = if (message.mine) Alignment.CenterEnd else Alignment.CenterStart) {
                    val color = if (message.mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                    Surface(Modifier.widthIn(max = 320.dp), shape = RoundedCornerShape(16.dp), color = color) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            SelectionContainer { Text(message.text) }
                            message.file?.let { file ->
                                TextButton(onClick = { export(file) }, enabled = !model.exporting) { Text("导出到系统") }
                            }
                        }
                    }
                }
            }
        }
    }
    model.incoming?.let { TransferProgress(it) }
    model.outgoing?.let { TransferProgress(it, model::cancelFile) }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(onClick = pick, enabled = ready && model.outgoing == null) { Text("文件") }
        OutlinedTextField(value = model.draft, onValueChange = { model.draft = it },
            modifier = Modifier.weight(1f), maxLines = 4, placeholder = { Text("消息") })
        Button(onClick = model::sendText, enabled = ready && model.draft.isNotBlank()) { Text("发送") }
    }
}

@Composable
private fun TransferProgress(progress: Progress, cancel: (() -> Unit)? = null) {
    val fraction = if (progress.total == 0uL) null else progress.done.toFloat() / progress.total.toFloat()
    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(progress.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (fraction != null) Text("${(fraction * 100).toInt()}%")
        if (cancel != null) TextButton(onClick = cancel) { Text("取消") }
    }
    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
}
