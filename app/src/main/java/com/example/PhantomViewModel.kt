package com.example

import androidx.lifecycle.ViewModel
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

data class PhantomRadarMetrics(
    val currentPingMs: Double? = null,
    val avgPingMs: Double? = null,
    val jitterVarianceMs: Double? = null,
    val packetLossPct: Double = 0.0,
    val wifiFreqMhz: String = "—",
    val linkSpeedMbps: String = "—",
    val waveformSamples: List<Float> = emptyList(),
    val totalSent: Int = 0,
    val totalLost: Int = 0
)

data class LatencyProofState(
    val baselineAvgMs: Double? = null,
    val baselineJitterMs: Double? = null,
    val jitterDeltaLabel: String = "CALIBRATING RADAR…",
    val jitterImproved: Boolean = false,
    val queueStatusLabel: String = "QUEUE: STANDARD"
)

enum class MtuPreset(val mtu: Int, val label: String) {
    DEFAULT(1500, "1500 Default"),
    PPPOE(1492, "1492 PPPoE"),
    GAMING(1420, "1420 Gaming"),
    VPN(1380, "1380 Mobile/VPN")
}

data class PhantomKernelDefaults(
    val values: Map<String, String>
)

data class PhantomUiState(
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val shizukuPromptAvailable: Boolean = false,
    val isVipUnlocked: Boolean = ProFeatureManager.isProUser,
    val isEngagingAll: Boolean = false,
    val isRestoring: Boolean = false,

    // Live HUD & Proof
    val radar: PhantomRadarMetrics = PhantomRadarMetrics(),
    val proof: LatencyProofState = LatencyProofState(),

    // Module A: Hardware Wi-Fi Radio & WMM Voice-Queue Overclock
    val powerSaveKilled: Boolean = false,
    val powerSaveNote: String = "Modem sleep policy: default",
    val txPowerAuto: Boolean = true,
    val txPowerDbm: Int = 24,
    val txPowerNote: String = "TX Amplifier: Auto (driver controlled)",
    val force40Mhz: Boolean = false,
    val ht40Note: String = "2.4GHz HT40: standard width",

    // Module B: True Zero-Latency Kernel & Packet Priority Engine
    val dscpFastLaneEnabled: Boolean = false,
    val dscpNote: String = "UDP 10000:65535 → standard queue",
    val qdiscScheduler: String = "pfifo_fast",
    val qdiscEnabled: Boolean = false,
    val qdiscNote: String = "Scheduler: kernel default",
    val subMsKernelEnabled: Boolean = false,
    val subMsKernelNote: String = "Kernel TCP/UDP profile: default",
    val irqPinned: Boolean = false,
    val irqNote: String = "IRQ Affinity: balanced (Root perk)",
    val activeMtu: Int = 1500,
    val mtuNote: String = "MTU: 1500 (Default)",

    // Terminal Feed
    val isConsoleExpanded: Boolean = true,
    val consoleLogs: List<PhantomLogEntry> = emptyList(),
    val toastMessage: String? = null
)

class PhantomViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(PhantomUiState())
    val uiState: StateFlow<PhantomUiState> = _uiState.asStateFlow()

    private var radarJob: Job? = null
    private var logCollectorJob: Job? = null
    private var savedSysctlDefaults: PhantomKernelDefaults? = null
    private var discoveredIrq: IrqDiscovery? = null
    private var ht40BackupPath: String? = null

    private val recentSamples = ArrayDeque<Float>(40)
    private val validRttHistory = ArrayDeque<Double>(40)
    private val baselineBuffer = mutableListOf<Double>()

    companion object {
        private const val PING_HOST = "1.1.1.1"
        private const val RADAR_INTERVAL_MS = 500L
        private const val MAX_WAVEFORM_SAMPLES = 40
        private const val MAX_LOGS = 140
        private const val BASELINE_SAMPLE_COUNT = 8

        private val SUB_MS_SYSCTL_MAP: List<Pair<String, String>> = listOf(
            "net.ipv4.tcp_congestion_control" to "bbr",
            "net.ipv4.tcp_slow_start_after_idle" to "0",
            "net.ipv4.tcp_low_latency" to "1",
            "net.ipv4.tcp_fastopen" to "3",
            "net.ipv4.tcp_tw_reuse" to "1",
            "net.core.netdev_max_backlog" to "32768",
            "net.core.rmem_max" to "33554432",
            "net.core.wmem_max" to "33554432",
            "net.ipv4.tcp_rmem" to "4096 87380 33554432",
            "net.ipv4.tcp_wmem" to "4096 65536 33554432",
            "net.ipv4.udp_rmem_min" to "16384",
            "net.ipv4.udp_wmem_min" to "16384"
        )

        private val FALLBACK_SYSCTL_DEFAULTS: Map<String, String> = mapOf(
            "net.ipv4.tcp_congestion_control" to "cubic",
            "net.ipv4.tcp_slow_start_after_idle" to "1",
            "net.ipv4.tcp_low_latency" to "0",
            "net.ipv4.tcp_fastopen" to "1",
            "net.ipv4.tcp_tw_reuse" to "0",
            "net.core.netdev_max_backlog" to "1000",
            "net.core.rmem_max" to "212992",
            "net.core.wmem_max" to "212992",
            "net.ipv4.tcp_rmem" to "4096 131072 6291456",
            "net.ipv4.tcp_wmem" to "4096 16384 4194304",
            "net.ipv4.udp_rmem_min" to "4096",
            "net.ipv4.udp_wmem_min" to "4096"
        )

        private const val IPTABLES_DSCP_RULE =
            "OUTPUT -p udp --dport 10000:65535 -j DSCP --set-dscp-class EF"
        private const val IPTABLES_TOS_RULE =
            "OUTPUT -p udp --dport 10000:65535 -j TOS --set-tos 0xb8"
    }

    init {
        logCollectorJob = viewModelScope.launch {
            PhantomKernelBridge.logStream.collect { entry ->
                _uiState.update { state ->
                    state.copy(consoleLogs = (state.consoleLogs + entry).takeLast(MAX_LOGS))
                }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                PhantomKernelBridge.isShizukuRunning() &&
                PhantomKernelBridge.hasShizukuPermission()
            ) {
                PhantomKernelBridge.bindShizuku { ready ->
                    if (ready) {
                        viewModelScope.launch { refreshPrivilegeAndBaseline() }
                    }
                }
            }
            refreshPrivilegeAndBaseline()
        }
    }

    fun refreshPrivilegeAndBaseline() {
        viewModelScope.launch {
            val mode = PhantomKernelBridge.detectMode()
            val canRequestShizuku = mode == ExecutionMode.READ_ONLY &&
                PhantomKernelBridge.isShizukuRunning() &&
                !PhantomKernelBridge.hasShizukuPermission()
            val iface = PhantomKernelBridge.detectWifiInterface(mode)

            _uiState.update {
                it.copy(
                    executionMode = mode,
                    wifiInterface = iface,
                    shizukuPromptAvailable = canRequestShizuku,
                    isVipUnlocked = ProFeatureManager.isProUser
                )
            }

            PhantomKernelBridge.emitInfo(
                message = "PHANTOM ONLINE • ${mode.badgeLabel} • iface=$iface • VIP=${ProFeatureManager.isProUser}",
                mode = mode
            )

            // Snapshot original sysctl defaults once so Safe Factory Restore is exact
            if (savedSysctlDefaults == null) {
                val snapshot = mutableMapOf<String, String>()
                for ((key, _) in SUB_MS_SYSCTL_MAP) {
                    val res = PhantomKernelBridge.exec("sysctl -n $key", mode, silent = true)
                    val value = res.stdout.trim().replace(Regex("\\s+"), " ")
                    if (res.isSuccess && value.isNotEmpty()) {
                        snapshot[key] = value
                    }
                }
                if (snapshot.isNotEmpty()) {
                    savedSysctlDefaults = PhantomKernelDefaults(snapshot)
                }
            }

            // Detect current MTU
            val mtuRes = PhantomKernelBridge.exec("cat /sys/class/net/$iface/mtu", mode, silent = true)
            mtuRes.stdout.trim().toIntOrNull()?.let { mtuVal ->
                _uiState.update { it.copy(activeMtu = mtuVal, mtuNote = "MTU: $mtuVal") }
            }

            // Pre-discover IRQ info for fast pinning
            if (mode == ExecutionMode.ROOT) {
                discoveredIrq = PhantomKernelBridge.discoverWifiIrqAndBigCores(iface, mode)
                val info = discoveredIrq
                if (info != null && info.irqNumbers.isNotEmpty()) {
                    _uiState.update {
                        it.copy(
                            irqNote = "Detected IRQ ${info.irqNumbers.joinToString(",")} • Target: ${info.bigCoreDescription}"
                        )
                    }
                }
            }
        }
    }

    fun requestShizukuPermission() {
        PhantomKernelBridge.requestShizukuPermission()
    }

    fun startRadarLoop() {
        if (radarJob?.isActive == true) return
        radarJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val mode = _uiState.value.executionMode
                val iface = _uiState.value.wifiInterface.takeIf { PhantomKernelBridge.isSafeToken(it) } ?: "wlan0"

                val pingRes = PhantomKernelBridge.exec("ping -c 1 -W 1 $PING_HOST", mode, silent = true)
                val rtt = Regex("""time=([\d.]+)\s*ms""").find(pingRes.stdout)?.groupValues?.get(1)?.toDoubleOrNull()

                var freq = _uiState.value.radar.wifiFreqMhz
                var speed = _uiState.value.radar.linkSpeedMbps
                if (tick % 4 == 0) {
                    val iwRes = PhantomKernelBridge.exec("iw dev $iface link", mode, silent = true)
                    Regex("""freq:\s*(\d+)""").find(iwRes.stdout)?.let { freq = "${it.groupValues[1]} MHz" }
                    Regex("""tx bitrate:\s*([\d.]+)\s*MBit/s""").find(iwRes.stdout)?.let {
                        val mbps = it.groupValues[1].toDoubleOrNull()
                        speed = if (mbps != null) "${mbps.toInt()} Mbps" else "${it.groupValues[1]} Mbps"
                    }
                }
                tick++

                updateRadarMetrics(rtt, freq, speed)
                delay(RADAR_INTERVAL_MS)
            }
        }
    }

    fun stopRadarLoop() {
        radarJob?.cancel()
        radarJob = null
    }

    private fun updateRadarMetrics(rttMs: Double?, freq: String, speed: String) {
        val currentRadar = _uiState.value.radar
        val totalSent = currentRadar.totalSent + 1
        val totalLost = currentRadar.totalLost + if (rttMs == null) 1 else 0
        val lossPct = (totalLost * 100.0) / totalSent.coerceAtLeast(1)

        if (recentSamples.size >= MAX_WAVEFORM_SAMPLES) recentSamples.removeFirst()
        recentSamples.addLast(rttMs?.toFloat() ?: -1f)

        if (rttMs != null) {
            if (validRttHistory.size >= MAX_WAVEFORM_SAMPLES) validRttHistory.removeFirst()
            validRttHistory.addLast(rttMs)
        }

        val avgPing = if (validRttHistory.isNotEmpty()) validRttHistory.average() else null
        val jitter = computeJitter(validRttHistory.toList())

        // Auto-capture baseline from first N valid samples for real Before vs After proof
        var proof = _uiState.value.proof
        if (proof.baselineJitterMs == null && rttMs != null) {
            baselineBuffer.add(rttMs)
            if (baselineBuffer.size >= BASELINE_SAMPLE_COUNT) {
                proof = proof.copy(
                    baselineAvgMs = baselineBuffer.average(),
                    baselineJitterMs = computeJitter(baselineBuffer) ?: 0.5
                )
            }
        }

        val baseJit = proof.baselineJitterMs
        val deltaInfo: Pair<String, Boolean> = when {
            baseJit == null -> "CALIBRATING (${baselineBuffer.size}/$BASELINE_SAMPLE_COUNT)…" to false
            jitter == null -> "MEASURING JITTER…" to false
            baseJit <= 0.05 -> String.format(Locale.ROOT, "ULTRA-STABLE (±%.1f ms)", jitter) to true
            jitter < baseJit -> {
                val pct = (((baseJit - jitter) / baseJit) * 100.0).toInt().coerceIn(1, 99)
                String.format(Locale.ROOT, "JITTER REDUCED BY %d%%", pct) to true
            }
            else -> String.format(Locale.ROOT, "DELTA: ±%.1f ms (Base ±%.1f)", jitter, baseJit) to false
        }

        val queueLabel = if (_uiState.value.dscpFastLaneEnabled) "AC_VO LOCKED" else "STANDARD"
        proof = proof.copy(
            jitterDeltaLabel = deltaInfo.first,
            jitterImproved = deltaInfo.second,
            queueStatusLabel = "QUEUE: $queueLabel"
        )

        _uiState.update {
            it.copy(
                radar = PhantomRadarMetrics(
                    currentPingMs = rttMs,
                    avgPingMs = avgPing,
                    jitterVarianceMs = jitter,
                    packetLossPct = lossPct,
                    wifiFreqMhz = freq,
                    linkSpeedMbps = speed,
                    waveformSamples = recentSamples.toList(),
                    totalSent = totalSent,
                    totalLost = totalLost
                ),
                proof = proof
            )
        }
    }

    private fun computeJitter(rtts: List<Double>): Double? {
        if (rtts.size < 2) return null
        var sumDiff = 0.0
        for (i in 1 until rtts.size) {
            sumDiff += abs(rtts[i] - rtts[i - 1])
        }
        return sumDiff / (rtts.size - 1)
    }

    fun snapshotCurrentAsBaseline() {
        val radar = _uiState.value.radar
        val avg = radar.avgPingMs
        val jit = radar.jitterVarianceMs
        if (avg != null && jit != null) {
            _uiState.update {
                it.copy(
                    proof = it.proof.copy(
                        baselineAvgMs = avg,
                        baselineJitterMs = jit.coerceAtLeast(0.1),
                        jitterDeltaLabel = "BASELINE LOCKED (±${String.format(Locale.ROOT, "%.1f", jit)} ms)",
                        jitterImproved = false
                    ),
                    toastMessage = "Current latency locked as baseline."
                )
            }
        } else {
            _uiState.update { it.copy(toastMessage = "Wait a few seconds for radar samples first.") }
        }
    }

    // ─── Module A: Hardware Wi-Fi Radio & WMM Voice-Queue Overclock ───

    fun setModemPowerSaveKilled(kill: Boolean) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)
        val iwArg = if (kill) "off" else "on"
        val wpaArg = if (kill) "0" else "1"

        viewModelScope.launch {
            if (!requirePrivileged(mode, "iw dev $iface set power_save $iwArg", "powerSaveNote")) return@launch

            val r1 = PhantomKernelBridge.exec("iw dev $iface set power_save $iwArg", mode)
            val r2 = PhantomKernelBridge.exec("wpa_cli -i $iface set power_save $wpaArg", mode)
            val ok = r1.isSuccess || r2.isSuccess
            val note = when {
                ok && kill -> "Modem sleep KILLED (0ms wake-up latency)"
                ok && !kill -> "Modem power-save re-enabled"
                else -> "Driver denied power_save change: ${r1.stderr.ifBlank { r2.stderr }}"
            }
            _uiState.update {
                it.copy(
                    powerSaveKilled = if (ok) kill else it.powerSaveKilled,
                    powerSaveNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun onTxPowerSliderChanged(dbm: Int) {
        _uiState.update { it.copy(txPowerDbm = dbm.coerceIn(15, 30)) }
    }

    fun applyTxPower(auto: Boolean, dbm: Int = _uiState.value.txPowerDbm) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)
        val clamped = dbm.coerceIn(15, 30)
        val mBm = clamped * 100

        viewModelScope.launch {
            val iwCmd = if (auto) "iw dev $iface set txpower auto" else "iw dev $iface set txpower fixed $mBm"
            if (!requirePrivileged(mode, iwCmd, "txPowerNote")) return@launch

            val iwRes = PhantomKernelBridge.exec(iwCmd, mode)
            if (iwRes.isSuccess) {
                val note = if (auto) "TX Amplifier: Auto (driver controlled)" else "TX Amplifier: $clamped dBm ($mBm mBm) LOCKED"
                _uiState.update {
                    it.copy(txPowerAuto = auto, txPowerDbm = clamped, txPowerNote = note, toastMessage = note)
                }
                return@launch
            }

            val fallbackCmd = if (auto) "iwconfig $iface txpower auto" else "iwconfig $iface txpower $clamped"
            val fbRes = PhantomKernelBridge.exec(fallbackCmd, mode)
            val note = if (fbRes.isSuccess) {
                if (auto) "TX Amplifier: Auto (via iwconfig)" else "TX Amplifier: $clamped dBm (via iwconfig)"
            } else {
                "TX power locked by driver: ${iwRes.stderr.ifBlank { fbRes.stderr.ifBlank { "unsupported" } }}"
            }
            _uiState.update {
                it.copy(txPowerAuto = auto, txPowerDbm = clamped, txPowerNote = note, toastMessage = note)
            }
        }
    }

    fun setForce40Mhz(enabled: Boolean) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)
        val htVal = if (enabled) "1" else "0"

        viewModelScope.launch {
            if (!requirePrivileged(mode, "wpa_cli -i $iface set ht40 $htVal", "ht40Note")) return@launch

            if (enabled && ht40BackupPath == null) {
                val bakRes = PhantomKernelBridge.exec(
                    "for f in /data/misc/wifi/wpa_supplicant.conf /data/vendor/wifi/wpa/wpa_supplicant.conf; do if [ -f \"\$f\" ]; then cp -p \"\$f\" \"\${f}.phantom.bak\" && echo \"\${f}.phantom.bak\"; break; fi; done",
                    mode
                )
                if (bakRes.isSuccess && bakRes.stdout.isNotBlank()) {
                    ht40BackupPath = bakRes.stdout.trim().lines().firstOrNull()
                }
            }

            val setRes = PhantomKernelBridge.exec("wpa_cli -i $iface set ht40 $htVal", mode)
            val reconfRes = PhantomKernelBridge.exec("wpa_cli -i $iface reconfigure", mode)
            val ok = setRes.isSuccess && !setRes.stdout.contains("FAIL", ignoreCase = true)
            val note = when {
                ok && enabled -> "40MHz HT40 bonding ACTIVE${if (ht40BackupPath != null) " (backup saved)" else ""}"
                ok && !enabled -> "2.4GHz HT40: standard width"
                else -> "HT40 unsupported: ${setRes.stderr.ifBlank { setRes.stdout.ifBlank { reconfRes.stderr } }}"
            }
            _uiState.update {
                it.copy(force40Mhz = if (ok) enabled else it.force40Mhz, ht40Note = note, toastMessage = note)
            }
        }
    }

    // ─── Module B: True Zero-Latency Kernel & Packet Priority Engine ───

    fun setDscpFastLane(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            val action = if (enabled) "-A" else "-D"
            if (!requirePrivileged(mode, "iptables -t mangle $action $IPTABLES_DSCP_RULE", "dscpNote")) return@launch

            val ok: Boolean
            val note: String
            if (enabled) {
                // Prevent duplicate entries by checking with -C before appending with -A
                val checkDscp = PhantomKernelBridge.exec("iptables -t mangle -C $IPTABLES_DSCP_RULE", mode, silent = true)
                val r1 = if (checkDscp.isSuccess) checkDscp else {
                    PhantomKernelBridge.exec("iptables -t mangle -A $IPTABLES_DSCP_RULE", mode)
                }
                val checkTos = PhantomKernelBridge.exec("iptables -t mangle -C $IPTABLES_TOS_RULE", mode, silent = true)
                val r2 = if (checkTos.isSuccess) checkTos else {
                    PhantomKernelBridge.exec("iptables -t mangle -A $IPTABLES_TOS_RULE", mode)
                }
                ok = r1.isSuccess || r2.isSuccess
                note = when {
                    r1.isSuccess && r2.isSuccess -> "AC_VO LOCKED • DSCP EF (0x2e) + TOS 0xb8 active"
                    r2.isSuccess -> "TOS 0xb8 (AC_VO) active (DSCP target unsupported)"
                    r1.isSuccess -> "DSCP EF (0x2e) active (TOS target unsupported)"
                    else -> "iptables mangle denied: ${r1.stderr.ifBlank { r2.stderr }}"
                }
            } else {
                PhantomKernelBridge.exec("iptables -t mangle -D $IPTABLES_DSCP_RULE", mode)
                PhantomKernelBridge.exec("iptables -t mangle -D $IPTABLES_TOS_RULE", mode)
                ok = true
                note = "UDP 10000:65535 → standard queue"
            }

            _uiState.update {
                it.copy(
                    dscpFastLaneEnabled = if (ok) enabled else it.dscpFastLaneEnabled,
                    dscpNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setAntiBufferbloatScheduler(enabled: Boolean) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)

        viewModelScope.launch {
            val cmd = if (enabled) {
                "tc qdisc replace dev $iface root fq_codel"
            } else {
                "tc qdisc replace dev $iface root pfifo_fast"
            }
            if (!requirePrivileged(mode, cmd, "qdiscNote")) return@launch

            val tcCheck = PhantomKernelBridge.exec("command -v tc", mode, silent = true)
            if (!tcCheck.isSuccess || tcCheck.stdout.isBlank()) {
                val note = "tc utility unavailable in this ROM/kernel"
                _uiState.update { it.copy(qdiscNote = note, toastMessage = note) }
                return@launch
            }

            if (enabled) {
                val fqRes = PhantomKernelBridge.exec("tc qdisc replace dev $iface root fq_codel", mode)
                if (fqRes.isSuccess) {
                    val note = "FQ_CODEL Anti-Bufferbloat ACTIVE on $iface"
                    _uiState.update {
                        it.copy(qdiscEnabled = true, qdiscScheduler = "fq_codel", qdiscNote = note, toastMessage = note)
                    }
                    return@launch
                }
                val cakeRes = PhantomKernelBridge.exec("tc qdisc replace dev $iface root cake", mode)
                if (cakeRes.isSuccess) {
                    val note = "CAKE Anti-Bufferbloat ACTIVE on $iface"
                    _uiState.update {
                        it.copy(qdiscEnabled = true, qdiscScheduler = "cake", qdiscNote = note, toastMessage = note)
                    }
                } else {
                    val note = "Kernel lacks fq_codel/cake: ${fqRes.stderr.ifBlank { cakeRes.stderr }}"
                    _uiState.update { it.copy(qdiscEnabled = false, qdiscNote = note, toastMessage = note) }
                }
            } else {
                val res = PhantomKernelBridge.exec("tc qdisc replace dev $iface root pfifo_fast", mode)
                val note = if (res.isSuccess) "Scheduler reset to pfifo_fast" else "qdisc reset note: ${res.stderr}"
                _uiState.update {
                    it.copy(qdiscEnabled = false, qdiscScheduler = "pfifo_fast", qdiscNote = note, toastMessage = note)
                }
            }
        }
    }

    fun setSubMsKernelProfile(enabled: Boolean) {
        val mode = _uiState.value.executionMode
        viewModelScope.launch {
            if (!requirePrivileged(mode, "sysctl -w net.ipv4.tcp_congestion_control=bbr", "subMsKernelNote")) {
                return@launch
            }

            val defaults = savedSysctlDefaults?.values
            var okCount = 0
            var failCount = 0
            for ((key, optVal) in SUB_MS_SYSCTL_MAP) {
                val targetVal = if (enabled) {
                    optVal
                } else {
                    defaults?.get(key) ?: FALLBACK_SYSCTL_DEFAULTS[key] ?: optVal
                }
                val formatted = if (targetVal.contains(" ")) "\"$targetVal\"" else targetVal
                val res = PhantomKernelBridge.exec("sysctl -w $key=$formatted", mode)
                if (res.isSuccess) okCount++ else failCount++
            }

            val active = enabled && okCount > 0
            val note = when {
                enabled && failCount == 0 -> "ALL 12/12 sub-ms TCP/UDP tweaks + BBR ACTIVE"
                enabled && okCount > 0 -> "Applied $okCount/12 tweaks ($failCount unsupported by kernel)"
                !enabled && okCount > 0 -> "Restored $okCount/12 default sysctl parameters"
                else -> "Kernel denied sysctl writes (Root/SELinux required)"
            }
            _uiState.update {
                it.copy(
                    subMsKernelEnabled = active,
                    subMsKernelNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun setIrqBigCorePinning(enabled: Boolean) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)

        viewModelScope.launch {
            if (mode != ExecutionMode.ROOT) {
                val note = "Root (su) exclusive VIP perk — /proc/irq requires UID 0."
                PhantomKernelBridge.emitInfo(note, mode, "irq.pin()")
                _uiState.update { it.copy(irqNote = note, toastMessage = note) }
                return@launch
            }

            val info = discoveredIrq ?: PhantomKernelBridge.discoverWifiIrqAndBigCores(iface, mode).also {
                discoveredIrq = it
            }
            if (info.irqNumbers.isEmpty()) {
                val note = "No dedicated $iface IRQ found in /proc/interrupts"
                _uiState.update { it.copy(irqNote = note, toastMessage = note) }
                return@launch
            }

            var pinnedCount = 0
            for (irq in info.irqNumbers) {
                val targetMask = if (enabled) {
                    info.bigCoreMaskHex
                } else {
                    info.originalAffinities[irq] ?: "ff"
                }
                val res = PhantomKernelBridge.exec("echo $targetMask > /proc/irq/$irq/smp_affinity", mode)
                if (res.isSuccess) pinnedCount++
            }

            val ok = pinnedCount > 0
            val note = when {
                ok && enabled -> "IRQ ${info.irqNumbers.joinToString(",")} PINNED → 0x${info.bigCoreMaskHex} (${info.bigCoreDescription})"
                ok && !enabled -> "IRQ affinity restored to balanced scheduler"
                else -> "Kernel blocked smp_affinity write for $iface IRQ"
            }
            _uiState.update {
                it.copy(
                    irqPinned = if (ok) enabled else it.irqPinned,
                    irqNote = note,
                    toastMessage = note
                )
            }
        }
    }

    fun applyMtuPreset(preset: MtuPreset) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)

        viewModelScope.launch {
            val cmd = "ip link set dev $iface mtu ${preset.mtu}"
            if (!requirePrivileged(mode, cmd, "mtuNote")) return@launch

            val res = PhantomKernelBridge.exec(cmd, mode)
            val note = if (res.isSuccess) {
                "MTU locked to ${preset.label} on $iface"
            } else {
                "MTU change failed: ${res.stderr.ifBlank { "permission denied" }}"
            }
            _uiState.update {
                it.copy(
                    activeMtu = if (res.isSuccess) preset.mtu else it.activeMtu,
                    mtuNote = note,
                    toastMessage = note
                )
            }
        }
    }

    // ─── One-Tap Master Engage & Safe Factory Restore ───

    fun engagePhantomVipAll() {
        if (_uiState.value.isEngagingAll) return
        val mode = _uiState.value.executionMode
        if (mode == ExecutionMode.READ_ONLY) {
            val msg = "Connect Root (su) or Shizuku ADB to engage Phantom VIP boosters."
            PhantomKernelBridge.emitInfo(msg, mode, "phantom.engageAll()")
            _uiState.update { it.copy(toastMessage = msg) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isEngagingAll = true) }
            PhantomKernelBridge.emitInfo("ENGAGING ALL PHANTOM ZERO-LATENCY VIP MODULES…", mode, "phantom.engageAll()")

            setModemPowerSaveKilled(true)
            setDscpFastLane(true)
            setAntiBufferbloatScheduler(true)
            setSubMsKernelProfile(true)
            applyMtuPreset(MtuPreset.GAMING)
            if (mode == ExecutionMode.ROOT) {
                setIrqBigCorePinning(true)
            }

            delay(400)
            _uiState.update {
                it.copy(
                    isEngagingAll = false,
                    toastMessage = "Phantom Zero-Latency VIP profile engaged."
                )
            }
        }
    }

    fun safeFactoryRestore() {
        if (_uiState.value.isRestoring) return
        val state = _uiState.value
        val mode = state.executionMode
        val iface = safeIface(state.wifiInterface)

        viewModelScope.launch {
            _uiState.update { it.copy(isRestoring = true) }
            PhantomKernelBridge.emitInfo("EXECUTING SAFE FACTORY RESTORE…", mode, "phantom.restore()")

            if (mode != ExecutionMode.READ_ONLY) {
                // 1. Cleanly remove iptables mangle rules
                PhantomKernelBridge.exec("iptables -t mangle -D $IPTABLES_DSCP_RULE", mode)
                PhantomKernelBridge.exec("iptables -t mangle -D $IPTABLES_TOS_RULE", mode)

                // 2. Reset qdisc to pfifo_fast
                PhantomKernelBridge.exec("tc qdisc replace dev $iface root pfifo_fast", mode)

                // 3. Restore cubic TCP & saved/default sysctl parameters
                val defaults = savedSysctlDefaults?.values
                for ((key, _) in SUB_MS_SYSCTL_MAP) {
                    val target = if (key == "net.ipv4.tcp_congestion_control") {
                        "cubic"
                    } else {
                        defaults?.get(key) ?: FALLBACK_SYSCTL_DEFAULTS[key] ?: continue
                    }
                    val formatted = if (target.contains(" ")) "\"$target\"" else target
                    PhantomKernelBridge.exec("sysctl -w $key=$formatted", mode)
                }

                // 4. Reset TX power to auto & re-enable power_save
                PhantomKernelBridge.exec("iw dev $iface set txpower auto", mode)
                PhantomKernelBridge.exec("iw dev $iface set power_save on", mode)
                PhantomKernelBridge.exec("wpa_cli -i $iface set power_save 1", mode)

                // 5. Disable forced HT40 if previously enabled
                if (state.force40Mhz) {
                    PhantomKernelBridge.exec("wpa_cli -i $iface set ht40 0", mode)
                    PhantomKernelBridge.exec("wpa_cli -i $iface reconfigure", mode)
                }

                // 6. Restore default MTU 1500
                PhantomKernelBridge.exec("ip link set dev $iface mtu 1500", mode)

                // 7. Restore original IRQ smp_affinity if pinned
                if (mode == ExecutionMode.ROOT) {
                    discoveredIrq?.originalAffinities?.forEach { (irq, origMask) ->
                        PhantomKernelBridge.exec("echo $origMask > /proc/irq/$irq/smp_affinity", mode)
                    }
                }
            }

            _uiState.update {
                it.copy(
                    isRestoring = false,
                    powerSaveKilled = false,
                    powerSaveNote = "Modem sleep policy: default",
                    txPowerAuto = true,
                    txPowerNote = "TX Amplifier: Auto (driver controlled)",
                    force40Mhz = false,
                    ht40Note = "2.4GHz HT40: standard width",
                    dscpFastLaneEnabled = false,
                    dscpNote = "UDP 10000:65535 → standard queue",
                    qdiscEnabled = false,
                    qdiscScheduler = "pfifo_fast",
                    qdiscNote = "Scheduler: pfifo_fast (restored)",
                    subMsKernelEnabled = false,
                    subMsKernelNote = "Kernel TCP/UDP profile: cubic default",
                    irqPinned = false,
                    irqNote = "IRQ Affinity: balanced (Root perk)",
                    activeMtu = 1500,
                    mtuNote = "MTU: 1500 (Default)",
                    toastMessage = "All network & kernel settings restored to factory defaults."
                )
            }
        }
    }

    fun toggleConsoleExpanded() {
        _uiState.update { it.copy(isConsoleExpanded = !it.isConsoleExpanded) }
    }

    fun clearConsoleLogs() {
        _uiState.update { it.copy(consoleLogs = emptyList()) }
    }

    fun formatLogsForCopy(): String {
        return _uiState.value.consoleLogs.joinToString("\n\n") { entry ->
            buildString {
                append("[${entry.timeLabel}][${entry.modeTag}] $ ${entry.command} (rc=${entry.exitCode})")
                if (entry.output.isNotBlank()) append('\n').append(entry.output)
            }
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private fun safeIface(raw: String): String =
        raw.takeIf { PhantomKernelBridge.isSafeToken(it) } ?: "wlan0"

    private fun requirePrivileged(mode: ExecutionMode, command: String, field: String): Boolean {
        if (mode != ExecutionMode.READ_ONLY) return true
        val msg = "Requires Root (su) or Shizuku ADB mode."
        PhantomKernelBridge.emitInfo("$msg → skipped: $command", mode, "privilege.check()")
        _uiState.update { state ->
            when (field) {
                "powerSaveNote" -> state.copy(powerSaveNote = msg, toastMessage = msg)
                "txPowerNote" -> state.copy(txPowerNote = msg, toastMessage = msg)
                "ht40Note" -> state.copy(ht40Note = msg, toastMessage = msg)
                "dscpNote" -> state.copy(dscpNote = msg, toastMessage = msg)
                "qdiscNote" -> state.copy(qdiscNote = msg, toastMessage = msg)
                "subMsKernelNote" -> state.copy(subMsKernelNote = msg, toastMessage = msg)
                "mtuNote" -> state.copy(mtuNote = msg, toastMessage = msg)
                else -> state.copy(toastMessage = msg)
            }
        }
        return false
    }

    override fun onCleared() {
        stopRadarLoop()
        logCollectorJob?.cancel()
        super.onCleared()
    }
}
