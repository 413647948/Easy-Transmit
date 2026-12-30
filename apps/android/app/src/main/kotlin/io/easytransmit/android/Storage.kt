package io.easytransmit.android

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class FileKind { Image, Video, Audio, Document, Archive, Other }

private val images = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "avif")
private val videos = setOf("mp4", "mov", "m4v", "3gp", "mkv", "webm", "avi")
private val audio = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "amr")
private val documents = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv",
    "rtf", "epub", "odt", "ods", "odp", "wps", "et", "dps", "key", "pages", "numbers")
private val archives = setOf("zip", "rar", "7z", "tar", "gz", "apk", "dmg")

internal fun kindOf(name: String): FileKind = when (name.substringAfterLast('.', "").lowercase()) {
    in images -> FileKind.Image
    in videos -> FileKind.Video
    in audio -> FileKind.Audio
    in documents -> FileKind.Document
    in archives -> FileKind.Archive
    else -> FileKind.Other
}

/** Metadata only. Listing never opens a file. */
internal data class Entry(
    val path: String, val name: String, val size: Long, val modified: Long, val folder: Boolean = false
) {
    val kind get() = kindOf(name)
}

internal enum class Shelf(val title: String) {
    Recent("最近"), Media("照片视频"), Documents("文档"), Downloads("下载"), Folders("全部文件夹")
}

internal fun List<Entry>.on(shelf: Shelf, roots: List<File>): List<Entry> = when (shelf) {
    Shelf.Recent -> take(200)
    Shelf.Media -> filter { it.kind == FileKind.Image || it.kind == FileKind.Video }
    Shelf.Documents -> filter { it.kind == FileKind.Document }
    Shelf.Downloads -> {
        val prefixes = roots.flatMap { listOf("${it.path}/download/", "${it.path}/downloads/") }
        filter { entry -> prefixes.any { entry.path.startsWith(it, ignoreCase = true) } }
    }
    Shelf.Folders -> this
}

internal fun List<Entry>.matching(query: String): List<Entry> {
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return this
    return filter { entry -> entry.name.lowercase().let { name -> words.all { it in name } } }
}

internal object Storage {
    private const val maxIndexed = 50_000
    private const val folderName = "Easy-Transmit"

    fun canBrowse(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) runCatching { Environment.isExternalStorageManager() }
            .onFailure { Diagnostics.warn("permission", "cannot read all-files access", it) }.getOrDefault(false)
        else granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)

    fun canSave(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 29 || granted(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    /** Runtime permissions that stand in for all-files access before Android 11. */
    val legacyPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT < 29)
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    @Suppress("DEPRECATION")
    fun roots(context: Context): List<File> {
        val primary = Environment.getExternalStorageDirectory()
        val others = if (Build.VERSION.SDK_INT >= 30) runCatching {
            context.getSystemService(StorageManager::class.java).storageVolumes.mapNotNull { it.directory }
        }.getOrDefault(emptyList()) else emptyList()
        return (listOf(primary) + others).distinctBy { it.path }
    }

    // Android/data and Android/obb stay closed even with all-files access.
    private fun visible(dir: File, roots: List<File>): List<File> {
        val apps = dir.name == "Android" && roots.any { it == dir.parentFile }
        return dir.listFiles().orEmpty().filter {
            !it.name.startsWith(".") && !(apps && (it.name == "data" || it.name == "obb")) &&
                !Files.isSymbolicLink(it.toPath())
        }
    }

    private fun entry(file: File): Entry {
        val folder = file.isDirectory
        return Entry(file.path, file.name, if (folder) 0 else file.length(), file.lastModified(), folder)
    }

    fun list(dir: File, roots: List<File>): List<Entry> =
        visible(dir, roots).map(::entry)
            .sortedWith(compareByDescending<Entry> { it.folder }.thenBy { it.name.lowercase() })

    /** Every visible file, newest first. Large stores report partial results along the way. */
    suspend fun index(roots: List<File>, partial: (List<Entry>) -> Unit = {}): List<Entry> {
        val found = ArrayList<Entry>()
        val pending = ArrayDeque(roots)
        var reported = System.nanoTime()
        while (pending.isNotEmpty() && found.size < maxIndexed) {
            currentCoroutineContext().ensureActive()
            for (file in visible(pending.removeFirst(), roots)) {
                if (file.isDirectory) pending.addLast(file)
                else {
                    val size = file.length()
                    if (size > 0) found.add(Entry(file.path, file.name, size, file.lastModified()))
                }
            }
            if (found.isNotEmpty() && System.nanoTime() - reported > 700_000_000L) {
                partial(found.sortedByDescending { it.modified })
                reported = System.nanoTime()
            }
        }
        found.sortByDescending { it.modified }
        return found
    }

    /** Copy a received file to the gallery or to Download/Easy-Transmit. */
    suspend fun publish(context: Context, file: File): Saved {
        val name = safeName(file.name)
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        val kind = kindOf(name)
        if (mime != null && (kind == FileKind.Image || kind == FileKind.Video)) {
            try {
                return save(context, file, name, mime, kind)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.warn("storage", "gallery refused ${Diagnostics.kind(name)}, using downloads", e)
            }
        }
        return save(context, file, name, mime ?: "application/octet-stream", FileKind.Other)
    }

    private suspend fun save(context: Context, file: File, name: String, mime: String, kind: FileKind): Saved {
        val base = when (kind) {
            FileKind.Image -> Environment.DIRECTORY_PICTURES
            FileKind.Video -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val gallery = kind == FileKind.Image || kind == FileKind.Video
        val place = if (gallery) "相册" else "下载/$folderName"
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(base), folderName)
            check(dir.isDirectory || dir.mkdirs()) { "cannot create $base folder" }
            val target = reserve(dir, name)
            try {
                file.inputStream().use { input -> target.outputStream().use { input.streamInto(it) } }
            } catch (e: Exception) {
                target.delete()
                throw e
            }
            MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mime), null)
            return Saved(target.name, place, Uri.fromFile(target).toString(), mime)
        }
        val collection = when (kind) {
            FileKind.Image -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            FileKind.Video -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$base/$folderName")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, values)) { "MediaStore insert returned null" }
        try {
            checkNotNull(resolver.openOutputStream(uri, "w")).use { output ->
                file.inputStream().use { it.streamInto(output) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        val stored = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: name
        return Saved(stored, place, uri.toString(), mime)
    }

    /** Delete a file this app saved. Returns false when it could not be removed. */
    fun remove(context: Context, saved: String): Boolean = try {
        val uri = Uri.parse(saved)
        if (uri.scheme == "file") {
            val file = File(uri.path.orEmpty())
            file.parentFile?.name == folderName && (!file.exists() || file.delete()).also {
                if (it) MediaScannerConnection.scanFile(context, arrayOf(file.path), null, null)
            }
        } else {
            context.contentResolver.delete(uri, null, null)
            true
        }
    } catch (e: Exception) {
        Diagnostics.warn("storage", "cannot delete saved file", e)
        false
    }

    private fun reserve(dir: File, name: String): File {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        for (n in 0 until 10_000) {
            val candidate = File(dir, if (n == 0) name else "${name.take(dot)} ($n)${name.substring(dot)}")
            if (candidate.createNewFile()) return candidate
        }
        error("too many files with the same name")
    }
}

internal data class Saved(val name: String, val place: String, val uri: String, val mime: String)

internal fun granted(context: Context, permission: String) =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
