package com.example

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ImmortalDaemonState(
    val isRunning: Boolean = false,
    val isLockedActive: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val vpnActive: Boolean = false,
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val activeProfile: ImmortalKernelProfile = ImmortalKernelProfile.GOD_MODE,
    val wifiInterface: String = "wlan0",
    val livePingMs: Double? = null,
    val minPingMs: Double? = null,
    val maxPingMs: Double? = null,
    val startedAtMs: Long = 0L,
    val restartCount: Int = 0,
    val lastRestartReason: String = "None",
    val kernelApplySummary: String = "Standby",
    val consoleLogs: List<String> = emptyList()
)

/**
 * 24/7 persistent foreground daemon (**IMMORTAL-ZERO PERSISTENT DAEMON**) designed
 * to keep low-latency Wi-Fi / CPU locks held, maintain real-time ping telemetry in
 * an ongoing notification, re-apply the saved kernel profile on start/boot/recovery,
 * and self-restart via [AlarmManager] when the app task is swiped away.
 */
class ImmortalZeroService : Service() {

    companion object {
        const val ACTION_START = "com.example.IMMORTAL_ZERO_START"
        const val ACTION_STOP = "com.example.IMMORTAL_ZERO_STOP"
        const val ACTION_BOOT_RESTORE = "com.example.IMMORTAL_ZERO_BOOT_RESTORE"
        const val ACTION_TASK_RECOVERY = "com.example.IMMORTAL_ZERO_TASK_RECOVERY"
        const val ACTION_REAPPLY_PROFILE = "com.example.IMMORTAL_ZERO_REAPPLY_PROFILE"

        private const val CHANNEL_ID = "immortal_zero_daemon_channel"
        private const val NOTIFICATION_ID = 9701
        private const val RESTART_REQUEST_CODE = 9702
        private const val RESTART_DELAY_MS = 850L
        private const val MAX_LOG_LINES = 80
        private const val PROBE_PORT = 443
        private const val PROBE_TIMEOUT_MS = 1800

        private val _daemonState = MutableStateFlow(ImmortalDaemonState())
        val daemonState: StateFlow<ImmortalDaemonState> = _daemonState.asStateFlow()

        fun startDaemon(context: Context, action: String = ACTION_START) {
            ImmortalDaemonPrefs.setDaemonEnabled(context, true)
            val intent = Intent(context, ImmortalZeroService::class.java).apply {
                this.action = action
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopDaemon(context: Context) {
            ImmortalDaemonPrefs.setDaemonEnabled(context, false)
            cancelPendingRestart(context)
            val intent = Intent(context, ImmortalZeroService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                // Service may not currently be running
            }
        }

        fun reapplyProfileNow(context: Context) {
            val intent = Intent(context, ImmortalZeroService::class.java).apply {
                action = ACTION_REAPPLY_PROFILE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                startDaemon(context, ACTION_REAPPLY_PROFILE)
            }
        }

        fun cancelPendingRestart(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val restartIntent = Intent(context, ImmortalZeroService::class.java).apply {
                action = ACTION_TASK_RECOVERY
            }
            val pendingIntent = PendingIntent.getService(
                context,
                RESTART_REQUEST_CODE,
                restartIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
            )
            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isStoppingExplicitly = false
    private var activeProfile = ImmortalKernelProfile.GOD_MODE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            handleExplicitStop()
            return START_NOT_STICKY
        }

        isStoppingExplicitly = false
        ImmortalDaemonPrefs.setDaemonEnabled(this, true)
        activeProfile = ImmortalDaemonPrefs.getKernelProfile(this)

        val reason = when (action) {
            ACTION_BOOT_RESTORE -> "Boot / Direct Boot restore"
            ACTION_TASK_RECOVERY -> "Task removed auto-restart"
            ACTION_REAPPLY_PROFILE -> "Manual profile re-apply"
            else -> if (_daemonState.value.isRunning) "Daemon refresh" else "Manual start"
        }

        if (!_daemonState.value.isRunning || action == ACTION_BOOT_RESTORE || action == ACTION_TASK_RECOVERY) {
            ImmortalDaemonPrefs.recordRestart(this, reason)
        }

        promoteToForeground(
            pingMs = _daemonState.value.livePingMs,
            vpnActive = GpnVpnService.isRunning.value
        )
        acquireHardwareLocks()

        _daemonState.update { prev ->
            prev.copy(
                isRunning = true,
                isLockedActive = true,
                wakeLockHeld = wakeLock?.isHeld == true,
                wifiLockHeld = wifiLock?.isHeld == true,
                vpnActive = GpnVpnService.isRunning.value,
                activeProfile = activeProfile,
                startedAtMs = if (prev.isRunning && prev.startedAtMs > 0L) prev.startedAtMs else System.currentTimeMillis(),
                restartCount = ImmortalDaemonPrefs.getRestartCount(this),
                lastRestartReason = ImmortalDaemonPrefs.getLastRestartReason(this)
            )
        }

        appendLog("DAEMON ACTIVE • Reason: $reason")
        appendLog("Locks: WakeLock=${wakeLock?.isHeld == true} | WifiLowLatency=${wifiLock?.isHeld == true}")

        if (action == ACTION_BOOT_RESTORE || action == ACTION_TASK_RECOVERY || action == ACTION_REAPPLY_PROFILE || !_daemonState.value.kernelApplySummary.startsWith("Applied")) {
            serviceScope.launch {
                applySavedKernelProfile()
                if (ImmortalDaemonPrefs.isRestartVpnIfPreparedEnabled(this@ImmortalZeroService)) {
                    ensureVpnRunningIfPrepared()
                }
            }
        }

        startWatchdogLoop()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!isStoppingExplicitly && ImmortalDaemonPrefs.isDaemonEnabled(this)) {
            appendLog("App swiped from Recents — scheduling immediate self-restart via AlarmManager")
            scheduleImmediateRestart()
        }
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        watchdogJob = null
        releaseHardwareLocks()

        val shouldAutoRestart = !isStoppingExplicitly && ImmortalDaemonPrefs.isDaemonEnabled(this)
        if (shouldAutoRestart) {
            scheduleImmediateRestart()
        }

        _daemonState.update {
            it.copy(
                isRunning = false,
                isLockedActive = false,
                wakeLockHeld = false,
                wifiLockHeld = false
            )
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleExplicitStop() {
        isStoppingExplicitly = true
        ImmortalDaemonPrefs.setDaemonEnabled(this, false)
        cancelPendingRestart(this)
        watchdogJob?.cancel()
        watchdogJob = null
        releaseHardwareLocks()
        // Also stop the GPN-ZERO VPN tunnel so one Stop tap cleanly disables everything
        if (GpnVpnService.isRunning.value) {
            try {
                startService(
                    Intent(this, GpnVpnService::class.java).apply {
                        action = GpnVpnService.ACTION_STOP
                    }
                )
            } catch (_: Exception) {
                // ignore if already stopped
            }
        }
        appendLog("ALL ENGINES STOPPED by user action")

        _daemonState.update {
            it.copy(
                isRunning = false,
                isLockedActive = false,
                wakeLockHeld = false,
                wifiLockHeld = false,
                vpnActive = false,
                kernelApplySummary = "Stopped"
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteToForeground(pingMs: Double?, vpnActive: Boolean) {
        val notification = buildNotification(pingMs, vpnActive)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireHardwareLocks() {
        if (wakeLock?.isHeld != true) {
            wakeLock = ImmortalPowerHelper.acquireCpuWakeLock(this)
        }
        if (wifiLock?.isHeld != true) {
            wifiLock = ImmortalPowerHelper.acquireWifiLowLatencyLock(this)
        }
    }

    private fun releaseHardwareLocks() {
        ImmortalPowerHelper.releaseWakeLock(wakeLock)
        wakeLock = null
        ImmortalPowerHelper.releaseWifiLock(wifiLock)
        wifiLock = null
    }

    private fun scheduleImmediateRestart() {
        try {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val restartIntent = Intent(applicationContext, ImmortalZeroService::class.java).apply {
                action = ACTION_TASK_RECOVERY
            }
            val pendingIntent = PendingIntent.getService(
                applicationContext,
                RESTART_REQUEST_CODE,
                restartIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val triggerAt = SystemClock.elapsedRealtime() + RESTART_DELAY_MS

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (ImmortalPowerHelper.canScheduleExactAlarms(applicationContext)) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        pendingIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        pendingIntent
                    )
                }
            } else {
                alarmManager.setExact(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }
        } catch (_: Exception) {
            // Best-effort recovery; START_STICKY remains active
        }
    }

    private suspend fun applySavedKernelProfile() {
        activeProfile = ImmortalDaemonPrefs.getKernelProfile(this)
        val mode = ShellExecutor.detectMode()
        val iface = ShellExecutor.detectWifiInterface(mode)
        _daemonState.update {
            it.copy(
                executionMode = mode,
                activeProfile = activeProfile,
                wifiInterface = iface
            )
        }

        val commands = activeProfile.shellCommands(iface)
        if (commands.isEmpty()) {
            _daemonState.update {
                it.copy(kernelApplySummary = "Lock-Only mode active (WakeLock + Wi-Fi Low-Latency)")
            }
            appendLog("Profile ${activeProfile.displayName} • no shell commands required")
            return
        }

        if (mode == ExecutionMode.READ_ONLY) {
            _daemonState.update {
                it.copy(kernelApplySummary = "Non-Root Turbo active (no root needed)")
            }
            appendLog("Non-Root Turbo active • WakeLock + Wi-Fi Low-Latency + VPN ready (no root required)")
            return
        }

        var okCount = 0
        for (cmd in commands) {
            val res = ShellExecutor.exec(cmd, mode)
            if (res.isSuccess) {
                okCount++
                appendLog("[OK] $cmd")
            } else {
                val err = res.stderr.lines().firstOrNull().orEmpty().ifBlank { "exit=${res.exitCode}" }
                appendLog("[SKIP] $cmd ($err)")
            }
        }

        val summary = "Applied $okCount/${commands.size} tweaks (${mode.badgeLabel}, $iface)"
        _daemonState.update { it.copy(kernelApplySummary = summary) }
        appendLog(summary)
    }

    private fun ensureVpnRunningIfPrepared() {
        if (GpnVpnService.isRunning.value) return
        val prepared = try {
            VpnService.prepare(this) == null
        } catch (_: Exception) {
            false
        }
        if (!prepared) {
            appendLog("VPN auto-restore skipped (VPN permission not granted)")
            return
        }
        try {
            val vpnIntent = Intent(this, GpnVpnService::class.java).apply {
                action = GpnVpnService.ACTION_START
                putExtra(GpnVpnService.EXTRA_NODE_NAME, "Cloudflare Edge")
                putExtra(GpnVpnService.EXTRA_NODE_HOST, "1.1.1.1")
                putExtra(GpnVpnService.EXTRA_NODE_PORT, 443)
                putExtra(GpnVpnService.EXTRA_NODE_DNS, "1.1.1.1")
            }
            ContextCompat.startForegroundService(this, vpnIntent)
            appendLog("GPN-ZERO Edge VPN re-started cleanly")
        } catch (e: Exception) {
            appendLog("VPN auto-restore failed: ${e.localizedMessage ?: "blocked"}")
        }
    }

    private fun startWatchdogLoop() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = serviceScope.launch {
            while (isActive && !isStoppingExplicitly) {
                acquireHardwareLocks()
                val target = ImmortalDaemonPrefs.getPingTarget(this@ImmortalZeroService)
                val rtt = probeTcpRttMs(target)
                val vpnRunning = GpnVpnService.isRunning.value

                ImmortalDaemonPrefs.setLastPingMs(this@ImmortalZeroService, rtt)
                _daemonState.update { prev ->
                    val newMin = if (rtt != null) minOf(prev.minPingMs ?: rtt, rtt) else prev.minPingMs
                    val newMax = if (rtt != null) maxOf(prev.maxPingMs ?: rtt, rtt) else prev.maxPingMs
                    prev.copy(
                        wakeLockHeld = wakeLock?.isHeld == true,
                        wifiLockHeld = wifiLock?.isHeld == true,
                        vpnActive = vpnRunning,
                        livePingMs = rtt,
                        minPingMs = newMin,
                        maxPingMs = newMax
                    )
                }

                updateNotification(rtt, vpnRunning)
                val intervalSec = ImmortalDaemonPrefs.getKeepaliveIntervalSec(this@ImmortalZeroService)
                delay(intervalSec * 1000L)
            }
        }
    }

    private suspend fun probeTcpRttMs(host: String): Double? = withContext(Dispatchers.IO) {
        var socket: Socket? = null
        try {
            socket = Socket()
            socket.tcpNoDelay = true
            socket.trafficClass = 0x10 // IPTOS_LOWDELAY
            val startNs = System.nanoTime()
            socket.connect(InetSocketAddress(host, PROBE_PORT), PROBE_TIMEOUT_MS)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            elapsedMs.coerceAtLeast(0.1)
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    private fun updateNotification(pingMs: Double?, vpnActive: Boolean) {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.notify(NOTIFICATION_ID, buildNotification(pingMs, vpnActive))
    }

    private fun buildNotification(pingMs: Double?, vpnActive: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, UnifiedNetHubActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ImmortalZeroService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pingText = if (pingMs != null) {
            String.format(Locale.ROOT, "%.0fms", pingMs)
        } else {
            "-- ms"
        }
        val title = "Ping ($pingText) | Engine: LOCKED ACTIVE"
        val vpnLabel = if (vpnActive) " • VPN ON" else ""
        val subtitle = "${activeProfile.name} • WakeLock + Wi-Fi Low-Latency$vpnLabel"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_phantom_bolt)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_close, getString(R.string.immortal_stop_engine), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.immortal_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.immortal_channel_desc)
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun appendLog(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        val line = "[$stamp] $message"
        _daemonState.update { prev ->
            val updated = (prev.consoleLogs + line).takeLast(MAX_LOG_LINES)
            prev.copy(consoleLogs = updated)
        }
    }
}
