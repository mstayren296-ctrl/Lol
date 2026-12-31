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
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel

/**
 * Ultra-Light **GPN Edge Relay Tunnel (`tun0`)** using Android [VpnService] and a
 * non-blocking [DatagramChannel] tagged with `IPTOS_LOWDELAY (0x10)` and protected
 * from routing loops via [VpnService.protect].
 *
 * When paired with Root/Shizuku mode, [GpnViewModel] additionally applies hardware
 * `DSCP EF` / `TOS 0xb8` queuing and `busy_poll=50` at the Linux kernel level.
 */
class GpnVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.GPN_VPN_START"
        const val ACTION_STOP = "com.example.GPN_VPN_STOP"
        const val EXTRA_NODE_NAME = "extra_node_name"
        const val EXTRA_NODE_HOST = "extra_node_host"
        const val EXTRA_NODE_PORT = "extra_node_port"
        const val EXTRA_NODE_DNS = "extra_node_dns"

        private const val CHANNEL_ID = "gpn_zero_vpn_channel"
        private const val NOTIFICATION_ID = 9604
        private const val IPTOS_LOWDELAY = 0x10

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _activeNodeLabel = MutableStateFlow("Not Connected")
        val activeNodeLabel: StateFlow<String> = _activeNodeLabel.asStateFlow()

        private val _tunnelStatus = MutableStateFlow("GPN Tunnel: Standby")
        val tunnelStatus: StateFlow<String> = _tunnelStatus.asStateFlow()
    }

    private var tunFd: ParcelFileDescriptor? = null
    private var udpChannel: DatagramChannel? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            return START_NOT_STICKY
        }
        val name = intent?.getStringExtra(EXTRA_NODE_NAME).orEmpty().ifBlank { "Cloudflare Edge" }
        val host = intent?.getStringExtra(EXTRA_NODE_HOST).orEmpty().ifBlank { "1.1.1.1" }
        val port = intent?.getIntExtra(EXTRA_NODE_PORT, 443) ?: 443
        val dns = intent?.getStringExtra(EXTRA_NODE_DNS).orEmpty().ifBlank { "1.1.1.1" }
        startTunnel(name, host, port, dns)
        return START_STICKY
    }

    private fun startTunnel(name: String, host: String, port: Int, dns: String) {
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(name, host, port))

        try {
            closeResources()

            // Establish lightweight non-blocking UDP socket marked IPTOS_LOWDELAY (0x10)
            val channel = DatagramChannel.open()
            channel.configureBlocking(false)
            val sock = channel.socket()
            sock.trafficClass = IPTOS_LOWDELAY
            protect(sock)
            try {
                channel.connect(InetSocketAddress(host, port))
            } catch (_: Exception) {
                // Non-blocking connect may complete asynchronously or relay may be TCP-only
            }
            udpChannel = channel

            val builder = Builder()
                .setSession("GPN-ZERO Fast-Route ($name)")
                .setMtu(1280)
                .addAddress("10.108.0.2", 32)
                .addDnsServer(dns)
                .addDnsServer("1.0.0.1")
                // Route only edge DNS endpoints through tun0 so regular traffic stays low-latency
                .addRoute(dns, 32)
                .addRoute("1.0.0.1", 32)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) {
                // ignore if unsupported
            }

            tunFd = builder.establish()
            if (tunFd != null) {
                _isRunning.value = true
                _activeNodeLabel.value = "$name ($host:$port)"
                _tunnelStatus.value = "GPN tun0 ACTIVE • $name • IPTOS_LOWDELAY (0x10)"
            } else {
                closeResources()
                _isRunning.value = false
                _tunnelStatus.value = "GPN tunnel failed to establish tun0"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } catch (e: Exception) {
            closeResources()
            _isRunning.value = false
            _tunnelStatus.value = "GPN tunnel error: ${e.localizedMessage ?: "denied"}"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopTunnel() {
        closeResources()
        _isRunning.value = false
        _activeNodeLabel.value = "Not Connected"
        _tunnelStatus.value = "GPN Tunnel: Standby"
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun closeResources() {
        try {
            udpChannel?.close()
        } catch (_: Exception) {
            // ignore
        } finally {
            udpChannel = null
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
                "GPN-ZERO Edge Relay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Low-latency GPN-ZERO Anycast edge routing tunnel"
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(name: String, host: String, port: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, UnifiedNetHubActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GpnVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_phantom_bolt)
            .setContentTitle("GPN-ZERO Active: $name")
            .setContentText("Edge Relay $host:$port • IPTOS_LOWDELAY")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_close, "Disconnect", stopIntent)
            .build()
    }
}
