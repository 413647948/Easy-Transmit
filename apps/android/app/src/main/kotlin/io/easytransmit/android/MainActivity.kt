package io.easytransmit.android

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.DragEvent
import android.os.Bundle
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.view.WindowCompat
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            registerForActivityResult(RequestPermission()) {}.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            val dark = isSystemInDarkTheme()
            val view = LocalView.current
            SideEffect {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val colors = if (dark) {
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
        // Compose replaces the content child, so the drop target is attached after setContent.
        window.decorView.post { attachDropTarget() }
    }

    override fun onStart() {
        super.onStart()
        model.setForeground(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        model.setWindowFocus(hasFocus)
    }

    override fun onResume() {
        super.onResume()
        // Samsung multi-window and pop-up view can replace the content view.
        attachDropTarget()
        // Covers permissions changed in a dialog or a split screen.
        model.refreshPermissions()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        attachDropTarget()
    }

    private fun attachDropTarget() {
        val listener = android.view.View.OnDragListener { _, event -> onDrag(event) }
        fun attach(view: android.view.View?) {
            view?.setOnDragListener(listener)
        }
        attach(window.decorView)
        val content = findViewById<android.view.ViewGroup>(android.R.id.content)
        attach(content)
        if (content != null) {
            for (index in 0 until content.childCount) attach(content.getChildAt(index))
        }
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

    private fun onDrag(event: DragEvent): Boolean {
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                val accepted = acceptsDrop(event)
                Diagnostics.info("transfer", "drag started accepted=$accepted types=${event.clipDescription?.mimeTypeCount ?: 0}")
                return accepted
            }
            DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION -> model.dropping = true
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> model.dropping = false
            DragEvent.ACTION_DROP -> {
                val permission = requestDragAndDropPermissions(event)
                val uris = droppedUris(event)
                val text = event.clipData?.takeIf { uris.isEmpty() && it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this)?.toString()
                Diagnostics.info("transfer", "drop uris=${uris.size} text=${!text.isNullOrBlank()}")
                model.dropping = false
                model.acceptDrop(uris, text) { permission?.release() }
            }
        }
        return true
    }

    private fun droppedUris(event: DragEvent): List<Uri> {
        val clip = event.clipData ?: return emptyList()
        return buildList {
            for (index in 0 until clip.itemCount) {
                val item = clip.getItemAt(index)
                item.uri?.let(::add)
                item.intent?.data?.let(::add)
                item.intent?.clipData?.let { nested ->
                    for (nestedIndex in 0 until nested.itemCount) nested.getItemAt(nestedIndex).uri?.let(::add)
                }
                val raw = item.text?.toString()?.trim().orEmpty().ifEmpty {
                    item.coerceToText(this@MainActivity)?.toString()?.trim().orEmpty()
                }
                raw.lineSequence().map { it.trim() }.filter { it.startsWith("content:") || it.startsWith("file:") }
                    .forEach { add(Uri.parse(it)) }
            }
        }.distinct()
    }

    private fun acceptsDrop(event: DragEvent): Boolean {
        // Samsung My Files can start a drag with no MIME list. Clip data arrives only on drop.
        return event.action == DragEvent.ACTION_DRAG_STARTED
    }

    // Drop the share extras so rotation or process recreation does not send the same items again.
    private fun consumeShare() {
        if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
            setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        }
    }
}

private enum class Page { Home, Settings, Browser }

@Composable
private fun App(model: TransferModel) {
    val save = rememberLauncherForActivityResult(CreateDocument("application/octet-stream"), model::export)
    val export: (String) -> Unit = { name ->
        model.exportName = name
        save.launch(safeName(name))
    }
    var showInbox by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var guide by rememberSaveable { mutableStateOf(false) }
    var chooser by rememberSaveable { mutableStateOf(false) }
    var cleaning by rememberSaveable { mutableStateOf(false) }
    var tipping by rememberSaveable { mutableStateOf(false) }
    var devicesOpen by rememberSaveable { mutableStateOf(false) }
    val wide = LocalConfiguration.current.screenWidthDp >= 700
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    LaunchedEffect(page) {
        if (page != Page.Home) devicesOpen = false
    }
    LaunchedEffect(devicesOpen, wide, page) {
        if (wide || page != Page.Home) {
            if (drawerState.isOpen) drawerState.close()
        } else if (devicesOpen) {
            drawerState.open()
        } else {
            drawerState.close()
        }
    }
    LaunchedEffect(drawerState.currentValue, wide) {
        if (!wide) devicesOpen = drawerState.isOpen
    }
    BackHandler(enabled = devicesOpen) { devicesOpen = false }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        // The scanned text is only ever parsed as an invitation.
        if (result.originalIntent?.getBooleanExtra(Intents.Scan.MISSING_CAMERA_PERMISSION, false) == true) {
            model.cameraResult(false)
        } else result.contents?.let(model::reviewInvitation)
    }
    val permissions = rememberPermissions(model,
        onCamera = {
            if (page == Page.Home) {
                Diagnostics.info("pairing", "scanner opened")
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("扫描 Easy-Transmit 配对二维码")
                    .setOrientationLocked(false).setBeepEnabled(false)
                    .addExtra(Intents.Scan.SHOW_MISSING_CAMERA_PERMISSION_DIALOG, false))
            }
        },
        onStorage = { allowed ->
            if (page == Page.Home && (model.trusted || model.busy)) {
                chooser = !allowed
                if (allowed) page = Page.Browser
            }
        })
    val pickers = rememberSystemPickers(model)
    val pick = {
        model.refreshPermissions()
        when {
            model.canBrowse -> page = Page.Browser
            model.firstAsk("storage") -> guide = true
            else -> chooser = true
        }
    }

    // Ask for the local network once, as soon as it is needed.
    val needsLan = !model.lanAllowed && (model.awaitingLan || model.trusted)
    LaunchedEffect(needsLan) {
        if (needsLan && !model.asked("lan")) permissions.lan()
    }
    // Some systems report the return from settings before access takes effect.
    LaunchedEffect(model.canBrowse) {
        if (model.canBrowse && chooser && page == Page.Home) {
            chooser = false
            page = Page.Browser
        }
    }
    LaunchedEffect(page, model.busy, model.trusted, model.canBrowse) {
        if (page == Page.Browser && !model.busy && (!model.trusted || !model.canBrowse)) page = Page.Home
    }

    Box(Modifier.fillMaxSize()) {
    val screen: @Composable () -> Unit = {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Row(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        AnimatedVisibility(
            visible = page == Page.Home && wide && devicesOpen,
            enter = expandHorizontally(tween(300, easing = FastOutSlowInEasing), expandFrom = Alignment.Start) +
                fadeIn(tween(300, easing = FastOutSlowInEasing)),
            exit = shrinkHorizontally(tween(250, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Start) +
                fadeOut(tween(200, easing = FastOutSlowInEasing)),
        ) {
            DevicePanel(model, docked = true, close = { devicesOpen = false }, pair = { permissions.camera() })
        }
        Column(
            Modifier.weight(1f).wrapContentWidth()
                .widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp)
        ) {
            if (page == Page.Home) {
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { devicesOpen = !devicesOpen }) {
                        Glyph(R.drawable.ic_laptop, if (devicesOpen) "收起设备" else "设备")
                    }
                    Text("Easy-Transmit", style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    IconButton(onClick = { tipping = true }) {
                        Glyph(R.drawable.ic_coffee, "打赏")
                    }
                    Spacer(Modifier.weight(1f))
                    if (model.inbox.isNotEmpty() && !model.saving) {
                        TextButton(onClick = { showInbox = true }) {
                            Text(if (model.exporting) "正在导出…" else "收件箱 · ${model.inbox.size}")
                        }
                    }
                    if (model.trusted) {
                        IconButton(onClick = { cleaning = true }, enabled = model.messages.isNotEmpty() && !model.saving) {
                            Glyph(R.drawable.ic_delete, "清理")
                        }
                    }
                    IconButton(onClick = { page = Page.Settings }) {
                        Glyph(R.drawable.ic_settings, "设置")
                    }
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
            when {
                model.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                page == Page.Settings -> SettingsPage(model, permissions) { page = Page.Home }
                page == Page.Browser -> if (model.trusted && model.canBrowse) FileBrowser(
                    close = { page = Page.Home },
                    send = { model.filesChosen(it); page = Page.Home },
                    system = { chooser = true })
                model.scannedMac != null || model.awaitingLan -> WaitingForMac(model, permissions)
                model.active || model.trusted -> Conversation(model, permissions, pick, export)
                model.localCode.isNotEmpty() -> Pairing(model, permissions)
            }
        }
        }
    }
    }
    if (wide) {
        screen()
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = page == Page.Home,
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.width(300.dp).fillMaxHeight(),
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    drawerContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    DevicePanel(
                        model,
                        docked = false,
                        close = { devicesOpen = false },
                        pair = { devicesOpen = false; permissions.camera() },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            },
            content = screen
        )
    }
    if (model.dropping) {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center
        ) {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                Text("松开以发送到 Mac", Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                    style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    }
    if (guide) {
        AlertDialog(
            onDismissRequest = { guide = false; chooser = true },
            title = { Text(if (Build.VERSION.SDK_INT >= 30) "开启「所有文件访问权限」" else "允许访问文件") },
            text = {
                Text("开启后可以在应用内浏览手机里的全部文件，支持搜索和多选。应用只会读取你选中发送的文件。" +
                    if (Build.VERSION.SDK_INT >= 30) "\n\n在接下来的页面打开开关，返回后会自动继续。" else "")
            },
            confirmButton = {
                Button(onClick = { guide = false; permissions.storage() }) { Text("去开启") }
            },
            dismissButton = {
                TextButton(onClick = {
                    Diagnostics.info("permission", "storage guide skipped")
                    guide = false
                    chooser = true
                }) { Text("暂不开启") }
            }
        )
    }
    if (chooser) {
        AlertDialog(
            onDismissRequest = { chooser = false },
            title = { Text("选择文件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(onClick = { chooser = false; page = Page.Home; pickers.media() },
                        modifier = Modifier.fillMaxWidth()) { Text("系统相册") }
                    FilledTonalButton(onClick = { chooser = false; page = Page.Home; pickers.files() },
                        modifier = Modifier.fillMaxWidth()) { Text("系统文件") }
                    Hint("两种方式都支持多选。")
                    if (!model.canBrowse) {
                        Banner("文件显示不全？开启文件访问权限后可在应用内浏览。", "去设置", permissions.storage)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { chooser = false }) { Text("取消") } }
        )
    }
    if (cleaning) CleanupDialog(model) { cleaning = false }
    if (tipping) TipDialog(model.canSave) { tipping = false }
    PairingDialogs(model)
    if (showInbox) {
        AlertDialog(
            onDismissRequest = { showInbox = false },
            title = { Text("收件箱") },
            text = {
                if (model.inbox.isEmpty()) Text("没有待保存的文件。")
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
            dismissButton = if (model.canSave && model.inbox.isNotEmpty()) {
                { TextButton(onClick = { model.publishPending(); showInbox = false }) { Text("重新保存") } }
            } else null,
            confirmButton = { TextButton(onClick = { showInbox = false }) { Text("完成") } }
        )
    }
}

@Composable
private fun CleanupDialog(model: TransferModel, close: () -> Unit) {
    var deleteFiles by rememberSaveable { mutableStateOf(false) }
    val count = model.receivedCount
    AlertDialog(
        onDismissRequest = close,
        title = { Text("清理聊天记录？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("只清理这部手机上的记录，Mac 上的记录不受影响。" + if (count > 0) "已收到的文件默认保留。" else "")
                if (count > 0) {
                    Row(Modifier.fillMaxWidth().toggleable(deleteFiles, role = Role.Checkbox) { deleteFiles = it },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(deleteFiles, onCheckedChange = null, modifier = Modifier.padding(vertical = 10.dp))
                        Text("同时删除记录中收到的 $count 个文件", Modifier.padding(start = 10.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { model.clearHistory(deleteFiles && count > 0); close() }) {
                Text("清理", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } }
    )
}

@Composable
private fun ColumnScope.Centered(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally, content = content)
}

@Composable
private fun Emblem() {
    Box(Modifier.size(72.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center) {
        Glyph(R.drawable.ic_laptop, null, 34.dp, MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable
private fun CenteredHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ColumnScope.WaitingForMac(model: TransferModel, permissions: Permissions) {
    BackHandler(onBack = model::cancelPairing)
    Centered {
        Emblem()
        if (model.awaitingLan) {
            Text("需要局域网权限", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            CenteredHint("允许访问附近的设备后，会自动继续配对。")
            Button(onClick = permissions.lan) { Text("去设置") }
        } else {
            Text("请在对方设备上点「允许」", style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            CenteredHint("配对请求已发送，这台手机显示为「${deviceName()}」。")
            LinearProgressIndicator(Modifier.width(160.dp))
        }
        TextButton(onClick = model::cancelPairing) { Text("取消配对") }
    }
}

@Composable
private fun ColumnScope.Pairing(model: TransferModel, permissions: Permissions) {
    Centered {
        Emblem()
        Text("配对设备", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        CenteredHint("让设备连上同一 Wi-Fi，或让 Mac 和平板连上这部手机的热点。可以扫描 Mac 或其他手机、平板上的二维码，也可以显示本机二维码给对方扫描。")
        if (model.cameraDenied) Banner("扫码需要相机权限", "去设置", permissions.camera)
        else Button(onClick = permissions.camera) { Text("扫描配对二维码") }
        OutlinedButton(onClick = model::showPairingCode) { Text("显示配对二维码") }
    }
}

@Composable
private fun ConnectionBar(model: TransferModel) {
    val ready = model.connected && !model.closing
    val onHotspot = model.networks.any { it.shared && it.contains(model.address) }
    val hotspot = model.networks.any { it.shared }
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
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Glyph(R.drawable.ic_laptop, null, 18.dp, MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(
                        if (ready && onHotspot && !model.overUsb) "${model.currentMacLabel} · 本机热点" else model.currentMacLabel,
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).background(dot, CircleShape))
                        Text(status, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                if (model.paused && !model.active) TextButton(onClick = model::reconnect) { Text("重试") }
            }
            if (model.active && !ready) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

private fun waitingHint(model: TransferModel) = when {
    model.active -> "正在连接 Mac…"
    !model.lanAllowed -> "允许访问局域网后，会自动连接你的 Mac。"
    model.paused -> "自动连接已暂停，点「重试」继续。"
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

private fun openSaved(context: Context, model: TransferModel, message: Message) {
    val uri = Uri.parse(message.saved ?: return)
    try {
        val intent = if (uri.scheme == "file") Intent(DownloadManager.ACTION_VIEW_DOWNLOADS) else {
            val ext = message.text.substringAfterLast('.', "").lowercase()
            val type = context.contentResolver.getType(uri)
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    } catch (e: RuntimeException) {
        Diagnostics.warn("storage", "cannot open saved file", e)
        model.notice = "无法打开这个文件，它可能已被移动，或手机上没有能打开它的应用"
    }
}

@Composable
private fun FileAction(label: String, enabled: Boolean = true, action: () -> Unit) {
    Text(label, Modifier.clickable(enabled = enabled, role = Role.Button, onClick = action)
        .padding(top = 8.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ColumnScope.Conversation(
    model: TransferModel, permissions: Permissions, pick: () -> Unit, export: (String) -> Unit
) {
    val context = LocalContext.current
    val ready = model.connected && !model.closing
    val offline = !model.active && !model.paused && model.lanAllowed && model.networks.isEmpty()
    val view = LocalView.current
    val transferring = model.outgoing != null || model.incoming != null
    DisposableEffect(transferring) {
        view.keepScreenOn = transferring
        onDispose { view.keepScreenOn = false }
    }
    ConnectionBar(model)
    val activity = context as? android.app.Activity
    if (activity?.isInMultiWindowMode == true) {
        Hint("把文件拖进这个窗口，即可发送到当前这台 Mac。", Modifier.padding(top = 8.dp))
    }
    if (!model.lanAllowed && !model.active) {
        Spacer(Modifier.height(8.dp))
        Banner("连接 Mac 需要局域网权限", "去设置", permissions.lan)
    }
    if (!model.canSave && model.inbox.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Banner("允许存储权限后，收到的文件会自动存入相册和下载", "去设置", permissions.storage)
    }
    if (model.messages.isEmpty()) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            CenteredHint(if (ready) "可以互发消息和文件了" else waitingHint(model))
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
        if (!ready && !model.active && model.lanAllowed) {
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
                                if (model.saving) Text("正在保存…", Modifier.padding(top = 4.dp),
                                    style = MaterialTheme.typography.bodySmall)
                                else if (file in model.inbox) FileAction("导出到系统", !model.exporting) { export(file) }
                            }
                            if (message.saved != null) FileAction("打开") { openSaved(context, model, message) }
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

@Composable
private fun DevicePanel(
    model: TransferModel,
    docked: Boolean,
    close: () -> Unit,
    pair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val width = if (docked) 280.dp else 300.dp
    Surface(
        modifier.width(width).fillMaxHeight(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = if (docked) 0.dp else 8.dp
    ) {
        Column(
            Modifier.fillMaxSize()
                .then(if (docked) Modifier else Modifier.windowInsetsPadding(WindowInsets.systemBars))
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("设备", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = close) { Glyph(R.drawable.ic_close, "收起设备") }
            }
            if (model.peers.isEmpty()) {
                Hint("还没有已配对的 Mac。配对后会出现在这里。", Modifier.padding(vertical = 8.dp))
            } else {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    model.peers.forEach { mac ->
                        val current = mac.fingerprint == model.peerPrint
                        val status = when {
                            mac.fingerprint in model.online -> "已连接"
                            current && (model.active || model.searching) -> "正在连接"
                            current -> "当前对话"
                            else -> "点按打开对话"
                        }
                        Surface(
                            Modifier.fillMaxWidth().clickable {
                                model.selectMac(mac.fingerprint)
                                if (!docked) close()
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = if (current) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surface
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Glyph(R.drawable.ic_laptop, null)
                                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                    Text(mac.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(status, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
            if (model.peers.isEmpty()) Spacer(Modifier.weight(1f))
            TextButton(onClick = pair, enabled = !model.busy && model.scannedMac == null) {
                Text("扫描二维码配对")
            }
            TextButton(onClick = { model.showPairingCode() }, enabled = !model.busy) {
                Text("显示配对二维码")
            }
        }
    }
}

@Composable
private fun PairingDialogs(model: TransferModel) {
    val invite = model.pairingInvite
    if (invite != null) {
        val image = remember(invite) { pairingBitmap(invite) }
        AlertDialog(
            onDismissRequest = model::cancelHost,
            title = { Text("让对方扫描这个二维码") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (image != null) Image(image.asImageBitmap(), "配对二维码", Modifier.size(220.dp))
                    Text("二维码 2 分钟内有效。对方扫码后，在这里点允许。", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = model::cancelHost) { Text("取消") } }
        )
    }
    val peer = model.pairingPeer
    if (peer != null) {
        AlertDialog(
            onDismissRequest = { model.answerPairing(false) },
            title = { Text("允许配对？") },
            text = { Text("「$peer」请求与这台设备配对。允许后，双方可以互传文字和文件。") },
            confirmButton = { TextButton(onClick = { model.answerPairing(true) }) { Text("允许") } },
            dismissButton = { TextButton(onClick = { model.answerPairing(false) }) { Text("拒绝") } }
        )
    }
}

private fun pairingBitmap(text: String): android.graphics.Bitmap? = runCatching {
    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
    val bitmap = android.graphics.Bitmap.createBitmap(matrix.width, matrix.height, android.graphics.Bitmap.Config.ARGB_8888)
    for (x in 0 until matrix.width) for (y in 0 until matrix.height) {
        bitmap.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    }
    bitmap
}.getOrNull()
