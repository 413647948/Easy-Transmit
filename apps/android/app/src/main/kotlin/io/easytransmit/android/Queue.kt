package io.easytransmit.android

import java.io.File
import org.json.JSONArray

// Durable outbound copies. Paths must stay inside the private outgoing directory.
internal object Queue {
    fun load(directory: File, peer: String, outgoing: File): List<File> {
        val file = file(directory, peer) ?: return emptyList()
        val root = outgoing.canonicalFile
        val rows = runCatching { JSONArray(file.readText()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until rows.length()) {
                val path = rows.optString(index)
                val item = File(path).canonicalFile
                if (item.isFile && item.path.startsWith(root.path + File.separator)) add(item)
            }
        }
    }

    fun save(directory: File, peer: String, files: List<File>) {
        val target = file(directory, peer) ?: return
        try {
            if (files.isEmpty()) {
                target.delete()
                return
            }
            check(directory.isDirectory || directory.mkdirs())
            val rows = JSONArray()
            files.forEach { rows.put(it.path) }
            val temporary = File(directory, "${target.name}.tmp")
            temporary.writeText(rows.toString())
            check(temporary.renameTo(target) || (target.delete() && temporary.renameTo(target)))
        } catch (_: Exception) {
            // A failed queue write must not interrupt the current transfer.
        }
    }

    fun remove(directory: File, peer: String) {
        file(directory, peer)?.delete()
    }

    private fun file(directory: File, peer: String): File? {
        if (!peer.matches(Regex("[0-9a-f]{64}"))) return null
        return File(directory, "$peer.json")
    }
}

internal fun sharedTextFile(directory: File, peer: String): File? {
    if (!peer.matches(Regex("[0-9a-f]{64}"))) return null
    return File(directory, "$peer.txt")
}

internal fun loadSharedText(directory: File, peer: String): String? {
    val file = sharedTextFile(directory, peer) ?: return null
    val text = runCatching { file.readText() }.getOrNull()?.trim().orEmpty()
    return text.takeIf { it.isNotEmpty() && it.length <= 256 * 1024 }
}

internal fun saveSharedText(directory: File, peer: String, text: String?) {
    val file = sharedTextFile(directory, peer) ?: return
    try {
        if (text.isNullOrEmpty()) file.delete()
        else {
            check(directory.isDirectory || directory.mkdirs())
            file.writeText(text)
        }
    } catch (_: Exception) {
    }
}
