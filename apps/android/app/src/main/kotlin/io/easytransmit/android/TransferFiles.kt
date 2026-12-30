package io.easytransmit.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// SAF display names are supplied by other apps. Never use a URI path as a filename.
internal fun safeName(name: String?): String {
    if (name.isNullOrBlank() || name == "." || name == ".." || name.length > 255 ||
        name.toByteArray().size > 255 || name.any {
            it in "/\\:" || it.isISOControl() || it.category == CharCategory.FORMAT ||
                it == '\u2028' || it == '\u2029'
        }
    ) return "未命名文件"
    return name
}

internal class TransferFiles(context: Context) {
    val identity = File(context.noBackupFilesDir, "identity")
    val inbox = File(context.filesDir, "inbox")
    val history = File(context.filesDir, "history")
    val outgoing = File(context.filesDir, "outgoing")
    val queue = File(context.filesDir, "queue")
    private val staging = File(context.cacheDir, "outgoing")
    private val resolver = context.contentResolver

    fun openInbox(): List<String> {
        // Cache copies are only for the current process. Durable queue files live in outgoing.
        staging.deleteRecursively()
        check(inbox.isDirectory || inbox.mkdirs())
        check(outgoing.isDirectory || outgoing.mkdirs())
        // Older builds could leave tempfile names after the process was killed.
        val partial = Regex("""\.tmp[A-Za-z0-9]{6}""")
        return inbox.listFiles().orEmpty()
            .filter { !partial.matches(it.name) && isReceived(it) }
            .sortedByDescending { it.lastModified() }
            .map { it.name }
    }

    fun clearOutgoing() {
        outgoing.deleteRecursively()
        check(outgoing.isDirectory || outgoing.mkdirs())
    }

    private fun isReceived(file: File): Boolean =
        file.parentFile == inbox && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)

    fun receivedName(path: String): String {
        val file = File(path)
        require(isReceived(file))
        return file.name
    }

    suspend fun export(name: String, uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val file = File(inbox, name)
        require(isReceived(file))
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            checkNotNull(resolver.openOutputStream(uri, "wt")).use { input.streamInto(it) }
        }
    }

    // The caller owns the directory even if cancellation races with the return from IO.
    fun newStage(): File {
        check(outgoing.isDirectory || outgoing.mkdirs())
        return Files.createTempDirectory(outgoing.toPath(), "send-").toFile()
    }

    fun staged(uri: Uri): File? {
        if (uri.scheme != ContentResolver.SCHEME_FILE) return null
        val file = File(uri.path ?: return null).canonicalFile
        val root = outgoing.canonicalFile
        return file.takeIf { it.isFile && it.path.startsWith(root.path + File.separator) }
    }

    suspend fun stage(uri: Uri, directory: File): File {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val column = OpenableColumns.DISPLAY_NAME
        val displayName = resolver.query(uri, arrayOf(column), null, null, null)?.use {
            val index = it.getColumnIndex(column)
            if (index >= 0 && it.moveToFirst()) it.getString(index) else null
        }
        val file = File(directory, safeName(displayName))
        require(file.canonicalFile.parentFile == directory.canonicalFile)
        check(file.createNewFile())
        checkNotNull(resolver.openInputStream(uri)).use { input ->
            file.outputStream().use { input.streamInto(it) }
        }
        return file
    }
}

private suspend fun InputStream.streamInto(output: OutputStream) {
    val buffer = ByteArray(128 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) return
        output.write(buffer, 0, count)
    }
}
