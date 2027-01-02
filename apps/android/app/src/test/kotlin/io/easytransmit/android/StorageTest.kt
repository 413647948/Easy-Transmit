package io.easytransmit.android

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageTest {
    @get:Rule val temp = TemporaryFolder()

    private fun file(root: File, path: String, modified: Long = 1_000_000) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText("data")
        setLastModified(modified)
    }

    @Test
    fun indexesVisibleFilesNewestFirst() = runBlocking {
        val root = temp.newFolder("0")
        file(root, "DCIM/Camera/a.JPG", 3_000_000)
        file(root, "Download/WeiXin/notes.pdf", 2_000_000)
        file(root, "Android/media/app/clip.mp4", 1_000_000)
        file(root, "Android/data/app/private.txt")
        file(root, ".hidden/secret.txt")
        file(root, ".nomedia")
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())

        val roots = listOf(root)
        val index = Storage.index(roots)
        assertEquals(listOf("a.JPG", "notes.pdf", "clip.mp4"), index.map { it.name })
        assertEquals(listOf("a.JPG", "clip.mp4"), index.on(Shelf.Media, roots).map { it.name })
        assertEquals(listOf("notes.pdf"), index.on(Shelf.Documents, roots).map { it.name })
        assertEquals(listOf("notes.pdf"), index.on(Shelf.Downloads, roots).map { it.name })
        assertEquals(listOf("media"), Storage.list(File(root, "Android"), roots).map { it.name })
    }

    @Test
    fun searchLooksBeyondTheRecentShelf() {
        val roots = listOf(File("/s"))
        val index = (0..250).map { Entry("/s/docs/Report $it.pdf", "Report $it.pdf", 1, 1000L - it) } +
            Entry("/s/other/report old.txt", "report old.txt", 1, 1)
        assertEquals(200, browse(Shelf.Recent, "", index, emptyList(), null, roots).size)
        assertEquals(listOf("report old.txt"), browse(Shelf.Recent, "OLD report", index, emptyList(), null, roots).map { it.name })
        assertTrue(browse(Shelf.Folders, "old", index, emptyList(), "/s/docs", roots).isEmpty())
        assertEquals(1, browse(Shelf.Folders, "old", index, emptyList(), "/s", roots).size)
    }

    @Test
    fun diagnosticsHideSecretsAndPaths() {
        assertEquals("bad [redacted]", Diagnostics.redact("bad ET1|10.0.0.2|1|7357|abc|def"))
        assertEquals("cert [redacted]", Diagnostics.redact("cert " + "A".repeat(200)))
        val hidden = Diagnostics.hidePaths("/storage/emulated/0/私人 日记.txt: open failed: EACCES (Permission denied)")
        assertFalse(hidden, "日记" in hidden)
        assertTrue(hidden, "EACCES (Permission denied)" in hidden)
        assertEquals("no access to content://…", Diagnostics.hidePaths("no access to content://media/external/1"))
        assertEquals("connect 192.168.43.20:7357 failed", Diagnostics.redact("connect 192.168.43.20:7357 failed"))
    }
}
