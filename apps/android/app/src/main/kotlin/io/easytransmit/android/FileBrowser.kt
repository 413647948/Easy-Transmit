package io.easytransmit.android

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the list shows. A search in 最近 or 全部文件夹 looks through every file there. */
internal fun browse(
    shelf: Shelf, query: String, index: List<Entry>, listing: List<Entry>, folder: String?, roots: List<File>
): List<Entry> {
    if (query.isBlank()) return if (shelf == Shelf.Folders) listing else index.on(shelf, roots)
    return when (shelf) {
        Shelf.Recent -> index.matching(query)
        Shelf.Folders -> (if (folder == null) index else index.filter { it.path.startsWith("$folder/") }).matching(query)
        else -> index.on(shelf, roots).matching(query)
    }
}

private val selectionSaver = listSaver<Map<String, Long>, Any>(
    save = { map -> map.flatMap { listOf(it.key, it.value) } },
    restore = { list -> list.chunked(2).associate { it[0] as String to it[1] as Long } }
)

@Composable
internal fun ColumnScope.FileBrowser(close: () -> Unit, send: (List<String>) -> Unit, system: () -> Unit) {
    val context = LocalContext.current
    val roots = remember { Storage.roots(context) }
    val top = roots.singleOrNull()?.path
    var shelf by rememberSaveable { mutableStateOf(Shelf.Recent) }
    var query by rememberSaveable { mutableStateOf("") }
    var folder by rememberSaveable { mutableStateOf(top) }
    var chosen by rememberSaveable(stateSaver = selectionSaver) { mutableStateOf(emptyMap<String, Long>()) }
    var index by remember { mutableStateOf<List<Entry>?>(null) }
    var indexing by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val started = System.currentTimeMillis()
        index = withContext(Dispatchers.IO) {
            try {
                Storage.index(roots) { index = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.warn("storage", "index failed", e)
                emptyList()
            }
        }
        indexing = false
        Diagnostics.info("storage", "browser indexed ${index?.size} files in ${System.currentTimeMillis() - started} ms")
    }
    val listing by produceState<Pair<String?, List<Entry>>?>(null, folder) {
        val dir = folder
        value = dir to withContext(Dispatchers.IO) {
            if (dir == null) roots.mapIndexed { i, root ->
                Entry(root.path, if (i == 0) "内部存储" else "存储卡 ${root.name}", 0, 0, folder = true)
            } else runCatching { Storage.list(File(dir), roots) }
                .onFailure { Diagnostics.warn("storage", "cannot list folder", it) }.getOrDefault(emptyList())
        }
    }
    val inFolder = shelf == Shelf.Folders && query.isBlank()
    val shown = remember(shelf, query, index, listing, folder) {
        browse(shelf, query, index.orEmpty(), listing?.takeIf { it.first == folder }?.second.orEmpty(), folder, roots)
    }
    val loading = if (inFolder) listing.let { it == null || it.first != folder } else indexing

    fun up() {
        val dir = folder ?: return
        folder = if (roots.any { it.path == dir }) top else File(dir).parent
    }
    val back = {
        when {
            query.isNotEmpty() -> query = ""
            shelf == Shelf.Folders && folder != top -> up()
            else -> close()
        }
    }
    BackHandler(onBack = back)

    PageHeader("选择文件", back) {
        TextButton(onClick = system) { Text("系统选择器") }
    }
    Field(query, { query = it.take(80) }, "搜索文件名", Modifier.fillMaxWidth(),
        trailing = if (query.isEmpty()) null else {
            {
                IconButton(onClick = { query = "" }, modifier = Modifier.size(36.dp)) {
                    Glyph(R.drawable.ic_close, "清除搜索", 16.dp)
                }
            }
        })
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (item in Shelf.entries) {
            val on = item == shelf
            val colors = MaterialTheme.colorScheme
            Text(item.title, Modifier.clip(RoundedCornerShape(16.dp))
                .background(if (on) colors.primary else colors.surfaceContainerHigh)
                .clickable(role = Role.Tab) { shelf = item }
                .semantics { selected = on }
                .padding(horizontal = 12.dp, vertical = 7.dp),
                color = if (on) colors.onPrimary else colors.onSurface,
                style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
    if (shelf == Shelf.Folders && folder != null) {
        val dir = folder!!
        val root = roots.firstOrNull { dir == it.path || dir.startsWith(it.path + "/") }
        val base = if (root == roots.first()) "内部存储" else "存储卡"
        val trail = (base + dir.removePrefix(root?.path.orEmpty())).replace("/", " › ")
        Text(trail, Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 6.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())

    val dates = remember { DateLabels() }
    val scroll = remember(shelf, folder, query) { LazyListState() }
    Box(Modifier.weight(1f).fillMaxWidth()) {
        if (shown.isEmpty() && !loading) {
            Hint(if (query.isNotBlank()) "没有找到匹配的文件" else "这里没有文件",
                Modifier.align(Alignment.Center).padding(24.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), state = scroll) {
            items(shown, key = { it.path }) { entry ->
                val detail = if (entry.folder) "" else buildList {
                    add(size(context, entry.size))
                    add(dates.label(entry.modified))
                    if (!inFolder) add(parentLabel(entry.path, roots))
                }.joinToString(" · ")
                EntryRow(entry, detail, entry.path in chosen) {
                    chosen = when {
                        entry.folder -> { folder = entry.path; chosen }
                        entry.path in chosen -> chosen - entry.path
                        chosen.size >= maxPicked -> chosen
                        else -> chosen + (entry.path to entry.size)
                    }
                }
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (chosen.isEmpty()) "可多选文件" else "已选 ${chosen.size} 个",
                style = MaterialTheme.typography.titleSmall)
            if (chosen.isNotEmpty()) Text(
                if (chosen.size >= maxPicked) "一次最多 $maxPicked 个" else size(context, chosen.values.sum()),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (chosen.isNotEmpty()) TextButton(onClick = { chosen = emptyMap() }) { Text("清空") }
        Button(onClick = { send(chosen.keys.toList()) }, enabled = chosen.isNotEmpty()) { Text("发送") }
    }
}

private fun size(context: Context, bytes: Long) = Formatter.formatShortFileSize(context, bytes)

private fun parentLabel(path: String, roots: List<File>): String {
    val parent = File(path).parentFile ?: return ""
    return if (parent in roots) "内部存储" else parent.name
}

private class DateLabels {
    private val year = Calendar.getInstance().get(Calendar.YEAR)
    private val calendar = Calendar.getInstance()
    private val recent = SimpleDateFormat("M月d日 HH:mm", Locale.CHINA)
    private val older = SimpleDateFormat("yyyy年M月d日", Locale.CHINA)
    fun label(time: Long): String {
        calendar.timeInMillis = time
        return (if (calendar.get(Calendar.YEAR) == year) recent else older).format(Date(time))
    }
}

@Composable
private fun EntryRow(entry: Entry, detail: String, on: Boolean, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val action = if (entry.folder) Modifier.clickable(role = Role.Button, onClick = click)
    else Modifier.toggleable(on, role = Role.Checkbox) { click() }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(if (on) colors.secondaryContainer else Color.Transparent)
        .then(action).padding(horizontal = 8.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        KindBadge(entry)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(entry.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!entry.folder) {
            Surface(Modifier.size(22.dp), shape = CircleShape, color = if (on) colors.primary else Color.Transparent,
                border = if (on) null else BorderStroke(1.5.dp, colors.outline)) {
                if (on) Box(contentAlignment = Alignment.Center) { Glyph(R.drawable.ic_check, null, 15.dp, colors.onPrimary) }
            }
        }
    }
}

// Type badges instead of thumbnails, so that browsing opens no file.
@Composable
private fun KindBadge(entry: Entry) {
    val kind = entry.kind
    val tint = if (entry.folder) Color(0xffd99a1e) else when (kind) {
        FileKind.Image -> Color(0xff2f9e6e)
        FileKind.Video -> Color(0xff8a5cd6)
        FileKind.Audio -> Color(0xffd0568f)
        FileKind.Document -> Color(0xff3478d4)
        FileKind.Archive -> Color(0xffd9772b)
        FileKind.Other -> Color(0xff7d8b88)
    }
    Box(Modifier.size(40.dp).background(tint.copy(alpha = 0.16f), RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center) {
        if (entry.folder) Glyph(R.drawable.ic_folder, null, 22.dp, tint)
        else Text(entry.name.substringAfterLast('.', "").take(4).uppercase().ifEmpty { "文件" },
            color = tint, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, textAlign = TextAlign.Center)
    }
}
