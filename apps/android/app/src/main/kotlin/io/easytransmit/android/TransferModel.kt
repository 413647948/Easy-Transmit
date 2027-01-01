package io.easytransmit.android

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.easy_transmit_ffi.PairingClient
import uniffi.easy_transmit_ffi.PairingHost
import uniffi.easy_transmit_ffi.TransferHub
import uniffi.easy_transmit_ffi.TransferEvent
import uniffi.easy_transmit_ffi.TransferException
import uniffi.easy_transmit_ffi.TransferSession
import uniffi.easy_transmit_ffi.localCertificate
import uniffi.easy_transmit_ffi.parseInvitation
import uniffi.easy_transmit_ffi.peerFingerprint
import uniffi.easy_transmit_ffi.renameDuplicateFiles

/** `file` names a copy still in the private inbox; `saved` is where it was published. */
internal data class Message(val text: String, val mine: Boolean, val file: String? = null, val saved: String? = null)
internal data class PairedMac(
    val certificate: String,
    val fingerprint: String,
    val address: String,
    val name: String,
    /** True when this device scanned the peer and should dial it. */
    val dial: Boolean = true,
) {
    val label: String get() = name.ifBlank { "设备 · ${fingerprint.take(8)}" }
}
internal data class Progress(val title: String, val done: ULong = 0u, val total: ULong = 0u)

// The Mac maps this loopback port through `adb reverse` over the USB cable.
internal const val usbAddress = "127.0.0.1:7357"
private const val maxRecoveries = 6
internal const val maxPicked = 100

internal fun deviceName(): String {
    val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
    val model = Build.MODEL.orEmpty()
    return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
}
private const val shareNotice = "已收下分享，连接 Mac 后发送"

internal fun isLoopback(address: String) = address.trim().startsWith("127.0.0.1:")

// An in-memory, single-use confirmation. Never serialize or log the invitation.
internal class ScannedMac(
    val invitation: String, val certificate: String, val fingerprint: String, val address: String
)

internal class TransferModel(app: Application) : AndroidViewModel(app) {
    private val files = TransferFiles(app)
    private val preferences by lazy { app.getSharedPreferences("devices", Context.MODE_PRIVATE) }
    // Kept apart from `devices`, which stores the paired Macs.
    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val context: Context get() = getApplication()
    var localCode by mutableStateOf("")
        private set
    var localPrint by mutableStateOf("")
        private set
    var address by mutableStateOf("")
    var networks by mutableStateOf(emptyList<LocalNetwork>())
        private set
    var searching by mutableStateOf(false)
        private set
    // Set by an explicit disconnect; cleared by connecting, sharing or queueing again.
    var paused by mutableStateOf(false)
        private set
    var lanAllowed by mutableStateOf(lanPermitted(app))
        private set
    private var foreground = false
    private var keepAlive = false
    private var warnedBackground = false
    private var search: Job? = null
    private var attempt: TransferSession? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var browsed = emptyList<String>()
    private var loggedEmpty = false
    var peerCode by mutableStateOf("")
        private set
    var peerPrint by mutableStateOf("")
        private set
    var trusted by mutableStateOf(false)
        private set
    var peers by mutableStateOf<List<PairedMac>>(emptyList())
        private set
    var online by mutableStateOf<Set<String>>(emptySet())
        private set
    var pairingInvite by mutableStateOf<String?>(null)
        private set
    var pairingPeer by mutableStateOf<String?>(null)
        private set
    val currentMacLabel: String
        get() = peers.firstOrNull { it.fingerprint == peerPrint }?.label ?: "我的 Mac"
    var busy by mutableStateOf(true)
        private set
    var notice by mutableStateOf<String?>(null)

    var scannedMac by mutableStateOf<ScannedMac?>(null)
        private set
    /** A scanned invitation held until the local network permission is granted. */
    private var held: ScannedMac? = null
    var awaitingLan by mutableStateOf(false)
        private set
    var cameraDenied by mutableStateOf(false)
        private set
    var cameraAllowed by mutableStateOf(granted(app, Manifest.permission.CAMERA))
        private set
    var canBrowse by mutableStateOf(Storage.canBrowse(app))
        private set
    var canSave by mutableStateOf(Storage.canSave(app))
        private set
    var clipboardSharing by mutableStateOf(settings.getBoolean("clipboard", false))
        private set
    var dropping by mutableStateOf(false)
    var saving by mutableStateOf(false)
        private set
    private val saveLock = Mutex()
    private var pairingJob by mutableStateOf<Job?>(null)
    val waitingForMac get() = pairingJob != null

    private var session: TransferSession? = null
    private val live = mutableMapOf<String, TransferSession>()
    private val pumps = mutableMapOf<String, Job>()
    private var hub: TransferHub? = null
    private var hubJob: Job? = null
    private var host: PairingHost? = null
    private var hostJob: Job? = null
    private val searches = mutableMapOf<String, Job>()
    private val clipboard = app.getSystemService(ClipboardManager::class.java)
    private var windowFocused = false
    private var applyingClipboard = false
    private var lastClipboard: String? = null
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        publishClipboard()
    }
    private var filePickerPeer: String? = null
    private var target = ""
    var overUsb by mutableStateOf(false)
        private set
    var active by mutableStateOf(false)
        private set
    var connected by mutableStateOf(false)
        private set
    var closing by mutableStateOf(false)
        private set
    var recovering by mutableStateOf(false)
        private set
    val messages = mutableStateListOf<Message>()
    var draft by mutableStateOf("")
    var outgoing by mutableStateOf<Progress?>(null)
        private set
    var incoming by mutableStateOf<Progress?>(null)
        private set
    // The head of the queue is the file in flight, if any.
    val outbound = mutableStateListOf<File>()
    var sharedText by mutableStateOf<String?>(null)
        private set
    var preparing by mutableStateOf(false)
        private set
    private var cancelling = false
    private val copyJobs = mutableListOf<Job>()
    private val restored = CompletableDeferred<Unit>()
    val inbox = mutableStateListOf<String>()
    var exporting by mutableStateOf(false)
        private set
    var exportName: String? = null

    init {
        Diagnostics.start(app)
        logPermissions()
        clipboard.addPrimaryClipChangedListener(clipboardListener)
        viewModelScope.launch {
            while (true) {
                delay(1_000)
                Diagnostics.drain()
            }
        }
        viewModelScope.launch {
            try {
                val (code, fingerprint, received) = withContext(Dispatchers.IO) {
                    val code = localCertificate(files.identity.path)
                    renameDuplicateFiles(true)
                    Triple(code, peerFingerprint(code), files.openInbox())
                }
                inbox.addAll(received)
                localCode = code
                localPrint = fingerprint
                // Bind the pin to this installation's identity, not to the IP address.
                val savedPeers = withContext(Dispatchers.IO) { loadPeers(code) }
                peers = savedPeers
                val selected = withContext(Dispatchers.IO) { preferences.getString("selected", null) }
                val current = savedPeers.firstOrNull { it.fingerprint == selected } ?: savedPeers.firstOrNull()
                if (current != null) {
                    address = current.address
                    validateCode(current.certificate)
                    trusted = peerPrint.isNotEmpty()
                    if (trusted) {
                        messages.clear()
                        messages.addAll(withContext(Dispatchers.IO) {
                            History.load(files.history, peerPrint)
                        })
                    }
                    if (preferences.getString("peers", null).isNullOrBlank()) persistPeers()
                }
                restoreQueue()
                Diagnostics.info("app", "ready paired=$trusted queued=${outbound.size} pending=${inbox.size}")
            } catch (e: Exception) {
                report(e, "初始化失败，请检查可用空间后重启应用")
            } catch (e: LinkageError) {
                Diagnostics.warn("app", "cannot load transport", e)
                notice = "无法加载传输组件，请检查安装包与设备架构"
            } finally {
                busy = false
                restored.complete(Unit)
                if (!trusted && notice == shareNotice) notice = "已收下分享，配对并连接 Mac 后发送"
                flushShare()
                resumeSearch()
                publishPending()
            }
        }
    }

    private val canPair get() = !busy && !waitingForMac && localCode.isNotEmpty()

    // The QR code pins the Mac's certificate and carries a one-time secret,
    // so the request goes out at once and the Mac's owner approves it.
    fun reviewInvitation(text: String) {
        if (!canPair || scannedMac != null) return
        val mac = try {
            val info = parseInvitation(text)
            val fingerprint = peerFingerprint(info.certificate)
            if (fingerprint == localPrint) {
                notice = "不能与本机配对"
                return
            }
            ScannedMac(text, info.certificate, fingerprint, info.address)
        } catch (e: Exception) {
            report(e, "无效的配对邀请，请重新扫描 Mac 上的二维码")
            return
        }
        if (peers.any { it.fingerprint == mac.fingerprint }) {
            Diagnostics.info("pairing", "already paired ${mac.fingerprint.take(8)}")
            selectMac(mac.fingerprint)
            notice = "已打开这台 Mac 的对话"
            return
        }
        Diagnostics.info("pairing", "scanned invitation for ${mac.address}")
        notice = null
        if (!isLoopback(mac.address) && !lanPermitted(context)) {
            held = mac
            awaitingLan = true
            return
        }
        requestPairing(mac)
    }

    private fun requestPairing(confirmed: ScannedMac) {
        if (!canPair || waitingForMac) return
        scannedMac = confirmed
        notice = null
        viewModelScope.launch {
            pairingJob = coroutineContext.job
            try {
                val result = withTimeoutOrNull(120_000) {
                    PairingClient.withName(files.identity.path, confirmed.invitation, deviceName()).use { client ->
                        try {
                            var event = client.nextEvent()
                            while (event == null) {
                                delay(100)
                                event = client.nextEvent()
                            }
                            event
                        } finally {
                            client.cancel()
                            Diagnostics.drain()
                        }
                    }
                }
                when {
                    result == null -> notice = "配对超时，请重新生成二维码"
                    result.kind == "error" -> notice = safeDetail(result.value, "配对失败，请重新扫码")
                    result.kind != "paired" -> notice = "配对已结束"
                    result.value != confirmed.certificate -> notice = "Mac 证书不一致，已取消配对"
                    else -> saveTrust(result.value, confirmed.fingerprint, confirmed.address, autoConnect = true)
                }
            } catch (e: Exception) {
                report(e, "配对失败，请重新扫码")
            } finally {
                pairingJob = null
                scannedMac = null
            }
        }
    }

    fun cancelPairing() {
        Diagnostics.info("pairing", "cancelled on phone")
        held = null
        awaitingLan = false
        pairingJob?.cancel()
        scannedMac = null
    }

    fun cameraResult(allowed: Boolean) {
        cameraDenied = !allowed
        cameraAllowed = allowed
        if (allowed) Diagnostics.info("permission", "camera granted") else Diagnostics.warn("permission", "camera denied")
    }

    /** True the first time only, so a refusal is never followed by repeated prompts. */
    fun firstAsk(what: String): Boolean {
        if (asked(what)) return false
        settings.edit().putBoolean("asked.$what", true).apply()
        return true
    }

    fun asked(what: String) = settings.getBoolean("asked.$what", false)

    fun permissionResult(what: String, allowed: Boolean) {
        if (allowed) Diagnostics.info("permission", "$what granted") else Diagnostics.warn("permission", "$what denied")
        refreshPermissions()
    }

    private fun logPermissions() = Diagnostics.info("permission",
        "lan=${lanPermitted(context)} camera=${granted(context, Manifest.permission.CAMERA)} " +
            "allFiles=${Storage.canBrowse(context)} save=${Storage.canSave(context)}")

    fun refreshPermissions() {
        val lan = lanPermitted(context)
        val browse = Storage.canBrowse(context)
        val save = Storage.canSave(context)
        val camera = granted(context, Manifest.permission.CAMERA)
        if (lan != lanAllowed || browse != canBrowse || save != canSave || (camera && cameraDenied)) logPermissions()
        lanAllowed = lan
        canBrowse = browse
        cameraAllowed = camera
        if (camera) cameraDenied = false
        val regained = save && !canSave
        canSave = save
        if (regained) publishPending()
        if (lan) {
            held?.let {
                held = null
                awaitingLan = false
                requestPairing(it)
            }
            resumeSearch()
        }
    }

    // Devices paired by earlier versions, including by code, keep working.
    private fun validateCode(code: String) {
        peerPrint = ""
        peerCode = code.filterNot { it.isWhitespace() }.take(4097)
        notice = null
        if (peerCode.isEmpty()) return
        try {
            val fingerprint = peerFingerprint(peerCode)
            if (fingerprint != localPrint) peerPrint = fingerprint
        } catch (e: Exception) {
            report(e, "无法读取已保存的设备，请重新扫码配对")
        }
    }

    fun forget() {
        if (busy || !trusted || localCode.isEmpty()) return
        val forgotten = peerPrint
        Diagnostics.info("app", "forgot device ${forgotten.take(8)}")
        browsed = emptyList()
        viewModelScope.launch {
            dropPeer(forgotten)
            stopCopies()
            outbound.clear()
            sharedText = null
            messages.clear()
            draft = ""
            val remaining = peers.filterNot { it.fingerprint == forgotten }
            withContext(Dispatchers.IO) {
                History.remove(files.history, forgotten)
                Queue.remove(files.queue, forgotten)
            }
            peers = remaining
            publishPeers()
            val next = remaining.firstOrNull()
            if (next == null) saveTrust(null, "", "")
            else openMac(next)
        }
    }

    fun selectMac(fingerprint: String) {
        val target = peers.firstOrNull { it.fingerprint == fingerprint } ?: return
        if (busy || (target.fingerprint == peerPrint && trusted)) return
        Diagnostics.info("app", "selected device ${fingerprint.take(8)}")
        persistQueue()
        persistHistory()
        openMac(target)
    }

    private fun openMac(target: PairedMac) {
        peerCode = target.certificate
        peerPrint = target.fingerprint
        address = target.address
        trusted = true
        paused = false
        draft = ""
        messages.clear()
        outbound.clear()
        sharedText = null
        outgoing = null
        incoming = null
        session = live[target.fingerprint]
        connected = target.fingerprint in online
        active = session != null
        persistPeers()
        viewModelScope.launch {
            messages.addAll(withContext(Dispatchers.IO) { History.load(files.history, target.fingerprint) })
            restoreQueue()
            if (connected) flushShare()
            resumeSearch()
        }
    }

    private fun loadPeers(local: String): List<PairedMac> {
        val stored = preferences.getString("peers", null)
        if (!stored.isNullOrBlank()) {
            return stored.lineSequence().mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 3) null
                else PairedMac(
                    parts[1], parts[0], parts[2], parts.getOrElse(3) { "" },
                    parts.getOrElse(4) { "1" } != "0",
                )
            }.toList()
        }
        val saved = preferences.getString(local, null) ?: return emptyList()
        val certificate = saved.substringBefore('\n')
        val fingerprint = runCatching { peerFingerprint(certificate) }.getOrNull() ?: return emptyList()
        return listOf(PairedMac(certificate, fingerprint, saved.substringAfter('\n', ""), "我的 Mac"))
    }

    private fun persistPeers() {
        val body = peers.joinToString("\n") {
            listOf(it.fingerprint, it.certificate, it.address, it.name, if (it.dial) "1" else "0").joinToString("\t")
        }
        preferences.edit().putString("peers", body).putString("selected", peerPrint).apply()
    }

    private fun saveTrust(code: String?, fingerprint: String, target: String, autoConnect: Boolean = false) {
        busy = true
        viewModelScope.launch {
            try {
                val compact = code?.filterNot { it.isWhitespace() }
                val previous = peerPrint
                if (compact == null) {
                    peerCode = ""
                    peerPrint = ""
                    address = ""
                    trusted = false
                    peers = emptyList()
                    persistPeers()
                    stopCopies()
                    messages.clear()
                    draft = ""
                    outbound.clear()
                    sharedText = null
                    withContext(Dispatchers.IO) {
                        if (previous.isNotEmpty()) {
                            History.remove(files.history, previous)
                            Queue.remove(files.queue, previous)
                        }
                        files.pruneOutgoing(emptyList())
                    }
                } else {
                    if (trusted) {
                        persistQueue()
                        persistHistory()
                    }
                    val name = peers.firstOrNull { it.fingerprint == fingerprint }?.name
                        ?: if (peers.isEmpty()) "我的 Mac" else "设备 · ${fingerprint.take(8)}"
                    val saved = PairedMac(compact, fingerprint, target, name, dial = true)
                    peers = peers.filterNot { it.fingerprint == fingerprint } + saved
                    peerCode = compact
                    peerPrint = fingerprint
                    address = target
                    trusted = true
                    persistPeers()
                    publishPeers()
                    messages.clear()
                    outbound.clear()
                    messages.addAll(withContext(Dispatchers.IO) {
                        History.load(files.history, fingerprint)
                    })
                    restoreQueue()
                }
                notice = null
            } catch (e: Exception) {
                report(e, "无法保存设备设置，请重试")
                return@launch
            } finally {
                busy = false
            }
            paused = false
            ensureHub()
            if (autoConnect) startSession(afterPairing = true) else resumeSearch()
        }
    }

    fun connect() = switchTo(usb = isLoopback(address))

    fun connectUsb() = switchTo(usb = true)

    private fun switchTo(usb: Boolean) {
        if (!active) return startSession(afterPairing = false, usb = usb)
        closing = true
        session?.disconnect()
        viewModelScope.launch {
            while (active) delay(50)
            startSession(afterPairing = false, usb = usb)
        }
    }

    fun setWindowFocus(focused: Boolean) {
        windowFocused = focused
        if (focused) publishClipboard()
    }

    fun updateClipboardSharing(enabled: Boolean) {
        clipboardSharing = enabled
        settings.edit().putBoolean("clipboard", enabled).apply()
        Diagnostics.info("clipboard", if (enabled) "sharing on" else "sharing off")
        if (enabled) publishClipboard()
    }

    fun acceptDrop(uris: List<Uri>, text: String?, finished: () -> Unit = {}) {
        dropping = false
        val files = uris.distinct().take(maxPicked)
        if (files.isNotEmpty()) {
            Diagnostics.info("transfer", "dropped ${files.size} files")
            if (uris.size > maxPicked) notice = "一次最多发送 $maxPicked 个文件，已添加前 $maxPicked 个"
            enqueue(files, "无法读取拖入的文件", finished)
            if (paused) reconnect() else wake.trySend(Unit)
            return
        }
        val dropped = text?.trim().orEmpty()
        if (dropped.isEmpty()) {
            notice = "没有可发送的拖入内容"
            finished()
            return
        }
        sharedText = dropped.take(256 * 1024)
        persistQueue()
        flushShare()
        if (!connected) notice = if (trusted || busy) shareNotice else "已收下分享，配对并连接 Mac 后发送"
        finished()
    }

    fun setForeground(visible: Boolean) {
        foreground = visible
        Diagnostics.info("app", if (visible) "foreground" else "background")
        if (visible) {
            refreshPermissions()
            resumeSearch()
            wake.trySend(Unit)
        } else if (keepAlive) {
            runCatching { LinkService.start(getApplication()) }
                .onFailure { Diagnostics.warn("app", "cannot keep the Mac link", it) }
        } else stopSearch()
    }

    fun reconnect() {
        Diagnostics.info("app", "reconnect requested")
        if (active) {
            val again = overUsb
            closing = true
            session?.disconnect()
            viewModelScope.launch {
                while (active) delay(50)
                paused = false
                if (again) connectUsb() else resumeSearch()
            }
            return
        }
        paused = false
        notice = null
        lanAllowed = lanPermitted(getApplication())
        resumeSearch()
        wake.trySend(Unit)
    }

    private fun stopSearch() {
        val running = search
        search = null
        attempt?.disconnect()
        attempt = null
        running?.cancel()
        searches.values.forEach { it.cancel() }
        searches.clear()
        searching = false
    }

    // Keep looking for the paired Mac while the app is visible, so that
    // opening it on the phone's hotspot or a shared Wi-Fi is enough.
    private fun resumeSearch(pause: Long = 0) {
        ensureHub()
        searchSides(pause)
        if ((!foreground && !keepAlive) || !trusted || peerPrint in live || busy || paused || !lanAllowed || search != null) return
        val dial = peers.firstOrNull { it.fingerprint == peerPrint }?.dial != false
        if (!dial) return
        searching = true
        val peer = peerPrint
        search = viewModelScope.launch {
            var browser: Job? = null
            try {
                delay(pause)
                var misses = 0
                var seen = emptyList<LocalNetwork>()
                while (true) {
                    val current = withContext(Dispatchers.IO) { localNetworks(getApplication()) }
                    networks = current
                    if (current != seen || (misses == 0 && current.isEmpty() && !loggedEmpty)) {
                        loggedEmpty = current.isEmpty()
                        Diagnostics.info("network", "networks: " +
                            current.joinToString { it.cidr + if (it.shared) " (hotspot)" else "" }.ifEmpty { "none" } +
                            " | interfaces: " + withContext(Dispatchers.IO) { describeInterfaces(context) })
                    }
                    if (current != seen) {
                        seen = current
                        misses = 0
                        browsed = emptyList()
                        browser?.cancel()
                        browser = null
                    }
                    if (current.isNotEmpty()) {
                        if (browser?.isActive != true && browsed.isEmpty() && current.any { !it.shared }) {
                            browser = launch {
                                browsed = browseMac(getApplication(), peer)
                                if (browsed.isNotEmpty()) Diagnostics.info("discovery", "nsd found $browsed")
                                if (browsed.isNotEmpty()) wake.trySend(Unit)
                            }
                        }
                        // Scan the phone's own hotspot often and shared Wi-Fi rarely.
                        val sweep = current.filter { if (it.shared) misses < 5 || misses % 3 == 0 else misses == 2 || misses % 8 == 0 }
                        // An address from another network rarely answers; retry it now and then.
                        val known = (browsed + address).filter { it.isNotBlank() && !isLoopback(it) }.distinct()
                            .filter { candidate -> misses % 4 == 0 || current.any { it.contains(candidate) } }
                        wake.tryReceive()
                        val handle = TransferSession.discover(
                            files.identity.path, peerCode, files.inbox.path,
                            known, current.map { it.cidr }, sweep.map { it.cidr }
                        )
                        attempt = handle
                        val first = try {
                            awaitEvent(handle)
                        } catch (e: CancellationException) {
                            if (attempt === handle) attempt = null
                            handle.disconnect()
                            handle.close()
                            throw e
                        }
                        attempt = null
                        Diagnostics.drain()
                        if (first.kind == "connected") {
                            address = first.value
                            search = null
                            searching = false
                            startSession(afterPairing = false, found = handle to first)
                            return@launch
                        }
                        handle.disconnect()
                        handle.close()
                        if (first.kind == "error") {
                            notice = safeDetail(first.value, "无法自动连接 Mac")
                            paused = true
                            return@launch
                        }
                        misses++
                    }
                    val wait = when {
                        current.isEmpty() -> 2_000L
                        misses < 5 -> 1_500L
                        misses < 15 -> 4_000L
                        else -> 8_000L
                    }
                    // Notice a hotspot being switched on without waiting out the backoff.
                    var left = wait
                    while (left > 0) {
                        val step = minOf(left, 2_000L)
                        if (withTimeoutOrNull(step) { wake.receive() } != null) {
                            misses = 0
                            break
                        }
                        left -= step
                        if (left > 0 && withContext(Dispatchers.IO) { localNetworks(getApplication()) } != seen) break
                    }
                }
            } catch (e: Exception) {
                report(e, "无法自动连接 Mac")
            } finally {
                browser?.cancel()
                if (search === coroutineContext.job) {
                    search = null
                    searching = false
                }
            }
        }
    }

    private suspend fun awaitEvent(handle: TransferSession): TransferEvent {
        while (true) {
            handle.nextEvent()?.let { return it }
            delay(100)
        }
    }

    private fun startSession(
        afterPairing: Boolean,
        usb: Boolean = isLoopback(address),
        found: Pair<TransferSession, TransferEvent>? = null
    ) {
        if (!trusted || peerPrint in live || busy) {
            found?.first?.run { disconnect(); close() }
            return
        }
        searches.remove(peerPrint)?.cancel()
        search?.cancel()
        search = null
        paused = false
        keepLink()
        if (usb) {
            // Keep the remembered LAN address for the next wireless connection.
            if (isLoopback(address)) address = ""
            target = usbAddress
        } else {
            address = address.trim().let { if (':' in it || it.isEmpty()) it else "$it:7357" }
            target = address
        }
        overUsb = usb
        active = true
        if (found == null) Diagnostics.info("app", "connecting to $target usb=$usb afterPairing=$afterPairing")
        if (found == null) notice = null
        val owner = peerPrint
        val certificate = peerCode
        viewModelScope.launch {
            // Mac switches from the one-shot pairing endpoint to its transfer listener.
            val retryUntil = if (afterPairing) SystemClock.elapsedRealtime() + 8_000 else 0L
            var recoveries = 0
            var recoveringNow = false
            var adopted = found
            var rest = 1_000L
            try {
                while (!closing) {
                    val handle = adopted?.first
                        ?: TransferSession(files.identity.path, certificate, files.inbox.path, target, false)
                    var pending = adopted?.second
                    adopted = null
                    if (owner == peerPrint) session = handle
                    live[owner] = handle
                    var connectedAt = 0L
                    var reason = ""
                    var error: String? = null
                    try {
                        while (true) {
                            val event = pending ?: handle.nextEvent()
                            pending = null
                            when (event?.kind) {
                                null -> delay(100)
                                "closed" -> {
                                    reason = event.value
                                    break
                                }
                                "error" -> error = event.value
                                else -> {
                                    if (event.kind == "connected") {
                                        connectedAt = SystemClock.elapsedRealtime()
                                        recoveringNow = false
                                        if (recovering) notice = null
                                        recovering = false
                                    }
                                    if (event.kind == "sent" || event.kind == "received") recoveries = 0
                                    if (owner == peerPrint) receive(event) else sideReceive(owner, event)
                                }
                            }
                        }
                    } finally {
                        handle.disconnect()
                        handle.close()
                        live.remove(owner)
                        online = online - owner
                        if (owner == peerPrint) {
                            session = null
                            connected = false
                            incoming = null
                        }
                        // A file the user already cancelled must not come back later.
                        if (cancelling && outgoing != null) finishHead()
                        cancelling = false
                        outgoing = null
                    }
                    if (closing) break
                    val now = SystemClock.elapsedRealtime()
                    if (connectedAt == 0L && !recoveringNow && now < retryUntil) {
                        delay(500)
                        continue
                    }
                    // Only a session that held up earns a fresh retry budget.
                    if (connectedAt != 0L && now - connectedAt > 30_000) recoveries = 0
                    if (reason == "interrupted") recoveringNow = true
                    if (!overUsb && (recoveringNow || (afterPairing && connectedAt == 0L))) {
                        // The Mac may have moved to another address; search again.
                        if (error != null && connectedAt != 0L) notice = safeDetail(error, "传输中断，请检查网络和剩余空间")
                        if (connectedAt != 0L && now - connectedAt < 5_000) rest = 5_000L
                        break
                    }
                    if (!recoveringNow) {
                        if (error != null) {
                            notice = if (overUsb && connectedAt == 0L) "无法通过 USB 连接，请确认数据线已连接，且 Mac 已在高级设置中打开 USB 连接"
                            else safeDetail(error, "传输中断，请检查网络和剩余空间")
                            // Slow down on a fault that ended an established session.
                            if (connectedAt != 0L) rest = 10_000L
                        }
                        break
                    }
                    if (recoveries >= maxRecoveries) {
                        notice = "连接中断，请重新连接。未发完的文件会在下次连接后继续"
                        break
                    }
                    recovering = true
                    notice = "连接意外中断，正在重新连接"
                    delay(minOf(1_000L shl recoveries, 15_000L))
                    recoveries++
                }
            } catch (e: Exception) {
                report(e, "无法连接或传输中断，请检查地址后重试")
            } finally {
                Diagnostics.drain()
                adopted?.first?.run { disconnect(); close() }
                live.remove(owner)
                online = online - owner
                if (owner == peerPrint) {
                    active = false
                    connected = false
                    closing = false
                    recovering = false
                    incoming = null
                }
                resumeSearch(rest)
            }
        }
    }

    fun disconnect() {
        if (!active) return
        Diagnostics.info("app", "disconnect requested")
        paused = true
        closing = true
        releaseLink()
        if (recovering) notice = null
        session?.disconnect()
    }

    private fun receive(event: TransferEvent) {
        when (event.kind) {
            "connected" -> {
                connected = true
                online = online + peerPrint
                if (notice == shareNotice) notice = null
                warnBackground()
                viewModelScope.launch {
                    networks = withContext(Dispatchers.IO) { localNetworks(getApplication()) }
                }
                peers = peers.map {
                    if (it.fingerprint == peerPrint) it.copy(address = address) else it
                }
                persistPeers()
                flushShare()
                publishClipboard()
            }
            "text", "sent_text" -> {
                append(Message(event.value, event.kind == "sent_text"))
                if (event.kind == "text" && !foreground) {
                    val flat = event.value.replace('\n', ' ').take(300)
                    Notices.message(getApplication(), flat)
                }
            }
            "clipboard" -> applyClipboard(event.value)
            "sending" -> if (outgoing != null) outgoing = Progress(
                "正在发送 · ${safeName(File(event.value).name)}", event.transferred, event.total
            )
            "receiving" -> incoming = Progress("正在接收", event.transferred, event.total)
            "sent", "rejected", "cancelled", "failed" -> {
                val name = safeName(File(event.value).name)
                when (event.kind) {
                    "sent" -> append(Message("已发送 · $name", true))
                    "rejected" -> notice = "Mac 已有同名文件，未覆盖"
                    "cancelled" -> notice = "已取消发送"
                    else -> notice = "无法读取待发送文件，已跳过"
                }
                cancelling = false
                outgoing = null
                finishHead()
                pumpFiles()
            }
            "peer_cancelled" -> {
                incoming = null
                notice = "Mac 已取消发送"
            }
            "received" -> {
                incoming = null
                val name = files.receivedName(event.value)
                inbox.add(0, name)
                append(Message("已收到 · ${safeName(name)}", false, name))
                if (!foreground) Notices.receivedFile(getApplication(), safeName(name))
                publishPending()
            }
        }
    }

    /** Move received files out of private storage. Failures stay in the inbox. */
    fun publishPending() {
        canSave = Storage.canSave(context)
        if (!canSave || inbox.isEmpty()) return
        viewModelScope.launch {
            saveLock.withLock {
                saving = true
                try {
                    for (name in inbox.toList().asReversed()) {
                        val saved = try {
                            // Finish a started copy so that it is neither lost nor saved twice.
                            withContext(Dispatchers.IO + NonCancellable) {
                                val file = files.pending(name)
                                Storage.publish(context, file).also { file.delete() }
                            }
                        } catch (e: Exception) {
                            report(e, "无法自动保存文件，已留在收件箱")
                            continue
                        }
                        Diagnostics.info("storage", "saved ${Diagnostics.kind(name)} to ${saved.place}")
                        inbox.remove(name)
                        val index = messages.indexOfFirst { it.file == name }
                        if (index >= 0) {
                            messages[index] = Message("已存入${saved.place} · ${saved.name}", false, saved = saved.uri)
                            persistHistory()
                        }
                    }
                } finally {
                    saving = false
                }
            }
        }
    }

    private fun append(message: Message) {
        messages.add(0, message)
        if (messages.size > History.limit) messages.removeAt(messages.lastIndex)
        persistHistory()
    }

    // One writer keeps snapshots in order, so a cleared history stays cleared.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val historyWriter = Dispatchers.IO.limitedParallelism(1)

    private fun persistHistory() {
        if (trusted && peerPrint.isNotEmpty()) {
            val snapshot = messages.toList()
            val peer = peerPrint
            viewModelScope.launch(historyWriter) {
                if (snapshot.isEmpty()) History.remove(files.history, peer)
                else History.save(files.history, peer, snapshot)
            }
        }
    }

    /** Received files named in the conversation. */
    val receivedCount get() = messages.count { it.saved != null || (it.file != null && it.file in inbox) }

    fun clearHistory(deleteFiles: Boolean) {
        if (busy) return
        val cleared = messages.toList()
        Diagnostics.info("app", "cleared ${cleared.size} records deleteFiles=$deleteFiles")
        messages.clear()
        persistHistory()
        if (!deleteFiles) return
        viewModelScope.launch {
            val failed = saveLock.withLock {
                val pending = cleared.mapNotNull { it.file }.filter { it in inbox }
                inbox.removeAll(pending)
                withContext(Dispatchers.IO) {
                    pending.count { name -> !runCatching { files.pending(name).delete() }.getOrDefault(false) } +
                        cleared.mapNotNull { it.saved }.count { !Storage.remove(context, it) }
                }
            }
            if (failed > 0) notice = "有 $failed 个文件无法删除，请在相册或文件管理中处理"
        }
    }

    fun offerShare(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val uris = shareUris(intent)
        Diagnostics.info("transfer", "share received: ${uris.size} files, text=${text.isNotEmpty()}")
        if (text.isEmpty() && uris.isEmpty()) {
            notice = "没有可发送的分享内容"
            return
        }
        if (text.isNotEmpty()) {
            sharedText = text.take(256 * 1024)
            persistQueue()
        }
        if (!connected) {
            notice = if (trusted || busy) shareNotice else "已收下分享，配对并连接 Mac 后发送"
            if (paused) reconnect() else wake.trySend(Unit)
        }
        // Copy now. A share grant may expire before the user finishes pairing or connecting.
        enqueue(uris.take(maxPicked), "无法读取分享的文件")
        flushShare()
    }

    private fun enqueue(uris: List<Uri>, failure: String, finished: () -> Unit = {}) {
        if (uris.isEmpty()) {
            finished()
            return
        }
        val previous = copyJobs.lastOrNull()
        preparing = true
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                restored.await()
                previous?.join()
                for (uri in uris) {
                    var directory: File? = null
                    try {
                        val copy = withContext(Dispatchers.IO) {
                            val stage = files.newStage()
                            directory = stage
                            files.stage(uri, stage)
                        }
                        outbound.add(copy)
                        directory = null
                        persistQueue()
                        pumpFiles()
                    } catch (e: Exception) {
                        report(e, failure)
                    } finally {
                        directory?.deleteRecursively()
                    }
                }
            } finally {
                copyJobs.remove(coroutineContext.job)
                preparing = copyJobs.isNotEmpty()
                finished()
            }
        }
        copyJobs.add(job)
        job.start()
    }

    private fun stopCopies() {
        copyJobs.toList().forEach { it.cancel() }
        copyJobs.clear()
        preparing = false
    }

    private fun flushShare() {
        if (!connected || closing || busy) return
        sharedText?.let { text ->
            val handle = session ?: return@let
            try {
                handle.sendText(text)
                sharedText = null
                persistQueue()
            } catch (e: Exception) {
                report(e, "分享文字发送失败")
            }
        }
        pumpFiles()
    }

    private fun pumpFiles() {
        val handle = session ?: return
        if (!connected || closing || outgoing != null) return
        val file = outbound.firstOrNull() ?: return
        try {
            handle.sendFile(file.path)
            outgoing = Progress("等待接收 · ${safeName(file.name)}")
        } catch (_: TransferException) {
            // The link is going down; the file stays queued for the next session.
        }
    }

    private fun finishHead() {
        val file = outbound.removeFirstOrNull() ?: return
        persistQueue()
        viewModelScope.launch(Dispatchers.IO) { files.discard(file) }
    }

    private fun publishClipboard() {
        if (!clipboardSharing || !windowFocused || applyingClipboard || !connected || closing) return
        val text = readClipboard() ?: return
        if (text.isEmpty() || text == lastClipboard || text.toByteArray().size > 256 * 1024) return
        val handle = session ?: return
        try {
            handle.sendClipboard(text)
            lastClipboard = text
        } catch (e: Exception) {
            Diagnostics.warn("clipboard", "cannot send clipboard", e)
        }
    }

    private fun readClipboard(): String? {
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(getApplication())?.toString()
    }

    private fun applyClipboard(text: String) {
        if (!clipboardSharing || text == lastClipboard) return
        applyingClipboard = true
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("Easy-Transmit", text))
            lastClipboard = text
            notice = "已同步剪切板，可直接粘贴"
        } catch (e: Exception) {
            Diagnostics.warn("clipboard", "cannot write clipboard", e)
        } finally {
            applyingClipboard = false
        }
    }

    fun sendText() {
        val handle = session ?: return
        if (!connected || closing || draft.isBlank()) return
        try {
            handle.sendText(draft)
            draft = ""
        } catch (e: Exception) {
            report(e, "消息发送失败")
        }
    }

    fun beginFilePick() {
        filePickerPeer = peerPrint
    }

    fun filePicked(uris: List<Uri>) {
        // The picker may outlive a disconnect, a new pairing or even this process.
        val peer = filePickerPeer ?: return
        filePickerPeer = null
        if (uris.isEmpty() || !trusted || peer != peerPrint) return
        Diagnostics.info("transfer", "system picker returned ${uris.size} files")
        if (uris.size > maxPicked) notice = "一次最多发送 $maxPicked 个文件，已添加前 $maxPicked 个"
        enqueue(uris.distinct().take(maxPicked), "无法读取所选文件，请检查读取权限和剩余空间")
        if (paused) reconnect() else wake.trySend(Unit)
    }

    /** Files chosen in the in-app browser are sent straight from storage. */
    fun filesChosen(paths: List<String>) {
        if (paths.isEmpty() || !trusted) return
        Diagnostics.info("transfer", "browser returned ${paths.size} files")
        val chosen = paths.distinct().take(maxPicked).map(::File)
        val previous = copyJobs.lastOrNull()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                for (file in chosen) {
                    if (file in outbound) continue
                    try {
                        val ready = withContext(Dispatchers.IO) {
                            if (files.sendableInPlace(file)) file
                            else {
                                check(file.isFile && file.canRead()) { "file is missing or unreadable" }
                                val stage = files.newStage()
                                try {
                                    files.copy(file, stage)
                                } catch (e: Exception) {
                                    stage.deleteRecursively()
                                    throw e
                                }
                            }
                        }
                        outbound.add(ready)
                        persistQueue()
                        pumpFiles()
                    } catch (e: Exception) {
                        report(e, "无法读取所选文件，请确认文件还在")
                    }
                }
            } finally {
                copyJobs.remove(coroutineContext.job)
                preparing = copyJobs.isNotEmpty()
            }
        }
        copyJobs.add(job)
        job.start()
        if (paused) reconnect() else wake.trySend(Unit)
    }

    fun exportDiagnostics(uri: Uri?) {
        if (uri == null) return
        val summary = Diagnostics.header(context) + "\n" +
            "paired=$trusted active=$active connected=$connected searching=$searching paused=$paused usb=$overUsb " +
            "address=$address networks=${networks.joinToString { it.cidr + if (it.shared) "(hotspot)" else "" }} " +
            "local=${localPrint.take(8)} peer=${peerPrint.take(8)} queued=${outbound.size} " +
            "lan=${lanPermitted(context)} camera=${granted(context, Manifest.permission.CAMERA)} " +
            "allFiles=${Storage.canBrowse(context)}"
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val interfaces = describeInterfaces(context)
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                        Diagnostics.export(it, "$summary\ninterfaces=$interfaces")
                    }
                }
                notice = "诊断日志已导出"
            } catch (e: Exception) {
                report(e, "导出日志失败，请换个位置重试")
            }
        }
    }

    private fun ensureHub() {
        if (hub != null || peers.isEmpty() || localCode.isEmpty() || !lanAllowed) return
        try {
            val created = TransferHub(files.identity.path, files.inbox.path, "0.0.0.0:7357")
            created.setPeers(peers.map { it.certificate })
            hub = created
            keepLink()
            hubJob = viewModelScope.launch {
                Diagnostics.info("app", "listening for paired devices")
                while (hub === created) {
                    while (true) {
                        val incoming = created.pollSession() ?: break
                        acceptInbound(incoming)
                    }
                    when (created.nextEvent()?.kind) {
                        "closed" -> break
                        "error" -> Diagnostics.warn("session", "listener error")
                    }
                    delay(100)
                }
                if (hub === created) hub = null
            }
        } catch (e: Exception) {
            Diagnostics.warn("session", "cannot listen for devices", e)
        }
    }

    private fun publishPeers() {
        runCatching { hub?.setPeers(peers.map { it.certificate }) }
            .onFailure { Diagnostics.warn("session", "cannot update paired devices", it) }
    }

    private fun stopHub() {
        hubJob?.cancel()
        hubJob = null
        hub?.disconnect()
        hub = null
    }

    private fun acceptInbound(incoming: TransferSession) {
        val fingerprint = incoming.peer()
        if (peers.none { it.fingerprint == fingerprint } || fingerprint in live) {
            incoming.disconnect()
            incoming.close()
            return
        }
        Diagnostics.info("session", "accepted ${fingerprint.take(8)}")
        live[fingerprint] = incoming
        if (fingerprint == peerPrint) {
            session = incoming
            active = true
        }
        pumps[fingerprint] = viewModelScope.launch {
            try {
                while (true) {
                    val event = incoming.nextEvent()
                    if (event == null) {
                        delay(100)
                        continue
                    }
                    if (event.kind == "closed") break
                    if (event.kind == "error") continue
                    if (fingerprint == peerPrint) receive(event) else sideReceive(fingerprint, event)
                }
            } finally {
                incoming.disconnect()
                incoming.close()
                live.remove(fingerprint)
                pumps.remove(fingerprint)
                online = online - fingerprint
                if (fingerprint == peerPrint) {
                    session = null
                    connected = false
                    active = false
                }
                resumeSearch()
            }
        }
    }

    private fun dropPeer(fingerprint: String) {
        searches.remove(fingerprint)?.cancel()
        pumps.remove(fingerprint)?.cancel()
        live.remove(fingerprint)?.let {
            it.disconnect()
            it.close()
        }
        online = online - fingerprint
        if (fingerprint == peerPrint) {
            session = null
            connected = false
            active = false
        }
    }

    private fun searchSides(pause: Long) {
        if ((!foreground && !keepAlive) || busy || paused || !lanAllowed) return
        for (peer in peers) {
            if (peer.fingerprint == peerPrint || !peer.dial || peer.fingerprint in live) continue
            if (searches[peer.fingerprint]?.isActive == true) continue
            searches[peer.fingerprint] = viewModelScope.launch {
                delay(pause)
                var misses = 0
                while (peer.fingerprint !in live) {
                    val current = withContext(Dispatchers.IO) { localNetworks(getApplication()) }
                    if (current.isEmpty()) {
                        delay(2_000)
                        continue
                    }
                    val handle = TransferSession.discover(
                        files.identity.path, peer.certificate, files.inbox.path,
                        listOf(peer.address).filter { it.isNotBlank() && !isLoopback(it) },
                        current.map { it.cidr },
                        current.filter { it.shared }.map { it.cidr },
                    )
                    val first = awaitEvent(handle)
                    if (first.kind == "connected" && peer.fingerprint !in live) {
                        searches.remove(peer.fingerprint)
                        startSideSession(peer, handle, first)
                        return@launch
                    }
                    handle.disconnect()
                    handle.close()
                    misses++
                    delay(if (misses < 5) 1_500 else 4_000)
                }
            }
        }
    }

    private fun startSideSession(peer: PairedMac, handle: TransferSession, first: TransferEvent) {
        live[peer.fingerprint] = handle
        pumps[peer.fingerprint] = viewModelScope.launch {
            var pending: TransferEvent? = first
            try {
                while (true) {
                    val event = pending ?: handle.nextEvent()
                    pending = null
                    if (event == null) {
                        delay(100)
                        continue
                    }
                    if (event.kind == "closed") break
                    if (event.kind == "error") continue
                    if (peer.fingerprint == peerPrint) receive(event) else sideReceive(peer.fingerprint, event)
                }
            } finally {
                handle.disconnect()
                handle.close()
                live.remove(peer.fingerprint)
                pumps.remove(peer.fingerprint)
                online = online - peer.fingerprint
                if (peer.fingerprint == peerPrint) {
                    session = null
                    connected = false
                    active = false
                }
                resumeSearch()
            }
        }
    }

    private fun sideReceive(fingerprint: String, event: TransferEvent) {
        when (event.kind) {
            "connected" -> {
                online = online + fingerprint
                peers = peers.map { if (it.fingerprint == fingerprint) it.copy(address = event.value) else it }
                persistPeers()
            }
            "text", "sent_text" -> rememberSide(fingerprint, Message(event.value, event.kind == "sent_text"))
            "received" -> {
                val name = files.receivedName(event.value)
                inbox.add(0, name)
                rememberSide(fingerprint, Message("已收到 · ${safeName(name)}", false, name))
                if (!foreground) Notices.receivedFile(getApplication(), safeName(name))
                publishPending()
            }
            "clipboard" -> applyClipboard(event.value)
        }
        if (event.kind == "text" && !foreground) {
            Notices.message(getApplication(), event.value.replace('\n', ' ').take(300))
        }
    }

    private fun rememberSide(fingerprint: String, message: Message) {
        viewModelScope.launch(historyWriter) {
            val previous = History.load(files.history, fingerprint)
            History.save(files.history, fingerprint, (listOf(message) + previous).take(History.limit))
        }
    }

    fun showPairingCode() {
        if (busy || localCode.isEmpty() || hostJob != null) return
        if (!lanAllowed) {
            permissionsNeedLan()
            return
        }
        hostJob = viewModelScope.launch {
            try {
                val networks = withContext(Dispatchers.IO) { localNetworks(getApplication()) }
                val hostAddress = networks.firstOrNull()?.host
                if (hostAddress == null) {
                    notice = "没有可用的局域网地址，请先连接 Wi-Fi 或打开热点"
                    return@launch
                }
                val created = PairingHost(files.identity.path, "0.0.0.0:0")
                host = created
                val until = SystemClock.elapsedRealtime() + 120_000
                while (SystemClock.elapsedRealtime() < until) {
                    val event = created.nextEvent()
                    when (event?.kind) {
                        null -> delay(100)
                        "listening" -> pairingInvite = created.invitation(hostAddress, 7357u)
                        "request" -> {
                            pairingInvite = null
                            pairingPeer = created.peerName().ifBlank { "附近的设备" }
                            pairingCertificate = event.value
                        }
                        "paired" -> {
                            val certificate = event.value
                            val fingerprint = peerFingerprint(certificate)
                            val name = pairingPeer ?: "设备 · ${fingerprint.take(8)}"
                            peers = peers.filterNot { it.fingerprint == fingerprint } +
                                PairedMac(certificate, fingerprint, "", name, dial = false)
                            publishPeers()
                            persistPeers()
                            pairingPeer = null
                            pairingCertificate = null
                            openMac(peers.first { it.fingerprint == fingerprint })
                            notice = "已配对 · $name"
                            return@launch
                        }
                        "error", "closed" -> {
                            notice = event.value.ifBlank { "配对已结束" }
                            return@launch
                        }
                    }
                }
                notice = "配对二维码已过期，请重新显示"
            } catch (e: Exception) {
                report(e, "无法显示配对二维码")
            } finally {
                host?.cancel()
                host = null
                hostJob = null
                pairingInvite = null
            }
        }
    }

    private var pairingCertificate: String? = null

    fun answerPairing(allow: Boolean) {
        host?.respond(allow)
        if (!allow) {
            pairingPeer = null
            pairingCertificate = null
        }
    }

    fun cancelHost() {
        host?.respond(false)
        host?.cancel()
        hostJob?.cancel()
        host = null
        hostJob = null
        pairingInvite = null
        pairingPeer = null
        pairingCertificate = null
    }

    private fun permissionsNeedLan() {
        notice = "显示配对二维码需要局域网权限"
    }

    override fun onCleared() {
        releaseLink()
        stopSearch()
        stopHub()
        cancelHost()
        live.values.forEach { it.disconnect() }
        session?.disconnect()
    }

    private fun warnBackground() {
        if (warnedBackground) return
        val power = getApplication<Application>().getSystemService(PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(getApplication<Application>().packageName)) return
        warnedBackground = true
        notice = "要在后台保持与 Mac 的连接，请在系统设置里允许 Easy-Transmit 后台运行，并把耗电管理设为不限制。"
    }

    private fun keepLink() {
        if (keepAlive) return
        keepAlive = true
        runCatching { LinkService.start(getApplication()) }
            .onFailure { Diagnostics.warn("app", "cannot keep the Mac link", it) }
    }

    private fun releaseLink() {
        if (!keepAlive) return
        keepAlive = false
        LinkService.stop(getApplication())
    }

    fun cancelFile() {
        if (outgoing == null || cancelling) return
        cancelling = true
        dropQueued(keep = 1)
        session?.cancelFile()
    }

    fun clearQueue() {
        stopCopies()
        sharedText = null
        dropQueued(keep = if (outgoing == null) 0 else 1)
    }

    private fun dropQueued(keep: Int) {
        val dropped = outbound.drop(keep)
        while (outbound.size > keep) outbound.removeAt(outbound.lastIndex)
        persistQueue()
        if (dropped.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) { dropped.forEach(files::discard) }
        }
    }

    private suspend fun restoreQueue() {
        val peer = if (trusted) peerPrint else ""
        val prints = (peers.map { it.fingerprint } + peer).filter { it.isNotEmpty() }.distinct()
        val (saved, text) = withContext(Dispatchers.IO) {
            val readable = { file: File -> runCatching { files.sendableInPlace(file) }.getOrDefault(false) }
            val saved = Queue.load(files.queue, peer, files.outgoing, readable)
            // Other paired Macs keep their own staged copies.
            val keep = prints.flatMap { Queue.load(files.queue, it, files.outgoing, readable) }
            files.pruneOutgoing(keep)
            saved to Queue.loadText(files.queue, peer)
        }
        outbound.addAll(0, saved)
        if (sharedText == null) sharedText = text
        persistQueue()
    }

    private fun persistQueue() {
        if (!trusted || peerPrint.isEmpty()) return
        Queue.save(files.queue, peerPrint, outbound.toList())
        Queue.saveText(files.queue, peerPrint, sharedText)
    }

    fun export(uri: Uri?) {
        val name = exportName ?: return
        exportName = null
        if (uri == null || exporting || name !in inbox) return
        exporting = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { files.export(name, uri) }
                notice = "已导出 · ${safeName(name)}"
            } catch (e: Exception) {
                report(e, "导出失败，请换个位置重试")
            } finally {
                exporting = false
            }
        }
    }

    private fun report(e: Exception, fallback: String) {
        if (e is CancellationException) throw e
        Diagnostics.warn("app", fallback, e)
        notice = if (e is TransferException.Failed) safeDetail(e.detail, fallback) else fallback
    }

    private fun safeDetail(detail: String, fallback: String): String =
        detail.substringBefore(": ").takeIf { text ->
            text.length in 1..100 && text.none { it in "/\\" || it.isISOControl() }
        } ?: fallback
}

@Suppress("DEPRECATION")
private fun shareUris(intent: Intent): List<Uri> {
    val extras = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
    } else {
        listOfNotNull(
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM)
        )
    }
    val clipped = intent.clipData?.let { clip ->
        (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }.orEmpty()
    return (extras.orEmpty() + clipped).distinct().filter { it.scheme == "content" }
}
