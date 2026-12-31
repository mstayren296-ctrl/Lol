package com.example

import android.app.Application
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

data class GpnUiState(
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val shizukuPromptAvailable: Boolean = false,
    val isRacing: Boolean = false,
    val isApplyingKernel: Boolean = false,

    // Race & Route Comparison Proof (real measurements only)
    val directIspPingMs: Double? = null,
    val gpnActivePingMs: Double? = null,
    val packetLossPct: Double? = null,
    val raceStatusNote: String = "Tap RACE & CONNECT to benchmark live Anycast Edge routes",
    val rankedNodes: List<GpnNodeProbeResult> = emptyList(),
    val selectedNode: GpnEdgeNode? = null,

    // Tunnel State
    val vpnRunning: Boolean = false,
    val activeTunnelLabel: String = "Not Connected",
    val tunnelStatusNote: String = "GPN Tunnel: Standby",

    // HFT Kernel Overdrive
    val kernelBoostActive: Boolean = false,
    val kernelBoostNote: String = "busy_poll=50 • BBR • notsent_lowat • DSCP EF / AC_VO: default",

    // Console Logs
    val consoleLogs: List<String> = emptyList(),
    val toastMessage: String? = null
) {
    /** Real measured difference (positive = ms saved, negative = slower). */
    val latencyDeltaMs: Double?
        get() {
            val isp = directIspPingMs ?: return null
            val gpn = gpnActivePingMs ?: return null
            return isp - gpn
        }
}

class GpnViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(GpnUiState())
    val uiState: StateFlow<GpnUiState> = _uiState.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    companion object {
        private const val MAX_LOGS = 100
        private val GPN_SYSCTLS = listOf(
            "net.core.busy_poll" to "50",
            "net.core.busy_read" to "50",
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_notsent_lowat" to "16384"
        )
        private val GPN_MANGLE_RULES = listOf(
            "OUTPUT -p udp --dport 1:65535 -j DSCP --set-dscp-class EF",
            "OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8"
        )
        private val FALLBACK_SYSCTLS = mapOf(
            "net.core.busy_poll" to "0",
            "net.core.busy_read" to "0",
            "net.ipv4.tcp_congestion_control" to "cubic",
            "net.ipv4.tcp_notsent_lowat" to "4294967295"
        )
    }

    init {
        viewModelScope.launch {
            GpnVpnService.isRunning.collect { running ->
                _uiState.update { it.copy(vpnRunning = running) }
            }
        }
        viewModelScope.launch {
            GpnVpnService.activeNodeLabel.collect { lbl ->
                _uiState.update { it.copy(activeTunnelLabel = lbl) }
            }
        }
        viewModelScope.launch {
            GpnVpnService.tunnelStatus.collect { status ->
                _uiState.update { it.copy(tunnelStatusNote = status) }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                ShellExecutor.isShizukuInstalledAndRunning() &&
                ShellExecutor.hasShizukuPermission()
            ) {
                ShellExecutor.bindShizukuIfPermitted { ready ->
                    if (ready) viewModelScope.launch { refreshPrivilege() }
                }
            }
            refreshPrivilege()
            loadNodeListWithoutProbe()
        }
    }

    fun refreshPrivilege() {
        viewModelScope.launch {
            val mode = ShellExecutor.detectMode()
            val promptShizuku = mode == ExecutionMode.READ_ONLY &&
                ShellExecutor.isShizukuInstalledAndRunning() &&
                !ShellExecutor.hasShizukuPermission()
            val iface = ShellExecutor.detectWifiInterface(mode)
            _uiState.update {
                it.copy(
                    executionMode = mode,
                    wifiInterface = iface,
                    shizukuPromptAvailable = promptShizuku
                )
            }
            appendLog("Mode: ${mode.badgeLabel} • iface=$iface")
        }
    }

    fun requestShizukuPermission() = ShellExecutor.requestShizukuPermission()

    private fun loadNodeListWithoutProbe() {
        val ctx = getApplication<Application>()
        val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
        val placeholderResults = allNodes.map { GpnNodeProbeResult(it, rttMs = null, lossPct = 0.0) }
        _uiState.update {
            it.copy(
                rankedNodes = placeholderResults,
                selectedNode = it.selectedNode ?: allNodes.firstOrNull()
            )
        }
    }

    fun addPrivateRelay(label: String, hostPort: String) {
        val ctx = getApplication<Application>()
        val res = GpnRouteOptimizer.addPrivateNode(ctx, label, hostPort)
        res.onSuccess { node ->
            appendLog("Added private relay: ${node.name} (${node.host}:${node.port})")
            loadNodeListWithoutProbe()
            _uiState.update { it.copy(selectedNode = node, toastMessage = "Private relay added.") }
        }.onFailure { err ->
            _uiState.update { it.copy(toastMessage = err.localizedMessage ?: "Invalid relay address.") }
        }
    }

    fun removePrivateRelay(nodeId: String) {
        val ctx = getApplication<Application>()
        GpnRouteOptimizer.removePrivateNode(ctx, nodeId)
        appendLog("Removed private relay node.")
        loadNodeListWithoutProbe()
        _uiState.update { it.copy(toastMessage = "Private relay removed.") }
    }

    fun selectNode(node: GpnEdgeNode) {
        _uiState.update { it.copy(selectedNode = node) }
    }

    /**
     * Runs the simultaneous **Parallel Ping Race** across all Edge Relay nodes + measures
     * baseline Direct ISP Ping. Optionally invokes [onWinnerReady] to connect the GPN tunnel.
     */
    fun runPingRace(connectOnWin: Boolean = false, onWinnerReady: ((GpnEdgeNode) -> Unit)? = null) {
        if (_uiState.value.isRacing) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
            _uiState.update {
                it.copy(isRacing = true, raceStatusNote = "Racing ${allNodes.size} Edge Relay nodes in parallel…")
            }
            appendLog("Starting parallel ping race across ${allNodes.size} nodes…")

            val ispPing = GpnRouteOptimizer.measureDirectIspPingMs("8.8.4.4", 443)
            val results = GpnRouteOptimizer.raceAllNodes(allNodes)
            val winner = results.firstOrNull { it.isFastest } ?: results.firstOrNull()

            if (winner?.rttMs != null) {
                appendLog(
                    String.format(
                        Locale.ROOT,
                        "Winner: %s (%.1f ms, loss=%.0f%%) • ISP baseline: %s",
                        winner.node.name,
                        winner.rttMs,
                        winner.lossPct,
                        ispPing?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "n/a"
                    )
                )
            } else {
                appendLog("No nodes responded — check internet connectivity.")
            }

            _uiState.update {
                it.copy(
                    isRacing = false,
                    directIspPingMs = ispPing,
                    gpnActivePingMs = winner?.rttMs,
                    packetLossPct = winner?.lossPct,
                    rankedNodes = results,
                    selectedNode = winner?.node ?: it.selectedNode,
                    raceStatusNote = if (winner?.rttMs != null) {
                        "Fastest Route: ${winner.node.name} (${String.format(Locale.ROOT, "%.1f ms", winner.rttMs)})"
                    } else {
                        "Race completed — no reachable edge nodes"
                    }
                )
            }

            if (connectOnWin && winner != null) {
                onWinnerReady?.invoke(winner.node)
            }
        }
    }

    /**
     * Applies the HFT Kernel & Wi-Fi Radio Overdrive underneath the GPN tunnel (Root/Shizuku).
     */
    fun applyKernelOverdrive(enable: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = _uiState.value.wifiInterface.takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"
        if (mode == ExecutionMode.READ_ONLY) {
            val msg = "Root (su) or Shizuku ADB needed for kernel stack underneath GPN."
            appendLog(msg)
            _uiState.update { it.copy(kernelBoostNote = msg, toastMessage = msg) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isApplyingKernel = true) }
            var okCount = 0
            for ((key, value) in GPN_SYSCTLS) {
                val target = if (enable) value else (FALLBACK_SYSCTLS[key] ?: value)
                val res = ShellExecutor.exec("sysctl -w $key=$target", mode)
                if (res.isSuccess) okCount++
                appendLog("$ sysctl -w $key=$target (rc=${res.exitCode})")
            }

            val psCmd = "iw dev $iface set power_save ${if (enable) "off" else "on"}"
            val psRes = ShellExecutor.exec(psCmd, mode)
            appendLog("$ $psCmd (rc=${psRes.exitCode})")

            var ruleOk = 0
            for (rule in GPN_MANGLE_RULES) {
                val res = if (enable) {
                    val exists = ShellExecutor.exec("iptables -t mangle -C $rule", mode)
                    if (exists.isSuccess) exists else ShellExecutor.exec("iptables -t mangle -A $rule", mode)
                } else {
                    ShellExecutor.exec("iptables -t mangle -D $rule", mode)
                }
                if (res.isSuccess) ruleOk++
                appendLog("$ iptables -t mangle ${if (enable) "-A" else "-D"} $rule (rc=${res.exitCode})")
            }

            val note = if (enable) {
                "ACTIVE: $okCount/4 sysctls • $ruleOk/2 DSCP/AC_VO • power_save ${if (psRes.isSuccess) "OFF" else "locked"}"
            } else {
                "Kernel & Wi-Fi restored to factory defaults"
            }
            _uiState.update {
                it.copy(
                    isApplyingKernel = false,
                    kernelBoostActive = enable && (okCount > 0 || ruleOk > 0 || psRes.isSuccess),
                    kernelBoostNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private fun appendLog(line: String) {
        val stamped = "[${timeFmt.format(Date())}] $line"
        _uiState.update { state ->
            state.copy(consoleLogs = (state.consoleLogs + stamped).takeLast(MAX_LOGS))
        }
    }
}
