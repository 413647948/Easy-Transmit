package io.easytransmit.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext

private fun appSettings(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

/** The switch for this app first, then the list of all apps, then app details. */
private fun storageSettings(context: Context): List<Intent> = buildList {
    if (Build.VERSION.SDK_INT >= 30) {
        add(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", context.packageName, null)))
        add(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
    add(appSettings(context))
}

/**
 * Asks for each permission once. After a refusal the same action opens the
 * system settings. The callbacks continue whatever needed the permission.
 */
internal class Permissions(
    val camera: () -> Unit,
    val lan: () -> Unit,
    val storage: () -> Unit,
)

@Composable
internal fun rememberPermissions(model: TransferModel, onCamera: () -> Unit, onStorage: (Boolean) -> Unit): Permissions {
    val context = LocalContext.current
    // Survives the process being killed while the settings screen is open.
    var awaiting by rememberSaveable { mutableStateOf<String?>(null) }
    val cameraDone by rememberUpdatedState(onCamera)
    val storageDone by rememberUpdatedState(onStorage)

    val settings = rememberLauncherForActivityResult(StartActivityForResult()) {
        val what = awaiting
        awaiting = null
        when (what) {
            "camera" -> granted(context, Manifest.permission.CAMERA).let {
                model.cameraResult(it)
                if (it) cameraDone()
            }
            "lan" -> model.permissionResult("lan", lanPermitted(context))
            "storage" -> Storage.canBrowse(context).let {
                model.permissionResult("storage", it)
                storageDone(it)
            }
            else -> model.refreshPermissions()
        }
    }
    fun open(what: String, intents: List<Intent>) {
        awaiting = what
        for (intent in intents) {
            try {
                settings.launch(intent)
                Diagnostics.info("permission", "$what: opened ${intent.action}")
                return
            } catch (e: RuntimeException) {
                Diagnostics.warn("permission", "$what: cannot open ${intent.action}", e)
            }
        }
        awaiting = null
        model.notice = "无法打开系统设置，请在手机设置里找到 Easy-Transmit"
        if (what == "storage") storageDone(false)
    }

    val camera = rememberLauncherForActivityResult(RequestPermission()) {
        model.cameraResult(it)
        if (it) cameraDone()
    }
    val lan = rememberLauncherForActivityResult(RequestPermission()) { model.permissionResult("lan", it) }
    val legacy = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        val allowed = Storage.canBrowse(context)
        model.permissionResult("storage", allowed)
        storageDone(allowed)
    }

    return Permissions(
        camera = {
            when {
                granted(context, Manifest.permission.CAMERA) -> { model.cameraResult(true); cameraDone() }
                model.firstAsk("camera") -> camera.launch(Manifest.permission.CAMERA)
                else -> open("camera", listOf(appSettings(context)))
            }
        },
        lan = {
            when {
                lanPermitted(context) -> model.refreshPermissions()
                model.firstAsk("lan") -> lan.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                else -> open("lan", listOf(appSettings(context)))
            }
        },
        storage = {
            when {
                Storage.canBrowse(context) -> { model.refreshPermissions(); storageDone(true) }
                Build.VERSION.SDK_INT < 30 && model.firstAsk("legacyStorage") -> legacy.launch(Storage.legacyPermissions)
                else -> open("storage", storageSettings(context))
            }
        },
    )
}

/** Photos and videos from the system gallery, several at a time. */
internal class PickMedia : ActivityResultContract<Unit, List<Uri>>() {
    private val picker = PickMultipleVisualMedia(maxPicked)

    override fun createIntent(context: Context, input: Unit): Intent =
        if (PickVisualMedia.isPhotoPickerAvailable(context)) {
            picker.createIntent(context, PickVisualMediaRequest(PickVisualMedia.ImageAndVideo))
        } else {
            // Without the photo picker, let the phone's own gallery answer.
            Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> =
        GetMultipleContents().parseResult(resultCode, intent)
}

internal class SystemPickers(val media: () -> Unit, val files: () -> Unit)

@Composable
internal fun rememberSystemPickers(model: TransferModel): SystemPickers {
    val media = rememberLauncherForActivityResult(remember { PickMedia() }, model::filePicked)
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments(), model::filePicked)
    val fallback = rememberLauncherForActivityResult(GetMultipleContents(), model::filePicked)
    fun launch(what: String, type: String, start: () -> Unit) {
        model.beginFilePick()
        Diagnostics.info("transfer", "opening system $what picker")
        try {
            start()
        } catch (e: RuntimeException) {
            Diagnostics.warn("transfer", "system $what picker unavailable", e)
            try {
                fallback.launch(type)
            } catch (e: RuntimeException) {
                Diagnostics.warn("transfer", "fallback picker unavailable", e)
                model.notice = "无法打开系统选择器"
            }
        }
    }
    return SystemPickers(
        media = { launch("media", "image/*") { media.launch(Unit) } },
        files = { launch("file", "*/*") { files.launch(arrayOf("*/*")) } },
    )
}
