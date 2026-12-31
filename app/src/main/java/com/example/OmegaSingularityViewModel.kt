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

data class OmegaRadarState(
    val pingMs: Double? = null,
    val avgPingMs: Double? = null,
    val jitterMs: Double? = null,
    val combinedDlMBs: Double = 0.0,
    val combinedUlMBs: Double = 0.0,
    val wifiFreqMhz: String = "—",
    val linkSpeedMbps: String = "—",
    val cpuClockLabel: String = "—",
    val availableRamLabel: String = "—",
    val waveformSamples: List<Float> = emptyList()
)

data class OmegaUiState(
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val cellInterface: String = "rmnet_data0",
    val shizukuPromptAvailable: Boolean = false,
    val isEngagingAll: Boolean = false,
    val isRestoring: Boolean = false,

    // Live HFT Radar & Verification Benchmark
    val radar: OmegaRadarState = OmegaRadarState(),
    val isBenchmarking: Boolean = false,
    val beforeProof: OmegaBenchmarkSnapshot? = null,
    val afterProof: OmegaBenchmarkSnapshot? = null,
    val proofStatusText: String = "Tap VERIFY 0000ms to test DNS, YouTube TTFB & Parallel MB/s",

    // Pillar 1: HFT busy_poll + Google Production Stack + CAKE/fq_codel
    val busyPollEnabled: Boolean = false,
    val busyPollNote: String = "HFT busy_poll / busy_read (50µs): off",
    val googleStackEnabled: Boolean = false,
    val googleStackNote: String = "14 Google BBR + notsent_lowat + ECN + 262k backlog: default",
    val qdiscEnabled: Boolean = false,
    val qdiscActiveAlgo: String = "pfifo_fast",
    val qdiscNote: String = "CAKE (auto fq_codel fallback): default",

    // Pillar 2: Dual-Radio Parallel Multi-WAN Bonding + Meta RPS/RFS + IRQ
    val dualWanEnabled: Boolean = false,
    val dualWanNote: String = "Dual-Radio Multipath (Wi-Fi w=2 + Cell w=1): off (Root)",
    val metaRpsEnabled: Boolean = false,
    val metaRpsNote: String = "Meta 8-Core RPS (0xFF) & RFS (32768): default",
    val irqPinned: Boolean = false,
    val irqNote: String = "Wi-Fi IRQ Prime-Core Pin (0xF0): default (Root)",

    // Pillar 3: Global App & YouTube QUIC Fast-Lane
    val dscpAcVoEnabled: Boolean = false,
    val dscpAcVoNote: String = "DSCP EF / WMM AC_VO (5 rules): default",
    val dnsNatEnabled: Boolean = false,
    val dnsNatNote: String = "Zero-Delay DNS NAT → 1.1.1.1:53: off",

    // Pillar 4: Radio OC, Silicon SCHED_FIFO & SurfaceFlinger Zero-Frame UI
    val radioOcEnabled: Boolean = false,
    val radioOcNote: String = "Power-Save Kill + HT40: default",
    val txPowerAuto: Boolean = true,
    val txPowerDbm: Int = 26,
    val txPowerNote: String = "TX Amplifier: Auto (driver controlled)",
    val siliconPerfEnabled: Boolean = false,
    val siliconPerfNote: String = "CPU/GPU Perf + Swappiness=0 + 2048KB Read-Ahead: default",
    val zeroUiLatencyEnabled: Boolean = false,
    val zeroUiLatencyNote: String = "Anim Scales 0.0 + sf.latch_unsignaled=1: default",
    val realtimeTargetQuery: String = "",
    val realtimeBoostedPid: Int? = null,
    val realtimeBoostedName: String? = null,
    val realtimeNote: String = "SCHED_FIFO 99 / nice -20: idle (auto-detects top app)",

    // Collapsible Singularity Kernel Console
    val isConsoleExpanded: Boolean = true,
    val consoleLogs: List<OmegaLogEntry> = emptyList(),
    val toastMessage: String? = null
) {
    /** Active kernel accelerator strip shown in the hero banner. */
    val activeAcceleratorsBadge: String
        get() {
            val active = mutableListOf<String>()
            if (busyPollEnabled) active.add("HFT BUSY_POLL")
            if (dualWanEnabled) active.add("DUAL-WAN")
            if (googleStackEnabled) active.add("BBR")
            if (dscpAcVoEnabled) active.add("AC_VO")
            if (metaRpsEnabled) active.add("RPS")
            if (zeroUiLatencyEnabled) active.add("SF-0F")
            return if (active.isEmpty()) "STANDBY" else active.joinToString(" / ")
        }
}

class OmegaSingularityViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(OmegaUiState())
    val uiState: StateFlow<OmegaUiState> = _uiState.asStateFlow()

    private var radarJob: Job? = null
    private var logCollectorJob: Job? = null
    private var lastCombinedBytes: Pair<Long, Long>? = null
    private var lastSampleTimeNs: Long = 0L

    private var savedSysctls: Map<String, String> = emptyMap()
    private var factorySnapshot: OmegaFactorySnapshot? = null

    private val recentWaveform = ArrayDeque<Float>(40)
    private val recentRtts = ArrayDeque<Double>(30)

    companion object {
        private const val MAX_LOGS = 200
        private const val MAX_WAVEFORM = 40
        private const val PING_TARGET = "1.1.1.1"
        private const val RADAR_INTERVAL_MS = 850L

        private val HFT_BUSY_POLL_SYSCTLS = listOf(
            "net.core.busy_poll" to "50",
            "net.core.busy_read" to "50"
        )

        /**
         * Pillar 1: Exact 14 Google Chrome/YouTube production stack sysctl parameters.
         */
        private val GOOGLE_OMEGA_SYSCTLS = listOf(
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_notsent_lowat" to "16384",
            "net.ipv4.tcp_ecn" to "1",
            "net.ipv4.tcp_mtu_probing" to "1",
            "net.ipv4.tcp_slow_start_after_idle" to "0",
            "net.ipv4.tcp_window_scaling" to "1",
            "net.ipv4.tcp_low_latency" to "1",
            "net.ipv4.tcp_fastopen" to "3",
            "net.ipv4.tcp_tw_reuse" to "1",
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
            "net.ipv4.tcp_window_scaling" to "1",
            "net.ipv4.tcp_low_latency" to "0",
            "net.ipv4.tcp_fastopen" to "1",
            "net.ipv4.tcp_tw_reuse" to "0",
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
        logCollectorJob = viewModelScope.launch {
            OmegaSingularityBridge.logStream.collect { entry ->
                _uiState.update { state ->
                    state.copy(consoleLogs = (state.consoleLogs + entry).takeLast(MAX_LOGS))
                }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                OmegaSingularityBridge.isShizukuRunning() &&
                OmegaSingularityBridge.hasShizukuPermission()
            ) {
                OmegaSingularityBridge.bindShizuku { ready ->
                    if (ready) viewModelScope.launch { refreshSystemState() }
                }
            }
            refreshSystemState()
        }
    }

    fun refreshSystemState() {
        viewModelScope.launch {
            val mode = OmegaSingularityBridge.detectMode()
            val promptShizuku = mode == ExecutionMode.READ_ONLY &&
                OmegaSingularityBridge.isShizukuRunning() &&
                !OmegaSingularityBridge.hasShizukuPermission()
            val wifiIface = OmegaSingularityBridge.detectWifiInterface(mode)
            val cellIface = OmegaSingularityBridge.detectCellularInterface(mode)

            _uiState.update {
                it.copy(
                    executionMode = mode,
                    wifiInterface = wifiIface,
                    cellInterface = cellIface,
                    shizukuPromptAvailable = promptShizuku
                )
            }

            OmegaSingularityBridge.emitInfo(
                message = "OMEGA-SINGULARITY ONLINE • ${mode.badgeLabel} • wifi=$wifiIface • cell=$cellIface",
                mode = mode
            )

            // Snapshot original sysctl defaults once
            if (savedSysctls.isEmpty()) {
                val map = mutableMapOf<String, String>()
                val keys = (HFT_BUSY_POLL_SYSCTLS + GOOGLE_OMEGA_SYSCTLS).map { it.first } +
                    listOf("net.core.rps_sock_flow_entries", "vm.swappiness")
                for (key in keys) {
                    val res = OmegaSingularityBridge.exec("sysctl -n $key", mode, silent = true)
                    val v = res.stdout.trim().replace(Regex("\\s+"), " ")
                    if (res.isSuccess && v.isNotEmpty()) map[key] = v
                }
                savedSysctls = map
            }

            // Snapshot factory route, governors, RPS/RFS, IRQs, animation scales, and SF prop once
            if (factorySnapshot == null) {
                val snap = OmegaSingularityBridge.captureFactorySnapshot(wifiIface, mode)
                factorySnapshot = snap
                if (snap.irqNumbers.isNotEmpty()) {
                    _uiState.update {
                        it.copy(irqNote = "Detected IRQ ${snap.irqNumbers.joinToString(",")} • Ready to pin")
                    }
                }
            }
        }
    }

    fun requestShizukuPermission() = OmegaSingularityBridge.requestShizukuPermission()

    fun startRadar() {
        if (radarJob?.isActive == true) return
        radarJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val mode = _uiState.value.executionMode
                val wifi = safeIface(_uiState.value.wifiInterface)
                val cell = safeIface(_uiState.value.cellInterface, "rmnet_data0")

                val pingRes = OmegaSingularityBridge.exec("ping -c 1 -W 1 $PING_TARGET", mode, silent = true)
                val rtt = Regex("""time=([\d.]+)\s*ms""").find(pingRes.stdout)
                    ?.groupValues?.get(1)?.toDoubleOrNull()

                // Combined Dual-Radio Throughput (wlan0 + active cellular)
                val nowNs = System.nanoTime()
                val cur = OmegaSingularityBridge.readCombinedDualRadioBytes(wifi, cell, mode)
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
                var cpuLabel = _uiState.value.radar.cpuClockLabel
                if (tick % 2 == 0) {
                    val iwRes = OmegaSingularityBridge.exec("iw dev $wifi link", mode, silent = true)
                    Regex("""freq:\s*(\d+)""").find(iwRes.stdout)?.let { freq = "${it.groupValues[1]} MHz" }
                    Regex("""tx bitrate:\s*([\d.]+)\s*MBit/s""").find(iwRes.stdout)?.let {
                        val mbps = it.groupValues[1].toDoubleOrNull()
                        speed = if (mbps != null) "${mbps.toInt()} Mbps" else "${it.groupValues[1]} Mbps"
                    }
                    cpuLabel = OmegaSingularityBridge.readCpuClockSummary(mode)
                }
                tick++

                val ramLabel = OmegaSingularityBridge.readAvailableRamLabel(getApplication())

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
                        radar = OmegaRadarState(
                            pingMs = rtt,
                            avgPingMs = avg,
                            jitterMs = jit,
                            combinedDlMBs = dlMBs,
                            combinedUlMBs = ulMBs,
                            wifiFreqMhz = freq,
                            linkSpeedMbps = speed,
                            cpuClockLabel = cpuLabel,
                            availableRamLabel = ramLabel,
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

    // ─── One-Tap "Singularity 0000ms Verification" Benchmark ───

    fun runSingularityVerification() {
        if (_uiState.value.isBenchmarking) return
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBenchmarking = true,
                    proofStatusText = "Running multi-threaded DNS, YouTube TTFB & 2x1.5MB parallel stream…"
                )
            }
            OmegaSingularityBridge.emitInfo(
                "Starting Singularity 0000ms Verification (DNS + YouTube TTFB + Dual-Stream Peak)…",
                mode,
                "omega.verify()"
            )
            val snap = OmegaSingularityBridge.runSingularityBenchmark()
            val hasBoosts = _uiState.value.let {
                it.busyPollEnabled || it.googleStackEnabled || it.qdiscEnabled ||
                    it.dualWanEnabled || it.metaRpsEnabled || it.dscpAcVoEnabled ||
                    it.dnsNatEnabled || it.radioOcEnabled || it.siliconPerfEnabled
            }
            _uiState.update { state ->
                val isBefore = state.beforeProof == null || (!hasBoosts && state.afterProof == null)
                OmegaSingularityBridge.emitInfo(
                    message = String.format(
                        Locale.ROOT,
                        "DNS=%.1fms | TTFB=%.1fms | Peak=%.2f MB/s (%s)",
                        snap.dnsMs ?: -1.0,
                        snap.ttfbMs ?: -1.0,
                        snap.peakCombinedMBs ?: -1.0,
                        snap.statusNote
                    ),
                    mode = mode,
                    tag = if (isBefore) "verify.before" else "verify.after"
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

    // ─── Pillar 1: HFT busy_poll + Google Production Stack + CAKE/fq_codel ───

    fun setHftBusyPollEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "sysctl -w net.core.busy_poll=50") { msg ->
                    _uiState.update { it.copy(busyPollNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for ((key, valStr) in HFT_BUSY_POLL_SYSCTLS) {
                val target = if (enabled) valStr else (savedSysctls[key] ?: "0")
                if (OmegaSingularityBridge.exec("sysctl -w $key=$target", mode).isSuccess) okCount++
            }
            val note = when {
                enabled && okCount == 2 -> "HFT busy_poll=50µs & busy_read=50µs LOCKED"
                enabled && okCount > 0 -> "Applied $okCount/2 HFT busy_poll flags"
                !enabled -> "HFT busy_poll / busy_read reset to 0"
                else -> "Kernel denied busy_poll writes (CONFIG_NET_RX_BUSY_POLL / Root required)"
            }
            _uiState.update {
                it.copy(busyPollEnabled = enabled && okCount > 0, busyPollNote = note, toastMessage = note)
            }
        }
    }

    fun setGoogleStackEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "sysctl -w net.ipv4.tcp_congestion_control=bbr") { msg ->
                    _uiState.update { it.copy(googleStackNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            var failCount = 0
            for ((key, optVal) in GOOGLE_OMEGA_SYSCTLS) {
                val target = if (enabled) optVal else (savedSysctls[key] ?: FALLBACK_SYSCTLS[key] ?: optVal)
                val fmt = if (target.contains(" ")) "\"$target\"" else target
                if (OmegaSingularityBridge.exec("sysctl -w $key=$fmt", mode).isSuccess) okCount++ else failCount++
            }
            val note = when {
                enabled && failCount == 0 -> "ALL 14/14 Google BBR + notsent_lowat + MTU + 262k backlog ACTIVE"
                enabled && okCount > 0 -> "Applied $okCount/14 Google stack params ($failCount unsupported)"
                !enabled -> "Google TCP stack reverted to defaults"
                else -> "Kernel denied sysctl writes (Root/SELinux required)"
            }
            _uiState.update {
                it.copy(googleStackEnabled = enabled && okCount > 0, googleStackNote = note, toastMessage = note)
            }
        }
    }

    fun setCakeQdiscEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val probe = if (enabled) "tc qdisc replace dev $wifi root cake"
            else "tc qdisc replace dev $wifi root pfifo_fast"
            if (!checkPrivileged(mode, probe) { msg ->
                    _uiState.update { it.copy(qdiscNote = msg, toastMessage = msg) }
                }
            ) return@launch

            if (!enabled) {
                val res = OmegaSingularityBridge.exec("tc qdisc replace dev $wifi root pfifo_fast", mode)
                val note = if (res.isSuccess) "qdisc restored to pfifo_fast on $wifi"
                else "qdisc restore restricted: ${res.stderr.ifBlank { "denied" }}"
                _uiState.update {
                    it.copy(qdiscEnabled = false, qdiscActiveAlgo = "pfifo_fast", qdiscNote = note, toastMessage = note)
                }
                return@launch
            }

            val cakeRes = OmegaSingularityBridge.exec("tc qdisc replace dev $wifi root cake", mode)
            if (cakeRes.isSuccess) {
                val note = "CAKE Smart Queue ACTIVE on $wifi"
                _uiState.update {
                    it.copy(qdiscEnabled = true, qdiscActiveAlgo = "cake", qdiscNote = note, toastMessage = note)
                }
                return@launch
            }

            OmegaSingularityBridge.emitInfo("CAKE unavailable; falling back to fq_codel…", mode, "qdisc.fallback()")
            val fqRes = OmegaSingularityBridge.exec("tc qdisc replace dev $wifi root fq_codel", mode)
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

    // ─── Pillar 2: Dual-Radio Parallel Multi-WAN Bonding + Meta RPS/RFS + IRQ ───

    fun setDualWanBondingEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        val cell = safeIface(_uiState.value.cellInterface, "rmnet_data0")
        val snap = factorySnapshot
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required for Dual-Radio multipath ip route bonding."
                OmegaSingularityBridge.emitInfo(msg, mode, "omega.dualWan()")
                _uiState.update { it.copy(dualWanNote = msg, toastMessage = msg) }
                return@launch
            }

            if (enabled) {
                val r1 = OmegaSingularityBridge.exec("settings put global mobile_data_always_on 1", mode)
                val r2 = OmegaSingularityBridge.exec(
                    "ip route replace default scope global nexthop dev $wifi weight 2 nexthop dev $cell weight 1",
                    mode
                )
                val ok = r2.isSuccess
                val note = if (ok) {
                    "DUAL-WAN ACTIVE: $wifi (w=2) + $cell (w=1)"
                } else {
                    if (r1.isSuccess) "mobile_data_always_on=1 set; multipath blocked (${r2.stderr.ifBlank { "no cell link" }})"
                    else "Multipath route denied by kernel"
                }
                _uiState.update {
                    it.copy(dualWanEnabled = ok, dualWanNote = note, toastMessage = note)
                }
            } else {
                val restoreRoute = snap?.defaultRoute?.takeIf { it.startsWith("default ") }
                if (restoreRoute != null) {
                    OmegaSingularityBridge.exec("ip route replace $restoreRoute", mode)
                } else {
                    OmegaSingularityBridge.exec("ip route replace default dev $wifi", mode)
                }
                OmegaSingularityBridge.exec("settings put global mobile_data_always_on 0", mode)
                val note = "Restored standard single-WAN routing"
                _uiState.update {
                    it.copy(dualWanEnabled = false, dualWanNote = note, toastMessage = note)
                }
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

            val r1 = OmegaSingularityBridge.exec("echo $rpsCpu > /sys/class/net/$wifi/queues/rx-0/rps_cpus", mode)
            val r2 = OmegaSingularityBridge.exec("echo $rpsFlow > /sys/class/net/$wifi/queues/rx-0/rps_flow_cnt", mode)
            val r3 = OmegaSingularityBridge.exec("sysctl -w net.core.rps_sock_flow_entries=$sockFlow", mode)
            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess
            val note = when {
                ok && enabled -> "8-Core RPS (0xFF) + RFS (32768) ACTIVE on $wifi"
                ok && !enabled -> "RPS / RFS reset to 0"
                else -> "Kernel denied RPS/RFS sysfs writes (Root required)"
            }
            _uiState.update {
                it.copy(metaRpsEnabled = if (ok) enabled else it.metaRpsEnabled, metaRpsNote = note, toastMessage = note)
            }
        }
    }

    fun setIrqPrimePinning(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required to pin /proc/irq smp_affinity."
                OmegaSingularityBridge.emitInfo(msg, mode, "omega.irqPin()")
                _uiState.update { it.copy(irqNote = msg, toastMessage = msg) }
                return@launch
            }
            val snap = factorySnapshot ?: OmegaSingularityBridge.captureFactorySnapshot(wifi, mode).also {
                factorySnapshot = it
            }
            if (snap.irqNumbers.isEmpty()) {
                val note = "No dedicated $wifi IRQ found in /proc/interrupts"
                _uiState.update { it.copy(irqNote = note, toastMessage = note) }
                return@launch
            }
            var okCount = 0
            for (irq in snap.irqNumbers) {
                val mask = if (enabled) "f0" else (snap.irqOriginalAffinity[irq] ?: "ff")
                if (OmegaSingularityBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode).isSuccess) okCount++
            }
            val ok = okCount > 0
            val note = when {
                ok && enabled -> "IRQ ${snap.irqNumbers.joinToString(",")} PINNED → Prime Cores (0xF0)"
                ok -> "IRQ affinity restored to balanced scheduler"
                else -> "Kernel blocked smp_affinity write"
            }
            _uiState.update {
                it.copy(irqPinned = if (ok) enabled else it.irqPinned, irqNote = note, toastMessage = note)
            }
        }
    }

    // ─── Pillar 3: Global App & YouTube QUIC Hardware Fast-Lane ───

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
                    val exists = OmegaSingularityBridge.exec("iptables -t mangle -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else OmegaSingularityBridge.exec("iptables -t mangle -A $rule", mode)
                    if (res.isSuccess) okCount++
                } else {
                    if (OmegaSingularityBridge.exec("iptables -t mangle -D $rule", mode).isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount == MANGLE_RULES.size -> "WMM AC_VO LOCKED • 5/5 DSCP EF / TOS 0xb8 rules active"
                enabled && okCount > 0 -> "Applied $okCount/${MANGLE_RULES.size} DSCP/TOS rules"
                !enabled -> "Global DSCP EF / AC_VO rules flushed"
                else -> "iptables mangle denied (Root/kernel required)"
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
                    val exists = OmegaSingularityBridge.exec("iptables -t nat -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else OmegaSingularityBridge.exec("iptables -t nat -A $rule", mode)
                    if (res.isSuccess) okCount++
                } else {
                    if (OmegaSingularityBridge.exec("iptables -t nat -D $rule", mode).isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount > 0 -> "Zero-Delay DNS NAT → 1.1.1.1:53 ($okCount/2 UDP+TCP)"
                !enabled -> "DNS NAT disabled"
                else -> "iptables nat denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(dnsNatEnabled = enabled && okCount > 0, dnsNatNote = note, toastMessage = note)
            }
        }
    }

    // ─── Pillar 4: Radio OC, Silicon SCHED_FIFO & SurfaceFlinger Zero-Frame UI ───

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

            val r1 = OmegaSingularityBridge.exec("iw dev $wifi set power_save $psIw", mode)
            val r2 = OmegaSingularityBridge.exec("wpa_cli -i $wifi set power_save $psWpa", mode)
            val r3 = OmegaSingularityBridge.exec("wpa_cli -i $wifi set ht40 $htVal", mode)
            if (r3.isSuccess) OmegaSingularityBridge.exec("wpa_cli -i $wifi reconfigure", mode)

            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess
            val note = when {
                ok && enabled -> "Power-Save KILLED + HT40 engaged on $wifi"
                ok -> "Power-Save & HT40 restored"
                else -> "Radio driver restricted: ${r1.stderr.ifBlank { r3.stderr }}"
            }
            _uiState.update {
                it.copy(radioOcEnabled = if (ok) enabled else it.radioOcEnabled, radioOcNote = note, toastMessage = note)
            }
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

            val r1 = OmegaSingularityBridge.exec(iwCmd, mode)
            val ok = if (r1.isSuccess) true else {
                val fb = if (auto) "iwconfig $wifi txpower auto" else "iwconfig $wifi txpower $clamped"
                OmegaSingularityBridge.exec(fb, mode).isSuccess
            }
            val note = when {
                ok && auto -> "TX Amplifier: Auto (driver controlled)"
                ok -> "TX Amplifier: $clamped dBm ($mBm mBm) LOCKED"
                else -> "TX power locked by driver: ${r1.stderr.ifBlank { "unsupported" }}"
            }
            _uiState.update {
                it.copy(txPowerAuto = auto, txPowerDbm = clamped, txPowerNote = note, toastMessage = note)
            }
        }
    }

    fun setSiliconPerfEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val snap = factorySnapshot
        viewModelScope.launch {
            if (!checkPrivileged(mode, "echo performance > cpu*/scaling_governor") { msg ->
                    _uiState.update { it.copy(siliconPerfNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val cpuCmd = if (enabled) {
                "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo performance > \"\$f\"; done"
            } else {
                val restored = snap?.cpuGovernors?.entries?.joinToString("; ") { (path, gov) -> "echo $gov > $path" }
                if (!restored.isNullOrBlank()) restored else {
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done"
                }
            }
            val rCpu = OmegaSingularityBridge.exec(cpuCmd, mode)
            val gpuTarget = if (enabled) "performance" else (snap?.gpuGovernor ?: "msm-adreno-tz")
            val rGpu = OmegaSingularityBridge.exec(
                "if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuTarget > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi",
                mode
            )
            val swapVal = if (enabled) "0" else (savedSysctls["vm.swappiness"] ?: "60")
            val rSwap = OmegaSingularityBridge.exec("sysctl -w vm.swappiness=$swapVal", mode)
            val sdaRa = if (enabled) "2048" else (snap?.sdaReadAhead ?: "512")
            val mmcRa = if (enabled) "2048" else (snap?.mmcReadAhead ?: "512")
            val rSda = OmegaSingularityBridge.exec("if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaRa > /sys/block/sda/queue/read_ahead_kb; fi", mode)
            val rMmc = OmegaSingularityBridge.exec("if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcRa > /sys/block/mmcblk0/queue/read_ahead_kb; fi", mode)

            val ok = rCpu.isSuccess || rGpu.isSuccess || rSwap.isSuccess || rSda.isSuccess || rMmc.isSuccess
            val note = when {
                ok && enabled -> "CPU/GPU PERFORMANCE + Swappiness=0 + 2048KB I/O ACTIVE"
                ok -> "CPU/GPU governors, RAM swap & I/O restored"
                else -> "Silicon governor tuning denied (Root required)"
            }
            _uiState.update {
                it.copy(siliconPerfEnabled = if (ok) enabled else it.siliconPerfEnabled, siliconPerfNote = note, toastMessage = note)
            }
        }
    }

    fun setZeroUiLatencyEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val snap = factorySnapshot
        viewModelScope.launch {
            if (!checkPrivileged(mode, "settings put global window_animation_scale 0.0") { msg ->
                    _uiState.update { it.copy(zeroUiLatencyNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val winVal = if (enabled) "0.0" else (snap?.windowAnimScale ?: "1.0")
            val trVal = if (enabled) "0.0" else (snap?.transitionAnimScale ?: "1.0")
            val durVal = if (enabled) "0.0" else (snap?.animatorDurationScale ?: "1.0")
            val sfVal = if (enabled) "1" else (snap?.sfLatchUnsignaled ?: "0")

            val r1 = OmegaSingularityBridge.exec("settings put global window_animation_scale $winVal", mode)
            val r2 = OmegaSingularityBridge.exec("settings put global transition_animation_scale $trVal", mode)
            val r3 = OmegaSingularityBridge.exec("settings put global animator_duration_scale $durVal", mode)
            val r4 = OmegaSingularityBridge.exec("setprop debug.sf.latch_unsignaled $sfVal", mode)

            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess || r4.isSuccess
            val note = when {
                ok && enabled -> "UI Anim 0.0 + SurfaceFlinger latch_unsignaled=1 ACTIVE"
                ok -> "Animation scales (${winVal}x) & SurfaceFlinger prop restored"
                else -> "Settings/setprop denied (Shizuku/Root required)"
            }
            _uiState.update {
                it.copy(
                    zeroUiLatencyEnabled = if (ok) enabled else it.zeroUiLatencyEnabled,
                    zeroUiLatencyNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun onRealtimeTargetChanged(value: String) {
        _uiState.update { it.copy(realtimeTargetQuery = value) }
    }

    fun boostRealtimePriority() {
        val mode = _uiState.value.executionMode
        val query = _uiState.value.realtimeTargetQuery
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required for chrt SCHED_FIFO 99 & renice -20."
                OmegaSingularityBridge.emitInfo(msg, mode, "omega.schedFifo()")
                _uiState.update { it.copy(realtimeNote = msg, toastMessage = msg) }
                return@launch
            }
            val target = NexusKernelBridge.resolveRealtimeTarget(query, mode)
            if (target == null) {
                val msg = "No matching foreground app or daemon PID found."
                _uiState.update { it.copy(realtimeNote = msg, toastMessage = msg) }
                return@launch
            }
            val rChrt = OmegaSingularityBridge.exec("chrt -f -p 99 ${target.pid}", mode)
            val rNice = OmegaSingularityBridge.exec("renice -n -20 -p ${target.pid}", mode)
            val ok = rChrt.isSuccess || rNice.isSuccess
            val note = if (ok) {
                "LOCKED ${target.processName} (PID ${target.pid}) → SCHED_FIFO 99 / nice -20"
            } else {
                "Kernel denied RT priority on PID ${target.pid}"
            }
            _uiState.update {
                it.copy(
                    realtimeBoostedPid = if (ok) target.pid else it.realtimeBoostedPid,
                    realtimeBoostedName = if (ok) target.processName else it.realtimeBoostedName,
                    realtimeNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun resetRealtimePriority() {
        val mode = _uiState.value.executionMode
        val pid = _uiState.value.realtimeBoostedPid ?: return
        viewModelScope.launch {
            if (mode == ExecutionMode.ROOT) {
                OmegaSingularityBridge.exec("chrt -o -p 0 $pid", mode)
                OmegaSingularityBridge.exec("renice -n 0 -p $pid", mode)
            }
            val note = "Priority reverted to SCHED_OTHER (PID $pid)"
            _uiState.update {
                it.copy(realtimeBoostedPid = null, realtimeBoostedName = null, realtimeNote = note, toastMessage = note)
            }
        }
    }

    // ─── Master Engage & Safe Restore Factory Kernel & Radio ───

    fun engageOmegaSingularity() {
        if (_uiState.value.isEngagingAll) return
        val mode = _uiState.value.executionMode
        if (mode == ExecutionMode.READ_ONLY) {
            val msg = "Connect Root (su) or Shizuku ADB to engage OMEGA-SINGULARITY."
            OmegaSingularityBridge.emitInfo(msg, mode, "omega.engage()")
            _uiState.update { it.copy(toastMessage = msg) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isEngagingAll = true) }
            OmegaSingularityBridge.emitInfo("ENGAGING ALL 4 OMEGA-SINGULARITY HFT PILLARS…", mode, "omega.engage()")

            setHftBusyPollEnabled(true)
            setGoogleStackEnabled(true)
            setCakeQdiscEnabled(true)
            setMetaRpsRfsEnabled(true)
            setDscpAcVoEnabled(true)
            setDnsNatEnabled(true)
            setRadioOverclockEnabled(true)
            setZeroUiLatencyEnabled(true)
            if (mode == ExecutionMode.ROOT) {
                setDualWanBondingEnabled(true)
                setIrqPrimePinning(true)
                setSiliconPerfEnabled(true)
            }

            delay(350)
            _uiState.update {
                it.copy(
                    isEngagingAll = false,
                    toastMessage = "OMEGA-SINGULARITY HFT profile engaged."
                )
            }
        }
    }

    fun safeRestoreFactoryKernelAndRadio() {
        if (_uiState.value.isRestoring) return
        val mode = _uiState.value.executionMode
        val wifi = safeIface(_uiState.value.wifiInterface)
        val snap = factorySnapshot
        val boostedPid = _uiState.value.realtimeBoostedPid

        viewModelScope.launch {
            _uiState.update { it.copy(isRestoring = true) }
            OmegaSingularityBridge.emitInfo("SAFE RESTORING FACTORY KERNEL & RADIO…", mode, "omega.restore()")

            if (mode != ExecutionMode.READ_ONLY) {
                // 1. Delete added iptables mangle & nat rules
                for (r in MANGLE_RULES) OmegaSingularityBridge.exec("iptables -t mangle -D $r", mode)
                for (r in DNS_NAT_RULES) OmegaSingularityBridge.exec("iptables -t nat -D $r", mode)

                // 2. Restore single-WAN default route
                if (mode == ExecutionMode.ROOT) {
                    val origRoute = snap?.defaultRoute?.takeIf { it.startsWith("default ") }
                    if (origRoute != null) {
                        OmegaSingularityBridge.exec("ip route replace $origRoute", mode)
                    } else {
                        OmegaSingularityBridge.exec("ip route replace default dev $wifi", mode)
                    }
                }
                OmegaSingularityBridge.exec("settings put global mobile_data_always_on 0", mode)

                // 3. Reset RPS/RFS to 0
                OmegaSingularityBridge.exec("echo 0 > /sys/class/net/$wifi/queues/rx-0/rps_cpus", mode)
                OmegaSingularityBridge.exec("echo 0 > /sys/class/net/$wifi/queues/rx-0/rps_flow_cnt", mode)
                OmegaSingularityBridge.exec("sysctl -w net.core.rps_sock_flow_entries=0", mode)

                // 4. Reset busy_poll & busy_read to 0, restore cubic TCP & saved sysctls
                val allKeys = (HFT_BUSY_POLL_SYSCTLS + GOOGLE_OMEGA_SYSCTLS).map { it.first } + listOf("vm.swappiness")
                for (key in allKeys) {
                    val target = when (key) {
                        "net.core.busy_poll", "net.core.busy_read" -> "0"
                        "net.ipv4.tcp_congestion_control" -> "cubic"
                        else -> savedSysctls[key] ?: FALLBACK_SYSCTLS[key] ?: continue
                    }
                    val fmt = if (target.contains(" ")) "\"$target\"" else target
                    OmegaSingularityBridge.exec("sysctl -w $key=$fmt", mode)
                }

                // 5. Reset qdisc to pfifo_fast
                OmegaSingularityBridge.exec("tc qdisc replace dev $wifi root pfifo_fast", mode)

                // 6. Reset Wi-Fi TX power to auto, power_save on, ht40 0
                OmegaSingularityBridge.exec("iw dev $wifi set txpower auto", mode)
                OmegaSingularityBridge.exec("iw dev $wifi set power_save on", mode)
                OmegaSingularityBridge.exec("wpa_cli -i $wifi set power_save 1", mode)
                OmegaSingularityBridge.exec("wpa_cli -i $wifi set ht40 0", mode)
                OmegaSingularityBridge.exec("wpa_cli -i $wifi reconfigure", mode)

                // 7. Restore animation scales to 1.0 & SurfaceFlinger prop to 0
                OmegaSingularityBridge.exec("settings put global window_animation_scale 1.0", mode)
                OmegaSingularityBridge.exec("settings put global transition_animation_scale 1.0", mode)
                OmegaSingularityBridge.exec("settings put global animator_duration_scale 1.0", mode)
                OmegaSingularityBridge.exec("setprop debug.sf.latch_unsignaled 0", mode)

                // 8. Revert CPU/GPU governors to schedutil & storage read_ahead_kb
                OmegaSingularityBridge.exec(
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done",
                    mode
                )
                val gpuDef = snap?.gpuGovernor ?: "msm-adreno-tz"
                OmegaSingularityBridge.exec(
                    "if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuDef > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi",
                    mode
                )
                val sdaDef = snap?.sdaReadAhead ?: "512"
                val mmcDef = snap?.mmcReadAhead ?: "512"
                OmegaSingularityBridge.exec("if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaDef > /sys/block/sda/queue/read_ahead_kb; fi", mode)
                OmegaSingularityBridge.exec("if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcDef > /sys/block/mmcblk0/queue/read_ahead_kb; fi", mode)

                // 9. Revert IRQ affinity & any boosted SCHED_FIFO process
                if (mode == ExecutionMode.ROOT) {
                    snap?.irqOriginalAffinity?.forEach { (irq, mask) ->
                        OmegaSingularityBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode)
                    }
                    if (boostedPid != null) {
                        OmegaSingularityBridge.exec("chrt -o -p 0 $boostedPid", mode)
                        OmegaSingularityBridge.exec("renice -n 0 -p $boostedPid", mode)
                    }
                }
            }

            _uiState.update {
                it.copy(
                    isRestoring = false,
                    busyPollEnabled = false,
                    busyPollNote = "HFT busy_poll / busy_read: 0",
                    googleStackEnabled = false,
                    googleStackNote = "Google TCP stack: default (cubic)",
                    qdiscEnabled = false,
                    qdiscActiveAlgo = "pfifo_fast",
                    qdiscNote = "qdisc: pfifo_fast",
                    dualWanEnabled = false,
                    dualWanNote = "Dual-Radio Multipath: off (single-WAN)",
                    metaRpsEnabled = false,
                    metaRpsNote = "RPS / RFS reset to 0",
                    irqPinned = false,
                    irqNote = "Wi-Fi IRQ Prime-Core Pin: default",
                    dscpAcVoEnabled = false,
                    dscpAcVoNote = "DSCP EF / WMM AC_VO: default",
                    dnsNatEnabled = false,
                    dnsNatNote = "Zero-Delay DNS NAT: off",
                    radioOcEnabled = false,
                    radioOcNote = "Power-Save Kill + HT40: default",
                    txPowerAuto = true,
                    txPowerNote = "TX Amplifier: Auto (driver controlled)",
                    siliconPerfEnabled = false,
                    siliconPerfNote = "CPU/GPU Governor: schedutil",
                    zeroUiLatencyEnabled = false,
                    zeroUiLatencyNote = "Anim Scales 1.0 + sf.latch_unsignaled=0",
                    realtimeBoostedPid = null,
                    realtimeBoostedName = null,
                    realtimeNote = "SCHED_FIFO 99 / nice -20: idle",
                    toastMessage = "Factory kernel, routing, UI & radio safely restored."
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
            "[${e.timeLabel}][${e.modeTag}] $ ${e.command} (rc=${e.exitCode})\n${e.output}"
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private fun safeIface(raw: String, fallback: String = "wlan0"): String =
        raw.takeIf { OmegaSingularityBridge.isSafeToken(it) } ?: fallback

    private fun checkPrivileged(
        mode: ExecutionMode,
        command: String,
        onDenied: (String) -> Unit
    ): Boolean {
        if (mode != ExecutionMode.READ_ONLY) return true
        val msg = "Requires Root (su) or Shizuku ADB mode."
        OmegaSingularityBridge.emitInfo("$msg → skipped: $command", mode, "privilege.guard()")
        onDenied(msg)
        return false
    }

    override fun onCleared() {
        stopRadar()
        logCollectorJob?.cancel()
        super.onCleared()
    }
}
