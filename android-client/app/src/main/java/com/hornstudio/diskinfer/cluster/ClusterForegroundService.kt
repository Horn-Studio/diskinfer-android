package com.hornstudio.diskinfer.cluster

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the app process important while the native worker engine is running.
 * Without this, Android 12+ phantom-process killer can reap the child engine
 * even though the UI is still in the foreground on some emulators.
 */
class ClusterForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(this))
        return START_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "horn_cluster"
        private const val NOTIFICATION_ID = 3249

        fun start(context: Context) {
            runCatching {
                val i = Intent(context, ClusterForegroundService::class.java)
                ContextCompat.startForegroundService(context, i)
                android.util.Log.i("ClusterService", "startForegroundService requested")
            }.onFailure {
                android.util.Log.e("ClusterService", "start failed", it)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ClusterForegroundService::class.java)) }
        }

        private fun buildNotification(context: Context): Notification {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "手机集群", NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(com.hornstudio.diskinfer.R.drawable.ic_ms_hub)
                .setContentTitle("diskinfer 集群")
                .setContentText("副设备推理引擎正在运行")
                .setOngoing(true)
                .build()
        }
    }
}
