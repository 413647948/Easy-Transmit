package io.easytransmit.android

import java.io.File
import org.json.JSONArray

// Durable outbound paths: private copies inside `outgoing`, or files the user
// picked in shared storage that `inPlace` still accepts.
internal object Queue {
    fun load(directory: File, peer: String, outgoing: File, inPlace: (File) -> Boolean = { false }): List<File> {
        val file = file(directory, peer, "json") ?: return emptyList()
        val root = outgoing.canonicalFile
        val rows = runCatching { JSONArray(file.readText()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until rows.length()) {
                val item = File(rows.optString(index)).canonicalFile
                if (item.isFile && (item.parentFile?.parentFile == root || inPlace(item))) add(item)
            }
        }
    }

    fun save(directory: File, peer: String, files: List<File>) {
        val target = file(directory, peer, "json") ?: return
        write(target, if (files.isEmpty()) null else JSONArray(files.map { it.path }).toString())
    }

    fun loadText(directory: File, peer: String): String? {
        val file = file(directory, peer, "txt") ?: return null
        val text = runCatching { file.readText() }.getOrNull().orEmpty()
        return text.takeIf { it.isNotBlank() && it.length <= 256 * 1024 }
    }

    fun saveText(directory: File, peer: String, text: String?) {
        val target = file(directory, peer, "txt") ?: return
        write(target, text?.takeIf { it.isNotEmpty() })
    }

    fun remove(directory: File, peer: String) {
        file(directory, peer, "json")?.delete()
        file(directory, peer, "txt")?.delete()
    }

    private fun write(target: File, content: String?) {
        try {
            if (content == null) {
                target.delete()
                return
            }
            val directory = target.parentFile ?: return
            check(directory.isDirectory || directory.mkdirs())
            val temporary = File(directory, "${target.name}.tmp")
            temporary.writeText(content)
            check(temporary.renameTo(target) || (target.delete() && temporary.renameTo(target)))
        } catch (_: Exception) {
            // A failed queue write must not interrupt the current transfer.
        }
    }

    private fun file(directory: File, peer: String, suffix: String): File? {
        if (!peer.matches(Regex("[0-9a-f]{64}"))) return null
        return File(directory, "$peer.$suffix")
    }
}
