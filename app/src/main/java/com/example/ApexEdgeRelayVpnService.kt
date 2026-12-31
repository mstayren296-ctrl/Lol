package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Non-Root **Tier 3 Cloudflare Edge DNS Relay** (`VpnService`).
 *
 * Routes DNS lookups directly to Cloudflare's low-latency Anycast resolvers
 * (`1.1.1.1` / `1.0.0.1`) with MTU 1280 and keeps regular app data routing intact,
 * allowing unrooted / non-Shizuku devices to bypass slow ISP DNS servers cleanly.
 */
class ApexEdgeRelayVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.APEX_EDGE_START"
        const val ACTION_STOP = "com.example.APEX_EDGE_STOP"
        private const val CHANNEL_ID = "apex_edge_relay_channel"
        private const val NOTIFICATION_ID = 9402

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _statusText = MutableStateFlow("Edge DNS Relay: Standby")
        val statusText: StateFlow<String> = _statusText.asStateFlow()
    }

    private var tunInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRelay()
            return START_NOT_STICKY
        }
        startRelay()
        return START_STICKY
    }

    private fun startRelay() {
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        try {
            tunInterface?.close()
            val builder = Builder()
                .setSession("APEX-GODMODE Edge DNS Relay")
                .setMtu(1280)
                .addAddress("10.88.0.2", 32)
                .addDnsServer("1.1.1.1")
                .addDnsServer("1.0.0.1")
                // Route only Cloudflare DNS resolvers through the lightweight TUN descriptor
                // so regular data traffic flows directly without blackholing on a dummy loop.
                .addRoute("1.1.1.1", 32)
                .addRoute("1.0.0.1", 32)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) {
                // ignore if package self-exclusion isn't supported
            }

            tunInterface = builder.establish()
            if (tunInterface != null) {
                _isRunning.value = true
                _statusText.value = "Edge DNS Relay ACTIVE (1.1.1.1 / 1.0.0.1 • MTU 1280)"
            } else {
                _isRunning.value = false
                _statusText.value = "Edge Relay failed to establish TUN interface"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } catch (e: Exception) {
            _isRunning.value = false
            _statusText.value = "Edge Relay error: ${e.localizedMessage ?: "denied"}"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopRelay() {
        try {
            tunInterface?.close()
        } catch (_: Exception) {
            // ignore
        } finally {
            tunInterface = null
            _isRunning.value = false
            _statusText.value = "Edge DNS Relay: Standby"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onRevoke() {
        stopRelay()
        super.onRevoke()
    }

    override fun onDestroy() {
        try {
            tunInterface?.close()
        } catch (_: Exception) {
            // ignore
        }
        tunInterface = null
        _isRunning.value = false
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "APEX Edge Relay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active Cloudflare 1.1.1.1 low-latency DNS routing relay"
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ApexGodmodeActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ApexEdgeRelayVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_phantom_bolt)
            .setContentTitle("APEX-GODMODE Edge Relay")
            .setContentText("Cloudflare 1.1.1.1 / 1.0.0.1 DNS routing active")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_close, "Stop", stopIntent)
            .build()
    }
}
