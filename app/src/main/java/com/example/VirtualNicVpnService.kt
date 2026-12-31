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
 * Non-Root **Virtual Wired-NIC Tunnel (`tun0`)** backed by Android [VpnService].
 *
 * Establishes a lightweight local TUN interface (MTU 1280) that pins DNS lookups to
 * Cloudflare `1.1.1.1` / `1.0.0.1` while keeping regular app data flowing directly without
 * requiring a physical USB cable, PC, or root access.
 */
class VirtualNicVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.VNIC_VPN_START"
        const val ACTION_STOP = "com.example.VNIC_VPN_STOP"
        private const val CHANNEL_ID = "virtual_nic_vpn_channel"
        private const val NOTIFICATION_ID = 9503

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _statusText = MutableStateFlow("tun0 Virtual Tunnel: Standby")
        val statusText: StateFlow<String> = _statusText.asStateFlow()
    }

    private var tunFd: ParcelFileDescriptor? = null
    private var dnsForwarder: TunDnsForwarder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            return START_NOT_STICKY
        }
        startTunnel()
        return START_STICKY
    }

    private fun startTunnel() {
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        try {
            closeResources()
            val builder = Builder()
                .setSession("Virtual Wired-NIC (Cable-Free tun0)")
                .setMtu(1280)
                .addAddress("10.99.0.2", 32)
                .addDnsServer("10.99.0.1")
                .addRoute("10.99.0.1", 32)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) {
                // ignore if unsupported
            }

            val established = builder.establish()
            if (established != null) {
                tunFd = established
                val forwarder = TunDnsForwarder(this, established, "1.1.1.1")
                forwarder.start()
                dnsForwarder = forwarder
                _isRunning.value = true
                _statusText.value = "tun0 LIVE • MTU 1280 • DNS Cache Relay → 1.1.1.1"
            } else {
                _isRunning.value = false
                _statusText.value = "tun0 failed to establish interface"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } catch (e: Exception) {
            closeResources()
            _isRunning.value = false
            _statusText.value = "tun0 error: ${e.localizedMessage ?: "denied"}"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopTunnel() {
        closeResources()
        _isRunning.value = false
        _statusText.value = "tun0 Virtual Tunnel: Standby"
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun closeResources() {
        try {
            dnsForwarder?.stop()
        } catch (_: Exception) {
            // ignore
        } finally {
            dnsForwarder = null
        }
        try {
            tunFd?.close()
        } catch (_: Exception) {
            // ignore
        } finally {
            tunFd = null
        }
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        closeResources()
        _isRunning.value = false
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Virtual Wired-NIC Plugin",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Cable-free virtual tun0 low-latency DNS engine"
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, VirtualNicActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VirtualNicVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_radio_engine)
            .setContentTitle("Virtual Wired-NIC Active")
            .setContentText("Cable-free tun0 • MTU 1280 • DNS 1.1.1.1")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_close, "Stop", stopIntent)
            .build()
    }
}
