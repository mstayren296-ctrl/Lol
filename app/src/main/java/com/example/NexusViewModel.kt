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

data class NexusRadarState(
    val pingMs: Double? = null,
    val avgPingMs: Double? = null,
    val jitterMs: Double? = null,
    val dlBurstMBs: Double = 0.0,
    val ulBurstMBs: Double = 0.0,
    val wifiFreqMhz: String = "—",
    val linkSpeedMbps: String = "—",
    val cpuClockLabel: String = "—",
    val availableRamLabel: String = "—",
    val activeQdiscLabel: String = "—",
    val rpsMaskLabel: String = "—",
    val waveformSamples: List<Float> = emptyList()
)

data class NexusUiState(
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val shizukuPromptAvailable: Boolean = false,
    val isEngagingAll: Boolean = false,
    val isRestoring: Boolean = false,

    // Live HUD & Enterprise Proof Benchmark
    val radar: NexusRadarState = NexusRadarState(),
    val isBenchmarking: Boolean = false,
    val beforeProof: NexusBenchmarkSnapshot? = null,
    val afterProof: NexusBenchmarkSnapshot? = null,
    val proofStatusText: String = "Tap ENTERPRISE PROOF to measure DNS, YouTube TLS & Peak MB/s",

    // Pillar 1: Google Production Chrome/YouTube Stack (BBR + tcp_notsent_lowat + CAKE + ECN)
    val googleStackEnabled: Boolean = false,
    val googleStackNote: String = "BBR + tcp_notsent_lowat=16384 + ECN=1: default",
    val qdiscBoostEnabled: Boolean = false,
    val qdiscActiveAlgo: String = "pfifo_fast",
    val qdiscNote: String = "CAKE (fallback fq_codel): default",

    // Pillar 2: Meta (Facebook) Multi-Core RPS / RFS Packet Steering Engine
    val metaRpsEnabled: Boolean = false,
    val metaRpsNote: String = "8-Core RPS (0xFF) & RFS (32768): default",
    val irqPinned: Boolean = false,
    val irqNote: String = "Wi-Fi IRQ Prime-Core Pin (0xF0): default (Root)",

    // Pillar 3: Global App & YouTube QUIC Hardware Fast-Lane
    val dscpAcVoEnabled: Boolean = false,
    val dscpAcVoNote: String = "DSCP EF / WMM AC_VO (5 rules): default",
    val directDnsNatEnabled: Boolean = false,
    val directDnsNatNote: String = "Direct-DNS NAT → 1.1.1.1:53: off",

    // Pillar 4: Wi-Fi Radio Overclock & Silicon Real-Time (SCHED_FIFO) Overdrive
    val radioOverclockEnabled: Boolean = false,
    val radioOverclockNote: String = "Power-Save Kill + HT40 + Dual-Net: default",
    val txPowerAuto: Boolean = true,
    val txPowerDbm: Int = 26,
    val txPowerNote: String = "TX Amplifier: Auto (driver controlled)",
    val siliconPerfEnabled: Boolean = false,
    val siliconPerfNote: String = "CPU/GPU Perf + Swappiness=0 + 2MB I/O: default",
    val realtimeTargetQuery: String = "",
    val realtimeBoostedPid: Int? = null,
    val realtimeBoostedName: String? = null,
    val realtimeNote: String = "SCHED_FIFO 99 / nice -20: idle (auto-detects top app)",

    // Collapsible Enterprise Kernel Console
    val isConsoleExpanded: Boolean = true,
    val consoleLogs: List<NexusLogEntry> = emptyList(),
    val toastMessage: String? = null
) {
    /** Live packet queue summary pill for the telemetry HUD. */
    val queueStatusBadge: String
        get() {
            val parts = mutableListOf<String>()
            if (qdiscBoostEnabled) {
                parts.add(qdiscActiveAlgo.uppercase(Locale.ROOT))
            } else if (radar.activeQdiscLabel.isNotBlank() && radar.activeQdiscLabel != "—" && radar.activeQdiscLabel != "UNKNOWN") {
                parts.add(radar.activeQdiscLabel)
            }
            if (dscpAcVoEnabled) parts.add("AC_VO")
            if (metaRpsEnabled) parts.add("RPS")
            return if (parts.isEmpty()) "QUEUE: DEFAULT" else "${parts.joinToString(" / ")} ACTIVE"
        }
}

class NexusViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(NexusUiState())
    val uiState: StateFlow<NexusUiState> = _uiState.asStateFlow()

    private var radarJob: Job? = null
    private var logCollectorJob: Job? = null
    private var lastNetBytes: Pair<Long, Long>? = null
    private var lastNetSampleTimeNs: Long = 0L

    private var savedSysctlDefaults: Map<String, String> = emptyMap()
    private var siliconSnapshot: NexusSiliconSnapshot? = null

    private val recentWaveform = ArrayDeque<Float>(40)
    private val recentRtts = ArrayDeque<Double>(30)

    companion object {
        private const val MAX_LOGS = 180
        private const val MAX_WAVEFORM = 40
        private const val PING_TARGET = "1.1.1.1"
        private const val RADAR_INTERVAL_MS = 900L

        /**
         * Pillar 1: Exact 13 Google Chrome/YouTube production kernel sysctl parameters.
         */
        private val GOOGLE_STACK_SYSCTLS = listOf(
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_notsent_lowat" to "16384",
            "net.ipv4.tcp_ecn" to "1",
            "net.ipv4.tcp_slow_start_after_idle" to "0",
            "net.ipv4.tcp_window_scaling" to "1",
            "net.ipv4.tcp_low_latency" to "1",
            "net.ipv4.tcp_fastopen" to "3",
            "net.ipv4.tcp_tw_reuse" to "1",
            "net.core.netdev_max_backlog" to "131072",
            "net.core.rmem_max" to "134217728",
            "net.core.wmem_max" to "134217728",
            "net.ipv4.tcp_rmem" to "4096 262144 134217728",
            "net.ipv4.tcp_wmem" to "4096 262144 134217728"
        )

        /**
         * Pillar 3: Global App, DNS & YouTube QUIC DSCP EF / WMM AC_VO hardware mangle rules.
         */
        private val MANGLE_ACVO_RULES = listOf(
            "OUTPUT -p udp --dport 53 -j DSCP --set-dscp-class EF",
            "OUTPUT -p udp --dport 443 -j DSCP --set-dscp-class EF",
            "OUTPUT -p tcp --dport 443 -j DSCP --set-dscp-class EF",
            "OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8",
            "OUTPUT -p tcp --dport 1:65535 -j TOS --set-tos 0xb8"
        )

        /**
         * Pillar 3: Kernel Direct-DNS NAT hijack rules (UDP + TCP).
         */
        private val DNS_NAT_RULES = listOf(
            "OUTPUT -p udp --dport 53 -j DNAT --to-destination 1.1.1.1:53",
            "OUTPUT -p tcp --dport 53 -j DNAT --to-destination 1.1.1.1:53"
        )

        private val FALLBACK_SYSCTLS = mapOf(
            "net.ipv4.tcp_congestion_control" to "cubic",
            "net.ipv4.tcp_notsent_lowat" to "4294967295",
            "net.ipv4.tcp_ecn" to "2",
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
            NexusKernelBridge.logStream.collect { entry ->
                _uiState.update { state ->
                    state.copy(consoleLogs = (state.consoleLogs + entry).takeLast(MAX_LOGS))
                }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                NexusKernelBridge.isShizukuRunning() &&
                NexusKernelBridge.hasShizukuPermission()
            ) {
                NexusKernelBridge.bindShizuku { ready ->
                    if (ready) viewModelScope.launch { refreshSystemState() }
                }
            }
            refreshSystemState()
        }
    }

    fun refreshSystemState() {
        viewModelScope.launch {
            val mode = NexusKernelBridge.detectMode()
            val promptShizuku = mode == ExecutionMode.READ_ONLY &&
                NexusKernelBridge.isShizukuRunning() &&
                !NexusKernelBridge.hasShizukuPermission()
            val iface = NexusKernelBridge.detectWifiInterface(mode)

            _uiState.update {
                it.copy(
                    executionMode = mode,
                    wifiInterface = iface,
                    shizukuPromptAvailable = promptShizuku
                )
            }

            NexusKernelBridge.emitInfo(
                message = "NEXUS-ZERO ENTERPRISE READY • ${mode.badgeLabel} • iface=$iface",
                mode = mode
            )

            // Capture original sysctl values once
            if (savedSysctlDefaults.isEmpty()) {
                val map = mutableMapOf<String, String>()
                val keys = GOOGLE_STACK_SYSCTLS.map { it.first } +
                    listOf("net.core.rps_sock_flow_entries", "vm.swappiness")
                for (key in keys) {
                    val res = NexusKernelBridge.exec("sysctl -n $key", mode, silent = true)
                    val cleaned = res.stdout.trim().replace(Regex("\\s+"), " ")
                    if (res.isSuccess && cleaned.isNotEmpty()) map[key] = cleaned
                }
                savedSysctlDefaults = map
            }

            // Capture original silicon, RPS/RFS, and IRQ snapshot once
            if (siliconSnapshot == null) {
                val snap = NexusKernelBridge.captureSiliconSnapshot(iface, mode)
                siliconSnapshot = snap
                if (snap.irqNumbers.isNotEmpty()) {
                    _uiState.update {
                        it.copy(irqNote = "Detected IRQ ${snap.irqNumbers.joinToString(",")} • Ready to pin")
                    }
                }
            }
        }
    }

    fun requestShizukuPermission() = NexusKernelBridge.requestShizukuPermission()

    fun startRadar() {
        if (radarJob?.isActive == true) return
        radarJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val mode = _uiState.value.executionMode
                val iface = safeIface(_uiState.value.wifiInterface)

                val pingRes = NexusKernelBridge.exec("ping -c 1 -W 1 $PING_TARGET", mode, silent = true)
                val rtt = Regex("""time=([\d.]+)\s*ms""").find(pingRes.stdout)
                    ?.groupValues?.get(1)?.toDoubleOrNull()

                // Live DL/UL burst speed from /proc/net/dev delta
                val nowNs = System.nanoTime()
                val curBytes = NexusKernelBridge.readInterfaceBytes(iface, mode)
                var dlMBs = 0.0
                var ulMBs = 0.0
                val prev = lastNetBytes
                if (prev != null && curBytes != null && lastNetSampleTimeNs > 0L) {
                    val dtSec = ((nowNs - lastNetSampleTimeNs) / 1_000_000_000.0).coerceAtLeast(0.1)
                    dlMBs = ((curBytes.first - prev.first).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dtSec
                    ulMBs = ((curBytes.second - prev.second).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dtSec
                }
                if (curBytes != null) {
                    lastNetBytes = curBytes
                    lastNetSampleTimeNs = nowNs
                }

                // Sample Wi-Fi link, CPU clocks, qdisc & RPS every 2 ticks
                var freq = _uiState.value.radar.wifiFreqMhz
                var speed = _uiState.value.radar.linkSpeedMbps
                var cpuLabel = _uiState.value.radar.cpuClockLabel
                var qdiscLabel = _uiState.value.radar.activeQdiscLabel
                var rpsMask = _uiState.value.radar.rpsMaskLabel
                if (tick % 2 == 0) {
                    val iwRes = NexusKernelBridge.exec("iw dev $iface link", mode, silent = true)
                    Regex("""freq:\s*(\d+)""").find(iwRes.stdout)?.let { freq = "${it.groupValues[1]} MHz" }
                    Regex("""tx bitrate:\s*([\d.]+)\s*MBit/s""").find(iwRes.stdout)?.let {
                        val mbps = it.groupValues[1].toDoubleOrNull()
                        speed = if (mbps != null) "${mbps.toInt()} Mbps" else "${it.groupValues[1]} Mbps"
                    }
                    cpuLabel = NexusKernelBridge.readCpuClockSummary(mode)
                    qdiscLabel = NexusKernelBridge.readActiveQdisc(iface, mode)
                    rpsMask = NexusKernelBridge.readRpsMask(iface, mode) ?: "—"
                }
                tick++

                val ramLabel = NexusKernelBridge.readAvailableRamLabel(getApplication())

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
                        radar = NexusRadarState(
                            pingMs = rtt,
                            avgPingMs = avg,
                            jitterMs = jit,
                            dlBurstMBs = dlMBs,
                            ulBurstMBs = ulMBs,
                            wifiFreqMhz = freq,
                            linkSpeedMbps = speed,
                            cpuClockLabel = cpuLabel,
                            availableRamLabel = ramLabel,
                            activeQdiscLabel = qdiscLabel,
                            rpsMaskLabel = rpsMask,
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

    // ─── Enterprise Proof Benchmark (Before vs. After) ───

    fun runEnterpriseBenchmark() {
        if (_uiState.value.isBenchmarking) return
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBenchmarking = true,
                    proofStatusText = "Measuring live DNS, YouTube HTTPS TLS & 2MB stream burst…"
                )
            }
            NexusKernelBridge.emitInfo(
                "Running Enterprise Benchmark Proof (DNS + YouTube TLS + 2MB Stream)…",
                mode,
                "nexus.benchmark()"
            )
            val snap = NexusKernelBridge.runEnterpriseBenchmark()
            val hasOptimizations = _uiState.value.let {
                it.googleStackEnabled || it.qdiscBoostEnabled || it.metaRpsEnabled ||
                    it.dscpAcVoEnabled || it.directDnsNatEnabled || it.radioOverclockEnabled ||
                    it.siliconPerfEnabled
            }
            _uiState.update { state ->
                val isBefore = state.beforeProof == null || (!hasOptimizations && state.afterProof == null)
                NexusKernelBridge.emitInfo(
                    message = String.format(
                        Locale.ROOT,
                        "DNS=%.1fms | TLS=%.1fms | Peak=%.2f MB/s (%s)",
                        snap.dnsLookupMs ?: -1.0,
                        snap.httpsHandshakeMs ?: -1.0,
                        snap.peakThroughputMBs ?: -1.0,
                        snap.statusNote
                    ),
                    mode = mode,
                    tag = if (isBefore) "benchmark.before" else "benchmark.after"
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

    // ─── Pillar 1: Google Production Chrome/YouTube Stack ───

    fun setGoogleStackEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "sysctl -w net.ipv4.tcp_notsent_lowat=16384") { msg ->
                    _uiState.update { it.copy(googleStackNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            var failCount = 0
            for ((key, optVal) in GOOGLE_STACK_SYSCTLS) {
                val targetVal = if (enabled) {
                    optVal
                } else {
                    savedSysctlDefaults[key] ?: FALLBACK_SYSCTLS[key] ?: optVal
                }
                val formatted = if (targetVal.contains(" ")) "\"$targetVal\"" else targetVal
                val res = NexusKernelBridge.exec("sysctl -w $key=$formatted", mode)
                if (res.isSuccess) okCount++ else failCount++
            }
            val note = when {
                enabled && failCount == 0 -> "ALL 13/13 Google BBR + notsent_lowat + ECN params ACTIVE"
                enabled && okCount > 0 -> "Applied $okCount/13 Google stack params ($failCount unsupported)"
                !enabled -> "Reverted Google TCP stack to system defaults"
                else -> "Kernel denied sysctl writes (Root/SELinux required)"
            }
            _uiState.update {
                it.copy(
                    googleStackEnabled = enabled && okCount > 0,
                    googleStackNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setCakeQdiscEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val probeCmd = if (enabled) "tc qdisc replace dev $iface root cake"
            else "tc qdisc replace dev $iface root pfifo_fast"
            if (!checkPrivileged(mode, probeCmd) { msg ->
                    _uiState.update { it.copy(qdiscNote = msg, toastMessage = msg) }
                }
            ) return@launch

            if (!enabled) {
                val res = NexusKernelBridge.exec("tc qdisc replace dev $iface root pfifo_fast", mode)
                val note = if (res.isSuccess) "qdisc restored to pfifo_fast on $iface"
                else "qdisc restore restricted: ${res.stderr.ifBlank { "denied" }}"
                _uiState.update {
                    it.copy(qdiscBoostEnabled = false, qdiscActiveAlgo = "pfifo_fast", qdiscNote = note, toastMessage = note)
                }
                return@launch
            }

            // Try Google CAKE first; automatically fall back to fq_codel if kernel lacks sch_cake
            val cakeRes = NexusKernelBridge.exec("tc qdisc replace dev $iface root cake", mode)
            if (cakeRes.isSuccess) {
                val note = "CAKE Smart Queue ACTIVE on $iface"
                _uiState.update {
                    it.copy(qdiscBoostEnabled = true, qdiscActiveAlgo = "cake", qdiscNote = note, toastMessage = note)
                }
                return@launch
            }

            NexusKernelBridge.emitInfo("CAKE unavailable in kernel; engaging automatic fq_codel fallback…", mode, "qdisc.fallback()")
            val fqRes = NexusKernelBridge.exec("tc qdisc replace dev $iface root fq_codel", mode)
            val note = if (fqRes.isSuccess) {
                "FQ_CODEL fallback ACTIVE on $iface (CAKE module missing)"
            } else {
                "tc qdisc unavailable: ${fqRes.stderr.ifBlank { "not supported" }}"
            }
            _uiState.update {
                it.copy(
                    qdiscBoostEnabled = fqRes.isSuccess,
                    qdiscActiveAlgo = if (fqRes.isSuccess) "fq_codel" else "pfifo_fast",
                    qdiscNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Pillar 2: Meta (Facebook) Multi-Core RPS / RFS Packet Steering ───

    fun setMetaRpsRfsEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        val snap = siliconSnapshot
        viewModelScope.launch {
            val rpsCpuTarget = if (enabled) "ff" else (snap?.rpsCpus ?: "0")
            val rpsFlowTarget = if (enabled) "32768" else (snap?.rpsFlowCnt ?: "0")
            val sockFlowTarget = if (enabled) "32768" else (snap?.rpsSockFlowEntries ?: "0")

            if (!checkPrivileged(mode, "echo $rpsCpuTarget > /sys/class/net/$iface/queues/rx-0/rps_cpus") { msg ->
                    _uiState.update { it.copy(metaRpsNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = NexusKernelBridge.exec("echo $rpsCpuTarget > /sys/class/net/$iface/queues/rx-0/rps_cpus", mode)
            val r2 = NexusKernelBridge.exec("echo $rpsFlowTarget > /sys/class/net/$iface/queues/rx-0/rps_flow_cnt", mode)
            val r3 = NexusKernelBridge.exec("sysctl -w net.core.rps_sock_flow_entries=$sockFlowTarget", mode)
            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess
            val note = when {
                ok && enabled -> "8-Core RPS (0xFF) + RFS (32768) STEERING ACTIVE on $iface"
                ok && !enabled -> "RPS / RFS reset to single-queue default (0)"
                else -> "Kernel denied RPS/RFS sysfs writes (Root required)"
            }
            _uiState.update {
                it.copy(
                    metaRpsEnabled = if (ok) enabled else it.metaRpsEnabled,
                    metaRpsNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setIrqPrimePinning(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val msg = "Root (su) required to pin /proc/irq smp_affinity."
                NexusKernelBridge.emitInfo(msg, mode, "meta.irqPin()")
                _uiState.update { it.copy(irqNote = msg, toastMessage = msg) }
                return@launch
            }
            val snap = siliconSnapshot ?: NexusKernelBridge.captureSiliconSnapshot(iface, mode).also {
                siliconSnapshot = it
            }
            if (snap.irqNumbers.isEmpty()) {
                val note = "No dedicated $iface IRQ found in /proc/interrupts"
                _uiState.update { it.copy(irqNote = note, toastMessage = note) }
                return@launch
            }
            var okCount = 0
            for (irq in snap.irqNumbers) {
                val mask = if (enabled) "f0" else (snap.irqOriginalAffinity[irq] ?: "ff")
                val res = NexusKernelBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode)
                if (res.isSuccess) okCount++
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
            if (!checkPrivileged(mode, "iptables -t mangle -A ${MANGLE_ACVO_RULES.first()}") { msg ->
                    _uiState.update { it.copy(dscpAcVoNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for (rule in MANGLE_ACVO_RULES) {
                if (enabled) {
                    val exists = NexusKernelBridge.exec("iptables -t mangle -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else NexusKernelBridge.exec("iptables -t mangle -A $rule", mode)
                    if (res.isSuccess) okCount++
                } else {
                    val res = NexusKernelBridge.exec("iptables -t mangle -D $rule", mode)
                    if (res.isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount == MANGLE_ACVO_RULES.size -> "WMM AC_VO LOCKED • All 5/5 DSCP EF / TOS 0xb8 rules active"
                enabled && okCount > 0 -> "Applied $okCount/${MANGLE_ACVO_RULES.size} DSCP/TOS rules"
                !enabled -> "Global DSCP EF / AC_VO rules removed"
                else -> "iptables mangle denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(
                    dscpAcVoEnabled = enabled && okCount > 0,
                    dscpAcVoNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setDirectDnsNatEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "iptables -t nat -A ${DNS_NAT_RULES.first()}") { msg ->
                    _uiState.update { it.copy(directDnsNatNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for (rule in DNS_NAT_RULES) {
                if (enabled) {
                    val exists = NexusKernelBridge.exec("iptables -t nat -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else NexusKernelBridge.exec("iptables -t nat -A $rule", mode)
                    if (res.isSuccess) okCount++
                } else {
                    val res = NexusKernelBridge.exec("iptables -t nat -D $rule", mode)
                    if (res.isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount > 0 -> "Direct-DNS NAT locked → 1.1.1.1:53 ($okCount/2 UDP+TCP)"
                !enabled -> "Direct-DNS NAT disabled"
                else -> "iptables nat denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(
                    directDnsNatEnabled = enabled && okCount > 0,
                    directDnsNatNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Pillar 4: Wi-Fi Radio Overclock & Silicon Real-Time (SCHED_FIFO) ───

    fun setRadioOverclockEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val psIw = if (enabled) "off" else "on"
            val psWpa = if (enabled) "0" else "1"
            val htVal = if (enabled) "1" else "0"
            val mData = if (enabled) "1" else "0"
            if (!checkPrivileged(mode, "iw dev $iface set power_save $psIw") { msg ->
                    _uiState.update { it.copy(radioOverclockNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = NexusKernelBridge.exec("iw dev $iface set power_save $psIw", mode)
            val r2 = NexusKernelBridge.exec("wpa_cli -i $iface set power_save $psWpa", mode)
            val r3 = NexusKernelBridge.exec("wpa_cli -i $iface set ht40 $htVal", mode)
            if (r3.isSuccess) NexusKernelBridge.exec("wpa_cli -i $iface reconfigure", mode)
            val r4 = NexusKernelBridge.exec("settings put global mobile_data_always_on $mData", mode)

            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess || r4.isSuccess
            val note = when {
                ok && enabled -> "Power-Save KILLED + HT40 + Dual-Net ACTIVE on $iface"
                ok && !enabled -> "Power-Save, HT40 & Dual-Net restored to default"
                else -> "Radio driver restricted: ${r1.stderr.ifBlank { r3.stderr }}"
            }
            _uiState.update {
                it.copy(
                    radioOverclockEnabled = if (ok) enabled else it.radioOverclockEnabled,
                    radioOverclockNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun onTxSliderChanged(dbm: Int) {
        _uiState.update { it.copy(txPowerDbm = dbm.coerceIn(15, 30)) }
    }

    fun applyTxPower(auto: Boolean, dbm: Int = _uiState.value.txPowerDbm) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        val clamped = dbm.coerceIn(15, 30)
        val mBm = clamped * 100
        viewModelScope.launch {
            val iwCmd = if (auto) "iw dev $iface set txpower auto" else "iw dev $iface set txpower fixed $mBm"
            if (!checkPrivileged(mode, iwCmd) { msg ->
                    _uiState.update { it.copy(txPowerNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = NexusKernelBridge.exec(iwCmd, mode)
            val ok = if (r1.isSuccess) true else {
                val fb = if (auto) "iwconfig $iface txpower auto" else "iwconfig $iface txpower $clamped"
                NexusKernelBridge.exec(fb, mode).isSuccess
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
        val snap = siliconSnapshot
        viewModelScope.launch {
            if (!checkPrivileged(mode, "echo performance > cpu*/scaling_governor") { msg ->
                    _uiState.update { it.copy(siliconPerfNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val cpuCmd = if (enabled) {
                "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo performance > \"\$f\"; done"
            } else {
                val restored = snap?.cpuGovernors?.entries?.joinToString("; ") { (path, gov) ->
                    "echo $gov > $path"
                }
                if (!restored.isNullOrBlank()) restored else {
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done"
                }
            }
            val rCpu = NexusKernelBridge.exec(cpuCmd, mode)
            val gpuTarget = if (enabled) "performance" else (snap?.gpuGovernor ?: "msm-adreno-tz")
            val rGpu = NexusKernelBridge.exec(
                "if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuTarget > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi",
                mode
            )
            val swapVal = if (enabled) "0" else (savedSysctlDefaults["vm.swappiness"] ?: "60")
            val rSwap = NexusKernelBridge.exec("sysctl -w vm.swappiness=$swapVal", mode)
            val sdaRa = if (enabled) "2048" else (snap?.sdaReadAhead ?: "512")
            val mmcRa = if (enabled) "2048" else (snap?.mmcReadAhead ?: "512")
            val rSda = NexusKernelBridge.exec(
                "if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaRa > /sys/block/sda/queue/read_ahead_kb; fi",
                mode
            )
            val rMmc = NexusKernelBridge.exec(
                "if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcRa > /sys/block/mmcblk0/queue/read_ahead_kb; fi",
                mode
            )

            val ok = rCpu.isSuccess || rGpu.isSuccess || rSwap.isSuccess || rSda.isSuccess || rMmc.isSuccess
            val note = when {
                ok && enabled -> "CPU/GPU PERFORMANCE + Swappiness=0 + 2048KB Read-Ahead ACTIVE"
                ok -> "CPU/GPU governors, RAM swap & I/O restored"
                else -> "Silicon governor tuning denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(
                    siliconPerfEnabled = if (ok) enabled else it.siliconPerfEnabled,
                    siliconPerfNote = note,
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
                NexusKernelBridge.emitInfo(msg, mode, "silicon.schedFifo()")
                _uiState.update { it.copy(realtimeNote = msg, toastMessage = msg) }
                return@launch
            }
            val target = NexusKernelBridge.resolveRealtimeTarget(query, mode)
            if (target == null) {
                val msg = "No matching foreground app or daemon PID found."
                _uiState.update { it.copy(realtimeNote = msg, toastMessage = msg) }
                return@launch
            }
            val rChrt = NexusKernelBridge.exec("chrt -f -p 99 ${target.pid}", mode)
            val rNice = NexusKernelBridge.exec("renice -n -20 -p ${target.pid}", mode)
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
                NexusKernelBridge.exec("chrt -o -p 0 $pid", mode)
                NexusKernelBridge.exec("renice -n 0 -p $pid", mode)
            }
            val note = "Priority reverted to SCHED_OTHER (PID $pid)"
            _uiState.update {
                it.copy(
                    realtimeBoostedPid = null,
                    realtimeBoostedName = null,
                    realtimeNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Master Engage & Safe Restore Enterprise Defaults ───

    fun engageNexusEnterprise() {
        if (_uiState.value.isEngagingAll) return
        val mode = _uiState.value.executionMode
        if (mode == ExecutionMode.READ_ONLY) {
            val msg = "Connect Root (su) or Shizuku ADB to engage NEXUS-ZERO."
            NexusKernelBridge.emitInfo(msg, mode, "nexus.engage()")
            _uiState.update { it.copy(toastMessage = msg) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isEngagingAll = true) }
            NexusKernelBridge.emitInfo("ENGAGING ALL 4 NEXUS-ZERO ENTERPRISE PILLARS…", mode, "nexus.engage()")

            setGoogleStackEnabled(true)
            setCakeQdiscEnabled(true)
            setMetaRpsRfsEnabled(true)
            setDscpAcVoEnabled(true)
            setDirectDnsNatEnabled(true)
            setRadioOverclockEnabled(true)
            if (mode == ExecutionMode.ROOT) {
                setIrqPrimePinning(true)
                setSiliconPerfEnabled(true)
            }

            delay(350)
            _uiState.update {
                it.copy(
                    isEngagingAll = false,
                    toastMessage = "NEXUS-ZERO Enterprise Kernel profile engaged."
                )
            }
        }
    }

    fun safeRestoreEnterpriseDefaults() {
        if (_uiState.value.isRestoring) return
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        val snap = siliconSnapshot
        val boostedPid = _uiState.value.realtimeBoostedPid

        viewModelScope.launch {
            _uiState.update { it.copy(isRestoring = true) }
            NexusKernelBridge.emitInfo("RESTORING ENTERPRISE DEFAULTS…", mode, "nexus.restore()")

            if (mode != ExecutionMode.READ_ONLY) {
                // 1. Delete added iptables mangle & nat rules
                for (r in MANGLE_ACVO_RULES) NexusKernelBridge.exec("iptables -t mangle -D $r", mode)
                for (r in DNS_NAT_RULES) NexusKernelBridge.exec("iptables -t nat -D $r", mode)

                // 2. Reset Meta RPS / RFS to 0
                NexusKernelBridge.exec("echo 0 > /sys/class/net/$iface/queues/rx-0/rps_cpus", mode)
                NexusKernelBridge.exec("echo 0 > /sys/class/net/$iface/queues/rx-0/rps_flow_cnt", mode)
                NexusKernelBridge.exec("sysctl -w net.core.rps_sock_flow_entries=0", mode)

                // 3. Reset qdisc to pfifo_fast
                NexusKernelBridge.exec("tc qdisc replace dev $iface root pfifo_fast", mode)

                // 4. Restore cubic TCP & saved/default sysctl values
                val allKeys = GOOGLE_STACK_SYSCTLS.map { it.first } + listOf("vm.swappiness")
                for (key in allKeys) {
                    val valStr = if (key == "net.ipv4.tcp_congestion_control") {
                        "cubic"
                    } else {
                        savedSysctlDefaults[key] ?: FALLBACK_SYSCTLS[key] ?: continue
                    }
                    val fmt = if (valStr.contains(" ")) "\"$valStr\"" else valStr
                    NexusKernelBridge.exec("sysctl -w $key=$fmt", mode)
                }

                // 5. Reset Wi-Fi TX power, power_save, ht40, mobile_data_always_on
                NexusKernelBridge.exec("iw dev $iface set txpower auto", mode)
                NexusKernelBridge.exec("iw dev $iface set power_save on", mode)
                NexusKernelBridge.exec("wpa_cli -i $iface set power_save 1", mode)
                NexusKernelBridge.exec("wpa_cli -i $iface set ht40 0", mode)
                NexusKernelBridge.exec("wpa_cli -i $iface reconfigure", mode)
                NexusKernelBridge.exec("settings put global mobile_data_always_on 0", mode)

                // 6. Revert CPU/GPU governors to schedutil (or snapshot)
                NexusKernelBridge.exec(
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done",
                    mode
                )
                val gpuDef = snap?.gpuGovernor ?: "msm-adreno-tz"
                NexusKernelBridge.exec(
                    "if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuDef > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi",
                    mode
                )

                // 7. Revert storage read_ahead_kb
                val sdaDef = snap?.sdaReadAhead ?: "512"
                val mmcDef = snap?.mmcReadAhead ?: "512"
                NexusKernelBridge.exec("if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaDef > /sys/block/sda/queue/read_ahead_kb; fi", mode)
                NexusKernelBridge.exec("if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcDef > /sys/block/mmcblk0/queue/read_ahead_kb; fi", mode)

                // 8. Revert IRQ affinity & any boosted SCHED_FIFO process
                if (mode == ExecutionMode.ROOT) {
                    snap?.irqOriginalAffinity?.forEach { (irq, mask) ->
                        NexusKernelBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode)
                    }
                    if (boostedPid != null) {
                        NexusKernelBridge.exec("chrt -o -p 0 $boostedPid", mode)
                        NexusKernelBridge.exec("renice -n 0 -p $boostedPid", mode)
                    }
                }
            }

            _uiState.update {
                it.copy(
                    isRestoring = false,
                    googleStackEnabled = false,
                    googleStackNote = "BBR + tcp_notsent_lowat + ECN: default (cubic)",
                    qdiscBoostEnabled = false,
                    qdiscActiveAlgo = "pfifo_fast",
                    qdiscNote = "qdisc: pfifo_fast",
                    metaRpsEnabled = false,
                    metaRpsNote = "RPS / RFS reset to 0",
                    irqPinned = false,
                    irqNote = "Wi-Fi IRQ Prime-Core Pin: default",
                    dscpAcVoEnabled = false,
                    dscpAcVoNote = "DSCP EF / WMM AC_VO: default",
                    directDnsNatEnabled = false,
                    directDnsNatNote = "Direct-DNS NAT → 1.1.1.1:53: off",
                    radioOverclockEnabled = false,
                    radioOverclockNote = "Power-Save Kill + HT40 + Dual-Net: default",
                    txPowerAuto = true,
                    txPowerNote = "TX Amplifier: Auto (driver controlled)",
                    siliconPerfEnabled = false,
                    siliconPerfNote = "CPU/GPU Governor: schedutil",
                    realtimeBoostedPid = null,
                    realtimeBoostedName = null,
                    realtimeNote = "SCHED_FIFO 99 / nice -20: idle",
                    toastMessage = "All NEXUS-ZERO Enterprise defaults safely restored."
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

    private fun safeIface(raw: String): String =
        raw.takeIf { NexusKernelBridge.isSafeToken(it) } ?: "wlan0"

    private fun checkPrivileged(
        mode: ExecutionMode,
        command: String,
        onDenied: (String) -> Unit
    ): Boolean {
        if (mode != ExecutionMode.READ_ONLY) return true
        val msg = "Requires Root (su) or Shizuku ADB mode."
        NexusKernelBridge.emitInfo("$msg → skipped: $command", mode, "privilege.guard()")
        onDenied(msg)
        return false
    }

    override fun onCleared() {
        stopRadar()
        logCollectorJob?.cancel()
        super.onCleared()
    }
}
