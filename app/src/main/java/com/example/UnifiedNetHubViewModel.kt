package com.example

import android.app.Application
import android.content.Intent
import android.net.VpnService
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

data class UnifiedHubUiState(
    val master: UnifiedMasterState = UnifiedMasterState(),
    val rankedNodes: List<GpnNodeProbeResult> = emptyList(),
    val isRacing: Boolean = false,
    val isVerifying: Boolean = false,
    val verifySummary: String = "Tap Test Apps to verify YouTube, Google & Cloudflare",
    val dozeWhitelisted: Boolean = false,
    val inspectorExpanded: Boolean = true,
    val toastMessage: String? = null
)

/**
 * Clean ViewModel driving the single centralized [UnifiedMasterForegroundService].
 * Zero conflicting VpnServices, zero background daemons fighting each other, 100% No-Root.
 */
class UnifiedNetHubViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UnifiedHubUiState())
    val uiState: StateFlow<UnifiedHubUiState> = _uiState.asStateFlow()

    init {
        loadNodesWithoutProbe()
        refreshDozeStatus()

        viewModelScope.launch {
            UnifiedMasterForegroundService.masterState.collect { st ->
                _uiState.update { it.copy(master = st) }
            }
        }
    }

    fun refreshDozeStatus() {
        val whitelisted = ImmortalPowerHelper.isIgnoringBatteryOptimizations(getApplication())
        _uiState.update { it.copy(dozeWhitelisted = whitelisted) }
    }

    fun toggleInspectorExpanded() {
        _uiState.update { it.copy(inspectorExpanded = !it.inspectorExpanded) }
    }

    private fun loadNodesWithoutProbe() {
        val ctx = getApplication<Application>()
        val nodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
        _uiState.update {
            it.copy(rankedNodes = nodes.map { n -> GpnNodeProbeResult(n, rttMs = null, lossPct = 0.0) })
        }
    }

    /**
     * Races Anycast DNS nodes in parallel, then launches the single [UnifiedMasterForegroundService]
     * so all 19 engines (7 core + 12 classic) start together cleanly and never conflict.
     */
    fun startUnifiedEngine(onNeedVpnPermission: (Intent, GpnEdgeNode) -> Unit) {
        if (_uiState.value.master.isTransitioning) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
            _uiState.update { it.copy(isRacing = true) }

            val results = GpnRouteOptimizer.raceAllNodes(allNodes)
            val winner = results.firstOrNull { it.isFastest }?.node
                ?: results.firstOrNull()?.node
                ?: GpnRouteOptimizer.DEFAULT_EDGE_NODES.first()

            _uiState.update { it.copy(isRacing = false, rankedNodes = results) }

            val prepareIntent = try {
                VpnService.prepare(ctx)
            } catch (_: Exception) {
                null
            }
            if (prepareIntent != null) {
                onNeedVpnPermission(prepareIntent, winner)
            } else {
                launchMasterService(winner)
            }
        }
    }

    fun onVpnPermissionGranted(node: GpnEdgeNode) {
        launchMasterService(node)
    }

    fun onVpnPermissionDenied() {
        _uiState.update {
            it.copy(toastMessage = "VPN permission is required to start the unified TUN engine.")
        }
    }

    private fun launchMasterService(node: GpnEdgeNode) {
        val ctx = getApplication<Application>()
        UnifiedMasterForegroundService.start(
            context = ctx,
            upstreamDns = node.dnsServer,
            upstreamName = node.name
        )
        _uiState.update {
            it.copy(toastMessage = "Starting all 19/19 engines (${node.name})…")
        }
    }

    fun stopUnifiedEngine() {
        UnifiedMasterForegroundService.stop(getApplication())
        _uiState.update {
            it.copy(toastMessage = "Stopping all 19 engines cleanly…")
        }
    }

    fun switchUpstreamNode(node: GpnEdgeNode, onNeedVpnPermission: (Intent, GpnEdgeNode) -> Unit) {
        val ctx = getApplication<Application>()
        if (!_uiState.value.master.isRunning) {
            val prepareIntent = try {
                VpnService.prepare(ctx)
            } catch (_: Exception) {
                null
            }
            if (prepareIntent != null) {
                onNeedVpnPermission(prepareIntent, node)
            } else {
                launchMasterService(node)
            }
        } else {
            UnifiedMasterForegroundService.switchUpstreamDns(ctx, node.dnsServer, node.name)
            _uiState.update { it.copy(toastMessage = "Switched DNS upstream → ${node.name}") }
        }
    }

    fun reRaceNodes() {
        if (_uiState.value.isRacing) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val allNodes = GpnRouteOptimizer.loadPrivateNodes(ctx) + GpnRouteOptimizer.DEFAULT_EDGE_NODES
            _uiState.update { it.copy(isRacing = true) }
            val results = GpnRouteOptimizer.raceAllNodes(allNodes)
            val winner = results.firstOrNull { it.isFastest }
            _uiState.update {
                it.copy(
                    isRacing = false,
                    rankedNodes = results,
                    toastMessage = winner?.rttMs?.let { rtt ->
                        String.format(Locale.ROOT, "Fastest: %s (%.1f ms)", winner.node.name, rtt)
                    } ?: "Ping race finished."
                )
            }
        }
    }

    fun verifyInternetAndApps() {
        if (_uiState.value.isVerifying) return
        viewModelScope.launch {
            _uiState.update { it.copy(isVerifying = true, verifySummary = "Testing YouTube, Google & Cloudflare…") }
            val yt = probeTcp("www.youtube.com", 443)
            val gg = probeTcp("www.google.com", 443)
            val cf = probeTcp("1.1.1.1", 443)
            val summary = listOf(
                "YouTube: " + (yt?.let { String.format(Locale.ROOT, "%.0fms ✓", it) } ?: "FAIL"),
                "Google: " + (gg?.let { String.format(Locale.ROOT, "%.0fms ✓", it) } ?: "FAIL"),
                "CF: " + (cf?.let { String.format(Locale.ROOT, "%.0fms ✓", it) } ?: "FAIL")
            ).joinToString("  |  ")

            _uiState.update {
                it.copy(
                    isVerifying = false,
                    verifySummary = summary,
                    toastMessage = if (yt != null && gg != null) "YouTube & Internet WORKING!" else "Check Wi-Fi / Mobile data."
                )
            }
        }
    }

    private suspend fun probeTcp(host: String, port: Int): Double? = withContext(Dispatchers.IO) {
        try {
            val addr = InetAddress.getByName(host)
            val start = System.nanoTime()
            Socket().use { sock ->
                sock.tcpNoDelay = true
                sock.trafficClass = 0xB8
                sock.connect(InetSocketAddress(addr, port), 2200)
            }
            (System.nanoTime() - start) / 1_000_000.0
        } catch (_: Exception) {
            null
        }
    }

    fun addPrivateRelay(label: String, hostPort: String) {
        val ctx = getApplication<Application>()
        GpnRouteOptimizer.addPrivateNode(ctx, label, hostPort)
            .onSuccess {
                loadNodesWithoutProbe()
                _uiState.update { st -> st.copy(toastMessage = "Private node added.") }
            }
            .onFailure { err ->
                _uiState.update { st -> st.copy(toastMessage = err.localizedMessage ?: "Invalid host:port") }
            }
    }

    fun removePrivateRelay(nodeId: String) {
        GpnRouteOptimizer.removePrivateNode(getApplication(), nodeId)
        loadNodesWithoutProbe()
        _uiState.update { it.copy(toastMessage = "Private node removed.") }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }
}
