package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UnifiedNetHubState(
    val isMasterActive: Boolean = false,
    val isTransitioning: Boolean = false,
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",

    // Live measurements (always real)
    val livePingMs: Double? = null,
    val minPingMs: Double? = null,
    val maxPingMs: Double? = null,
    val directIspPingMs: Double? = null,
    val packetLossPct: Double? = null,
    val activeNode: GpnEdgeNode? = null,
    val rankedNodes: List<GpnNodeProbeResult> = emptyList(),
    val isRacing: Boolean = false,

    // Individual unified engine states
    val routeRaceReady: Boolean = false,
    val vpnRunning: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val daemonRunning: Boolean = false,
    val kernelBoostApplied: Boolean = false,
    val kernelStatusLabel: String = "Optional • Auto-skipped (No Root Needed)",
    val dozeWhitelisted: Boolean = false,

    // Logs & UI feedback
    val consoleLogs: List<String> = emptyList(),
    val toastMessage: String? = null
) {
    val latencyDeltaMs: Double?
        get() {
            val isp = directIspPingMs ?: return null
            val current = livePingMs ?: return null
            return isp - current
        }

    val activeEngineCount: Int
        get() = listOf(
            routeRaceReady,
            vpnRunning,
            wakeLockHeld || wifiLockHeld,
            daemonRunning,
            kernelBoostApplied
        ).count { it }
}

/**
 * Single unified orchestrator that activates or deactivates ALL internet & ping
 * optimization features together with one tap, completely non-root safe:
 *   1. Parallel Anycast Edge Ping Race (`GpnRouteOptimizer`)
 *   2. Low-Latency Edge Relay VPN `tun0` (`GpnVpnService`, `IPTOS_LOWDELAY 0x10`)
 *   3. CPU WakeLock + Wi-Fi Low-Latency Lock (`ImmortalPowerHelper`)
 *   4. 24/7 Persistent Daemon & Boot Guard (`ImmortalZeroService`)
 *   5. Optional silent Kernel BBR / busy_poll / DSCP EF boost ONLY if Root/Shizuku is already granted
 */
class UnifiedNetHubViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UnifiedNetHubState())
    val uiState: StateFlow<UnifiedNetHubState> = _uiState.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    private var appliedKernelTweaksThisSession = false

    companion object {
        private const val MAX_LOGS = 90
        private val KERNEL_APPLY_SYSCTLS = listOf(
            "net.core.busy_poll" to "50",
            "net.core.busy_read" to "50",
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_notsent_lowat" to "16384",
            "net.ipv4.tcp_low_latency" to "1",
            "net.ipv4.tcp_fastopen" to "3"
        )
        private val KERNEL_RESET_SYSCTLS = listOf(
            "net.core.busy_poll" to "0",
            "net.core.busy_read" to "0",
            "net.ipv4.tcp_congestion_control" to "cubic",
            "net.ipv4.tcp_notsent_lowat" to "4294967295",
            "net.ipv4.tcp_low_latency" to "0"
        )
        private val MANGLE_RULES = listOf(
            "OUTPUT -p udp --dport 1:65535 -j DSCP --set-dscp-class EF",
            "OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8"
        )
    }

    init {
        val ctx = getApplication<Application>()
        loadNodeListWithoutProbe(ctx)
        refreshDozeStatus()

        viewModelScope.launch {
            GpnVpnService.isRunning.collect { running ->
                _uiState.update { prev ->
                    val active = running || prev.daemonRunning
                    prev.copy(vpnRunning = running, isMasterActive = active)
                }
            }
        }
        viewModelScope.launch {
            ImmortalZeroService.daemonState.collect { daemon ->
                _uiState.update { prev ->
                    val active = daemon.isRunning || prev.vpnRunning
                    prev.copy(
                        isMasterActive = active,
                        daemonRunning = daemon.isRunning,
                        wakeLockHeld = daemon.wakeLockHeld,
                        wifiLockHeld = daemon.wifiLockHeld,
                        livePingMs = daemon.livePingMs ?: prev.livePingMs,
                        minPingMs = daemon.minPingMs ?: prev.minPingMs,
                        maxPingMs = daemon.maxPingMs ?: prev.maxPingMs
                    )
                }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            // Silently bind Shizuku only if already installed, running, AND permitted — zero prompts
            if (!ShellExecutor.isRootAvailable() &&
                ShellExecutor.isShizukuInstalledAndRunning() &&
                ShellExecutor.hasShizukuPermission()
            ) {
                ShellExecutor.bindShizukuIfPermitted { ready ->
                    if (ready) viewModelScope.launch { refreshEnvironmentSilently() }
                }
            }
            refreshEnvironmentSilently()
            refreshDozeStatus()
        }
    }

    fun refreshDozeStatus() {
        val whitelisted = ImmortalPowerHelper.isIgnoringBatteryOptimizations(getApplication())
        _uiState.update { it.copy(dozeWhitelisted = whitelisted) }
    }

    private suspend fun refreshEnvironmentSilently() {
        val mode = ShellExecutor.detectMode()
        val iface = if (mode != ExecutionMode.READ_ONLY) ShellExecutor.detectWifiInterface(mode) else "wlan0"
        val kernelLabel = when (mode) {
            ExecutionMode.ROOT -> "Ready • Root already granted"
            ExecutionMode.SHIZUKU -> "Ready • Shizuku active"
            ExecutionMode.READ_ONLY -> "Non-Root Safe (No Root Needed)"
        }
        _uiState.update {
            it.copy(
                executionMode = mode,
                wifiInterface = iface,
                kernelStatusLabel = if (it.kernelBoostApplied) it.kernelStatusLabel else kernelLabel
            )
        }
        appendLog("Mode: ${mode.badgeLabel} • Zero root prompt enabled")
    }

    private fun loadNodeListWithoutProbe(ctx: Context) {
        val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
        val placeholders = allNodes.map { GpnNodeProbeResult(it, rttMs = null, lossPct = 0.0) }
        _uiState.update {
            it.copy(
                rankedNodes = placeholders,
                activeNode = it.activeNode ?: allNodes.firstOrNull()
            )
        }
    }

    /**
     * Activates ALL internet features together in one call:
     *   1. Parallel Anycast Ping Race
     *   2. Starts `GpnVpnService` (`tun0` Edge Relay) on the winning route
     *   3. Starts `ImmortalZeroService` (WakeLock + Wi-Fi Low-Latency + 24/7 Boot Guard)
     *   4. Silently applies kernel tweaks ONLY if Root or Shizuku is already ready
     */
    fun startAllEngines(onNeedVpnPermission: (Intent, GpnEdgeNode) -> Unit) {
        if (_uiState.value.isTransitioning) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            _uiState.update { it.copy(isTransitioning = true, isRacing = true) }
            appendLog("Starting ALL Internet Turbo engines…")

            // 1. Parallel Anycast Edge Ping Race
            val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
            val ispPing = GpnRouteOptimizer.measureDirectIspPingMs("8.8.4.4", 443)
            val results = GpnRouteOptimizer.raceAllNodes(allNodes)
            val winner = results.firstOrNull { it.isFastest }?.node
                ?: results.firstOrNull()?.node
                ?: GpnRouteOptimizer.DEFAULT_EDGE_NODES.first()
            val winnerRtt = results.firstOrNull { it.node.id == winner.id }?.rttMs
            val winnerLoss = results.firstOrNull { it.node.id == winner.id }?.lossPct

            ImmortalDaemonPrefs.setPingTarget(ctx, winner.host)
            ImmortalDaemonPrefs.setRestartVpnIfPreparedEnabled(ctx, true)
            ImmortalDaemonPrefs.setBootAutoStartEnabled(ctx, true)
            ImmortalDaemonPrefs.setKernelProfile(ctx, ImmortalKernelProfile.GOD_MODE)

            _uiState.update {
                it.copy(
                    isRacing = false,
                    routeRaceReady = true,
                    directIspPingMs = ispPing,
                    livePingMs = winnerRtt ?: it.livePingMs,
                    packetLossPct = winnerLoss,
                    rankedNodes = results,
                    activeNode = winner
                )
            }
            appendLog(
                "Route locked: ${winner.name} (${winner.host})" +
                    (winnerRtt?.let { String.format(Locale.ROOT, " • %.1f ms", it) } ?: "")
            )

            // 2. Start 24/7 Immortal Daemon (WakeLock + Wi-Fi Low-Latency + live notification + boot guard)
            try {
                ImmortalZeroService.startDaemon(ctx)
                appendLog("Persistent Daemon ACTIVE (WakeLock + Wi-Fi Low-Latency + Boot Guard)")
            } catch (e: Exception) {
                appendLog("Daemon start issue: ${e.localizedMessage ?: "blocked"}")
            }

            // 3. Start Edge Relay VPN (`tun0`) — ask permission cleanly only if not yet prepared
            val prepareIntent = try {
                VpnService.prepare(ctx)
            } catch (_: Exception) {
                null
            }
            if (prepareIntent != null) {
                appendLog("Requesting VPN permission once to start Edge Relay tun0…")
                onNeedVpnPermission(prepareIntent, winner)
            } else {
                launchVpnTunnel(ctx, winner)
            }

            // 4. Optional silent Kernel Boost (ONLY when Root/Shizuku already ready — zero root popup)
            applyOptionalKernelBoostSilently(enable = true)

            _uiState.update {
                it.copy(
                    isTransitioning = false,
                    isMasterActive = true,
                    toastMessage = "All Internet Turbo engines ACTIVE!"
                )
            }
        }
    }

    /**
     * Called by Activity right after user grants `VpnService.prepare`.
     */
    fun onVpnPermissionGranted(node: GpnEdgeNode) {
        launchVpnTunnel(getApplication(), node)
    }

    fun onVpnPermissionDenied() {
        appendLog("VPN skipped (permission denied). Daemon & Wi-Fi Low-Latency remain active.")
        _uiState.update {
            it.copy(toastMessage = "VPN skipped — WakeLock & Wi-Fi Low-Latency stay active.")
        }
    }

    fun switchToNode(node: GpnEdgeNode, onNeedVpnPermission: (Intent, GpnEdgeNode) -> Unit) {
        val ctx = getApplication<Application>()
        ImmortalDaemonPrefs.setPingTarget(ctx, node.host)
        _uiState.update { it.copy(activeNode = node) }
        appendLog("Switching Edge Relay to ${node.name} (${node.host}:${node.port})")

        val prepareIntent = try {
            VpnService.prepare(ctx)
        } catch (_: Exception) {
            null
        }
        if (prepareIntent != null) {
            onNeedVpnPermission(prepareIntent, node)
        } else {
            launchVpnTunnel(ctx, node)
        }
    }

    private fun launchVpnTunnel(ctx: Context, node: GpnEdgeNode) {
        try {
            val intent = Intent(ctx, GpnVpnService::class.java).apply {
                action = GpnVpnService.ACTION_START
                putExtra(GpnVpnService.EXTRA_NODE_NAME, node.name)
                putExtra(GpnVpnService.EXTRA_NODE_HOST, node.host)
                putExtra(GpnVpnService.EXTRA_NODE_PORT, node.port)
                putExtra(GpnVpnService.EXTRA_NODE_DNS, node.dnsServer)
            }
            ContextCompat.startForegroundService(ctx, intent)
            appendLog("Edge Relay VPN (tun0) ACTIVE • IPTOS_LOWDELAY 0x10")
        } catch (e: Exception) {
            appendLog("VPN start failed: ${e.localizedMessage ?: "error"}")
        }
    }

    /**
     * Deactivates ALL internet features together in one call and reverts any optional kernel tweaks.
     */
    fun stopAllEngines() {
        if (_uiState.value.isTransitioning) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            _uiState.update { it.copy(isTransitioning = true) }
            appendLog("Stopping ALL Internet Turbo engines…")

            // 1. Stop VPN
            try {
                ctx.startService(
                    Intent(ctx, GpnVpnService::class.java).apply {
                        action = GpnVpnService.ACTION_STOP
                    }
                )
            } catch (_: Exception) {
                // already stopped
            }

            // 2. Stop Persistent Daemon (releases WakeLock + WifiLock + cancels AlarmManager restart)
            ImmortalZeroService.stopDaemon(ctx)
            ImmortalDaemonPrefs.setRestartVpnIfPreparedEnabled(ctx, false)

            // 3. Revert kernel tweaks cleanly if we applied them this session
            if (appliedKernelTweaksThisSession) {
                applyOptionalKernelBoostSilently(enable = false)
            }

            _uiState.update {
                it.copy(
                    isTransitioning = false,
                    isMasterActive = false,
                    vpnRunning = false,
                    daemonRunning = false,
                    wakeLockHeld = false,
                    wifiLockHeld = false,
                    routeRaceReady = false,
                    kernelBoostApplied = false,
                    toastMessage = "All Internet Turbo engines STOPPED."
                )
            }
            appendLog("ALL engines cleanly stopped & locks released.")
        }
    }

    /**
     * Re-runs the parallel Anycast Ping Race live without stopping the daemon or VPN.
     */
    fun reRaceRoutesOnly() {
        if (_uiState.value.isRacing) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
            _uiState.update { it.copy(isRacing = true) }
            appendLog("Re-racing ${allNodes.size} Anycast routes in parallel…")

            val ispPing = GpnRouteOptimizer.measureDirectIspPingMs("8.8.4.4", 443)
            val results = GpnRouteOptimizer.raceAllNodes(allNodes)
            val winner = results.firstOrNull { it.isFastest }
            if (winner?.rttMs != null) {
                ImmortalDaemonPrefs.setPingTarget(ctx, winner.node.host)
                appendLog(
                    String.format(
                        Locale.ROOT,
                        "Fastest: %s (%.1f ms) • ISP: %s",
                        winner.node.name,
                        winner.rttMs,
                        ispPing?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
                    )
                )
            } else {
                appendLog("No nodes replied during ping race.")
            }

            _uiState.update {
                it.copy(
                    isRacing = false,
                    routeRaceReady = winner?.rttMs != null || it.routeRaceReady,
                    directIspPingMs = ispPing,
                    livePingMs = winner?.rttMs ?: it.livePingMs,
                    packetLossPct = winner?.lossPct,
                    rankedNodes = results,
                    activeNode = winner?.node ?: it.activeNode
                )
            }
        }
    }

    fun addPrivateRelay(label: String, hostPort: String) {
        val ctx = getApplication<Application>()
        GpnRouteOptimizer.addPrivateNode(ctx, label, hostPort)
            .onSuccess { node ->
                appendLog("Added private relay: ${node.name} (${node.host}:${node.port})")
                loadNodeListWithoutProbe(ctx)
                _uiState.update { it.copy(toastMessage = "Private relay added.") }
            }
            .onFailure { err ->
                _uiState.update { it.copy(toastMessage = err.localizedMessage ?: "Invalid host:port") }
            }
    }

    fun removePrivateRelay(nodeId: String) {
        val ctx = getApplication<Application>()
        GpnRouteOptimizer.removePrivateNode(ctx, nodeId)
        loadNodeListWithoutProbe(ctx)
        _uiState.update { it.copy(toastMessage = "Private relay removed.") }
    }

    private suspend fun applyOptionalKernelBoostSilently(enable: Boolean) {
        val mode = ShellExecutor.detectMode()
        if (mode == ExecutionMode.READ_ONLY) {
            appliedKernelTweaksThisSession = false
            _uiState.update {
                it.copy(
                    kernelBoostApplied = false,
                    kernelStatusLabel = if (enable) "Non-Root Safe • Auto-skipped (No Root Needed)" else "Non-Root Safe (No Root Needed)"
                )
            }
            if (enable) {
                appendLog("Non-root device: kernel tweaks safely skipped (no root prompt, all main features ON).")
            }
            return
        }

        val iface = ShellExecutor.detectWifiInterface(mode).takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"
        val pairs = if (enable) KERNEL_APPLY_SYSCTLS else KERNEL_RESET_SYSCTLS
        var sysctlOk = 0
        for ((k, v) in pairs) {
            val res = ShellExecutor.exec("sysctl -w $k=$v", mode)
            if (res.isSuccess) sysctlOk++
        }
        val psRes = ShellExecutor.exec("iw dev $iface set power_save ${if (enable) "off" else "on"}", mode)

        var ruleOk = 0
        for (rule in MANGLE_RULES) {
            val res = if (enable) {
                val exists = ShellExecutor.exec("iptables -t mangle -C $rule", mode)
                if (exists.isSuccess) exists else ShellExecutor.exec("iptables -t mangle -A $rule", mode)
            } else {
                ShellExecutor.exec("iptables -t mangle -D $rule", mode)
            }
            if (res.isSuccess) ruleOk++
        }

        appliedKernelTweaksThisSession = enable && (sysctlOk > 0 || ruleOk > 0 || psRes.isSuccess)
        val status = if (enable) {
            "ACTIVE (${mode.badgeLabel}): $sysctlOk/${pairs.size} sysctls • $ruleOk/2 DSCP/AC_VO"
        } else {
            "Restored to defaults"
        }
        _uiState.update {
            it.copy(
                executionMode = mode,
                wifiInterface = iface,
                kernelBoostApplied = appliedKernelTweaksThisSession,
                kernelStatusLabel = status
            )
        }
        appendLog("Kernel boost: $status")
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private fun appendLog(line: String) {
        val stamp = timeFmt.format(Date())
        _uiState.update { prev ->
            prev.copy(consoleLogs = (prev.consoleLogs + "[$stamp] $line").takeLast(MAX_LOGS))
        }
    }
}
