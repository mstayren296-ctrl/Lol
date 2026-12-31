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

data class TitanRadarState(
    val pingMs: Double? = null,
    val avgPingMs: Double? = null,
    val jitterMs: Double? = null,
    val dlBurstMBs: Double = 0.0,
    val ulBurstMBs: Double = 0.0,
    val wifiFreqMhz: String = "—",
    val linkSpeedMbps: String = "—",
    val cpuClockLabel: String = "—",
    val availableRamLabel: String = "—",
    val waveformSamples: List<Float> = emptyList()
)

data class TitanUiState(
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val shizukuPromptAvailable: Boolean = false,
    val isIgnitingAll: Boolean = false,
    val isRestoring: Boolean = false,

    // Live HUD & Proof Benchmark
    val radar: TitanRadarState = TitanRadarState(),
    val isBenchmarking: Boolean = false,
    val beforeProof: TitanBenchmarkSnapshot? = null,
    val afterProof: TitanBenchmarkSnapshot? = null,
    val proofStatusText: String = "Tap TITAN PROOF to measure DNS, YouTube TLS & Burst MB/s",

    // Pillar 1: Global App, YouTube QUIC & DNS Hardware Fast-Lane
    val globalDscpEnabled: Boolean = false,
    val globalDscpNote: String = "Global DSCP EF / AC_VO: default",
    val dnsHijackEnabled: Boolean = false,
    val dnsHijackNote: String = "DNS NAT → 1.1.1.1:53: off",

    // Pillar 2: 128MB BBR Mega-Stream & FQ_CODEL
    val bbr128MbEnabled: Boolean = false,
    val bbr128MbNote: String = "128MB BBR Mega-Stream: default",
    val fqCodelEnabled: Boolean = false,
    val fqCodelNote: String = "Smart Queue (fq_codel): default",

    // Pillar 3: Wi-Fi Radio Overclock & Dual-Network Bonding
    val radioOverclockEnabled: Boolean = false,
    val radioOverclockNote: String = "Power-Save Kill + HT40: default",
    val txPowerAuto: Boolean = true,
    val txPowerDbm: Int = 26,
    val txPowerNote: String = "TX Amplifier: Auto (driver controlled)",
    val dualNetworkEnabled: Boolean = false,
    val dualNetworkNote: String = "Dual-Network Failover: default",

    // Pillar 4: Silicon Overdrive (CPU/GPU, RAM/I/O, IRQ Pinning)
    val cpuGpuPerfLocked: Boolean = false,
    val cpuGpuNote: String = "CPU/GPU Governor: default",
    val zeroSwapIoEnabled: Boolean = false,
    val zeroSwapIoNote: String = "Zero-Swap RAM & 2MB Read-Ahead: off",
    val irqPinned: Boolean = false,
    val irqNote: String = "Wi-Fi IRQ Prime-Core Pin: default (Root)",

    // Live Kernel & Hardware Console
    val isConsoleExpanded: Boolean = true,
    val consoleLogs: List<TitanLogEntry> = emptyList(),
    val toastMessage: String? = null
)

class QuantumTitanViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(TitanUiState())
    val uiState: StateFlow<TitanUiState> = _uiState.asStateFlow()

    private var radarJob: Job? = null
    private var logCollectorJob: Job? = null
    private var lastNetBytes: Pair<Long, Long>? = null
    private var lastNetSampleTimeNs: Long = 0L

    private var savedSysctlDefaults: Map<String, String> = emptyMap()
    private var siliconSnapshot: SiliconSnapshot? = null

    private val recentWaveform = ArrayDeque<Float>(40)
    private val recentRtts = ArrayDeque<Double>(30)

    companion object {
        private const val MAX_LOGS = 160
        private const val MAX_WAVEFORM = 40
        private const val PING_TARGET = "1.1.1.1"
        private const val RADAR_DELAY_MS = 1000L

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

        private val BBR_128MB_SYSCTL = listOf(
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_slow_start_after_idle" to "0",
            "net.ipv4.tcp_window_scaling" to "1",
            "net.ipv4.tcp_low_latency" to "1",
            "net.ipv4.tcp_fastopen" to "3",
            "net.ipv4.tcp_tw_reuse" to "1",
            "net.core.netdev_max_backlog" to "131072",
            "net.core.rmem_max" to "134217728",
            "net.core.wmem_max" to "134217728",
            "net.ipv4.tcp_rmem" to "4096 262144 134217728",
            "net.ipv4.tcp_wmem" to "4096 262144 134217728",
            "net.ipv4.udp_rmem_min" to "65536",
            "net.ipv4.udp_wmem_min" to "65536"
        )

        private val FALLBACK_SYSCTL = mapOf(
            "net.ipv4.tcp_congestion_control" to "cubic",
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
            "net.ipv4.udp_rmem_min" to "4096",
            "net.ipv4.udp_wmem_min" to "4096",
            "vm.swappiness" to "60",
            "vm.vfs_cache_pressure" to "100"
        )
    }

    init {
        logCollectorJob = viewModelScope.launch {
            QuantumTitanBridge.logStream.collect { entry ->
                _uiState.update { state ->
                    state.copy(consoleLogs = (state.consoleLogs + entry).takeLast(MAX_LOGS))
                }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                QuantumTitanBridge.isShizukuRunning() &&
                QuantumTitanBridge.hasShizukuPermission()
            ) {
                QuantumTitanBridge.bindShizuku { ready ->
                    if (ready) viewModelScope.launch { refreshSystemState() }
                }
            }
            refreshSystemState()
        }
    }

    fun refreshSystemState() {
        viewModelScope.launch {
            val mode = QuantumTitanBridge.detectMode()
            val promptShizuku = mode == ExecutionMode.READ_ONLY &&
                QuantumTitanBridge.isShizukuRunning() &&
                !QuantumTitanBridge.hasShizukuPermission()
            val iface = QuantumTitanBridge.detectWifiInterface(mode)

            _uiState.update {
                it.copy(
                    executionMode = mode,
                    wifiInterface = iface,
                    shizukuPromptAvailable = promptShizuku
                )
            }

            QuantumTitanBridge.emitInfo(
                message = "TITAN OVERDRIVE READY • ${mode.badgeLabel} • iface=$iface",
                mode = mode
            )

            // Snapshot original sysctl values once
            if (savedSysctlDefaults.isEmpty()) {
                val map = mutableMapOf<String, String>()
                val keys = BBR_128MB_SYSCTL.map { it.first } + listOf("vm.swappiness", "vm.vfs_cache_pressure")
                for (key in keys) {
                    val res = QuantumTitanBridge.exec("sysctl -n $key", mode, silent = true)
                    val v = res.stdout.trim().replace(Regex("\\s+"), " ")
                    if (res.isSuccess && v.isNotEmpty()) map[key] = v
                }
                savedSysctlDefaults = map
            }

            // Snapshot original CPU/GPU governors, I/O read_ahead_kb, and Wi-Fi IRQs once
            if (siliconSnapshot == null) {
                siliconSnapshot = QuantumTitanBridge.captureSiliconSnapshot(iface, mode)
                val info = siliconSnapshot
                if (info != null && info.irqNumbers.isNotEmpty()) {
                    _uiState.update {
                        it.copy(irqNote = "Detected IRQ ${info.irqNumbers.joinToString(",")} • Ready to pin")
                    }
                }
            }
        }
    }

    fun requestShizukuPermission() = QuantumTitanBridge.requestShizukuPermission()

    fun startRadar() {
        if (radarJob?.isActive == true) return
        radarJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val mode = _uiState.value.executionMode
                val iface = safeIface(_uiState.value.wifiInterface)

                val pingRes = QuantumTitanBridge.exec("ping -c 1 -W 1 $PING_TARGET", mode, silent = true)
                val rtt = Regex("""time=([\d.]+)\s*ms""").find(pingRes.stdout)?.groupValues?.get(1)?.toDoubleOrNull()

                // Live Download / Upload burst MB/s via /proc/net/dev delta
                val nowNs = System.nanoTime()
                val curBytes = QuantumTitanBridge.readInterfaceBytes(iface, mode)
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

                // Sample Wi-Fi link & CPU clocks every 2 ticks
                var freq = _uiState.value.radar.wifiFreqMhz
                var speed = _uiState.value.radar.linkSpeedMbps
                var cpuLabel = _uiState.value.radar.cpuClockLabel
                if (tick % 2 == 0) {
                    val iwRes = QuantumTitanBridge.exec("iw dev $iface link", mode, silent = true)
                    Regex("""freq:\s*(\d+)""").find(iwRes.stdout)?.let { freq = "${it.groupValues[1]} MHz" }
                    Regex("""tx bitrate:\s*([\d.]+)\s*MBit/s""").find(iwRes.stdout)?.let {
                        val mbps = it.groupValues[1].toDoubleOrNull()
                        speed = if (mbps != null) "${mbps.toInt()} Mbps" else "${it.groupValues[1]} Mbps"
                    }
                    cpuLabel = QuantumTitanBridge.readCpuClockSummary(mode)
                }
                tick++

                val ramLabel = QuantumTitanBridge.readAvailableRamLabel(getApplication())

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
                        radar = TitanRadarState(
                            pingMs = rtt,
                            avgPingMs = avg,
                            jitterMs = jit,
                            dlBurstMBs = dlMBs,
                            ulBurstMBs = ulMBs,
                            wifiFreqMhz = freq,
                            linkSpeedMbps = speed,
                            cpuClockLabel = cpuLabel,
                            availableRamLabel = ramLabel,
                            waveformSamples = recentWaveform.toList()
                        )
                    )
                }

                delay(RADAR_DELAY_MS)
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

    fun runTitanProofBenchmark() {
        if (_uiState.value.isBenchmarking) return
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            _uiState.update {
                it.copy(isBenchmarking = true, proofStatusText = "Running live DNS, YouTube TLS & 2MB burst test…")
            }
            QuantumTitanBridge.emitInfo("Starting Titan Proof benchmark (DNS + YouTube TLS + 2MB Stream)…", mode, "titan.proof()")
            val snap = QuantumTitanBridge.runTitanProofBenchmark()
            val hasBoosts = _uiState.value.let {
                it.globalDscpEnabled || it.bbr128MbEnabled || it.fqCodelEnabled ||
                    it.radioOverclockEnabled || it.cpuGpuPerfLocked || it.dnsHijackEnabled
            }
            _uiState.update { state ->
                val isBefore = state.beforeProof == null || (!hasBoosts && state.afterProof == null)
                val newBefore = if (isBefore) snap else state.beforeProof
                val newAfter = if (isBefore) state.afterProof else snap
                QuantumTitanBridge.emitInfo(
                    message = String.format(
                        Locale.ROOT,
                        "DNS=%.1fms | TLS=%.1fms | Burst=%.2f MB/s (%s)",
                        snap.dnsLookupMs ?: -1.0,
                        snap.httpsHandshakeMs ?: -1.0,
                        snap.peakThroughputMBs ?: -1.0,
                        snap.statusNote
                    ),
                    mode = mode,
                    tag = if (isBefore) "titan.proof.before" else "titan.proof.after"
                )
                state.copy(
                    isBenchmarking = false,
                    beforeProof = newBefore,
                    afterProof = newAfter,
                    proofStatusText = snap.statusNote
                )
            }
        }
    }

    // ─── Pillar 1: Global App, YouTube QUIC & DNS Hardware Fast-Lane ───

    fun setGlobalDscpFastLane(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "iptables -t mangle -A ${MANGLE_RULES.first()}") { msg ->
                    _uiState.update { it.copy(globalDscpNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for (rule in MANGLE_RULES) {
                if (enabled) {
                    val exists = QuantumTitanBridge.exec("iptables -t mangle -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else {
                        QuantumTitanBridge.exec("iptables -t mangle -A $rule", mode)
                    }
                    if (res.isSuccess) okCount++
                } else {
                    val res = QuantumTitanBridge.exec("iptables -t mangle -D $rule", mode)
                    if (res.isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount == MANGLE_RULES.size -> "AC_VO LOCKED • All 5/5 global DSCP/TOS rules active"
                enabled && okCount > 0 -> "Applied $okCount/${MANGLE_RULES.size} DSCP/TOS rules"
                !enabled -> "Global DSCP EF / AC_VO rules flushed"
                else -> "iptables mangle denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(
                    globalDscpEnabled = enabled && okCount > 0,
                    globalDscpNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setDnsNatHijack(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "iptables -t nat -A ${DNS_NAT_RULES.first()}") { msg ->
                    _uiState.update { it.copy(dnsHijackNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            for (rule in DNS_NAT_RULES) {
                if (enabled) {
                    val exists = QuantumTitanBridge.exec("iptables -t nat -C $rule", mode, silent = true)
                    val res = if (exists.isSuccess) exists else {
                        QuantumTitanBridge.exec("iptables -t nat -A $rule", mode)
                    }
                    if (res.isSuccess) okCount++
                } else {
                    val res = QuantumTitanBridge.exec("iptables -t nat -D $rule", mode)
                    if (res.isSuccess) okCount++
                }
            }
            val note = when {
                enabled && okCount > 0 -> "DNS NAT locked → 1.1.1.1:53 ($okCount/2 UDP+TCP)"
                !enabled -> "DNS NAT hijack disabled"
                else -> "iptables nat denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(
                    dnsHijackEnabled = enabled && okCount > 0,
                    dnsHijackNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Pillar 2: 128MB BBR Mega-Stream & FQ_CODEL ───

    fun setBbr128MbProfile(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!checkPrivileged(mode, "sysctl -w net.ipv4.tcp_congestion_control=bbr") { msg ->
                    _uiState.update { it.copy(bbr128MbNote = msg, toastMessage = msg) }
                }
            ) return@launch

            var okCount = 0
            var failCount = 0
            for ((key, optVal) in BBR_128MB_SYSCTL) {
                val value = if (enabled) {
                    optVal
                } else {
                    savedSysctlDefaults[key] ?: FALLBACK_SYSCTL[key] ?: optVal
                }
                val formatted = if (value.contains(" ")) "\"$value\"" else value
                val res = QuantumTitanBridge.exec("sysctl -w $key=$formatted", mode)
                if (res.isSuccess) okCount++ else failCount++
            }
            val note = when {
                enabled && failCount == 0 -> "ALL 13/13 128MB BBR Mega-Stream tweaks ACTIVE"
                enabled && okCount > 0 -> "Applied $okCount/13 tweaks ($failCount unsupported)"
                !enabled -> "Reverted 128MB BBR profile to system defaults"
                else -> "Kernel denied sysctl writes (Root/SELinux required)"
            }
            _uiState.update {
                it.copy(
                    bbr128MbEnabled = enabled && okCount > 0,
                    bbr128MbNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setFqCodelScheduler(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val cmd = if (enabled) "tc qdisc replace dev $iface root fq_codel"
            else "tc qdisc replace dev $iface root pfifo_fast"
            if (!checkPrivileged(mode, cmd) { msg ->
                    _uiState.update { it.copy(fqCodelNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val res = QuantumTitanBridge.exec(cmd, mode)
            val note = when {
                res.isSuccess && enabled -> "FQ_CODEL Smart Queue ACTIVE on $iface"
                res.isSuccess && !enabled -> "qdisc reset to pfifo_fast"
                else -> "tc fq_codel unavailable: ${res.stderr.ifBlank { "not supported" }}"
            }
            _uiState.update {
                it.copy(
                    fqCodelEnabled = enabled && res.isSuccess,
                    fqCodelNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Pillar 3: Wi-Fi Radio Overclock & Dual-Network Zero-Drop Bonding ───

    fun setRadioOverclock(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        viewModelScope.launch {
            val psIw = if (enabled) "off" else "on"
            val psWpa = if (enabled) "0" else "1"
            val htVal = if (enabled) "1" else "0"
            if (!checkPrivileged(mode, "iw dev $iface set power_save $psIw") { msg ->
                    _uiState.update { it.copy(radioOverclockNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = QuantumTitanBridge.exec("iw dev $iface set power_save $psIw", mode)
            val r2 = QuantumTitanBridge.exec("wpa_cli -i $iface set power_save $psWpa", mode)
            val r3 = QuantumTitanBridge.exec("wpa_cli -i $iface set ht40 $htVal", mode)
            if (r3.isSuccess) QuantumTitanBridge.exec("wpa_cli -i $iface reconfigure", mode)

            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess
            val note = when {
                ok && enabled -> "Power-Save KILLED + HT40 engaged on $iface"
                ok && !enabled -> "Power-Save & HT40 restored to default"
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

            val r1 = QuantumTitanBridge.exec(iwCmd, mode)
            val ok = if (r1.isSuccess) {
                true
            } else {
                val fb = if (auto) "iwconfig $iface txpower auto" else "iwconfig $iface txpower $clamped"
                QuantumTitanBridge.exec(fb, mode).isSuccess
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

    fun setDualNetworkFailover(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            val mData = if (enabled) "1" else "0"
            val watchdog = if (enabled) "0" else "1"
            if (!checkPrivileged(mode, "settings put global mobile_data_always_on $mData") { msg ->
                    _uiState.update { it.copy(dualNetworkNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val r1 = QuantumTitanBridge.exec("settings put global mobile_data_always_on $mData", mode)
            val r2 = QuantumTitanBridge.exec("settings put global wifi_watchdog_poor_network_test_enabled $watchdog", mode)
            val ok = r1.isSuccess || r2.isSuccess
            val note = when {
                ok && enabled -> "Dual-Network Instant Failover ACTIVE (Wi-Fi + Cellular)"
                ok -> "Dual-Network settings restored to default"
                else -> "Settings write denied: ${r1.stderr.ifBlank { r2.stderr }}"
            }
            _uiState.update {
                it.copy(
                    dualNetworkEnabled = if (ok) enabled else it.dualNetworkEnabled,
                    dualNetworkNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── Pillar 4: Silicon Overdrive (CPU/GPU, RAM/I/O, IRQ Pinning) ───

    fun setCpuGpuPerformanceLock(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val snap = siliconSnapshot
        viewModelScope.launch {
            if (!checkPrivileged(mode, "echo performance > cpu*/scaling_governor") { msg ->
                    _uiState.update { it.copy(cpuGpuNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val targetGov = if (enabled) "performance" else "schedutil"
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
            val cpuRes = QuantumTitanBridge.exec(cpuCmd, mode)

            val gpuTarget = if (enabled) "performance" else (snap?.gpuGovernor ?: "msm-adreno-tz")
            val gpuRes = QuantumTitanBridge.exec(
                "if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuTarget > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi",
                mode
            )

            val ok = cpuRes.isSuccess || gpuRes.isSuccess
            val note = when {
                ok && enabled -> "CPU & GPU governors locked to PERFORMANCE"
                ok -> "CPU/GPU governors restored (${snap?.gpuGovernor ?: targetGov})"
                else -> "Governor write denied (Root/kernel required)"
            }
            _uiState.update {
                it.copy(
                    cpuGpuPerfLocked = if (ok) enabled else it.cpuGpuPerfLocked,
                    cpuGpuNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setZeroSwapIoBoost(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        val snap = siliconSnapshot
        viewModelScope.launch {
            if (!checkPrivileged(mode, "sysctl -w vm.swappiness=0") { msg ->
                    _uiState.update { it.copy(zeroSwapIoNote = msg, toastMessage = msg) }
                }
            ) return@launch

            val swapVal = if (enabled) "0" else (savedSysctlDefaults["vm.swappiness"] ?: "60")
            val vfsVal = if (enabled) "50" else (savedSysctlDefaults["vm.vfs_cache_pressure"] ?: "100")
            val sdaRa = if (enabled) "2048" else (snap?.sdaReadAhead ?: "512")
            val mmcRa = if (enabled) "2048" else (snap?.mmcReadAhead ?: "512")

            val r1 = QuantumTitanBridge.exec("sysctl -w vm.swappiness=$swapVal", mode)
            val r2 = QuantumTitanBridge.exec("sysctl -w vm.vfs_cache_pressure=$vfsVal", mode)
            val r3 = QuantumTitanBridge.exec(
                "if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaRa > /sys/block/sda/queue/read_ahead_kb; fi",
                mode
            )
            val r4 = QuantumTitanBridge.exec(
                "if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcRa > /sys/block/mmcblk0/queue/read_ahead_kb; fi",
                mode
            )

            val ok = r1.isSuccess || r2.isSuccess || r3.isSuccess || r4.isSuccess
            val note = when {
                ok && enabled -> "Zero-Swap (0), VFS=50 & 2048KB Read-Ahead ACTIVE"
                ok -> "RAM swappiness & I/O read-ahead restored"
                else -> "VM/I/O tuning denied (Root required)"
            }
            _uiState.update {
                it.copy(
                    zeroSwapIoEnabled = if (ok) enabled else it.zeroSwapIoEnabled,
                    zeroSwapIoNote = note,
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
                QuantumTitanBridge.emitInfo(msg, mode, "irq.primePin()")
                _uiState.update { it.copy(irqNote = msg, toastMessage = msg) }
                return@launch
            }
            val snap = siliconSnapshot ?: QuantumTitanBridge.captureSiliconSnapshot(iface, mode).also {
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
                val res = QuantumTitanBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode)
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

    // ─── Master Ignite & Safe Factory Restore ───

    fun igniteTitanOverdrive() {
        if (_uiState.value.isIgnitingAll) return
        val mode = _uiState.value.executionMode
        if (mode == ExecutionMode.READ_ONLY) {
            val msg = "Connect Root (su) or Shizuku ADB to ignite Titan Overdrive."
            QuantumTitanBridge.emitInfo(msg, mode, "titan.ignite()")
            _uiState.update { it.copy(toastMessage = msg) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isIgnitingAll = true) }
            QuantumTitanBridge.emitInfo("IGNITING ALL 4 TITAN OVERDRIVE PILLARS…", mode, "titan.ignite()")

            setGlobalDscpFastLane(true)
            setDnsNatHijack(true)
            setBbr128MbProfile(true)
            setFqCodelScheduler(true)
            setRadioOverclock(true)
            setDualNetworkFailover(true)
            if (mode == ExecutionMode.ROOT) {
                setCpuGpuPerformanceLock(true)
                setZeroSwapIoBoost(true)
                setIrqPrimePinning(true)
            }

            delay(350)
            _uiState.update {
                it.copy(
                    isIgnitingAll = false,
                    toastMessage = "Quantum Overdrive Titan profile engaged."
                )
            }
        }
    }

    fun safeRestoreSystemDefaults() {
        if (_uiState.value.isRestoring) return
        val mode = _uiState.value.executionMode
        val iface = safeIface(_uiState.value.wifiInterface)
        val snap = siliconSnapshot

        viewModelScope.launch {
            _uiState.update { it.copy(isRestoring = true) }
            QuantumTitanBridge.emitInfo("RESTORING SYSTEM DEFAULTS…", mode, "titan.restore()")

            if (mode != ExecutionMode.READ_ONLY) {
                // 1. Flush added iptables mangle & nat rules
                for (r in MANGLE_RULES) QuantumTitanBridge.exec("iptables -t mangle -D $r", mode)
                for (r in DNS_NAT_RULES) QuantumTitanBridge.exec("iptables -t nat -D $r", mode)

                // 2. Reset qdisc to pfifo_fast
                QuantumTitanBridge.exec("tc qdisc replace dev $iface root pfifo_fast", mode)

                // 3. Restore cubic TCP & saved/default sysctl parameters
                val allKeys = BBR_128MB_SYSCTL.map { it.first } + listOf("vm.swappiness", "vm.vfs_cache_pressure")
                for (key in allKeys) {
                    val valStr = if (key == "net.ipv4.tcp_congestion_control") {
                        "cubic"
                    } else {
                        savedSysctlDefaults[key] ?: FALLBACK_SYSCTL[key] ?: continue
                    }
                    val fmt = if (valStr.contains(" ")) "\"$valStr\"" else valStr
                    QuantumTitanBridge.exec("sysctl -w $key=$fmt", mode)
                }

                // 4. Reset Wi-Fi radio TX power, power_save, ht40
                QuantumTitanBridge.exec("iw dev $iface set txpower auto", mode)
                QuantumTitanBridge.exec("iw dev $iface set power_save on", mode)
                QuantumTitanBridge.exec("wpa_cli -i $iface set power_save 1", mode)
                QuantumTitanBridge.exec("wpa_cli -i $iface set ht40 0", mode)
                QuantumTitanBridge.exec("wpa_cli -i $iface reconfigure", mode)

                // 5. Restore dual-network settings
                QuantumTitanBridge.exec("settings put global mobile_data_always_on 0", mode)
                QuantumTitanBridge.exec("settings put global wifi_watchdog_poor_network_test_enabled 1", mode)

                // 6. Revert CPU/GPU governors to schedutil (or saved snapshot)
                QuantumTitanBridge.exec(
                    "for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo schedutil > \"\$f\"; done",
                    mode
                )
                val gpuDefault = snap?.gpuGovernor ?: "msm-adreno-tz"
                QuantumTitanBridge.exec(
                    "if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/governor ]; then echo $gpuDefault > /sys/class/kgsl/kgsl-3d0/devfreq/governor; fi",
                    mode
                )

                // 7. Restore storage read_ahead_kb
                val sdaDef = snap?.sdaReadAhead ?: "512"
                val mmcDef = snap?.mmcReadAhead ?: "512"
                QuantumTitanBridge.exec("if [ -f /sys/block/sda/queue/read_ahead_kb ]; then echo $sdaDef > /sys/block/sda/queue/read_ahead_kb; fi", mode)
                QuantumTitanBridge.exec("if [ -f /sys/block/mmcblk0/queue/read_ahead_kb ]; then echo $mmcDef > /sys/block/mmcblk0/queue/read_ahead_kb; fi", mode)

                // 8. Restore IRQ smp_affinity
                if (mode == ExecutionMode.ROOT) {
                    snap?.irqOriginalAffinity?.forEach { (irq, mask) ->
                        QuantumTitanBridge.exec("echo $mask > /proc/irq/$irq/smp_affinity", mode)
                    }
                }
            }

            _uiState.update {
                it.copy(
                    isRestoring = false,
                    globalDscpEnabled = false,
                    globalDscpNote = "Global DSCP EF / AC_VO: default",
                    dnsHijackEnabled = false,
                    dnsHijackNote = "DNS NAT → 1.1.1.1:53: off",
                    bbr128MbEnabled = false,
                    bbr128MbNote = "128MB BBR Mega-Stream: default",
                    fqCodelEnabled = false,
                    fqCodelNote = "Smart Queue (fq_codel): pfifo_fast",
                    radioOverclockEnabled = false,
                    radioOverclockNote = "Power-Save Kill + HT40: default",
                    txPowerAuto = true,
                    txPowerNote = "TX Amplifier: Auto (driver controlled)",
                    dualNetworkEnabled = false,
                    dualNetworkNote = "Dual-Network Failover: default",
                    cpuGpuPerfLocked = false,
                    cpuGpuNote = "CPU/GPU Governor: schedutil",
                    zeroSwapIoEnabled = false,
                    zeroSwapIoNote = "Zero-Swap RAM & 2MB Read-Ahead: off",
                    irqPinned = false,
                    irqNote = "Wi-Fi IRQ Prime-Core Pin: default",
                    toastMessage = "All Titan hardware & kernel tweaks safely restored."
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
        raw.takeIf { QuantumTitanBridge.isSafeToken(it) } ?: "wlan0"

    private fun checkPrivileged(
        mode: ExecutionMode,
        command: String,
        onDenied: (String) -> Unit
    ): Boolean {
        if (mode != ExecutionMode.READ_ONLY) return true
        val msg = "Requires Root (su) or Shizuku ADB mode."
        QuantumTitanBridge.emitInfo("$msg → skipped: $command", mode, "privilege.guard()")
        onDenied(msg)
        return false
    }

    override fun onCleared() {
        stopRadar()
        logCollectorJob?.cancel()
        super.onCleared()
    }
}
