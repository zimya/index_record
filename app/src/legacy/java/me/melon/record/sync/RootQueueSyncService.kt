package me.melon.record.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.melon.record.R

class RootQueueSyncService : Service() {
    companion object {
        private const val CHANNEL_ID = "root_queue_sync"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "me.melon.record.action.ROOT_SYNC_START"
        private const val ACTION_STOP = "me.melon.record.action.ROOT_SYNC_STOP"

        fun start(context: Context) {
            val intent = Intent(context, RootQueueSyncService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RootQueueSyncService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification("Root 同步服务运行中"))
        if (syncJob?.isActive != true) {
            syncJob = serviceScope.launch {
                while (isActive) {
                    val imported = runCatching {
                        RootQueueSyncBridge.drainQueue(applicationContext)
                    }.getOrDefault(0)
                    val text = if (imported > 0) "本轮导入 $imported 条知乎缓存" else "等待知乎新缓存…"
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIFICATION_ID, buildNotification(text))
                    delay(if (imported > 0) 1200L else 3000L)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        syncJob?.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Root 队列同步",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Root 模式下持续同步知乎队列"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("小茵记录 Root 同步")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }
}
