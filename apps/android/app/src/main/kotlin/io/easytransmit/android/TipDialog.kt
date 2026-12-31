package io.easytransmit.android

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TipDialog(canSave: Boolean, close: () -> Unit) {
    var note by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val qr = remember {
        context.resources.openRawResource(R.drawable.tip_wechat).use {
            BitmapFactory.decodeStream(it)?.asImageBitmap()
        }
    }

    fun save() {
        if (saving) return
        if (!canSave) {
            note = "请先在系统设置里允许存储权限，然后再保存二维码。"
            return
        }
        saving = true
        scope.launch {
            note = try {
                val saved = saveTipQr(context)
                "已保存到${saved.place}。"
            } catch (e: Exception) {
                Diagnostics.warn("tip", "cannot save tip QR", e)
                "无法保存二维码，请稍后重试。"
            }
            saving = false
        }
    }

    AlertDialog(
        onDismissRequest = close,
        title = { Text("向作者表示心意") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "如果喜欢这款软件，请给作者打赏，金额随意。",
                    Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (qr != null) {
                    Image(
                        qr,
                        contentDescription = "微信收款二维码",
                        modifier = Modifier
                            .size(220.dp)
                            .background(Color.White, RoundedCornerShape(12.dp))
                            .padding(8.dp)
                            .combinedClickable(
                                role = Role.Image,
                                onClick = {},
                                onLongClick = ::save,
                                onLongClickLabel = "保存二维码"
                            )
                    )
                }
                note?.let {
                    Text(it, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::save, enabled = !saving) {
                Text(if (saving) "正在保存…" else "保存二维码")
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("关闭") } }
    )
}

private suspend fun saveTipQr(context: Context): Saved = withContext(Dispatchers.IO) {
    val file = File(context.cacheDir, "Easy-Transmit-tip.png")
    context.resources.openRawResource(R.drawable.tip_wechat).use { input ->
        file.outputStream().use { input.copyTo(it) }
    }
    try {
        Storage.publish(context, file)
    } finally {
        file.delete()
    }
}
