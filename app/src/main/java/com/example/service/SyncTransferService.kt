package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.LocalSendApplication
import com.example.MainActivity
import com.example.R
import com.example.data.model.ActiveTransferState
import com.example.data.model.TransferDirection
import com.example.data.model.TransferStatus
import com.example.network.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SyncTransferService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastNotificationUpdateMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val coordinator = (application as LocalSendApplication).coordinator

        when (intent?.action) {
            ACTION_CANCEL -> {
                coordinator.cancelActiveTransfer()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            else -> {
                acquireLocks()
                val initial = coordinator.activeTransfer.value
                val notif = buildProgressNotification(initial)
                startForegroundCompat(notif)
                observeTransferUpdates()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID_PROGRESS, notification, fgsType)
        }
    }

    private fun observeTransferUpdates() {
        if (collectorJob != null) return
        val coordinator = (application as LocalSendApplication).coordinator
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        collectorJob = serviceScope.launch {
            coordinator.activeTransfer.collectLatest { state ->
                when (state.status) {
                    TransferStatus.SCANNING,
                    TransferStatus.CHECKING_CONFLICTS,
                    TransferStatus.WAITING_PEER_APPROVAL,
                    TransferStatus.IN_PROGRESS -> {
                        val now = System.currentTimeMillis()
                        if (now - lastNotificationUpdateMs >= 250L || state.completedFiles == 0) {
                            lastNotificationUpdateMs = now
                            runCatching {
                                manager.notify(NOTIFICATION_ID_PROGRESS, buildProgressNotification(state))
                            }
                        }
                    }
                    TransferStatus.COMPLETED,
                    TransferStatus.FAILED,
                    TransferStatus.CANCELLED -> {
                        postCompletionNotification(manager, state)
                        stopSelfCleanly()
                    }
                    TransferStatus.IDLE,
                    TransferStatus.AWAITING_OVERWRITE_CONFIRMATION -> {
                        // Release foreground while waiting on user dialog or idle
                        stopSelfCleanly()
                    }
                }
            }
        }
    }

    private fun buildProgressNotification(state: ActiveTransferState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, SyncTransferService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            101,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val peerName = state.peerAlias.ifBlank { state.peerIp.ifBlank { "Peer" } }
        val title = when (state.direction) {
            TransferDirection.SYNC -> getString(R.string.notif_sync_title, peerName)
            TransferDirection.SEND -> getString(R.string.notif_send_title, peerName)
            TransferDirection.RECEIVE -> getString(R.string.notif_receive_title, peerName)
        }

        val indeterminate = state.status != TransferStatus.IN_PROGRESS || (state.totalBytes <= 0L && state.totalFiles <= 0)
        val percent = (state.progressFraction * 100).toInt().coerceIn(0, 100)

        val detailText = when (state.status) {
            TransferStatus.SCANNING -> "Scanning folders…"
            TransferStatus.CHECKING_CONFLICTS -> getString(R.string.sync_checking_conflicts)
            TransferStatus.WAITING_PEER_APPROVAL -> "Waiting for $peerName to accept…"
            TransferStatus.IN_PROGRESS -> {
                val speedStr = if (state.speedBytesPerSec > 0L) " • ${NetworkUtils.formatSpeed(state.speedBytesPerSec)}" else ""
                val countStr = "${state.completedFiles}/${state.totalFiles} files"
                val fileLabel = state.currentFileName.substringAfterLast('/')
                "$countStr ($percent%)$speedStr — $fileLabel"
            }
            else -> state.statusMessage ?: "Preparing transfer…"
        }

        return NotificationCompat.Builder(this, CHANNEL_TRANSFER_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(detailText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detailText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentPendingIntent)
            .setProgress(100, percent, indeterminate)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notif_action_cancel),
                cancelPendingIntent
            )
            .build()
    }

    private fun postCompletionNotification(manager: NotificationManager, state: ActiveTransferState) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            102,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when (state.status) {
            TransferStatus.COMPLETED -> getString(R.string.notif_complete_title)
            TransferStatus.CANCELLED -> getString(R.string.notif_cancelled_title)
            else -> getString(R.string.notif_failed_title)
        }
        val peerName = state.peerAlias.ifBlank { state.peerIp.ifBlank { "Peer" } }
        val body = when (state.status) {
            TransferStatus.COMPLETED -> {
                val actionWord = when (state.direction) {
                    TransferDirection.SYNC -> "Synced"
                    TransferDirection.SEND -> "Sent"
                    TransferDirection.RECEIVE -> "Received"
                }
                val skippedSuffix = if (state.skippedFiles > 0) " (${state.skippedFiles} skipped)" else ""
                "$actionWord ${state.completedFiles} files (${NetworkUtils.formatBytes(state.transferredBytes)}) with $peerName$skippedSuffix"
            }
            TransferStatus.CANCELLED -> "Transfer with $peerName was cancelled."
            else -> state.errorMessage ?: "Transfer with $peerName failed."
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_TRANSFER_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)
            .build()

        runCatching {
            manager.notify(NOTIFICATION_ID_RESULT, notification)
        }
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalSendSync::TransferWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                // 30-minute safety timeout; released explicitly on completion
                wakeLock?.acquire(30 * 60 * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockMode, "LocalSendSync::TransferWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun stopSelfCleanly() {
        collectorJob?.cancel()
        collectorJob = null
        releaseLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_TRANSFER_PROGRESS = "localsend_transfer_progress"
        const val CHANNEL_INCOMING_REQUESTS = "localsend_incoming_requests"
        const val NOTIFICATION_ID_PROGRESS = 53317
        const val NOTIFICATION_ID_RESULT = 53318
        const val NOTIFICATION_ID_INCOMING = 53319

        const val ACTION_START = "com.example.service.ACTION_START_TRANSFER"
        const val ACTION_CANCEL = "com.example.service.ACTION_CANCEL_TRANSFER"
        const val ACTION_STOP = "com.example.service.ACTION_STOP_TRANSFER"

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val progressChannel = NotificationChannel(
                    CHANNEL_TRANSFER_PROGRESS,
                    context.getString(R.string.notif_channel_transfer_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notif_channel_transfer_desc)
                    setShowBadge(false)
                }
                val incomingChannel = NotificationChannel(
                    CHANNEL_INCOMING_REQUESTS,
                    context.getString(R.string.notif_channel_incoming_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_incoming_desc)
                }
                manager.createNotificationChannel(progressChannel)
                manager.createNotificationChannel(incomingChannel)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, SyncTransferService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncTransferService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.startService(intent)
            }
        }

        fun notifyIncomingRequest(context: Context, senderAlias: String, fileCount: Int, isSyncMode: Boolean) {
            ensureNotificationChannels(context)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                103,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (isSyncMode) "Incoming Folder Sync" else "Incoming Transfer"
            val text = "$senderAlias wants to send $fileCount file(s). Tap to review."
            val notif = NotificationCompat.Builder(context, CHANNEL_INCOMING_REQUESTS)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { manager.notify(NOTIFICATION_ID_INCOMING, notif) }
        }

        fun clearIncomingNotification(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { manager.cancel(NOTIFICATION_ID_INCOMING) }
        }
    }
}
