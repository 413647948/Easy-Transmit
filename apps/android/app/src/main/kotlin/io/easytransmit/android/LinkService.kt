package io.easytransmit.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Keeps the paired Mac link alive after the phone leaves the foreground. */
class LinkService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notices.channels(this)
        val notification = Notices.link(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notices.linkId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(Notices.linkId, notification)
        }
        runCatching { holdLocks() }
            .onFailure { Diagnostics.warn("app", "cannot hold the Mac link awake", it) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    /** ColorOS can freeze a background process and drop the Mac socket unless the CPU and Wi-Fi stay awake. */
    private fun holdLocks() {
        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "easy-transmit:link")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
        val wifi = applicationContext.getSystemService(WifiManager::class.java) ?: return
        if (wifiLock?.isHeld != true) {
            @Suppress("DEPRECATION")
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "easy-transmit:link").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (multicastLock?.isHeld != true) {
            multicastLock = wifi.createMulticastLock("easy-transmit:link").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }.getOrNull()
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }.getOrNull()
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }.getOrNull()
        wakeLock = null
        wifiLock = null
        multicastLock = null
    }

    companion object {
        fun start(context: Context) {
            val intent = Intent(context, LinkService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LinkService::class.java))
        }
    }
}

internal object Notices {
    const val linkId = 1
    private const val messageId = 2
    private const val linkChannel = "link"
    private const val messageChannel = "messages"
    private var received = 0
    private var receivedAt = 0L

    fun channels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(linkChannel, "保持连接", NotificationManager.IMPORTANCE_LOW).apply {
                description = "手机在后台时继续与 Mac 保持连接"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(messageChannel, "收到的消息", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Mac 发来文字或文件时提示"
            }
        )
    }

    fun link(context: Context): Notification {
        channels(context)
        return NotificationCompat.Builder(context, linkChannel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Easy-Transmit")
            .setContentText("正在与 Mac 保持连接")
            .setOngoing(true)
            .setContentIntent(open(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    fun message(context: Context, title: String, detail: String, action: String, file: Boolean = false) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        channels(context)
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val layout = if (night) R.layout.notice_island_dark else R.layout.notice_island
        val icon = when {
            file && night -> R.drawable.ic_notice_file_dark
            file -> R.drawable.ic_notice_file
            night -> R.drawable.ic_notice_message_dark
            else -> R.drawable.ic_notice_message
        }
        val views = RemoteViews(context.packageName, layout).apply {
            setTextViewText(R.id.title, title)
            setTextViewText(R.id.detail, detail)
            setTextViewText(R.id.action, action)
            setImageViewResource(R.id.badge, icon)
        }
        val notification = NotificationCompat.Builder(context, messageChannel)
            .setSmallIcon(R.drawable.ic_stat)
            .setCustomContentView(views)
            .setCustomHeadsUpContentView(views)
            .setCustomBigContentView(views)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentTitle(title)
            .setContentText(detail)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(open(context))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(messageId, notification) }
            .onFailure { Diagnostics.warn("notice", "cannot show message", it) }
    }

    fun receivedFile(context: Context, name: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        received = if (now - receivedAt < 4_500) received + 1 else 1
        receivedAt = now
        val title = if (received == 1) "收到文件" else "收到 $received 个文件"
        message(context, title, name, "查看", file = true)
    }

    private fun open(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
