package com.chrono.ssh.core.service

import android.app.Notification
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
import com.chrono.ssh.R

class TerminalSessionForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nonTerminalConnectionCount = intent
            ?.takeIf { it.hasExtra(ExtraNonTerminalConnectionCount) }
            ?.getIntExtra(ExtraNonTerminalConnectionCount, 0)
        val connectionCount = startCommandConnectionCount(
            intentConnectionCount = intent?.takeIf { it.hasExtra(ExtraConnectionCount) }?.getIntExtra(ExtraConnectionCount, 0),
            intentNonTerminalConnectionCount = nonTerminalConnectionCount,
            registeredTerminalSessionCount = TerminalSessionRegistry.activeCount()
        )
        ensureChannel()
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NotificationId,
                    notification(connectionCount.coerceAtLeast(1)),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NotificationId, notification(connectionCount.coerceAtLeast(1)))
            }
        }.isSuccess
        lastStartId = startId
        lastNonTerminalConnectionCount = nonTerminalConnectionCount?.coerceAtLeast(0) ?: 0
        if (started) {
            startedForeground = true
        }
        if (!started || pendingStop || connectionCount <= 0) {
            startedForeground = false
            pendingStop = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return serviceRestartMode(connectionCount)
    }

    override fun onDestroy() {
        startedForeground = false
        pendingStop = false
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val connectionCount = maxOf(TerminalSessionRegistry.activeCount(), lastNonTerminalConnectionCount)
        if (connectionCount > 0) {
            ensureChannel()
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NotificationId,
                        notification(connectionCount),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NotificationId, notification(connectionCount))
                }
            }.isSuccess
            if (!started) stopSelfResult(lastStartId)
        } else {
            stopSelfResult(lastStartId)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            ChannelId,
            "Background connections",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps active chronoSSH connections running."
        }
        manager.createNotificationChannel(channel)
    }

    private fun notification(connectionCount: Int): Notification {
        val connectionLabel = when (connectionCount) {
            0 -> "Keeping terminal, file, tunnel, and desktop sessions connected."
            1 -> "Keeping 1 active connection running in the background."
            else -> "Keeping $connectionCount active connections running in the background."
        }
        return NotificationCompat.Builder(this, ChannelId)
            .setSmallIcon(R.drawable.ic_stat_chrono)
            .setContentTitle("chronoSSH connections active")
            .setContentText(connectionLabel)
            .setContentIntent(terminalSessionNotificationIntent(this))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val ChannelId = "terminal_sessions"
        private const val NotificationId = 41
        private const val NotificationRequestCode = 41
        private const val ExtraConnectionCount = "connection_count"
        private const val ExtraNonTerminalConnectionCount = "non_terminal_connection_count"
        @Volatile private var lastStartId: Int = 0
        @Volatile private var lastNonTerminalConnectionCount: Int = 0
        @Volatile private var startedForeground: Boolean = false
        @Volatile private var pendingStop: Boolean = false

        fun setRunning(
            context: Context,
            running: Boolean,
            connectionCount: Int = 0,
            nonTerminalConnectionCount: Int = connectionCount
        ) {
            val intent = Intent(context, TerminalSessionForegroundService::class.java)
                .putExtra(ExtraConnectionCount, connectionCount.coerceAtLeast(0))
                .putExtra(ExtraNonTerminalConnectionCount, nonTerminalConnectionCount.coerceAtLeast(0))
            runCatching {
                if (running) {
                    pendingStop = false
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    lastNonTerminalConnectionCount = 0
                    pendingStop = true
                    if (startedForeground) {
                        context.stopService(intent)
                    }
                }
            }
        }

        internal fun notificationActivityFlags(): Int {
            return Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

        internal fun startCommandConnectionCount(
            intentConnectionCount: Int?,
            intentNonTerminalConnectionCount: Int? = null,
            registeredTerminalSessionCount: Int
        ): Int {
            if (intentConnectionCount == null) return registeredTerminalSessionCount.coerceAtLeast(0)
            val registeredCount = registeredTerminalSessionCount.coerceAtLeast(0)
            val nonTerminalCount = intentNonTerminalConnectionCount?.coerceAtLeast(0)
            return if (nonTerminalCount != null) {
                nonTerminalCount + registeredCount
            } else {
                maxOf(intentConnectionCount.coerceAtLeast(0), registeredCount)
            }
        }

        internal fun serviceRestartMode(connectionCount: Int): Int =
            if (connectionCount > 0) START_STICKY else START_NOT_STICKY

        private fun terminalSessionNotificationIntent(context: Context): PendingIntent? {
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?.addFlags(notificationActivityFlags())
                ?: return null
            return PendingIntent.getActivity(
                context,
                NotificationRequestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
