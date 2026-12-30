package io.easytransmit.android

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

// Local transcript only. The newest message stays at the front, matching the conversation list.
internal object History {
    const val limit = 100

    fun load(directory: File, peer: String): List<Message> {
        val file = file(directory, peer) ?: return emptyList()
        val rows = runCatching { JSONArray(file.readText()) }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until minOf(rows.length(), limit)) {
                message(rows.optJSONObject(index))?.let(::add)
            }
        }
    }

    fun save(directory: File, peer: String, messages: List<Message>) {
        val file = file(directory, peer) ?: return
        val rows = JSONArray()
        messages.take(limit).forEach { message ->
            rows.put(JSONObject().put("text", message.text).put("mine", message.mine).apply {
                message.file?.let { put("file", it) }
                message.saved?.let { put("saved", it) }
            })
        }
        try {
            check(directory.isDirectory || directory.mkdirs())
            val temporary = File(directory, "${file.name}.tmp")
            temporary.writeText(rows.toString())
            check(temporary.renameTo(file) || (file.delete() && temporary.renameTo(file)))
        } catch (_: Exception) {
            // History is best-effort. A failed write must not interrupt a transfer.
        }
    }

    fun remove(directory: File, peer: String) {
        file(directory, peer)?.delete()
    }

    private fun file(directory: File, peer: String): File? {
        if (!peer.matches(Regex("[0-9a-f]{64}"))) return null
        return File(directory, "$peer.json")
    }

    private fun message(row: JSONObject?): Message? {
        if (row == null) return null
        val text = row.optString("text")
        if (text.isEmpty() || text.length > 256 * 1024) return null
        val name = row.optString("file").takeIf { it.isNotEmpty() && safeName(it) == it }
        val saved = row.optString("saved").takeIf { it.startsWith("content://") || it.startsWith("file://") }
        return Message(text, row.optBoolean("mine"), name, saved)
    }
}
