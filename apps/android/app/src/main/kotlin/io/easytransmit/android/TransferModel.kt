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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
    private var filePickerSession: TransferSession? = null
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
    private var copyJob: Job? = null
    private var fileResult: CompletableDeferred<String>? = null
    private val outbound = ArrayDeque<Uri>()
    private var sharedText: String? = null
    private var abandonSend = false
    private var sendingCopy: File? = null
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
                        restoreQueue()
                    }
                }
            } catch (e: Exception) {
                report(e, "初始化失败，请检查可用空间后重启应用")
            } catch (_: LinkageError) {
                notice = "无法加载传输组件，请检查安装包与设备架构"
            } finally {
                busy = false
                flushShare()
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
            if (trusted) saveTrust(null, "", "")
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
                    withContext(Dispatchers.IO) {
                        History.remove(files.history, previous)
                        Queue.remove(files.queue, previous)
                        saveSharedText(files.queue, previous, null)
                        files.clearOutgoing()
                    }
                    messages.clear()
                    draft = ""
                    outbound.clear()
                    sharedText = null
                } else {
                    messages.clear()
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
            if (autoConnect) startSession(afterPairing = true)
        }
    }

    fun connect() = startSession(afterPairing = false)

    private fun startSession(afterPairing: Boolean) {
        if (!trusted || active || busy) return
        address = address.trim().let { if (':' in it || it.isEmpty()) it else "$it:7357" }
        active = true
        closing = false
        recovering = false
        notice = null
        viewModelScope.launch {
            // Mac switches from the one-shot pairing endpoint to its transfer listener.
            val retryUntil = if (afterPairing) SystemClock.elapsedRealtime() + 8_000 else 0L
            var recoveries = 0
            var resume = false
            try {
                while (!closing) {
                    val handle = TransferSession(files.identity.path, peerCode, files.inbox.path, address, false)
                    session = handle
                    var retry = false
                    var established = false
                    try {
                        while (true) {
                            val event = handle.nextEvent()
                            if (event == null) delay(100)
                            else if (event.kind == "closed") {
                                established = established || connected
                                break
                            } else if (event.kind == "connected") {
                                recoveries = 0
                                receive(event)
                            } else if (event.kind == "error" && !connected && !closing &&
                                (resume || SystemClock.elapsedRealtime() < retryUntil)
                            ) {
                                retry = true
                                break
                            } else receive(event)
                        }
                    } finally {
                        handle.disconnect()
                        handle.close()
                        session = null
                        connected = false
                        fileResult?.complete("interrupted")
                    }
                    copyJob?.join()
                    if (closing) break
                    if (established) resume = true
                    if (retry || resume) {
                        if (resume && recoveries >= 5) {
                            notice = "连接中断，请重新连接。未完成的文件会在下次连接后续传"
                            break
                        }
                        if (resume) {
                            recoveries += 1
                            recovering = true
                            notice = "连接中断，正在重新连接"
                            delay(1_000)
                        } else delay(500)
                        continue
                    }
                    break
                }
            } catch (e: Exception) {
                report(e, "无法连接或传输中断，请检查地址后重试")
            } finally {
                filePickerSession = null
                copyJob?.cancel()
                active = false
                connected = false
                closing = false
                recovering = false
                incoming = null
            }
        }
    }

    fun disconnect() {
        if (!active) return
        closing = true
        copyJob?.cancel()
        session?.disconnect()
    }

    private fun receive(event: TransferEvent) {
        when (event.kind) {
            "connected" -> {
                connected = true
                recovering = false
                preferences.edit().putString(localCode, "$peerCode\n$address").apply()
                flushShare()
            }
            "text", "sent_text" -> append(Message(event.value, event.kind == "sent_text"))
            "sending" -> outgoing = Progress(
                "正在发送 · ${safeName(File(event.value).name)}", event.transferred, event.total
            )
            "receiving" -> incoming = Progress("正在接收", event.transferred, event.total)
            "sent", "rejected", "cancelled" -> fileResult?.complete(event.kind)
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
            "error" -> notice = safeDetail(event.value, "传输中断，请检查网络和剩余空间")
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
            if (trusted) saveSharedText(files.queue, peerPrint, sharedText)
        }
        if (!connected) {
            notice = if (trusted) "已收下分享，连接 Mac 后发送" else "已收下分享，配对并连接 Mac 后发送"
        }
        // Copy now. A share grant may expire before the user finishes pairing or connecting.
        viewModelScope.launch {
            try {
                val copies = withContext(Dispatchers.IO) {
                    uris.take(20).map { uri ->
                        val directory = files.newStage()
                        files.stage(uri, directory)
                    }
                }
                copies.forEach { outbound.addLast(Uri.fromFile(it)) }
                persistQueue()
            } catch (e: Exception) {
                report(e, "无法读取分享的文件")
            }
            flushShare()
        }
    }

    private fun flushShare() {
        if (!connected || closing || busy) return
        sharedText?.let { text ->
            val handle = session ?: return@let
            try {
                handle.sendText(text)
                sharedText = null
                if (trusted) saveSharedText(files.queue, peerPrint, null)
            } catch (e: Exception) {
                report(e, "分享文字发送失败")
            }
        }
        pumpFiles()
    }

    private fun pumpFiles() {
        if (!connected || closing || outgoing != null || copyJob?.isActive == true) return
        val uri = outbound.removeFirstOrNull() ?: return
        sendingCopy = files.staged(uri)
        persistQueue()
        sendUri(uri)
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
        filePickerSession = session
    }

    fun filePicked(uri: Uri?) {
        // The picker may outlive a disconnect. Copy immediately so the grant can expire.
        filePickerSession = null
        if (uri == null || !trusted || closing) return
        viewModelScope.launch {
            try {
                val copy = withContext(Dispatchers.IO) {
                    files.stage(uri, files.newStage())
                }
                outbound.addLast(Uri.fromFile(copy))
                persistQueue()
                if (!connected) notice = "已加入待发送，连接后发送"
                pumpFiles()
            } catch (e: Exception) {
                report(e, "无法读取所选文件")
            }
        }
    }

    private fun sendUri(uri: Uri) {
        val handle = session ?: return
        outgoing = Progress("正在准备文件")
        copyJob = viewModelScope.launch {
            var stage: File? = null
            var file: File? = null
            var started = false
            var finished = false
            var cancelled = false
            try {
                file = files.staged(uri) ?: withContext(Dispatchers.IO) {
                    val directory = files.newStage()
                    stage = directory
                    files.stage(uri, directory)
                }
                if (stage == null) stage = file.parentFile
                val result = CompletableDeferred<String>()
                fileResult = result
                handle.sendFile(file.path)
                started = true
                sendingCopy = file
                persistQueue()
                outgoing = Progress("等待接收 · ${file.name}")
                when (result.await()) {
                    "sent" -> {
                        finished = true
                        append(Message("已发送 · ${file.name}", true))
                    }
                    "rejected" -> {
                        finished = true
                        notice = "Mac 已有同名文件，未覆盖"
                    }
                    "cancelled" -> {
                        finished = true
                        cancelled = true
                        notice = "已取消发送"
                    }
                }
            } catch (e: Exception) {
                report(e, "文件发送失败，请检查读取权限和剩余空间")
            } finally {
                fileResult = null
                val keep = started && !finished && !abandonSend
                if (!keep) {
                    withContext(NonCancellable + Dispatchers.IO) { stage?.deleteRecursively() }
                } else if (file != null) {
                    outbound.addFirst(Uri.fromFile(file))
                }
                sendingCopy = null
                persistQueue()
                outgoing = null
                abandonSend = false
                if (cancelled) {
                    outbound.clear()
                    persistQueue()
                } else pumpFiles()
            }
        }
    }

    fun cancelFile() {
        abandonSend = true
        outbound.clear()
        persistQueue()
        if (fileResult == null) copyJob?.cancel() else session?.cancelFile()
    }

    private fun restoreQueue() {
        val known = outbound.mapNotNull { files.staged(it)?.path }.toSet()
        Queue.load(files.queue, peerPrint, files.outgoing)
            .filter { it.path !in known }
            .forEach { outbound.addLast(Uri.fromFile(it)) }
        sharedText = loadSharedText(files.queue, peerPrint) ?: sharedText
    }

    private fun persistQueue() {
        if (!trusted || peerPrint.isEmpty()) return
        val filesToKeep = listOfNotNull(sendingCopy) + outbound.mapNotNull { files.staged(it) }
        Queue.save(files.queue, peerPrint, filesToKeep.distinctBy { it.path })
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
