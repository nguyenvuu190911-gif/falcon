package com.phongvu.videodownloader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Android 7–14 Foreground Service for High-Speed Background Downloads.
 * Uses ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC on Android 14+ (targetSdk 34)
 * and provides a Cancel action button + Completion notification.
 */
class DownloadForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PhongVuDownloader::DownloadWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L) // 60 minutes safety ceiling
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "FALCON"

        when (action) {
            ACTION_START -> {
                val notif = buildProgressNotification(title, 0, "Đang khởi tạo luồng tải...")
                startForegroundCompat(notif)
            }
            ACTION_UPDATE -> {
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0
                val status = intent?.getStringExtra(EXTRA_STATUS) ?: "$progress%"
                val notif = buildProgressNotification(title, progress, status)
                notificationManager.notify(NOTIF_PROGRESS_ID, notif)
            }
            ACTION_CANCEL_FROM_NOTIF -> {
                onCancelRequested?.invoke()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_COMPLETE -> {
                val savedUriStr = intent?.getStringExtra(EXTRA_SAVED_URI)
                val mimeType = intent?.getStringExtra(EXTRA_MIME_TYPE) ?: "video/mp4"
                stopForeground(STOP_FOREGROUND_REMOVE)
                showCompletedNotification(title, savedUriStr, mimeType)
                stopSelf()
            }
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_PROGRESS_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS,
                "Tiến trình tải xuống",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Hiển thị phần trăm, tốc độ và tiến trình tải video ngầm"
                setShowBadge(false)
            }
            val completeChannel = NotificationChannel(
                CHANNEL_COMPLETE,
                "Tải xuống hoàn tất",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Thông báo khi video hoặc nhạc đã lưu xong vào Bộ sưu tập"
            }
            notificationManager.createNotificationChannel(progressChannel)
            notificationManager.createNotificationChannel(completeChannel)
        }
    }

    private fun buildProgressNotification(title: String, progress: Int, statusText: String) =
        NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setContentTitle(title)
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Hủy tải",
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, DownloadForegroundService::class.java).apply {
                        action = ACTION_CANCEL_FROM_NOTIF
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()

    private fun showCompletedNotification(title: String, savedUriStr: String?, mimeType: String) {
        val openIntent = if (!savedUriStr.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(savedUriStr), mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        }

        val notif = NotificationCompat.Builder(this, CHANNEL_COMPLETE)
            .setContentTitle("✅ Đã lưu vào Bộ sưu tập")
            .setContentText(title)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    2,
                    openIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()

        notificationManager.notify(NOTIF_COMPLETE_ID, notif)
    }

    override fun onDestroy() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_PROGRESS = "phongvu_download_progress"
        const val CHANNEL_COMPLETE = "phongvu_download_complete"
        const val NOTIF_PROGRESS_ID = 8888
        const val NOTIF_COMPLETE_ID = 8889

        const val ACTION_START = "com.phongvu.videodownloader.START"
        const val ACTION_UPDATE = "com.phongvu.videodownloader.UPDATE"
        const val ACTION_COMPLETE = "com.phongvu.videodownloader.COMPLETE"
        const val ACTION_STOP = "com.phongvu.videodownloader.STOP"
        const val ACTION_CANCEL_FROM_NOTIF = "com.phongvu.videodownloader.CANCEL"

        const val EXTRA_TITLE = "title"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_STATUS = "status"
        const val EXTRA_SAVED_URI = "saved_uri"
        const val EXTRA_MIME_TYPE = "mime_type"

        @Volatile
        var onCancelRequested: (() -> Unit)? = null
    }
}
