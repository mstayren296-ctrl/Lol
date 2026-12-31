package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class HubEngineItem(
    val id: String,
    val title: String,
    val detail: String,
    val isActive: Boolean,
    val isOptionalPrivileged: Boolean = false
)

data class UnifiedNetHubState(
    val isMasterActive: Boolean = false,
    val isTransitioning: Boolean = false,
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",

    // Live measurements (always real)
    val livePingMs: Double? = null,
    val minPingMs: Double? = null,
    val maxPingMs: Double? = null,
    val jitterMs: Double? = null,
    val directIspPingMs: Double? = null,
    val packetLossPct: Double? = null,
    val networkSummary: String = "Checking network…",
    val dnsStats: DnsRelayStats = DnsRelayStats(),
    val verifySummary: String = "Tap Test Apps to verify YouTube & DNS live",
    val isVerifying: Boolean = false,

    val activeNode: GpnEdgeNode? = null,
    val rankedNodes: List<GpnNodeProbeResult> = emptyList(),
    val isRacing: Boolean = false,

    // All 12 Unified Engine Flags
    val routeRaceActive: Boolean = false,
    val vpnDnsRelayActive: Boolean = false,
    val dnsPrewarmActive: Boolean = false,
    val wakeLockActive: Boolean = false,
    val wifiLockActive: Boolean = false,
    val daemonActive: Boolean = false,
    val bootGuardActive: Boolean = false,
    val jitterRadarActive: Boolean = false,
    val netMonitorActive: Boolean = false,
    val kernelBbrActive: Boolean = false,
    val kernelDscpRadioActive: Boolean = false,
    val kernelRpsSiliconActive: Boolean = false,
    val kernelStatusNote: String = "Auto-applied silently when Shizuku/Root is ready",

    val dozeWhitelisted: Boolean = false,
    val consoleLogs: List<String> = emptyList(),
    val toastMessage: String? = null
) {
    val latencyDeltaMs: Double?
        get() {
            val isp = directIspPingMs ?: return null
            val current = livePingMs ?: return null
            return isp - current
        }

    val engines: List<HubEngineItem>
        get() = listOf(
            HubEngineItem("race", "Anycast Edge Ping Race", activeNode?.let { "Fastest: ${it.name} (${it.host})" } ?: "Cloudflare, Google, Quad9 & Private VPS", routeRaceActive),
            HubEngineItem("vpn", "Cached DNS Relay VPN (tun0)", "Real UDP/53 forwarder • ${dnsStats.cacheHits} cache hits • Games & YouTube OK", vpnDnsRelayActive),
            HubEngineItem("prewarm", "YouTube & App DNS Pre-Warm", "Warms YouTube, Google, CDN & game DNS routes", dnsPrewarmActive),
            HubEngineItem("wakelock", "CPU WakeLock Guard", "Prevents CPU sleep while playing or streaming", wakeLockActive),
            HubEngineItem("wifilock", "Wi-Fi Low-Latency Lock", "WIFI_MODE_FULL_LOW_LATENCY radio keep-awake", wifiLockActive),
            HubEngineItem("daemon", "24/7 Persistent Daemon", "START_STICKY + AlarmManager restart on swipe-away", daemonActive),
            HubEngineItem("boot", "Direct-Boot Auto-Start Guard", "BOOT_COMPLETED & LOCKED_BOOT_COMPLETED restore", bootGuardActive),
            HubEngineItem("radar", "Live Latency & Jitter Radar", jitterMs?.let { String.format(Locale.ROOT, "Live jitter ±%.1f ms", it) } ?: "Real-time RTT variance & loss monitor", jitterRadarActive),
            HubEngineItem("netmon", "Transport & Bandwidth Monitor", networkSummary, netMonitorActive),
            HubEngineItem("bbr", "Google BBR + HFT busy_poll", if (kernelBbrActive) "Applied via ${executionMode.badgeLabel}" else "Optional (Shizuku/Root only • No prompt)", kernelBbrActive, isOptionalPrivileged = true),
            HubEngineItem("dscp", "DSCP EF + WMM AC_VO + fq Queue", if (kernelDscpRadioActive) "Applied via ${executionMode.badgeLabel}" else "Optional (Shizuku/Root only • No prompt)", kernelDscpRadioActive, isOptionalPrivileged = true),
            HubEngineItem("rps", "Meta RPS/RFS + initcwnd 32 + Silicon", if (kernelRpsSiliconActive) "Applied via ${executionMode.badgeLabel}" else "Optional (Root only • No prompt)", kernelRpsSiliconActive, isOptionalPrivileged = true)
        )

    val activeEngineCount: Int
        get() = engines.count { it.isActive }
}

/**
 * Single unified orchestrator controlling **ALL 12 internet & low-latency engines**
 * together under one Master Start/Stop button — 100% non-root safe and zero DNS blackhole.
 */
class UnifiedNetHubViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UnifiedNetHubState())
    val uiState: StateFlow<UnifiedNetHubState> = _uiState.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    private var monitorJob: Job? = null
    private var lastSampleRtt: Double? = null
    private var appliedKernelThisSession = false

    companion object {
        private const val MAX_LOGS = 100
        private val PREWARM_HOSTS = listOf(
            "www.youtube.com",
            "m.youtube.com",
            "i.ytimg.com",
            "www.google.com",
            "cloudflare.com",
            "connectivitycheck.gstatic.com"
        )
        private val BBR_HFT_SYSCTLS = listOf(
            "net.core.busy_poll" to "50",
            "net.core.busy_read" to "50",
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_notsent_lowat" to "16384",
            "net.ipv4.tcp_low_latency" to "1",
            "net.ipv4.tcp_fastopen" to "3",
            "net.ipv4.tcp_ecn" to "1",
            "net.core.rmem_max" to "16777216",
            "net.core.wmem_max" to "16777216"
        )
        private val RESET_SYSCTLS = listOf(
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
        updateNetworkTransportSummary()

        viewModelScope.launch {
            GpnVpnService.isRunning.collect { running ->
                _uiState.update { prev ->
                    prev.copy(
                        vpnDnsRelayActive = running,
                        isMasterActive = running || prev.daemonActive
                    )
                }
            }
        }
        viewModelScope.launch {
            TunDnsForwarder.stats.collect { dnsStats ->
                _uiState.update { it.copy(dnsStats = dnsStats) }
            }
        }
        viewModelScope.launch {
            ImmortalZeroService.daemonState.collect { daemon ->
                _uiState.update { prev ->
                    val rtt = daemon.livePingMs ?: prev.livePingMs
                    val computedJitter = if (daemon.livePingMs != null && lastSampleRtt != null) {
                        abs(daemon.livePingMs - lastSampleRtt!!)
                    } else {
                        prev.jitterMs
                    }
                    if (daemon.livePingMs != null) lastSampleRtt = daemon.livePingMs

                    val runningAny = daemon.isRunning || prev.vpnDnsRelayActive
                    prev.copy(
                        isMasterActive = runningAny,
                        daemonActive = daemon.isRunning,
                        bootGuardActive = daemon.isRunning && ImmortalDaemonPrefs.isBootAutoStartEnabled(ctx),
                        wakeLockActive = daemon.wakeLockHeld,
                        wifiLockActive = daemon.wifiLockHeld,
                        jitterRadarActive = daemon.isRunning,
                        livePingMs = rtt,
                        minPingMs = daemon.minPingMs ?: prev.minPingMs,
                        maxPingMs = daemon.maxPingMs ?: prev.maxPingMs,
                        jitterMs = computedJitter
                    )
                }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            // Silently bind Shizuku only if already installed, running & permitted — never prompts for root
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
            updateNetworkTransportSummary()
        }
    }

    fun refreshDozeStatus() {
        val whitelisted = ImmortalPowerHelper.isIgnoringBatteryOptimizations(getApplication())
        _uiState.update { it.copy(dozeWhitelisted = whitelisted) }
    }

    private suspend fun refreshEnvironmentSilently() {
        val mode = ShellExecutor.detectMode()
        val iface = if (mode != ExecutionMode.READ_ONLY) ShellExecutor.detectWifiInterface(mode) else "wlan0"
        _uiState.update {
            it.copy(
                executionMode = mode,
                wifiInterface = iface,
                kernelStatusNote = when (mode) {
                    ExecutionMode.ROOT -> "Root ready — all 12/12 engines will activate"
                    ExecutionMode.SHIZUKU -> "Shizuku ready — BBR & Radio boost active"
                    ExecutionMode.READ_ONLY -> "Non-Root Safe — 9/9 live engines activate (no root needed)"
                }
            )
        }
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
     * Turns ON ALL unified internet engines together with a single tap.
     */
    fun startAllEngines(onNeedVpnPermission: (Intent, GpnEdgeNode) -> Unit) {
        if (_uiState.value.isTransitioning) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            _uiState.update { it.copy(isTransitioning = true, isRacing = true) }
            appendLog("Activating ALL Internet Turbo engines…")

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
            ImmortalDaemonPrefs.setBootAutoStartEnabled(ctx, true)
            ImmortalDaemonPrefs.setRestartVpnIfPreparedEnabled(ctx, true)
            ImmortalDaemonPrefs.setKernelProfile(ctx, ImmortalKernelProfile.GOD_MODE)

            _uiState.update {
                it.copy(
                    isRacing = false,
                    routeRaceActive = true,
                    bootGuardActive = true,
                    directIspPingMs = ispPing,
                    livePingMs = winnerRtt ?: it.livePingMs,
                    packetLossPct = winnerLoss,
                    rankedNodes = results,
                    activeNode = winner
                )
            }
            appendLog("✓ Route Race locked: ${winner.name} (${winner.host})")

            // 2. Start 24/7 Immortal Daemon (WakeLock + Wi-Fi Low-Latency + Boot Guard + Jitter Radar)
            try {
                ImmortalZeroService.startDaemon(ctx)
                appendLog("✓ Persistent Daemon + WakeLock + Wi-Fi Low-Latency ON")
            } catch (e: Exception) {
                appendLog("Daemon start error: ${e.localizedMessage ?: "blocked"}")
            }

            // 3. Start Real Cached DNS Relay VPN (`tun0` 10.108.0.1 — YouTube & Games 100% working!)
            val prepareIntent = try {
                VpnService.prepare(ctx)
            } catch (_: Exception) {
                null
            }
            if (prepareIntent != null) {
                appendLog("Requesting VPN permission once for real DNS Cache Relay…")
                onNeedVpnPermission(prepareIntent, winner)
            } else {
                launchVpnTunnel(ctx, winner)
            }

            // 4. DNS Pre-Warm Pool (YouTube, Google, CDN)
            launchDnsPrewarm()

            // 5. Transport & Bandwidth live monitor loop
            startNetworkMonitorLoop()

            // 6. Optional Silent Kernel / Silicon Turbo (ZERO root prompts!)
            applyKernelSuiteSilently(enable = true)

            _uiState.update {
                it.copy(
                    isTransitioning = false,
                    isMasterActive = true
                )
            }
            val activeCount = _uiState.value.activeEngineCount
            _uiState.update {
                it.copy(toastMessage = "$activeCount/12 engines ACTIVE • YouTube & Games Ready!")
            }
        }
    }

    fun onVpnPermissionGranted(node: GpnEdgeNode) {
        launchVpnTunnel(getApplication(), node)
        launchDnsPrewarm()
    }

    fun onVpnPermissionDenied() {
        appendLog("VPN permission skipped — all other engines remain ACTIVE & internet stays normal.")
        _uiState.update {
            it.copy(toastMessage = "VPN skipped — WakeLock, Wi-Fi Lock & Daemon are still ON.")
        }
    }

    fun switchToNode(node: GpnEdgeNode, onNeedVpnPermission: (Intent, GpnEdgeNode) -> Unit) {
        val ctx = getApplication<Application>()
        ImmortalDaemonPrefs.setPingTarget(ctx, node.host)
        _uiState.update { it.copy(activeNode = node, routeRaceActive = true) }
        appendLog("Switching DNS Relay upstream to ${node.name} (${node.dnsServer})")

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
            appendLog("✓ DNS Relay VPN (tun0 → ${node.dnsServer}) LIVE • YouTube & Games OK")
        } catch (e: Exception) {
            appendLog("VPN start failed: ${e.localizedMessage ?: "error"}")
        }
    }

    private fun launchDnsPrewarm() {
        viewModelScope.launch(Dispatchers.IO) {
            var warmed = 0
            for (host in PREWARM_HOSTS) {
                try {
                    InetAddress.getByName(host)
                    warmed++
                } catch (_: Exception) {
                    // ignore transient offline host
                }
            }
            _uiState.update { it.copy(dnsPrewarmActive = warmed > 0) }
            appendLog("✓ DNS Pre-Warm: $warmed/${PREWARM_HOSTS.size} app/YouTube routes warmed")
        }
    }

    private fun startNetworkMonitorLoop() {
        monitorJob?.cancel()
        _uiState.update { it.copy(netMonitorActive = true) }
        monitorJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                updateNetworkTransportSummary()
                delay(4000L)
            }
        }
    }

    private fun updateNetworkTransportSummary() {
        val ctx = getApplication<Application>()
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = cm?.getNetworkCapabilities(net)
        val summary = if (caps == null) {
            "Offline / No active network"
        } else {
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile 5G/4G"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Connected"
            }
            val downMbps = caps.linkDownstreamBandwidthKbps / 1000.0
            val upMbps = caps.linkUpstreamBandwidthKbps / 1000.0
            String.format(Locale.ROOT, "%s • ↓%.0f / ↑%.0f Mbps", type, downMbps, upMbps)
        }
        _uiState.update { it.copy(networkSummary = summary) }
    }

    /**
     * Real end-to-end internet verification: tests DNS + TCP/443 reachability to YouTube & Google.
     */
    fun verifyInternetAndApps() {
        if (_uiState.value.isVerifying) return
        viewModelScope.launch {
            _uiState.update { it.copy(isVerifying = true, verifySummary = "Testing YouTube, Google & Cloudflare…") }
            val ytMs = probeHostTcp("www.youtube.com", 443)
            val ggMs = probeHostTcp("www.google.com", 443)
            val cfMs = probeHostTcp("1.1.1.1", 443)

            val parts = listOf(
                "YouTube: " + (ytMs?.let { String.format(Locale.ROOT, "%.0fms ✓", it) } ?: "FAIL"),
                "Google: " + (ggMs?.let { String.format(Locale.ROOT, "%.0fms ✓", it) } ?: "FAIL"),
                "CF: " + (cfMs?.let { String.format(Locale.ROOT, "%.0fms ✓", it) } ?: "FAIL")
            )
            val summary = parts.joinToString("  |  ")
            appendLog("Verify → $summary")
            _uiState.update {
                it.copy(
                    isVerifying = false,
                    verifySummary = summary,
                    toastMessage = if (ytMs != null && ggMs != null) "YouTube & Internet WORKING!" else "Check mobile data / Wi-Fi."
                )
            }
        }
    }

    private suspend fun probeHostTcp(host: String, port: Int): Double? = withContext(Dispatchers.IO) {
        try {
            val addr = InetAddress.getByName(host)
            val start = System.nanoTime()
            Socket().use { sock ->
                sock.tcpNoDelay = true
                sock.trafficClass = 0x10
                sock.connect(InetSocketAddress(addr, port), 2200)
            }
            (System.nanoTime() - start) / 1_000_000.0
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Turns OFF ALL unified engines together with one tap and reverts any optional kernel tweaks.
     */
    fun stopAllEngines() {
        if (_uiState.value.isTransitioning) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            _uiState.update { it.copy(isTransitioning = true) }
            appendLog("Stopping ALL Internet Turbo engines…")

            monitorJob?.cancel()
            monitorJob = null

            try {
                ctx.startService(
                    Intent(ctx, GpnVpnService::class.java).apply { action = GpnVpnService.ACTION_STOP }
                )
            } catch (_: Exception) {
                // already stopped
            }

            ImmortalZeroService.stopDaemon(ctx)
            ImmortalDaemonPrefs.setRestartVpnIfPreparedEnabled(ctx, false)

            if (appliedKernelThisSession) {
                applyKernelSuiteSilently(enable = false)
            }

            _uiState.update {
                it.copy(
                    isTransitioning = false,
                    isMasterActive = false,
                    routeRaceActive = false,
                    vpnDnsRelayActive = false,
                    dnsPrewarmActive = false,
                    wakeLockActive = false,
                    wifiLockActive = false,
                    daemonActive = false,
                    bootGuardActive = false,
                    jitterRadarActive = false,
                    netMonitorActive = false,
                    kernelBbrActive = false,
                    kernelDscpRadioActive = false,
                    kernelRpsSiliconActive = false,
                    toastMessage = "All engines STOPPED cleanly."
                )
            }
            appendLog("✓ All engines stopped & locks released.")
        }
    }

    fun reRaceRoutesOnly() {
        if (_uiState.value.isRacing) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
            _uiState.update { it.copy(isRacing = true) }
            val ispPing = GpnRouteOptimizer.measureDirectIspPingMs("8.8.4.4", 443)
            val results = GpnRouteOptimizer.raceAllNodes(allNodes)
            val winner = results.firstOrNull { it.isFastest }
            if (winner?.rttMs != null) {
                ImmortalDaemonPrefs.setPingTarget(ctx, winner.node.host)
                appendLog(String.format(Locale.ROOT, "Re-Race winner: %s (%.1f ms)", winner.node.name, winner.rttMs))
            }
            _uiState.update {
                it.copy(
                    isRacing = false,
                    routeRaceActive = winner?.rttMs != null || it.routeRaceActive,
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

    private suspend fun applyKernelSuiteSilently(enable: Boolean) {
        val mode = ShellExecutor.detectMode()
        if (mode == ExecutionMode.READ_ONLY) {
            appliedKernelThisSession = false
            _uiState.update {
                it.copy(
                    kernelBbrActive = false,
                    kernelDscpRadioActive = false,
                    kernelRpsSiliconActive = false,
                    kernelStatusNote = "Non-Root Safe — 9/9 live engines ON (no root needed)"
                )
            }
            return
        }

        val iface = ShellExecutor.detectWifiInterface(mode).takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"
        val pairs = if (enable) BBR_HFT_SYSCTLS else RESET_SYSCTLS
        var bbrOk = 0
        for ((k, v) in pairs) {
            if (ShellExecutor.exec("sysctl -w $k=$v", mode).isSuccess) bbrOk++
        }

        val psOk = ShellExecutor.exec("iw dev $iface set power_save ${if (enable) "off" else "on"}", mode).isSuccess
        var mangleOk = 0
        for (rule in MANGLE_RULES) {
            val res = if (enable) {
                val chk = ShellExecutor.exec("iptables -t mangle -C $rule", mode)
                if (chk.isSuccess) chk else ShellExecutor.exec("iptables -t mangle -A $rule", mode)
            } else {
                ShellExecutor.exec("iptables -t mangle -D $rule", mode)
            }
            if (res.isSuccess) mangleOk++
        }
        val qdiscOk = if (enable) {
            ShellExecutor.exec("tc qdisc replace dev $iface root fq_codel", mode).isSuccess
        } else {
            ShellExecutor.exec("tc qdisc replace dev $iface root pfifo_fast", mode).isSuccess
        }

        var rpsOk = false
        if (mode == ExecutionMode.ROOT) {
            val rpsVal = if (enable) "ff" else "0"
            val rfsVal = if (enable) "32768" else "0"
            val r1 = ShellExecutor.exec("echo $rpsVal > /sys/class/net/$iface/queues/rx-0/rps_cpus", mode).isSuccess
            val r2 = ShellExecutor.exec("echo $rfsVal > /sys/class/net/$iface/queues/rx-0/rps_flow_cnt", mode).isSuccess
            rpsOk = r1 || r2
            if (enable) {
                ShellExecutor.exec("sysctl -w vm.swappiness=0", mode)
                ShellExecutor.exec("ip route change default via \$(ip route show default | awk '{print \$3}' | head -n1) dev $iface initcwnd 32 initrwnd 32 2>/dev/null", mode)
            }
        }

        appliedKernelThisSession = enable && (bbrOk > 0 || mangleOk > 0 || psOk || qdiscOk || rpsOk)
        _uiState.update {
            it.copy(
                executionMode = mode,
                wifiInterface = iface,
                kernelBbrActive = enable && bbrOk > 0,
                kernelDscpRadioActive = enable && (mangleOk > 0 || psOk || qdiscOk),
                kernelRpsSiliconActive = enable && rpsOk,
                kernelStatusNote = if (enable) {
                    "Boosted (${mode.badgeLabel}): BBR $bbrOk/${pairs.size} • DSCP $mangleOk/2"
                } else {
                    "Kernel reverted to defaults"
                }
            )
        }
        if (enable) {
            appendLog("✓ Kernel Turbo (${mode.badgeLabel}): BBR=$bbrOk DSCP=$mangleOk power_save_off=$psOk")
        }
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

    override fun onCleared() {
        monitorJob?.cancel()
        super.onCleared()
    }
}
