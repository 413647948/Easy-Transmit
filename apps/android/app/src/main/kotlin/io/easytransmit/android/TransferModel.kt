package io.easytransmit.android

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.easy_transmit_ffi.PairingClient
import uniffi.easy_transmit_ffi.TransferEvent
import uniffi.easy_transmit_ffi.TransferException
import uniffi.easy_transmit_ffi.TransferSession
import uniffi.easy_transmit_ffi.localCertificate
import uniffi.easy_transmit_ffi.parseInvitation
import uniffi.easy_transmit_ffi.peerFingerprint

internal data class Message(val text: String, val mine: Boolean, val file: String? = null)
internal data class Progress(val title: String, val done: ULong = 0u, val total: ULong = 0u)

// The Mac maps this loopback port through `adb reverse` over the USB cable.
internal const val usbAddress = "127.0.0.1:7357"
private const val maxRecoveries = 6
private const val shareNotice = "已收下分享，连接 Mac 后发送"

internal fun isLoopback(address: String) = address.trim().startsWith("127.0.0.1:")

// An in-memory, single-use confirmation. Never serialize or log the invitation.
internal class ScannedMac(
    val invitation: String, val certificate: String, val fingerprint: String, val address: String
)

internal class TransferModel(app: Application) : AndroidViewModel(app) {
    private val files = TransferFiles(app)
    private val preferences by lazy { app.getSharedPreferences("devices", Context.MODE_PRIVATE) }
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
    private var search: Job? = null
    private var attempt: TransferSession? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var browsed = emptyList<String>()
    var peerCode by mutableStateOf("")
        private set
    var peerPrint by mutableStateOf("")
        private set
    var trusted by mutableStateOf(false)
        private set
    var busy by mutableStateOf(true)
        private set
    var notice by mutableStateOf<String?>(null)

    var scannedMac by mutableStateOf<ScannedMac?>(null)
        private set
    private var pairingJob by mutableStateOf<Job?>(null)
    val waitingForMac get() = pairingJob != null

    private var session: TransferSession? = null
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
        viewModelScope.launch {
            try {
                val (code, fingerprint, received) = withContext(Dispatchers.IO) {
                    val code = localCertificate(files.identity.path)
                    Triple(code, peerFingerprint(code), files.openInbox())
                }
                inbox.addAll(received)
                localCode = code
                localPrint = fingerprint
                // Bind the pin to this installation's identity, not to the IP address.
                val saved = withContext(Dispatchers.IO) { preferences.getString(code, null) }
                if (saved != null) {
                    address = saved.substringAfter('\n', "")
                    validateCode(saved.substringBefore('\n'))
                    trusted = peerPrint.isNotEmpty()
                    if (trusted) {
                        messages.clear()
                        messages.addAll(withContext(Dispatchers.IO) {
                            History.load(files.history, peerPrint)
                        })
                    }
                }
                restoreQueue()
            } catch (e: Exception) {
                report(e, "初始化失败，请检查可用空间后重启应用")
            } catch (_: LinkageError) {
                notice = "无法加载传输组件，请检查安装包与设备架构"
            } finally {
                busy = false
                restored.complete(Unit)
                if (!trusted && notice == shareNotice) notice = "已收下分享，配对并连接 Mac 后发送"
                flushShare()
                resumeSearch()
            }
        }
    }

    private val canPair get() = !busy && !trusted && !active && localCode.isNotEmpty()

    fun reviewInvitation(text: String) {
        if (!canPair || scannedMac != null) return
        try {
            val info = parseInvitation(text)
            val fingerprint = peerFingerprint(info.certificate)
            if (fingerprint == localPrint) {
                notice = "不能与本机配对"
                return
            }
            notice = null
            scannedMac = ScannedMac(text, info.certificate, fingerprint, info.address)
        } catch (e: Exception) {
            report(e, "无效的配对邀请，请重新扫描 Mac 上的二维码")
        }
    }

    fun requestPairing(confirmed: ScannedMac) {
        // A permission result must still belong to the exact scan the user approved.
        if (!canPair || confirmed !== scannedMac || waitingForMac) return
        notice = null
        viewModelScope.launch {
            pairingJob = coroutineContext.job
            try {
                val result = withTimeoutOrNull(120_000) {
                    PairingClient(files.identity.path, confirmed.invitation).use { client ->
                        try {
                            var event = client.nextEvent()
                            while (event == null) {
                                delay(100)
                                event = client.nextEvent()
                            }
                            event
                        } finally {
                            client.cancel()
                        }
                    }
                }
                when {
                    result == null -> notice = "配对超时，请重新生成二维码"
                    result.kind == "error" -> notice = safeDetail(result.value, "配对失败，请重新扫码")
                    result.kind != "paired" -> notice = "配对已结束，未信任设备"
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
        pairingJob?.cancel()
        scannedMac = null
    }

    fun changeCode(code: String) {
        if (!canPair || scannedMac != null) return
        validateCode(code)
    }

    private fun validateCode(code: String) {
        peerPrint = ""
        peerCode = code.filterNot { it.isWhitespace() }.take(4097)
        notice = null
        if (peerCode.isEmpty()) return
        try {
            val fingerprint = peerFingerprint(peerCode)
            if (fingerprint == localPrint) notice = "这是本机的配对码，请粘贴 Mac 的配对码"
            else peerPrint = fingerprint
        } catch (e: Exception) {
            report(e, "请粘贴完整的 Mac 配对码")
        }
    }

    // The dialog passes the exact fingerprint that the user just confirmed.
    fun setTrust(confirmed: String?) {
        if (busy || active || scannedMac != null || localCode.isEmpty()) return
        if (confirmed == null) {
            if (trusted) {
                stopSearch()
                browsed = emptyList()
                saveTrust(null, "", "")
            }
        } else if (!trusted && peerPrint.isNotEmpty() && confirmed == peerPrint) {
            saveTrust(peerCode, confirmed, address)
        }
    }

    private fun saveTrust(code: String?, fingerprint: String, target: String, autoConnect: Boolean = false) {
        busy = true
        viewModelScope.launch {
            try {
                val compact = code?.filterNot { it.isWhitespace() }
                val record = compact?.let { "$it\n$target" }
                val key = localCode
                val previous = peerPrint
                check(withContext(Dispatchers.IO) {
                    preferences.edit().clear().putString(key, record).commit()
                })
                peerCode = compact.orEmpty()
                peerPrint = fingerprint
                address = target
                trusted = compact != null
                if (!trusted) {
                    stopCopies()
                    messages.clear()
                    draft = ""
                    outbound.clear()
                    sharedText = null
                    withContext(Dispatchers.IO) {
                        History.remove(files.history, previous)
                        Queue.remove(files.queue, previous)
                        files.pruneOutgoing(emptyList())
                    }
                } else {
                    messages.clear()
                    messages.addAll(withContext(Dispatchers.IO) {
                        History.load(files.history, fingerprint)
                    })
                    // Keep anything shared before pairing.
                    persistQueue()
                }
                notice = null
            } catch (e: Exception) {
                report(e, "无法保存设备设置，请重试")
                return@launch
            } finally {
                busy = false
            }
            paused = false
            if (autoConnect) startSession(afterPairing = true) else resumeSearch()
        }
    }

    fun connect() = startSession(afterPairing = false)

    fun connectUsb() = startSession(afterPairing = false, usb = true)

    fun setForeground(visible: Boolean) {
        foreground = visible
        lanAllowed = lanPermitted(getApplication())
        if (visible) {
            resumeSearch()
            wake.trySend(Unit)
        } else stopSearch()
    }

    fun reconnect() {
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
        searching = false
    }

    // Keep looking for the paired Mac while the app is visible, so that
    // opening it on the phone's hotspot or a shared Wi-Fi is enough.
    private fun resumeSearch(pause: Long = 0) {
        if (!foreground || !trusted || active || busy || paused || !lanAllowed || search != null) return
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
        if (!trusted || active || busy) {
            found?.first?.run { disconnect(); close() }
            return
        }
        stopSearch()
        paused = false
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
        if (found == null) notice = null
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
                        ?: TransferSession(files.identity.path, peerCode, files.inbox.path, target, false)
                    var pending = adopted?.second
                    adopted = null
                    session = handle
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
                                    receive(event)
                                }
                            }
                        }
                    } finally {
                        handle.disconnect()
                        handle.close()
                        session = null
                        connected = false
                        incoming = null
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
                            notice = if (overUsb && connectedAt == 0L) "无法通过 USB 连接，请确认数据线已连接，且 Mac 已在 USB 模式下开始监听"
                            else safeDetail(error, "传输中断，请检查网络和剩余空间")
                            // Do not loop on a fault that ended an established session.
                            if (connectedAt != 0L) paused = true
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
                adopted?.first?.run { disconnect(); close() }
                active = false
                connected = false
                closing = false
                recovering = false
                incoming = null
                resumeSearch(rest)
            }
        }
    }

    fun disconnect() {
        if (!active) return
        paused = true
        closing = true
        if (recovering) notice = null
        session?.disconnect()
    }

    private fun receive(event: TransferEvent) {
        when (event.kind) {
            "connected" -> {
                connected = true
                if (notice == shareNotice) notice = null
                viewModelScope.launch {
                    networks = withContext(Dispatchers.IO) { localNetworks(getApplication()) }
                }
                preferences.edit().putString(localCode, "$peerCode\n$address").apply()
                flushShare()
            }
            "text", "sent_text" -> append(Message(event.value, event.kind == "sent_text"))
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
            }
        }
    }

    private fun append(message: Message) {
        messages.add(0, message)
        if (messages.size > History.limit) messages.removeAt(messages.lastIndex)
        if (trusted && peerPrint.isNotEmpty()) {
            val snapshot = messages.toList()
            val peer = peerPrint
            viewModelScope.launch(Dispatchers.IO) { History.save(files.history, peer, snapshot) }
        }
    }

    fun offerShare(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val uris = shareUris(intent)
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
        enqueue(uris.take(20), "无法读取分享的文件")
        flushShare()
    }

    private fun enqueue(uris: List<Uri>, failure: String) {
        if (uris.isEmpty()) return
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
        enqueue(uris.distinct().take(20), "无法读取所选文件，请检查读取权限和剩余空间")
        if (paused) reconnect() else wake.trySend(Unit)
    }

    override fun onCleared() {
        stopSearch()
        session?.disconnect()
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
        val (saved, text) = withContext(Dispatchers.IO) {
            val saved = Queue.load(files.queue, peer, files.outgoing)
            files.pruneOutgoing(saved)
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
