package io.easytransmit.android

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import uniffi.easy_transmit_ffi.TransferException
import uniffi.easy_transmit_ffi.takeDiagnostics

/**
 * Recent diagnostic lines, mirrored to logcat under the tag `EasyTransmit`.
 * Never pass chat text, file contents or names, keys, or invitations.
 */
internal object Diagnostics {
    const val tag = "EasyTransmit"
    private const val limit = 512 * 1024
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "diagnostics").apply { isDaemon = true } }
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val secrets = Regex("""ET1\|\S+|[A-Za-z0-9+/=_-]{80,}""")
    @Volatile private var directory: File? = null
    @Volatile private var native = true

    fun start(context: Context) {
        if (directory != null) return
        directory = File(context.noBackupFilesDir, "logs")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                append(line(System.currentTimeMillis(), "E", "crash", "${thread.name}: ${describe(error)} " +
                    error.stackTrace.take(12).joinToString(" < ")))
            }
            previous?.uncaughtException(thread, error)
        }
        info("app", "started ${header(context)}")
    }

    fun info(area: String, message: String) = write(System.currentTimeMillis(), "I", area, message)

    fun warn(area: String, message: String, error: Throwable? = null) =
        write(System.currentTimeMillis(), "W", area, if (error == null) message else "$message: ${describe(error)}")

    /** Collect what the transport recorded. */
    fun drain() {
        if (!native) return
        try {
            for (entry in takeDiagnostics()) {
                write(entry.timeMs.toLong(), if (entry.warning) "W" else "I", entry.area, entry.message)
            }
        } catch (e: LinkageError) {
            native = false
            warn("app", "transport diagnostics unavailable", e)
        } catch (_: RuntimeException) {
            // Diagnostics must never break the app.
        }
    }

    fun redact(text: String): String = secrets.replace(text.replace('\n', ' '), "[redacted]")

    /** Describe a file by its type only. */
    fun kind(name: String): String {
        val ext = name.substringAfterLast('.', "")
        return if (ext.length in 1..8 && ext.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' })
            ".${ext.lowercase()} file" else "file"
    }

    fun describe(error: Throwable): String {
        val parts = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(4).map {
            val detail = if (it is TransferException.Failed) it.detail else it.message
            "${it.javaClass.name}: ${hidePaths(detail.orEmpty())}"
        }
        return parts.joinToString(" <- ")
    }

    // File exceptions quote full paths; keep the reason that follows them.
    fun hidePaths(text: String): String = text
        .replace(Regex("""content://\S+"""), "content://…")
        .replace(Regex("""(?<![\w.])/(storage|sdcard|data|mnt)/[^:()]*?(?=:| \(|$)""")) { "/${it.groupValues[1]}/…(${kind(it.value)})" }

    private fun line(time: Long, level: String, area: String, message: String) =
        "${synchronized(format) { format.format(Date(time)) }} $level [$area] ${redact(message)}"

    private fun write(time: Long, level: String, area: String, message: String) {
        val text = "[$area] ${redact(message)}"
        if (level == "I") Log.i(tag, text) else Log.w(tag, text)
        if (directory != null) writer.execute { runCatching { append(line(time, level, area, message)) } }
    }

    @Synchronized
    private fun append(line: String) {
        val dir = directory ?: return
        dir.mkdirs()
        val current = File(dir, "current.log")
        if (current.length() > limit) {
            val previous = File(dir, "previous.log")
            previous.delete()
            current.renameTo(previous)
        }
        current.appendText(line + "\n")
    }

    fun header(context: Context): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull() ?: "?"
        return "Easy-Transmit $version · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} " +
            "(API ${Build.VERSION.SDK_INT}) · ${Build.DISPLAY}"
    }

    /** Blocks on disk I/O. */
    fun export(output: OutputStream, summary: String) {
        drain()
        writer.submit {}.get()
        val body = synchronized(this) {
            listOf("previous.log", "current.log").mapNotNull { name ->
                directory?.let { File(it, name) }?.takeIf { it.isFile }?.readText()
            }.joinToString("")
        }
        output.write("$summary\n\n$body".toByteArray())
    }
}
