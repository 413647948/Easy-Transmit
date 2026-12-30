package io.easytransmit.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private val model by viewModels<TransferModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model.offerShare(intent)
        consumeShare()
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(primary = Color(0xff73dfca), secondaryContainer = Color(0xff24413c),
                    onSecondaryContainer = Color(0xffc4ece3), onPrimary = Color(0xff00382f),
                    primaryContainer = Color(0xff124e46), onPrimaryContainer = Color(0xffb2f6e7),
                    background = Color(0xff101514), surface = Color(0xff101514),
                    surfaceContainer = Color(0xff1b2221), surfaceContainerHigh = Color(0xff252d2c),
                    surfaceContainerHighest = Color(0xff2e3736), surfaceVariant = Color(0xff2a3332),
                    onSurfaceVariant = Color(0xffa9b8b5), outlineVariant = Color(0xff333d3c))
            } else {
                lightColorScheme(primary = Color(0xff00695c), secondaryContainer = Color(0xffd9eee8),
                    onSecondaryContainer = Color(0xff0b4a41), primaryContainer = Color(0xffccf5e9),
                    onPrimaryContainer = Color(0xff00483f), background = Color(0xfff5f8f7),
                    surface = Color(0xfff5f8f7), surfaceContainer = Color(0xffffffff),
                    surfaceContainerHigh = Color(0xffe9efed), surfaceContainerHighest = Color(0xffe1e8e6),
                    surfaceVariant = Color(0xffe6ecea), onSurfaceVariant = Color(0xff566663),
                    outlineVariant = Color(0xffdde5e3))
            }
            MaterialTheme(colorScheme = colors) { App(model) }
        }
    }

    override fun onStart() {
        super.onStart()
        model.setForeground(true)
    }

    override fun onStop() {
        super.onStop()
        model.setForeground(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        model.offerShare(intent)
        consumeShare()
    }

    // Drop the share extras so rotation or process recreation does not send the same items again.
    private fun consumeShare() {
        if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
            setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        }
    }
}

@Composable
private fun App(model: TransferModel) {
    val open = rememberLauncherForActivityResult(OpenMultipleDocuments(), model::filePicked)
    val save = rememberLauncherForActivityResult(CreateDocument("application/octet-stream"), model::export)
    val export: (String) -> Unit = { name ->
        model.exportName = name
        save.launch(safeName(name))
    }
    var showInbox by rememberSaveable { mutableStateOf(false) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.safeDrawingPadding().imePadding().wrapContentWidth()
                .widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp)
        ) {
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Easy-Transmit", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { showInbox = true }) {
                    Text(if (model.exporting) "正在导出…" else "收件箱 · ${model.inbox.size}")
                }
            }
            model.notice?.let { message ->
                Surface(Modifier.padding(bottom = 8.dp), shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(message, Modifier.weight(1f).padding(vertical = 10.dp),
                            style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        IconButton(onClick = { model.notice = null }, modifier = Modifier.size(40.dp)) {
                            Glyph(R.drawable.ic_close, "关闭", 16.dp)
                        }
                    }
                }
            }
            val review = model.scannedMac
            val pick = {
                model.beginFilePick()
                open.launch(arrayOf("*/*"))
            }
            when {
                model.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                model.active || model.trusted -> Conversation(model, pick, export)
                review != null -> ReviewPairing(model, review)
                model.localCode.isNotEmpty() -> Pairing(model)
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
private fun Glyph(id: Int, label: String?, size: Dp = 20.dp, tint: Color = LocalContentColor.current) {
    Icon(painterResource(id), label, Modifier.size(size), tint = tint)
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

// A low, softly filled input. Material's outlined fields are much taller.
@Composable
private fun Field(
    value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    maxLines: Int = 1, enabled: Boolean = true, keyboard: KeyboardType = KeyboardType.Text,
    fill: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    trailing: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface)
    BasicTextField(
        value = value, onValueChange = onChange, modifier = modifier, enabled = enabled,
        textStyle = style, singleLine = maxLines == 1, maxLines = maxLines,
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        decorationBox = { inner ->
            Row(
                Modifier.background(fill, RoundedCornerShape(20.dp))
                    .heightIn(min = 40.dp).padding(start = 16.dp, end = if (trailing == null) 16.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
                    if (value.isEmpty()) Text(placeholder, style = style, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
                trailing?.invoke()
            }
        }
    )
}

@Composable
private fun AddressField(
    model: TransferModel, fill: Color = MaterialTheme.colorScheme.surfaceContainerHigh
) {
    Field(model.address, { model.address = it.take(80) }, "Mac 地址，如 192.168.43.20",
        Modifier.widthIn(max = 320.dp).fillMaxWidth(), keyboard = KeyboardType.Uri, fill = fill)
}

@Composable
private fun ScanButton(model: TransferModel) {
    // CaptureActivity requests CAMERA on launch and never dispatches a scanned URI.
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        if (result.originalIntent?.getBooleanExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false) == true) {
            model.notice = "未获相机权限，可展开下方的手动配对"
        } else result.contents?.let(model::reviewInvitation)
    }
    Button(onClick = {
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("扫描 Mac 上的 Easy-Transmit 配对二维码")
            .setOrientationLocked(false).setBeepEnabled(false)
            .addExtra(Intents.Scan.SHOW_MISSING_CAMERA_PERMISSION_DIALOG, false))
    }) { Text("扫描 Mac 配对二维码") }
}

@Composable
private fun NetworkButton(
    model: TransferModel, label: String, enabled: Boolean = true, local: Boolean = false, action: () -> Unit
) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) action() else model.notice = "需要局域网权限才能连接 Mac，请在系统设置中允许"
    }
    Button(onClick = {
        // A USB tunnel ends on the loopback interface and needs no LAN access.
        if (!local && Build.VERSION.SDK_INT >= 37 && !lanPermitted(context)) {
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else action()
    }, enabled = enabled) { Text(label) }
}

@Composable
private fun ReviewPairing(model: TransferModel, mac: ScannedMac) {
    BackHandler(onBack = model::cancelPairing)
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (model.waitingForMac) {
            Text("等待 Mac 确认", style = MaterialTheme.typography.headlineSmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("请在 Mac 上逐字核对以下本机指纹，一致后才允许配对。")
            Text("本机指纹", fontWeight = FontWeight.Bold)
            Fingerprint(model.localPrint)
        } else {
            Text("核对 Mac 指纹", style = MaterialTheme.typography.headlineSmall)
            Text("请与 Mac 屏幕上的本机指纹逐字核对。双方确认后将自动连接并接收文件。")
            val usb = isLoopback(mac.address)
            Text(if (usb) "Mac · USB 数据线" else "Mac · ${mac.address}", fontWeight = FontWeight.Bold)
            Fingerprint(mac.fingerprint)
            NetworkButton(model, "一致，发送配对请求", local = usb) { model.requestPairing(mac) }
        }
        OutlinedButton(onClick = model::cancelPairing) {
            Text("取消配对")
        }
    }
}

@Composable
private fun Pairing(model: TransferModel) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var verifying by remember { mutableStateOf<String?>(null) }
    var manual by rememberSaveable { mutableStateOf(model.peerCode.isNotEmpty()) }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("与 Mac 配对", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card {
            Hint("让 Mac 连上这部手机的个人热点，或让两台设备连同一个 Wi-Fi。然后在 Mac 上打开 Easy-Transmit，点「扫码配对」。")
            ScanButton(model)
        }
        TextButton(onClick = { manual = !manual }) { Text(if (manual) "收起手动配对" else "无法扫码？手动配对") }
        if (manual) Card {
            Hint("双方交换配对码，逐字核对指纹后再信任。")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("本机指纹", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = {
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Easy-Transmit", model.localCode))
                    model.notice = "已复制本机配对码，请在 Mac 上粘贴"
                }) { Text("复制本机配对码") }
            }
            Fingerprint(model.localPrint)
            Field(model.peerCode, model::changeCode, "Mac 配对码", Modifier.fillMaxWidth(), maxLines = 3) {
                TextButton(onClick = {
                    val text = clipboard?.primaryClip?.getItemAt(0)?.text
                    if (text.isNullOrBlank()) model.notice = "剪贴板中没有配对码"
                    else model.changeCode(text.toString())
                }) { Text("粘贴") }
            }
            AddressField(model)
            Button(onClick = { verifying = model.peerPrint }, enabled = model.peerPrint.isNotEmpty()) {
                Text("核对 Mac 指纹")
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
}

@Composable
private fun Fingerprint(value: String) {
    SelectionContainer {
        Text(value.chunked(8).joinToString(" "), fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ConnectionBar(model: TransferModel) {
    val ready = model.connected && !model.closing
    val onHotspot = model.networks.any { it.shared && it.contains(model.address) }
    val hotspot = model.networks.any { it.shared }
    var menu by remember { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    var forgetting by rememberSaveable { mutableStateOf(false) }
    val status = when {
        model.closing -> "正在断开"
        ready -> if (model.overUsb) "已通过 USB 连接" else "已连接"
        model.recovering -> "正在重连"
        model.active -> "正在连接"
        !model.lanAllowed -> "需要局域网权限"
        model.paused -> "已断开"
        model.networks.isEmpty() -> "等待网络"
        hotspot -> "正在热点中查找"
        else -> "正在查找"
    }
    val dot = when {
        ready -> Color(0xff1fa971)
        model.active || model.searching -> Color(0xffe8a317)
        else -> MaterialTheme.colorScheme.outline
    }
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Glyph(R.drawable.ic_laptop, null, 18.dp, MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(if (ready && onHotspot && !model.overUsb) "我的 Mac · 本机热点" else "我的 Mac",
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).background(dot, CircleShape))
                        Text(status, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                when {
                    model.active -> TextButton(onClick = model::disconnect, enabled = !model.closing) { Text("断开") }
                    !model.lanAllowed -> NetworkButton(model, "允许", action = model::reconnect)
                    model.paused -> TextButton(onClick = model::reconnect) { Text("连接") }
                }
                Box {
                    IconButton(onClick = { menu = true }) { Glyph(R.drawable.ic_more, "更多") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (!model.active) {
                            DropdownMenuItem(text = { Text("手动输入地址") }, onClick = { menu = false; manual = true })
                            DropdownMenuItem(text = { Text("通过 USB 连接") }, onClick = { menu = false; model.connectUsb() })
                        }
                        DropdownMenuItem(text = { Text("设备信息") }, onClick = { menu = false; details = true })
                        if (!model.active) {
                            DropdownMenuItem(
                                text = { Text("忘记此设备", color = MaterialTheme.colorScheme.error) },
                                onClick = { menu = false; forgetting = true })
                        }
                    }
                }
            }
            if (model.active && !ready) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (manual && !model.active) {
        AlertDialog(
            onDismissRequest = { manual = false },
            title = { Text("手动输入地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Hint("填写 Mac 窗口左侧显示的地址，默认端口为 7357。")
                    AddressField(model, MaterialTheme.colorScheme.surfaceContainer)
                }
            },
            confirmButton = {
                NetworkButton(model, "连接 Mac", model.address.isNotBlank()) {
                    manual = false
                    model.connect()
                }
            },
            dismissButton = { TextButton(onClick = { manual = false }) { Text("取消") } }
        )
    }
    if (details) {
        AlertDialog(
            onDismissRequest = { details = false },
            title = { Text("设备信息") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (model.address.isNotBlank()) Text("Mac 地址：${model.address}")
                    Text("Mac 指纹", fontWeight = FontWeight.Bold)
                    Fingerprint(model.peerPrint)
                    Text("本机指纹", fontWeight = FontWeight.Bold)
                    Fingerprint(model.localPrint)
                }
            },
            confirmButton = { TextButton(onClick = { details = false }) { Text("完成") } }
        )
    }
    if (forgetting && !model.active) {
        AlertDialog(
            onDismissRequest = { forgetting = false },
            title = { Text("忘记这台 Mac？") },
            text = { Text("下次连接需要重新配对，待发送的文件会被清除。已收到的文件会保留。") },
            confirmButton = {
                TextButton(onClick = { model.setTrust(null); forgetting = false }) { Text("忘记") }
            },
            dismissButton = { TextButton(onClick = { forgetting = false }) { Text("取消") } }
        )
    }
}

private fun waitingHint(model: TransferModel) = when {
    model.active -> "正在连接 Mac…"
    !model.lanAllowed -> "允许访问局域网后，会自动连接你的 Mac。"
    model.paused -> "点「连接」或选择文件，即可重新连接。"
    model.networks.isEmpty() -> "打开手机的个人热点并让 Mac 连上，或让两台设备连同一个 Wi-Fi。"
    else -> "在 Mac 上打开 Easy-Transmit，就会自动连接。"
}

@Composable
private fun HotspotSettings() {
    val context = LocalContext.current
    TextButton(onClick = {
        val opened = listOf("android.settings.TETHER_SETTINGS", Settings.ACTION_WIRELESS_SETTINGS).any { action ->
            runCatching { context.startActivity(Intent(action)) }.isSuccess
        }
        if (!opened) runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }) { Text("打开热点设置") }
}

@Composable
private fun ColumnScope.Conversation(model: TransferModel, pick: () -> Unit, export: (String) -> Unit) {
    val ready = model.connected && !model.closing
    val offline = !model.active && !model.paused && model.lanAllowed && model.networks.isEmpty()
    val view = LocalView.current
    val transferring = model.outgoing != null || model.incoming != null
    DisposableEffect(transferring) {
        view.keepScreenOn = transferring
        onDispose { view.keepScreenOn = false }
    }
    ConnectionBar(model)
    if (model.messages.isEmpty()) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (ready) "可以互发消息和文件了" else waitingHint(model),
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (offline) HotspotSettings()
            FilledTonalButton(onClick = pick, enabled = !model.closing) {
                Glyph(R.drawable.ic_attach, null, 18.dp)
                Spacer(Modifier.width(6.dp))
                Text("选择文件")
            }
            if (!ready) Text("选好的文件会在连接后自动发送", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        if (!ready && !model.active) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(waitingHint(model), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (offline) HotspotSettings()
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
            items(model.messages) { message ->
                Box(Modifier.fillMaxWidth(), contentAlignment = if (message.mine) Alignment.CenterEnd else Alignment.CenterStart) {
                    val color = if (message.mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                    Surface(Modifier.widthIn(max = 300.dp), shape = RoundedCornerShape(16.dp), color = color) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                            SelectionContainer { Text(message.text, style = MaterialTheme.typography.bodyMedium) }
                            message.file?.let { file ->
                                Text("导出到系统", Modifier.clickable(enabled = !model.exporting, role = Role.Button) { export(file) }
                                    .padding(top = 8.dp, bottom = 2.dp),
                                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
    model.incoming?.let { TransferProgress(it) }
    model.outgoing?.let { TransferProgress(it, model::cancelFile) }
    QueueRow(model)
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalIconButton(onClick = pick, enabled = !model.closing, modifier = Modifier.size(40.dp)) {
            Glyph(R.drawable.ic_attach, "发送文件")
        }
        Field(model.draft, { model.draft = it }, if (ready) "发消息给 Mac" else "连接后可发消息",
            Modifier.weight(1f), maxLines = 4)
        FilledIconButton(onClick = model::sendText, enabled = ready && model.draft.isNotBlank(),
            modifier = Modifier.size(40.dp)) {
            Glyph(R.drawable.ic_send, "发送")
        }
    }
}

@Composable
private fun QueueRow(model: TransferModel) {
    val waiting = model.outbound.drop(if (model.outgoing == null) 0 else 1)
    val summary = buildList {
        if (waiting.isNotEmpty()) add("待发送 ${waiting.size} 个 · ${safeName(waiting.first().name)}")
        if (model.sharedText != null) add("有待发送的分享文字")
        if (model.preparing) add("正在准备文件…")
    }
    if (summary.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(summary.joinToString("，"), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = model::clearQueue) { Text("清空") }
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
