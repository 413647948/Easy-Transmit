// JVM smoke test for the generated Kotlin API and the host Rust library.
import uniffi.easy_transmit_ffi.*
import java.io.File
import java.nio.file.Files

private fun TransferSession.await(kind: String) = awaitEvent(kind, ::nextEvent)

private fun awaitEvent(kind: String, nextEvent: () -> TransferEvent?): TransferEvent {
    val until = System.nanoTime() + 10_000_000_000L
    while (System.nanoTime() < until) {
        val event = nextEvent()
        if (event == null) {
            Thread.sleep(10)
            continue
        }
        if (event.kind == kind) return event
        check(event.kind != "error" && event.kind != "closed") {
            "Expected $kind, got ${event.kind}: ${event.value}"
        }
    }
    error("Timed out waiting for $kind")
}

fun main(args: Array<String>) {
    if (args.isNotEmpty()) {
        // A separate Swift process is the listener in the cross-language test.
        val (phone, inbox) = args
        localCertificate(phone)
        val invitation = readln()
        val info = parseInvitation(invitation)
        PairingClient(phone, invitation).use { pairing ->
            check(awaitEvent("paired", pairing::nextEvent).value == info.certificate)
        }
        check(readln() == "ready")
        TransferSession(phone, info.certificate, inbox, info.address, false).use { b ->
            b.await("connected")
            b.sendText("你好，Swift")
            check(b.await("text").value == "你好，Kotlin")
            b.sendFile(b.await("received").value)
            b.await("sent")
            b.await("closed")
        }
        return
    }
    val dir = Files.createTempDirectory("easy-transmit-").toFile()
    try {
        val mac = File(dir, "mac").path
        val phone = File(dir, "phone").path
        val macCode = localCertificate(mac)
        val phoneCode = localCertificate(phone)
        check(localCertificate(mac) == macCode)
        check(peerFingerprint(phoneCode) != peerFingerprint(macCode))
        check(runCatching { peerFingerprint("not a certificate") }.isFailure)
        TransferSession(mac, phoneCode, File(dir, "downloads").path, "127.0.0.1:0", true).use { a ->
            val address = a.await("listening").value
            TransferSession(phone, macCode, File(dir, "inbox").path, address, false).use { b ->
                a.await("connected")
                b.await("connected")
                b.sendText("你好，Mac")
                check(a.await("text").value == "你好，Mac")
                b.await("sent_text")
                val source = File(dir, "大文件 test.bin")
                val bytes = ByteArray(1_050_000) { it.toByte() }
                source.writeBytes(bytes)
                a.sendFile(source.path)
                check(a.await("sending").total == bytes.size.toULong())
                check(a.await("sent").value == source.path)
                val received = File(b.await("received").value)
                check(received.readBytes().contentEquals(bytes))
                b.sendFile(received.path)
                b.await("sent")
                check(File(a.await("received").value).readBytes().contentEquals(bytes))
                a.sendFile(source.path)
                a.await("rejected")
                a.disconnect()
                a.await("closed")
                b.await("closed")
            }
        }
    } finally {
        dir.deleteRecursively()
    }
    println("UniFFI Kotlin round trip passed")
}
