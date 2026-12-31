package com.example

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

data class ApexRadarState(
    val pingMs: Double? = null,
    val avgPingMs: Double? = null,
    val jitterMs: Double? = null,
    val packetLossPct: Double = 0.0,
    val combinedDlMBs: Double = 0.0,
    val combinedUlMBs: Double = 0.0,
    val wifiFreqMhz: String = "—",
    val linkSpeedMbps: String = "—",
    val waveformSamples: List<Float> = emptyList()
)

data class ApexUiState(
    val activeTier: ApexTier = ApexTier.TIER_3_EDGE_VPN,
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val cellInterface: String = "rmnet_data0",
    val shizukuPromptAvailable: Boolean = false,
    val isEngagingAll: Boolean = false,
    val isRestoring: Boolean = false,

    // Live Radar & Apex Godmode Proof
    val radar: ApexRadarState = ApexRadarState(),
    val isBenchmarking: Boolean = false,
    val beforeProof: ApexBenchmarkSnapshot? = null,
    val afterProof: ApexBenchmarkSnapshot? = null,
    val proofStatusText: String = "Tap APEX PROOF to measure DNS, YouTube TTFB, Loss % & Burst MB/s",

    // Pillar 1: Google initcwnd 32 + HFT busy_poll + BBR + CAKE
    val initCwndEnabled: Boolean = false,
    val initCwndNote: String = "initcwnd 32 / initrwnd 32: default (10)",
    val hftGoogleStackEnabled: Boolean = false,
    val hftGoogleStackNote: String = "busy_poll=50 + BBR + notsent_lowat + ECN (13 sysctls): default",
    val qdiscEnabled: Boolean = false,
    val qdiscActiveAlgo: String = "pfifo_fast",
    val qdiscNote: String = "CAKE (auto fq_codel fallback): default",

    // Pillar 2: Dual-Radio Bonding + Meta RPS/RFS + IRQ
    val dualWanEnabled: Boolean = false,
    val dualWanNote: String = "Dual-Radio Multipath (Wi-Fi w=2 + Cell w=1): off (Root)",
    val metaRpsEnabled: Boolean = false,
    val metaRpsNote: String = "Meta 8-Core RPS (0xFF) & RFS (32768): default",
    val irqPinned: Boolean = false,
    val irqNote: String = "Wi-Fi IRQ Prime-Core Pin (0xF0): default (Root)",

    // Pillar 3: Active-App cgroup Isolation + DSCP EF / AC_VO + Direct DNS
    val appIsolationEnabled: Boolean = false,
    val appIsolationNote: String = "Background Freeze + Foreground RT Lock: idle",
    val frozenPackageCount: Int = 0,
    val dscpAcVoEnabled: Boolean = false,
    val dscpAcVoNote: String = "DSCP EF / WMM AC_VO (5 rules): default",
    val dnsNatEnabled: Boolean = false,
    val dnsNatNote: String = "Direct-DNS NAT → 1.1.1.1:53: off",

    // Pillar 4: Radio OC, Silicon performance, 0.0x UI & Non-Root Edge Relay
    val radioOcEnabled: Boolean = false,
    val radioOcNote: String = "Power-Save Kill + HT40: default",
    val txPowerAuto: Boolean = true,
    val txPowerDbm: Int = 26,
    val txPowerNote: String = "TX Amplifier: Auto (driver controlled)",
    val siliconUiEnabled: Boolean = false,
    val siliconUiNote: String = "CPU/GPU Perf + Swappiness=0 + 2MB I/O + 0.0x UI: default",
    val edgeRelayActive: Boolean = false,
    val edgeRelayNote: String = "Edge DNS Relay: Standby",

    // Console
    val isConsoleExpanded: Boolean = true,
    val consoleLogs: List<ApexLogEntry> = emptyList(),
    val toastMessage: String? = null
) {
    val activeModulesBadge: String
        get() {
            val active = mutableListOf<String>()
            if (initCwndEnabled) active.add("ICW32")
            if (hftGoogleStackEnabled) active.add("BBR+HFT")
            if (dualWanEnabled) active.add("DUAL-WAN")
            if (metaRpsEnabled) active.add("RPS")
            if (appIsolationEnabled) active.add("ISO-RT")
            if (dscpAcVoEnabled) active.add("AC_VO")
            if (edgeRelayActive) active.add("EDGE-1.1")
            return if (active.isEmpty()) "STANDBY" else active.joinToString(" • ")
        }
}

class ApexGodmodeViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ApexUiState())
    val uiState: StateFlow<ApexUiState> = _uiState.asStateFlow()

    private var radarJob: Job? = null
    private var logJob: Job? = null
    private var vpnStateJob: Job? = null
    private var lastCombinedBytes: Pair<Long, Long>? = null
    private var lastSampleTimeNs: Long = 0L

    private var savedSysctls: Map<String, String> = emptyMap()
    private var factorySnapshot: ApexFactorySnapshot? = null
    private val frozenPackages = mutableListOf<String>()
    private var boostedPid: Int? = null

    private val recentWaveform = ArrayDeque<Float>(40)
    private val recentRtts = ArrayDeque<Double>(30)
    private val recentPingResults = ArrayDeque<Boolean>(20)

    companion object {
        private const val MAX_LOGS = 200
        private const val MAX_WAVEFORM = 40
        private const val PING_TARGET = "1.1.1.1"
        private const val RADAR_INTERVAL_MS = 850L

        private val HFT_GOOGLE_SYSCTLS = listOf(
            "net.core.busy_poll" to "50",
            "net.core.busy_read" to "50",
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_notsent_lowat" to "16384",
            "net.ipv4.tcp_ecn" to "1",
            "net.ipv4.tcp_mtu_probing" to "1",
            "net.ipv4.tcp_slow_start_after_idle" to "0",
            "net.ipv4.tcp_fastopen" to "3",
            "net.core.netdev_max_backlog" to "262144",
            "net.core.rmem_max" to "134217728",
            "net.core.wmem_max" to "134217728",
            "net.ipv4.tcp_rmem" to "4096 262144 134217728",
            "net.ipv4.tcp_wmem" to "4096 262144 134217728"
        )

        private val MANGLE_RULES = listOf(
            "OUTPUT -p udp --dport 53 -j DSCP --set-dscp-class EF",
            "OUTPUT -p udp --dport 443 -j DSCP --set-dscp-class EF",
            "OUTPUT -p tcp --dport 443 -j DSCP --set-dscp-class EF",
            "OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8",
            "OUTPUT -p tcp --dport 1:65535 -j TOS --set-tos 0xb8"
        )

        private val DNS_NAT_RULES = listOf(
            "OUTPUT -p udp --dport 53 -j DNAT --to-destination 1.1.1.1:53",
            "OUTPUT -p tcp --dport 53 -j DNAT --to-destination 1.1.1.1:53"
        )

        private val FALLBACK_SYSCTLS = mapOf(
            "net.core.busy_poll" to "0",
            "net.core.busy_read" to "0",
            "net.ipv4.tcp_congestion_control" to "cubic",
            "net.ipv4.tcp_notsent_lowat" to "4294967295",
            "net.ipv4.tcp_ecn" to "2",
            "net.ipv4.tcp_mtu_probing" to "0",
            "net.ipv4.tcp_slow_start_after_idle" to "1",
            "net.ipv4.tcp_fastopen" to "1",
            "net.core.netdev_max_backlog" to "1000",
            "net.core.rmem_max" to "212992",
            "net.core.wmem_max" to "212992",
            "net.ipv4.tcp_rmem" to "4096 131072 6291456",
            "net.ipv4.tcp_wmem" to "4096 16384 4194304",
            "net.core.rps_sock_flow_entries" to "0",
            "vm.swappiness" to "60"
        )
    }

    init {
        logJob = viewModelScope.launch {
            ApexGodmodeBridge.logStream.collect { entry ->
                _uiState.update { state ->
                    state.copy(consoleLogs = (state.consoleLogs + entry).takeLast(MAX_LOGS))
                }
            }
        }
        vpnStateJob = viewModelScope.launch {
            ApexEdgeRelayVpnService.isRunning.collect { running ->
                _uiState.update { it.copy(edgeRelayActive = running) }
            }
        }
        viewModelScope.launch {
            ApexEdgeRelayVpnService.statusText.collect { note ->
                _uiState.update { it.copy(edgeRelayNote = note) }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                ApexGodmodeBridge.isShizukuRunning() &&
                ApexGodmodeBridge.hasShizukuPermission()
            ) {
                ApexGodmodeBridge.bindShizuku { ready ->
                    if (ready) viewModelScope.launch { refreshSystemState() }
                }
            }
            refreshSystemState()
        }
    }

    fun refreshSystemState() {
        viewModelScope.launch {
            val (tier, mode) = ApexGodmodeBridge.detectTier()
            val promptShizuku = mode == ExecutionMode.READ_ONLY &&
                ApexGodmodeBridge.isShizukuRunning() &&
                !ApexGodmodeBridge.hasShizukuPermission()
            val wifi = ApexGodmodeBridge.detectWifiInterface(mode)
            val cell = ApexGodmodeBridge.detectCellularInterface(mode)

            _uiState.update {
                it.copy(
                    activeTier = tier,
                    executionMode = mode,
                    wifiInterface = wifi,
                    cellInterface = cell,
                    shizukuPromptAvailable = promptShizuku
                )
            }

            ApexGodmodeBridge.emitInfo(
                message = "${tier.badgeLabel} • wifi=$wifi • cell=$cell",
                mode = mode
            )

            if (savedSysctls.isEmpty()) {
                val map = mutableMapOf<String, String>()
                val keys = HFT_GOOGLE_SYSCTLS.map { it.first } + listOf("net.core.rps_sock_flow_entries", "vm.swappiness")
                for (key in keys) {
                    val res = ApexGodmodeBridge.exec("sysctl -n $key", mode, silent = true)
                    val v = res.stdout.trim().replace(Regex("\\s+"), " ")
                    if (res.isSuccess && v.isNotEmpty()) map[key] = v
                }
                savedSysctls = map
            }

            if (factorySnapshot == null) {
                val snap = ApexGodmodeBridge.captureFactorySnapshot(wifi, mode)
                factorySnapshot = snap
                if (snap.irqNumbers.isNotEmpty()) {
                    _uiState.update {
                        it.copy(irqNote = "Detected IRQ ${snap.irqNumbers.joinToString(",")} • Ready to pin")
                    }
                }
            }
        }
    }

    fun requestShizukuPermission() = ApexGodmodeBridge.requestShizukuPermission()

    fun startRadar() {
        if (radarJob?.isActive == true) return
        radarJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val mode = _uiState.value.executionMode
                val wifi = safeIface(_uiState.value.wifiInterface)
                val cell = safeIface(_uiState.value.cellInterface, "rmnet_data0")

                val pingRes = ApexGodmodeBridge.exec("ping -c 1 -W 1 $PING_TARGET", mode, silent = true)
                val rtt = Regex("""time=([\d.]+)\s*ms""").find(pingRes.stdout)
                    ?.groupValues?.get(1)?.toDoubleOrNull()

                if (recentPingResults.size >= 20) recentPingResults.removeFirst()
                recentPingResults.addLast(rtt != null)
                val lossPct = if (recentPingResults.isNotEmpty()) {
                    (recentPingResults.count { !it } * 100.0) / recentPingResults.size
                } else 0.0

                val nowNs = System.nanoTime()
                val cur = ApexGodmodeBridge.readCombinedDualRadioBytes(wifi, cell, mode)
                var dlMBs = 0.0
                var ulMBs = 0.0
                val prev = lastCombinedBytes
                if (prev != null && cur != null && lastSampleTimeNs > 0L) {
                    val dt = ((nowNs - lastSampleTimeNs) / 1_000_000_000.0).coerceAtLeast(0.1)
                    dlMBs = ((cur.first - prev.first).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dt
                    ulMBs = ((cur.second - prev.second).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dt
                }
                if (cur != null) {
                    lastCombinedBytes = cur
                    lastSampleTimeNs = nowNs
                }

                var freq = _uiState.value.radar.wifiFreqMhz
                var speed = _uiState.value.radar.linkSpeedMbps
                if (tick % 2 == 0) {
                    val iwRes = ApexGodmodeBridge.exec("iw dev $wifi link", mode, silent = true)
                    Regex("""freq:\s*(\d+)""").find(iwRes.stdout)?.let { freq = "${it.groupValues[1]} MHz" }
                    Regex("""tx bitrate:\s*([\d.]+)\s*MBit/s""").find(iwRes.stdout)?.let {
                        val mbps = it.groupValues[1].toDoubleOrNull()
                        speed = if (mbps != null) "${mbps.toInt()} Mbps" else "${it.groupValues[1]} Mbps"
                    }
                }
                tick++

                if (recentWaveform.size >= MAX_WAVEFORM) recentWaveform.removeFirst()
                recentWaveform.addLast(rtt?.toFloat() ?: -1f)
                if (rtt != null) {
                    if (recentRtts.size >= 30) recentRtts.removeFirst()
                    recentRtts.addLast(rtt)
                }
                val avg = if (recentRtts.isNotEmpty()) recentRtts.average() else null
                val jit = computeJitter(recentRtts.toList())

                _uiState.update {
                    it.copy(
                        radar = ApexRadarState(
                            pingMs = rtt,
                            avgPingMs = avg,
                            jitterMs = jit,
                            packetLossPct = lossPct,
                            combinedDlMBs = dlMBs,
                            combinedUlMBs = ulMBs,
                            wifiFreqMhz = freq,
                            linkSpeedMbps = speed,
                            waveformSamples = recentWaveform.toList()
                        )
                    )
                }

                delay(RADAR_INTERVAL_MS)
            }
        }
    }

    fun stopRadar() {
        radarJob?.cancel()
        radarJob = null
    }

    private fun computeJitter(rtts: List<Double>): Double? {
        if (rtts.size < 2) return null
        var diffSum = 0.0
        for (i in 1 until rtts.size) diffSum += abs(rtts[i] - rtts[i - 1])
        return diffSum / (rtts.size - 1)
    }

    // ─── Apex Godmode Proof Benchmark ───

    fun runApexProofBenchmark() {
        if (_uiState.value.isBenchmarking) return
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBenchmarking = true,
                    proofStatusText = "Measuring DNS, YouTube TTFB, 5-ping loss % & 2x1.5MB burst…"
                )
            }
            ApexGodmodeBridge.emitInfo("Running Apex Godmode Proof benchmark…", mode, "apex.proof()")
            val snap = ApexGodmodeBridge.runApexProofBenchmark(mode)
            val hasBoosts = _uiState.value.let {
                it.initCwndEnabled || it.hftGoogleStackEnabled || it.qdiscEnabled ||
                    it.dualWanEnabled || it.metaRpsEnabled || it.dscpAcVoEnabled ||
                    it.dnsNatEnabled || it.radioOcEnabled || it.siliconUiEnabled || it.edgeRelayActive
            }
            _uiState.update { state ->
                val isBefore = state.beforeProof == null || (!hasBoosts && state.afterProof == null)
                ApexGodmodeBridge.emitInfo(
                    message = String.format(
                        Locale.ROOT,
                        "DNS=%.1fms | TTFB=%.1fms | Loss=%.1f%% | Burst=%.2f MB/s",
                        snap.dnsMs ?: -1.0,
                        snap.ttfbMs ?: -1.0,
                        snap.packetLossPct ?: -1.0,
                        snap.burstMBs ?: -1.0
                    ),
                    mode = mode,
                    tag = if (isBefore) "proof.before" else "proof.after"
                )
                state.copy(
                    isBenchmarking = false,
                    beforeProof = if (isBefore) snap else state.beforeProof,
                    afterProof = if (isBefore) state.afterProof else snap,
                    proofStatusText = snap.statusNote
                )
            }
        }
    }

    // ─── Pillar 1: Google initcwnd 32 + HFT busy_poll + BBR + CAKE ───

    fun setInitCwnd32Enabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required for ip route change initcwnd 32."
                ApexGodmodeBridge.emitInfo(msg, mode, "apex.initcwnd()")
                _uiState.update { it.copy(initCwndNote = msg, toastMessage = msg) }
                return@launch
            }
            val baseRoute = ApexGodmodeBridge.readDefaultRouteBase(mode) ?: factorySnapshot?.defaultRoute
            if (baseRoute.isNullOrBlank()) {
                val msg = "Active default IPv4 route not detected."
                _uiState.update { it.copy(initCwndNote = msg, toastMessage = msg) }
                return@launch
            }
            val cwnd = if (enabled) 32 else 10
            val res = ApexGodmodeBridge.exec("ip route change $baseRoute initcwnd $cwnd initrwnd $cwnd", mode)
            val note = if (res.isSuccess) {
                if (enabled) "ACTIVE: initcwnd 32 / initrwnd 32 instant-burst locked"
                else "Reverted routing window to standard initcwnd 10"
            } else {
                "Route update denied: ${res.stderr.ifBlank { "unsupported" }}"
            }
            _uiState.update {
                it.copy(
                    initCwndEnabled = if (res.isSuccess) enabled else it.initCwndEnabled,
                    initCwndNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setHftGoogleStackEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "sysctl -w net.core.busy_poll=50") { msg ->
                    _uiState.update { it.copy(hftGoogleStackNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            var failCount = 0
            for ((key, optVal) in HFT_GOOGLE_SYSCTLS) {
                val target = if (enabled) optVal else (savedSysctls[key] ?: FALLBACK_SYSCTLS[key] ?: optVal)
                val fmt = if (target.contains(" ")) "\"$target\"" else target
                if (ApexGodmodeBridge.exec("sysctl -w $key=$fmt", mode).isSuccess) okCount++ else failCount++
            }
            val note = when {
                enabled && failCount == 0 -> "ALL 13/13 HFT busy_poll + Google BBR + notsent_lowat ACTIVE"
                enabled && okCount > 0 -> "Applied $okCount/13 sysctl params ($failCount unsupported)"
                !enabled -> "Reverted HFT + Google stack to defaults"
                else -> "Kernel denied sysctl writes (Root/SELinux required)"
            }
            _uiState.update {
                it.copy(
                    hftGoogleStackEnabled = enabled && okCount > 0,
                    hftGoogleStackNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setCakeQdiscEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val cmd = if (enabled) "tc qdisc replace dev $wifi root cake"
            else "tc qdisc replace dev $wifi root pfifo_fast"
            if (!checkPrivileged(mode, cmd) { msg ->
                    _uiState.update { it.copy(qdiscNote = msg, toastMessage = msg) }
                }
            ) return@launch

            if (!enabled) {
                ApexGodmodeBridge.exec("tc qdisc replace dev $wifi root pfifo_fast", mode)
                _uiState.update {
                    it.copy(qdiscEnabled = false, qdiscActiveAlgo = "pfifo_fast", qdiscNote = "qdisc: pfifo_fast")
                }
                return@launch
            }
            val cakeRes = ApexGodmodeBridge.exec("tc qdisc replace dev $wifi root cake", mode)
            if (cakeRes.isSuccess) {
                val note = "CAKE Smart Queue ACTIVE on $wifi"
                _uiState.update { it.copy(qdiscEnabled = true, qdiscActiveAlgo = "cake", qdiscNote = note, toastMessage = note) }
                return@launch
            }
            val fqRes = ApexGodmodeBridge.exec("tc qdisc replace dev $wifi root fq_codel", mode)
            val note = if (fqRes.isSuccess) "FQ_CODEL fallback ACTIVE on $wifi (CAKE missing)"
            else "tc qdisc unavailable: ${fqRes.stderr.ifBlank { "not supported" }}"
            _uiState.update {
                it.copy(
                    qdiscEnabled = fqRes.isSuccess,
                    qdiscActiveAlgo = if (fqRes.isSuccess) "fq_codel" else "pfifo_fast",
                    qdiscNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Pillar 2: Dual-Radio Redundant Bonding + Meta RPS/RFS + IRQ ───

    fun setDualWanBondingEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        val cell = safeIface(_uiState.value.cellInterface, "rmnet_data0")
        val snap = factorySnapshot
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required for Dual-Radio multipath bonding."
                ApexGodmodeBridge.emitInfo(msg, mode, "apex.dualWan()")
                _uiState.update { it.copy(dualWanNote = msg, toastMessage = msg) }
                return@launch
            }
            if (enabled) {
                ApexGodmodeBridge.exec("settings put global mobile_data_always_on 1", mode)
                val r = ApexGodmodeBridge.exec(
                    "ip route replace default scope global nexthop dev $wifi weight 2 nexthop dev $cell weight 1",
                    mode
                )
                val note = if (r.isSuccess) "DUAL-WAN ACTIVE: $wifi (w=2) + $cell (w=1)"
                else "Multipath route unavailable (${r.stderr.ifBlank { "check cell link" }})"
                _uiState.update { it.copy(dualWanEnabled = r.isSuccess, dualWanNote = note, toastMessage = note) }
            } else {
                val orig = snap?.defaultRoute?.takeIf { it.startsWith("default ") }
                if (orig != null) ApexGodmodeBridge.exec("ip route replace $orig", mode)
                else ApexGodmodeBridge.exec("ip route replace default dev $wifi", mode)
                ApexGodmodeBridge.exec("settings put global mobile_data_always_on 0", mode)
                _uiState.update { it.copy(dualWanEnabled = false, dualWanNote = "Restored single-WAN routing") }
            }
        }
    }

    fun setMetaRpsRfsEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        val snap = factorySnapshot
        viewModelScope.launch {
            val rpsCpu = if (enabled) "ff" else (snap?.rpsCpus ?: "0")
            val rpsFlow = if (enabled) "32768" else (snap?.rpsFlowCnt ?: "0")
            val sockFlow = if (enabled) "32768" else (snap?.rpsSockFlowEntries ?: "0")
            if (!checkPrivileged(mode, "echo $rpsCpu > /sys/class/net/$wifi/queues/rx-0/rps_cpus") { msg ->
                    _uiState.update { it.copy(metaRpsNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = ApexGodmodeBridge.exec("echo $rpsCpu > /sys/class/net/$wifi/queues/rx-0/rps_cpus", mode)
            val r2 = ApexGodmodeBridge.exec("echo $rpsFlow > /sys/class/net/$wifi/queues/rx-0/rps_flow_cnt", mode)
            val r3 = ApexGodmodeBridge.exec("sysctl -w net.core.rps_sock_flow_entries=$sockFlow", mode)
            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess
            val note = when {
                ok && enabled -> "8-Core RPS (0xFF) + RFS (32768) ACTIVE on $wifi"
                ok -> "RPS / RFS reset to 0"
                else -> "Kernel denied RPS/RFS writes (Root required)"
            }
            _uiState.update { it.copy(metaRpsEnabled = if (ok) enabled else it.metaRpsEnabled, metaRpsNote = note, toastMessage = note) }
        }
    }

    fun setIrqPrimePinning(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required to pin /proc/irq smp_affinity."
                ApexGodmodeBridge.emitInfo(msg, mode, "apex.irqPin()")
                _uiState.update { it.copy(irqNote = msg, toastMessage = msg) }
                return@launch
            }
            val snap = factorySnapshot ?: ApexGodmodeBridge.captureFactorySnapshot(wifi, mode).also { factorySnapshot = it }
            if (snap.irqNumbers.isEmpty()) {
                val note = "No dedicated $wifi IRQ found in /proc/interrupts"
                _uiState.update { it.copy(irqNote = note, toastMessage = note) }
                return@launch
            }
            var okCount = 0
            for (irq in snap.irqNumbers) {
                val mask = if (enabled) "f0" else (snap.irqOriginalAffinity[irq] ?: "ff")
                if (ApexGodmodeBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode).isSuccess) okCount++
            }
            val ok = okCount > 0
            val note = if (ok && enabled) "IRQ ${snap.irqNumbers.joinToString(",")} PINNED → Prime Cores (0xF0)"
            else if (ok) "IRQ affinity restored"
            else "Kernel blocked smp_affinity write"
            _uiState.update { it.copy(irqPinned = if (ok) enabled else it.irqPinned, irqNote = note, toastMessage = note) }
        }
    }

    // ─── Pillar 3: Active-App cgroup Isolation + DSCP EF / AC_VO + Direct DNS ───

    fun setAppIsolationEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "am set-inactive <pkg> true") { msg ->
                    _uiState.update { it.copy(appIsolationNote = msg, toastMessage = msg) }
                }
            ) return@launch

            if (enabled) {
                val fgTarget = NexusKernelBridge.resolveRealtimeTarget("", mode)
                val bgPkgs = ApexGodmodeBridge.listBackgroundNoisePackages(
                    selfPackage = getApplication<Application>().packageName,
                    foregroundPackage = fgTarget?.processName,
                    mode = mode
                )
                frozenPackages.clear()
                for (pkg in bgPkgs) {
                    val r1 = ApexGodmodeBridge.exec("am set-inactive $pkg true", mode, silent = true)
                    val r2 = ApexGodmodeBridge.exec("cmd appops set $pkg RUN_IN_BACKGROUND ignore", mode, silent = true)
                    if (r1.isSuccess || r2.isSuccess) frozenPackages.add(pkg)
                }
                var rtLabel = ""
                if (mode == ExecutionMode.ROOT && fgTarget != null) {
                    val chrt = ApexGodmodeBridge.exec("chrt -f -p 99 ${fgTarget.pid}", mode)
                    ApexGodmodeBridge.exec("renice -n -20 -p ${fgTarget.pid}", mode)
                    if (chrt.isSuccess) {
                        boostedPid = fgTarget.pid
                        rtLabel = " + RT 99 on ${fgTarget.processName}"
                    }
                }
                val note = "Isolated ${frozenPackages.size} bg apps$rtLabel"
                ApexGodmodeBridge.emitInfo(note, mode, "apex.isolate()")
                _uiState.update {
                    it.copy(
                        appIsolationEnabled = frozenPackages.isNotEmpty() || boostedPid != null,
                        frozenPackageCount = frozenPackages.size,
                        appIsolationNote = note,
                        toastMessage = note
                    )
                }
            } else {
                for (pkg in frozenPackages) {
                    ApexGodmodeBridge.exec("am set-inactive $pkg false", mode, silent = true)
                    ApexGodmodeBridge.exec("cmd appops set $pkg RUN_IN_BACKGROUND allow", mode, silent = true)
                }
                val prevCount = frozenPackages.size
                frozenPackages.clear()
                boostedPid?.let { pid ->
                    if (mode == ExecutionMode.ROOT) {
                        ApexGodmodeBridge.exec("chrt -o -p 0 $pid", mode)
                        ApexGodmodeBridge.exec("renice -n 0 -p $pid", mode)
                    }
                    boostedPid = null
                }
                val note = "Unfroze $prevCount bg apps & restored SCHED_OTHER"
                _uiState.update {
                    it.copy(
                        appIsolationEnabled = false,
                        frozenPackageCount = 0,
                        appIsolationNote = note,
                        toastMessage = note
                    )
                }
            }
        }
    }

    fun setDscpAcVoEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "iptables -t mangle -A ${MANGLE_RULES.first()}") { msg ->
                    _uiState.update { it.copy(dscpAcVoNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for (rule in MANGLE_RULES) {
                if (enabled) {
                    val exists = ApexGodmodeBridge.exec("iptables -t mangle -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else ApexGodmodeBridge.exec("iptables -t mangle -A $rule", mode)
                    if (res.isSuccess) okCount++
                } else {
                    if (ApexGodmodeBridge.exec("iptables -t mangle -D $rule", mode).isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount == MANGLE_RULES.size -> "WMM AC_VO LOCKED • 5/5 DSCP EF rules active"
                enabled && okCount > 0 -> "Applied $okCount/${MANGLE_RULES.size} DSCP rules"
                !enabled -> "Global DSCP EF rules flushed"
                else -> "iptables mangle denied (Root required)"
            }
            _uiState.update {
                it.copy(dscpAcVoEnabled = enabled && okCount > 0, dscpAcVoNote = note, toastMessage = note)
            }
        }
    }

    fun setDnsNatEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "iptables -t nat -A ${DNS_NAT_RULES.first()}") { msg ->
                    _uiState.update { it.copy(dnsNatNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for (rule in DNS_NAT_RULES) {
                if (enabled) {
                    val exists = ApexGodmodeBridge.exec("iptables -t nat -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else ApexGodmodeBridge.exec("iptables -t nat -A $rule", mode)
                    if (res.isSuccess) okCount++
                } else {
                    if (ApexGodmodeBridge.exec("iptables -t nat -D $rule", mode).isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount > 0 -> "Direct-DNS NAT → 1.1.1.1:53 ($okCount/2 UDP+TCP)"
                !enabled -> "Direct-DNS NAT disabled"
                else -> "iptables nat denied (Root required)"
            }
            _uiState.update { it.copy(dnsNatEnabled = enabled && okCount > 0, dnsNatNote = note, toastMessage = note) }
        }
    }

    // ─── Pillar 4: Radio OC, Silicon Perf + 0.0x UI ───

    fun setRadioOverclockEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val psIw = if (enabled) "off" else "on"
            val psWpa = if (enabled) "0" else "1"
            val htVal = if (enabled) "1" else "0"
            if (!checkPrivileged(mode, "iw dev $wifi set power_save $psIw") { msg ->
                    _uiState.update { it.copy(radioOcNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = ApexGodmodeBridge.exec("iw dev $wifi set power_save $psIw", mode)
            val r2 = ApexGodmodeBridge.exec("wpa_cli -i $wifi set power_save $psWpa", mode)
            val r3 = ApexGodmodeBridge.exec("wpa_cli -i $wifi set ht40 $htVal", mode)
            if (r3.isSuccess) ApexGodmodeBridge.exec("wpa_cli -i $wifi reconfigure", mode)

            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess
            val note = if (ok && enabled) "Power-Save KILLED + HT40 ACTIVE on $wifi"
            else if (ok) "Power-Save & HT40 restored"
            else "Radio driver restricted: ${r1.stderr.ifBlank { r3.stderr }}"
            _uiState.update { it.copy(radioOcEnabled = if (ok) enabled else it.radioOcEnabled, radioOcNote = note, toastMessage = note) }
        }
    }

    fun onTxSliderChanged(dbm: Int) {
        _uiState.update { it.copy(txPowerDbm = dbm.coerceIn(15, 30)) }
    }

    fun applyTxPower(auto: Boolean, dbm: Int = _uiState.value.txPowerDbm) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        val clamped = dbm.coerceIn(15, 30)
        val mBm = clamped * 100
        viewModelScope.launch {
            val iwCmd = if (auto) "iw dev $wifi set txpower auto" else "iw dev $wifi set txpower fixed $mBm"
            if (!checkPrivileged(mode, iwCmd) { msg ->
                    _uiState.update { it.copy(txPowerNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = ApexGodmodeBridge.exec(iwCmd, mode)
            val ok = if (r1.isSuccess) true else {
                ApexGodmodeBridge.exec(
                    if (auto) "iwconfig $wifi txpower auto" else "iwconfig $wifi txpower $clamped",
                    mode
                ).isSuccess
            }
            val note = when {
                ok && auto -> "TX Amplifier: Auto (driver controlled)"
                ok -> "TX Amplifier: $clamped dBm ($mBm mBm) LOCKED"
                else -> "TX power locked by driver"
            }
            _uiState.update { it.copy(txPowerAuto = auto, txPowerDbm = clamped, txPowerNote = note, toastMessage = note) }
        }
    }

    fun setSiliconUiEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val snap = factorySnapshot
        viewModelScope.launch {
            if (!checkPrivileged(mode, "echo performance > cpu*/scaling_governor") { msg ->
                    _uiState.update { it.copy(siliconUiNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val cpuCmd = if (enabled) {
                "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo performance > \"\$f\"; done"
            } else {
                val restored = snap?.cpuGovernors?.entries?.joinToString("; ") { (p, g) -> "echo $g > $p" }
                if (!restored.isNullOrBlank()) restored else {
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done"
                }
            }
            val rCpu = ApexGodmodeBridge.exec(cpuCmd, mode)
            val gpuTarget = if (enabled) "performance" else (snap?.gpuGovernor ?: "msm-adreno-tz")
            ApexGodmodeBridge.exec("if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuTarget > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi", mode)
            val swapVal = if (enabled) "0" else (savedSysctls["vm.swappiness"] ?: "60")
            ApexGodmodeBridge.exec("sysctl -w vm.swappiness=$swapVal", mode)
            val sdaRa = if (enabled) "2048" else (snap?.sdaReadAhead ?: "512")
            val mmcRa = if (enabled) "2048" else (snap?.mmcReadAhead ?: "512")
            ApexGodmodeBridge.exec("if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaRa > /sys/block/sda/queue/read_ahead_kb; fi", mode)
            ApexGodmodeBridge.exec("if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcRa > /sys/block/mmcblk0/queue/read_ahead_kb; fi", mode)

            val animVal = if (enabled) "0.0" else (snap?.windowAnimScale ?: "1.0")
            val rAnim1 = ApexGodmodeBridge.exec("settings put global window_animation_scale $animVal", mode)
            ApexGodmodeBridge.exec("settings put global transition_animation_scale $animVal", mode)
            ApexGodmodeBridge.exec("settings put global animator_duration_scale $animVal", mode)

            val ok = rCpu.isSuccess || rAnim1.isSuccess
            val note = if (ok && enabled) "CPU/GPU Perf + Swappiness=0 + 2MB I/O + 0.0x UI ACTIVE"
            else if (ok) "Silicon governors, swap, I/O & UI animations restored"
            else "Silicon tuning denied"
            _uiState.update { it.copy(siliconUiEnabled = if (ok) enabled else it.siliconUiEnabled, siliconUiNote = note, toastMessage = note) }
        }
    }

    // ─── Master Engage & Safe Restore Factory Defaults ───

    fun engageApexGodmode() {
        if (_uiState.value.isEngagingAll) return
        val mode = _uiState.value.executionMode
        if (mode == ExecutionMode.READ_ONLY) {
            val msg = "Non-Root Tier 3 active: toggle Edge DNS Relay VPN below for 1.1.1.1 routing."
            ApexGodmodeBridge.emitInfo(msg, mode, "apex.engage()")
            _uiState.update { it.copy(toastMessage = msg) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isEngagingAll = true) }
            ApexGodmodeBridge.emitInfo("ENGAGING ALL 4 APEX-GODMODE PILLARS…", mode, "apex.engage()")

            if (mode == ExecutionMode.ROOT) {
                setInitCwnd32Enabled(true)
            }
            setHftGoogleStackEnabled(true)
            setCakeQdiscEnabled(true)
            setMetaRpsRfsEnabled(true)
            setDscpAcVoEnabled(true)
            setDnsNatEnabled(true)
            setRadioOverclockEnabled(true)
            setSiliconUiEnabled(true)
            setAppIsolationEnabled(true)
            if (mode == ExecutionMode.ROOT) {
                setDualWanBondingEnabled(true)
                setIrqPrimePinning(true)
            }

            delay(350)
            _uiState.update {
                it.copy(isEngagingAll = false, toastMessage = "APEX-GODMODE profile engaged.")
            }
        }
    }

    fun safeRestoreFactoryDefaults(stopVpn: () -> Unit) {
        if (_uiState.value.isRestoring) return
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        val snap = factorySnapshot

        viewModelScope.launch {
            _uiState.update { it.copy(isRestoring = true) }
            ApexGodmodeBridge.emitInfo("SAFE RESTORING FACTORY DEFAULTS…", mode, "apex.restore()")
            stopVpn()

            if (mode != ExecutionMode.READ_ONLY) {
                for (r in MANGLE_RULES) ApexGodmodeBridge.exec("iptables -t mangle -D $r", mode)
                for (r in DNS_NAT_RULES) ApexGodmodeBridge.exec("iptables -t nat -D $r", mode)

                // Unfreeze any background apps & reset RT priority
                for (pkg in frozenPackages) {
                    ApexGodmodeBridge.exec("am set-inactive $pkg false", mode, silent = true)
                    ApexGodmodeBridge.exec("cmd appops set $pkg RUN_IN_BACKGROUND allow", mode, silent = true)
                }
                frozenPackages.clear()
                boostedPid?.let { pid ->
                    if (mode == ExecutionMode.ROOT) {
                        ApexGodmodeBridge.exec("chrt -o -p 0 $pid", mode)
                        ApexGodmodeBridge.exec("renice -n 0 -p $pid", mode)
                    }
                    boostedPid = null
                }

                // Restore standard routing + initcwnd 10
                if (mode == ExecutionMode.ROOT) {
                    val base = snap?.defaultRoute?.takeIf { it.startsWith("default ") }
                    if (base != null) {
                        ApexGodmodeBridge.exec("ip route replace $base initcwnd 10 initrwnd 10", mode)
                    } else {
                        ApexGodmodeBridge.exec("ip route replace default dev $wifi initcwnd 10 initrwnd 10", mode)
                    }
                }
                ApexGodmodeBridge.exec("settings put global mobile_data_always_on 0", mode)

                // Reset RPS / RFS
                ApexGodmodeBridge.exec("echo 0 > /sys/class/net/$wifi/queues/rx-0/rps_cpus", mode)
                ApexGodmodeBridge.exec("echo 0 > /sys/class/net/$wifi/queues/rx-0/rps_flow_cnt", mode)
                ApexGodmodeBridge.exec("sysctl -w net.core.rps_sock_flow_entries=0", mode)

                // Reset busy_poll=0, cubic TCP & saved sysctls
                val keys = HFT_GOOGLE_SYSCTLS.map { it.first } + listOf("vm.swappiness")
                for (key in keys) {
                    val target = when (key) {
                        "net.core.busy_poll", "net.core.busy_read" -> "0"
                        "net.ipv4.tcp_congestion_control" -> "cubic"
                        else -> savedSysctls[key] ?: FALLBACK_SYSCTLS[key] ?: continue
                    }
                    val fmt = if (target.contains(" ")) "\"$target\"" else target
                    ApexGodmodeBridge.exec("sysctl -w $key=$fmt", mode)
                }

                // Reset qdisc to pfifo_fast
                ApexGodmodeBridge.exec("tc qdisc replace dev $wifi root pfifo_fast", mode)

                // Reset radio
                ApexGodmodeBridge.exec("iw dev $wifi set txpower auto", mode)
                ApexGodmodeBridge.exec("iw dev $wifi set power_save on", mode)
                ApexGodmodeBridge.exec("wpa_cli -i $wifi set power_save 1", mode)
                ApexGodmodeBridge.exec("wpa_cli -i $wifi set ht40 0", mode)
                ApexGodmodeBridge.exec("wpa_cli -i $wifi reconfigure", mode)

                // Restore 1.0 animations, governors & read_ahead_kb
                ApexGodmodeBridge.exec("settings put global window_animation_scale 1.0", mode)
                ApexGodmodeBridge.exec("settings put global transition_animation_scale 1.0", mode)
                ApexGodmodeBridge.exec("settings put global animator_duration_scale 1.0", mode)
                ApexGodmodeBridge.exec(
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done",
                    mode
                )
                val gpuDef = snap?.gpuGovernor ?: "msm-adreno-tz"
                ApexGodmodeBridge.exec("if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuDef > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi", mode)
                val sdaDef = snap?.sdaReadAhead ?: "512"
                val mmcDef = snap?.mmcReadAhead ?: "512"
                ApexGodmodeBridge.exec("if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaDef > /sys/block/sda/queue/read_ahead_kb; fi", mode)
                ApexGodmodeBridge.exec("if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcDef > /sys/block/mmcblk0/queue/read_ahead_kb; fi", mode)

                if (mode == ExecutionMode.ROOT) {
                    snap?.irqOriginalAffinity?.forEach { (irq, mask) ->
                        ApexGodmodeBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode)
                    }
                }
            }

            _uiState.update {
                it.copy(
                    isRestoring = false,
                    initCwndEnabled = false,
                    initCwndNote = "initcwnd 10 / initrwnd 10 (factory)",
                    hftGoogleStackEnabled = false,
                    hftGoogleStackNote = "busy_poll=0 • cubic TCP (factory)",
                    qdiscEnabled = false,
                    qdiscActiveAlgo = "pfifo_fast",
                    qdiscNote = "qdisc: pfifo_fast",
                    dualWanEnabled = false,
                    dualWanNote = "Dual-Radio Multipath: off",
                    metaRpsEnabled = false,
                    metaRpsNote = "RPS / RFS reset to 0",
                    irqPinned = false,
                    irqNote = "Wi-Fi IRQ Prime-Core Pin: default",
                    appIsolationEnabled = false,
                    frozenPackageCount = 0,
                    appIsolationNote = "Background apps unfrozen",
                    dscpAcVoEnabled = false,
                    dscpAcVoNote = "DSCP EF / AC_VO: default",
                    dnsNatEnabled = false,
                    dnsNatNote = "Direct-DNS NAT: off",
                    radioOcEnabled = false,
                    radioOcNote = "Power-Save Kill + HT40: default",
                    txPowerAuto = true,
                    txPowerNote = "TX Amplifier: Auto",
                    siliconUiEnabled = false,
                    siliconUiNote = "Governors: schedutil • Anim: 1.0x",
                    toastMessage = "All factory kernel, routing, apps & radio settings restored."
                )
            }
        }
    }

    fun toggleConsoleExpanded() {
        _uiState.update { it.copy(isConsoleExpanded = !it.isConsoleExpanded) }
    }

    fun clearConsole() {
        _uiState.update { it.copy(consoleLogs = emptyList()) }
    }

    fun formatLogsForCopy(): String {
        return _uiState.value.consoleLogs.joinToString("\n\n") { e ->
            "[${e.timeLabel}][${e.tierTag}] $ ${e.command} (rc=${e.exitCode})\n${e.output}"
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private fun safeIface(raw: String, fallback: String = "wlan0"): String =
        raw.takeIf { ApexGodmodeBridge.isSafeToken(it) } ?: fallback

    private fun checkPrivileged(
        mode: ExecutionMode,
        command: String,
        onDenied: (String) -> Unit
    ): Boolean {
        if (mode != ExecutionMode.READ_ONLY) return true
        val msg = "Requires Tier 1 (Root) or Tier 2 (Shizuku ADB). Use Edge Relay below."
        ApexGodmodeBridge.emitInfo("$msg → skipped: $command", mode, "tier.guard()")
        onDenied(msg)
        return false
    }

    override fun onCleared() {
        stopRadar()
        logJob?.cancel()
        vpnStateJob?.cancel()
        super.onCleared()
    }
}
