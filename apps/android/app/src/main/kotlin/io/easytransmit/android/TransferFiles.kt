package io.easytransmit.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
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

internal class TransferFiles(private val context: Context) {
    val identity = File(context.noBackupFilesDir, "identity")
    val inbox = File(context.filesDir, "inbox")
    val history = File(context.filesDir, "history")
    // Queued copies must survive restarts, so they live outside the cache.
    val outgoing = File(context.noBackupFilesDir, "outgoing")
    val queue = File(context.noBackupFilesDir, "queue")
    private val legacyStaging = File(context.cacheDir, "outgoing")
    private val resolver = context.contentResolver

    fun openInbox(): List<String> {
        legacyStaging.deleteRecursively()
        check(inbox.isDirectory || inbox.mkdirs())
        // Older builds could leave tempfile names after the process was killed.
        val partial = Regex("""\.tmp[A-Za-z0-9]{6}""")
        return inbox.listFiles().orEmpty()
            .filter { !partial.matches(it.name) && isReceived(it) }
            .sortedByDescending { it.lastModified() }
            .map { it.name }
    }

    // Remove copies left behind by a crash or an interrupted copy.
    fun pruneOutgoing(keep: List<File>) {
        val kept = keep.mapNotNull { it.parentFile?.name }.toSet()
        outgoing.listFiles().orEmpty().filter { it.name !in kept }.forEach { it.deleteRecursively() }
    }

    /** Only private copies are deleted. Files sent in place belong to the user. */
    fun discard(file: File) {
        val stage = file.parentFile ?: return
        if (stage.parentFile?.canonicalFile == outgoing.canonicalFile) stage.deleteRecursively()
    }

    /** Whether a file in shared storage can be sent without copying it. */
    fun sendableInPlace(file: File): Boolean {
        val roots = Storage.roots(context).map { it.canonicalPath + "/" }
        return Storage.canBrowse(context) && file.isFile && file.canRead() &&
            safeName(file.name) == file.name && roots.any { file.canonicalPath.startsWith(it) }
    }

    fun copy(file: File, directory: File): File {
        val target = File(directory, safeName(file.name))
        check(target.canonicalFile.parentFile == directory.canonicalFile)
        return file.copyTo(target)
    }

    fun pending(name: String): File = File(inbox, name).also { require(isReceived(it)) }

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
        check(outgoing.isDirectory || outgoing.mkdirs() || outgoing.isDirectory)
        return Files.createTempDirectory(outgoing.toPath(), "send-").toFile()
    }

    suspend fun stage(uri: Uri, directory: File): File {
        val source = if (uri.scheme == "file") uri.path?.let(::File) else null
        require(uri.scheme == ContentResolver.SCHEME_CONTENT || source?.isFile == true)
        val column = OpenableColumns.DISPLAY_NAME
        val displayName = if (source != null) source.name else resolver.query(uri, arrayOf(column), null, null, null)?.use {
            val index = it.getColumnIndex(column)
            if (index >= 0 && it.moveToFirst()) it.getString(index) else null
        }
        var name = safeName(displayName)
        if ('.' !in name) {
            // Some galleries omit the extension; the Mac and the gallery rely on it.
            runCatching { resolver.getType(uri)?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) } }
                .getOrNull()?.let { name = safeName("$name.$it") }
        }
        val file = File(directory, name)
        require(file.canonicalFile.parentFile == directory.canonicalFile)
        check(file.createNewFile())
        val input = source?.inputStream() ?: checkNotNull(resolver.openInputStream(uri))
        input.use { stream ->
            file.outputStream().use { stream.streamInto(it) }
        }
        return file
    }
}

internal suspend fun InputStream.streamInto(output: OutputStream) {
    val buffer = ByteArray(128 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) return
        output.write(buffer, 0, count)
    }
}
