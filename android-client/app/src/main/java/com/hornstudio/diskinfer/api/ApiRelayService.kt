package com.hornstudio.diskinfer.api

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hornstudio.diskinfer.R

/**
 * Foreground host for the API relay.
 *
 * The actual ServerSocket lives in [ApiManager] (same process); this service
 * only keeps the process alive with an ongoing notification and exposes a
 * "stop" action.  Register it in AndroidManifest.xml as documented in
 * docs/api-manager-handoff.md.  When it is not registered the manager falls
 * back to in-process hosting so the relay still works while the UI is open.
 */
class ApiRelayService : Service() {

    companion object {
        const val ACTION_START = "com.hornstudio.diskinfer.api.action.START"
        const val ACTION_STOP = "com.hornstudio.diskinfer.api.action.STOP"

        private const val CHANNEL_ID = "api_relay"
        private const val NOTIFICATION_ID = 7710

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ApiRelayService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ApiRelayService::class.java))
        }
    }

    private val manager: ApiManager by lazy { ApiManager.get(this) }

    private val statusListener: (ApiRelayStatus) -> Unit = { updateNotification() }

    private var foregroundStarted = false
    private var lastNotificationText: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        manager.setStatusListener(statusListener)
        foregroundStarted = try {
            startForeground(NOTIFICATION_ID, buildNotification("正在启动…"))
            true
        } catch (t: Throwable) {
            manager.onServiceFailure(
                "前台服务启动失败：${t.message ?: t.javaClass.simpleName}"
            )
            false
        }
        if (!foregroundStarted) stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                manager.stopRelay()
                stopSelf()
            }

            else -> {
                if (foregroundStarted) manager.startFromService()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        manager.setStatusListener(null)
        manager.onServiceDestroyed()
        super.onDestroy()
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        val current = manager.status
        val text = when {
            current.running ->
                "运行中 · 端口 ${current.port} · ${current.modelCount} 个模型"

            current.starting -> "正在启动…"
            current.lastError != null -> "已停止 · ${current.lastError}"
            else -> "已停止"
        }
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching {
            val notifications = getSystemService(NotificationManager::class.java)
                ?: return@runCatching
            notifications.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun buildNotification(text: String): android.app.Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = launchIntent?.let { intent ->
            PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ApiRelayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_api_manager)
            .setContentTitle("API 中继")
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "停止", stopIntent)
        if (contentIntent != null) builder.setContentIntent(contentIntent)
        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val notifications = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "API 中继",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "在后台保持 API 中继运行"
            setShowBadge(false)
            enableVibration(false)
        }
        notifications.createNotificationChannel(channel)
    }
}
