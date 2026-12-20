package com.wscanplus.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wscanplus.android.MainActivity
import com.wscanplus.android.R
import com.wscanplus.android.WscanPlusApplication
import com.wscanplus.android.core.AppPreferences
import com.wscanplus.android.core.TailscaleDetector

/**
 * McpBridgeService – dedicated foreground service keeping AgentMcpServer alive
 * when wscan+ is backgrounded on Android 14–17 (prevents Doze/cached-process socket drops
 * for remote Tailscale MCP clients).
 */
class McpBridgeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val app = application as WscanPlusApplication

        if (action == ACTION_STOP) {
            app.mcpServer.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val allowRemote = intent?.getBooleanExtra(
            EXTRA_ALLOW_REMOTE,
            AppPreferences.isMcpAllowRemoteEnabled(this)
        ) ?: AppPreferences.isMcpAllowRemoteEnabled(this)

        val started = app.mcpServer.start(allowRemote = allowRemote)
        val notification = buildNotification(allowRemote, started, app.mcpServer.port)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (!started) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    override fun onDestroy() {
        (application as? WscanPlusApplication)?.mcpServer?.stop()
        super.onDestroy()
    }

    private fun buildNotification(allowRemote: Boolean, running: Boolean, port: Int): Notification {
        val ts = TailscaleDetector.detect(this)
        val tailnetIp = TailscaleDetector.getPreferredTailscaleIp(ts)
        val detail = when {
            !running -> "MCP bridge failed to bind port $port"
            allowRemote && tailnetIp != null -> "Tailnet active: ${TailscaleDetector.formatHostForUrl(tailnetIp)}:$port (auth required)"
            allowRemote -> "Remote enabled on :$port (waiting for Tailscale IP)"
            else -> "Loopback only: 127.0.0.1:$port"
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, McpBridgeService::class.java).apply {
            this.action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("wscan+ MCP Bridge")
            .setContentText(detail)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MCP Remote Bridge",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the authenticated Tailscale / loopback MCP bridge reachable in the background"
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "wscanplus_mcp_bridge"
        private const val NOTIFICATION_ID = 42080
        const val ACTION_START = "com.wscanplus.android.action.MCP_START"
        const val ACTION_STOP = "com.wscanplus.android.action.MCP_STOP"
        const val EXTRA_ALLOW_REMOTE = "extra_allow_remote"

        fun start(context: Context, allowRemote: Boolean) {
            val intent = Intent(context, McpBridgeService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ALLOW_REMOTE, allowRemote)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, McpBridgeService::class.java)
            context.stopService(intent)
        }
    }
}
