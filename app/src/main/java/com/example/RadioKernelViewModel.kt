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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class LiveRadioStats(
    val frequencyMhz: String = "—",
    val channelWidth: String = "—",
    val linkSpeedMbps: String = "—",
    val txPowerDbm: String = "—",
    val signalRssiDbm: String = "—",
    val ssid: String = ""
)

data class PingBenchmark(
    val isTesting: Boolean = false,
    val avgPingMs: Double? = null,
    val jitterMs: Double? = null,
    val packetLossPct: Int? = null,
    val samplesCount: Int = 0,
    val statusText: String = "Tap Test Latency to ping 1.1.1.1 (5 packets)"
)

data class TerminalLogEntry(
    val timeLabel: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean,
    val modeTag: String
)

data class KernelBufferDefaults(
    val rmemMax: String,
    val wmemMax: String,
    val tcpRmem: String,
    val tcpWmem: String,
    val tcpLowLatency: String?,
    val tcpFastopen: String?
)

data class RadioKernelUiState(
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val isDetectingMode: Boolean = true,
    val shizukuPromptAvailable: Boolean = false,
    val wifiInterface: String = "wlan0",
    val radioStats: LiveRadioStats = LiveRadioStats(),
    val pingBenchmark: PingBenchmark = PingBenchmark(),

    // Section A: Wi-Fi Radio & Frequency Booster
    val txPowerAuto: Boolean = true,
    val txPowerDbm: Int = 20,
    val txPowerStatusNote: String = "Auto (driver controlled)",
    val isTxPowerBusy: Boolean = false,

    val force40MhzEnabled: Boolean = false,
    val ht40BackupPath: String? = null,
    val ht40StatusNote: String = "Standard channel width",
    val isHt40Busy: Boolean = false,

    // Section B: Linux Kernel TCP/IP & BBR Optimizer
    val availableCongestionAlgos: List<String> = emptyList(),
    val activeCongestionAlgo: String = "",
    val congestionStatusNote: String = "Reading kernel sysctl…",
    val isCongestionBusy: Boolean = false,

    val bufferProfileEnabled: Boolean = false,
    val bufferStatusNote: String = "System default socket buffers",
    val isBufferBusy: Boolean = false,

    // Terminal console & global status
    val isTerminalExpanded: Boolean = true,
    val terminalLogs: List<TerminalLogEntry> = emptyList(),
    val isRestoringDefaults: Boolean = false,
    val bannerFeedback: String? = null
)

class RadioKernelViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(RadioKernelUiState())
    val uiState: StateFlow<RadioKernelUiState> = _uiState.asStateFlow()

    private var telemetryJob: Job? = null
    private var savedBufferDefaults: KernelBufferDefaults? = null
    private var originalCongestionAlgo: String? = null
    private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    companion object {
        private const val MAX_LOG_ENTRIES = 120
        private const val PING_TARGET = "1.1.1.1"
        private const val PING_COUNT = 5

        // Optimal low-latency / high-throughput buffer profile
        private const val OPT_RMEM_MAX = "16777216"
        private const val OPT_WMEM_MAX = "16777216"
        private const val OPT_TCP_RMEM = "4096 87380 16777216"
        private const val OPT_TCP_WMEM = "4096 65536 16777216"
        private const val OPT_LOW_LATENCY = "1"
        private const val OPT_FASTOPEN = "3"

        // Safe fallback Linux defaults if initial snapshot wasn't readable
        private const val DEFAULT_RMEM_MAX = "212992"
        private const val DEFAULT_WMEM_MAX = "212992"
        private const val DEFAULT_TCP_RMEM = "4096 131072 6291456"
        private const val DEFAULT_TCP_WMEM = "4096 16384 4194304"
        private const val DEFAULT_LOW_LATENCY = "0"
        private const val DEFAULT_FASTOPEN = "1"
    }

    fun initializeEngine() {
        viewModelScope.launch {
            _uiState.update { it.copy(isDetectingMode = true) }

            // Attempt Shizuku binding if installed and permitted (non-blocking if absent)
            if (!ShellExecutor.isRootAvailable() &&
                ShellExecutor.isShizukuInstalledAndRunning() &&
                ShellExecutor.hasShizukuPermission()
            ) {
                ShellExecutor.bindShizukuIfPermitted { ready ->
                    if (ready) {
                        viewModelScope.launch { refreshPrivilegeAndState() }
                    }
                }
            }
            refreshPrivilegeAndState()
        }
    }

    fun refreshPrivilegeAndState() {
        viewModelScope.launch {
            val mode = ShellExecutor.detectMode()
            val canRequestShizuku = mode == ExecutionMode.READ_ONLY &&
                ShellExecutor.isShizukuInstalledAndRunning() &&
                !ShellExecutor.hasShizukuPermission()
            val iface = ShellExecutor.detectWifiInterface(mode)

            _uiState.update {
                it.copy(
                    executionMode = mode,
                    isDetectingMode = false,
                    shizukuPromptAvailable = canRequestShizuku,
                    wifiInterface = iface
                )
            }

            appendLog(
                command = "engine.init()",
                exitCode = 0,
                output = "Active mode: ${mode.badgeLabel} | Interface: $iface",
                isError = mode == ExecutionMode.READ_ONLY,
                mode = mode
            )

            loadKernelNetworkState(mode)
            pollRadioStatsOnce()
        }
    }

    fun requestShizukuAuthorization() {
        ShellExecutor.requestShizukuPermission()
    }

    fun startTelemetryPolling() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = viewModelScope.launch {
            while (isActive) {
                pollRadioStatsOnce()
                delay(2000L)
            }
        }
    }

    fun stopTelemetryPolling() {
        telemetryJob?.cancel()
        telemetryJob = null
    }

    private suspend fun pollRadioStatsOnce() {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = state.wifiInterface.takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"

        val wirelessRes = ShellExecutor.exec("cat /proc/net/wireless", mode)
        val iwLinkRes = ShellExecutor.exec("iw dev $iface link", mode)
        val iwInfoRes = ShellExecutor.exec("iw dev $iface info", mode)

        val stats = parseRadioTelemetry(
            iface = iface,
            procWireless = wirelessRes.stdout,
            iwLink = iwLinkRes.stdout,
            iwInfo = iwInfoRes.stdout
        )
        _uiState.update { it.copy(radioStats = stats) }
    }

    private fun parseRadioTelemetry(
        iface: String,
        procWireless: String,
        iwLink: String,
        iwInfo: String
    ): LiveRadioStats {
        var freq = "—"
        var width = "—"
        var speed = "—"
        var txPower = "—"
        var rssi = "—"
        var ssid = ""

        // Parse /proc/net/wireless for RSSI fallback
        procWireless.lineSequence().drop(2).forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("$iface:") || (rssi == "—" && trimmed.contains(":"))) {
                val parts = trimmed.substringAfter(":").trim().split(Regex("\\s+"))
                if (parts.size >= 3) {
                    val levelToken = parts[2].trimEnd('.')
                    val levelNum = levelToken.toDoubleOrNull()
                    if (levelNum != null && levelNum != 0.0) {
                        rssi = "${levelNum.toInt()} dBm"
                    }
                }
            }
        }

        // Parse `iw dev <iface> link`
        Regex("""SSID:\s*(.+)""").find(iwLink)?.let {
            ssid = it.groupValues[1].trim()
        }
        Regex("""freq:\s*(\d+)""").find(iwLink)?.let {
            freq = "${it.groupValues[1]} MHz"
        }
        Regex("""signal:\s*(-?\d+)\s*dBm""").find(iwLink)?.let {
            rssi = "${it.groupValues[1]} dBm"
        }
        Regex("""tx bitrate:\s*([\d.]+)\s*MBit/s""").find(iwLink)?.let {
            val mbps = it.groupValues[1].toDoubleOrNull()
            speed = if (mbps != null) "${mbps.toInt()} Mbps" else "${it.groupValues[1]} Mbps"
        }
        Regex("""(?:width:\s*)(\d+\s*MHz)""").find(iwLink)?.let {
            width = it.groupValues[1].replace(" ", "")
        }

        // Parse `iw dev <iface> info` for channel width & TX power
        if (width == "—") {
            Regex("""width:\s*(\d+)\s*MHz""").find(iwInfo)?.let {
                width = "${it.groupValues[1]}MHz"
            } ?: Regex("""channel\s+\d+\s*\((\d+)\s*MHz\),\s*width:\s*(\d+)\s*MHz""").find(iwInfo)?.let {
                if (freq == "—") freq = "${it.groupValues[1]} MHz"
                width = "${it.groupValues[2]}MHz"
            }
        }
        if (freq == "—") {
            Regex("""\((\d+)\s*MHz\)""").find(iwInfo)?.let {
                freq = "${it.groupValues[1]} MHz"
            }
        }
        Regex("""txpower\s+([\d.]+)\s*dBm""").find(iwInfo)?.let {
            txPower = "${it.groupValues[1]} dBm"
        }

        return LiveRadioStats(
            frequencyMhz = freq,
            channelWidth = width,
            linkSpeedMbps = speed,
            txPowerDbm = txPower,
            signalRssiDbm = rssi,
            ssid = ssid
        )
    }

    fun runPingBenchmark() {
        if (_uiState.value.pingBenchmark.isTesting) return
        val mode = _uiState.value.executionMode
        val cmd = "ping -c $PING_COUNT -W 2 $PING_TARGET"

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    pingBenchmark = it.pingBenchmark.copy(
                        isTesting = true,
                        statusText = "Pinging $PING_TARGET ($PING_COUNT packets)…"
                    )
                )
            }

            val res = ShellExecutor.exec(cmd, mode)
            logCommandResult(res)

            val rtts = Regex("""time=([\d.]+)\s*ms""")
                .findAll(res.stdout)
                .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                .toList()

            val lossMatch = Regex("""(\d+)%\s*packet loss""").find(res.stdout)
            val lossPct = lossMatch?.groupValues?.get(1)?.toIntOrNull()
                ?: if (rtts.isEmpty()) 100 else (((PING_COUNT - rtts.size) * 100) / PING_COUNT)

            if (rtts.isNotEmpty()) {
                val avgPing = rtts.average()
                val jitter = if (rtts.size >= 2) {
                    var diffSum = 0.0
                    for (i in 1 until rtts.size) {
                        diffSum += abs(rtts[i] - rtts[i - 1])
                    }
                    diffSum / (rtts.size - 1)
                } else {
                    0.0
                }
                _uiState.update {
                    it.copy(
                        pingBenchmark = PingBenchmark(
                            isTesting = false,
                            avgPingMs = avgPing,
                            jitterMs = jitter,
                            packetLossPct = lossPct,
                            samplesCount = rtts.size,
                            statusText = String.format(
                                Locale.ROOT,
                                "%d/%d replies from %s • %d%% loss",
                                rtts.size,
                                PING_COUNT,
                                PING_TARGET,
                                lossPct
                            )
                        )
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        pingBenchmark = PingBenchmark(
                            isTesting = false,
                            avgPingMs = null,
                            jitterMs = null,
                            packetLossPct = lossPct,
                            samplesCount = 0,
                            statusText = res.stderr.ifBlank { "No response from $PING_TARGET (check connection)" }
                        )
                    )
                }
            }
        }
    }

    private suspend fun loadKernelNetworkState(mode: ExecutionMode) {
        val availRes = ShellExecutor.exec("sysctl -n net.ipv4.tcp_available_congestion_control", mode)
        logCommandResult(availRes)
        val activeRes = ShellExecutor.exec("sysctl -n net.ipv4.tcp_congestion_control", mode)
        logCommandResult(activeRes)

        val algos = availRes.stdout
            .trim()
            .split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() && ShellExecutor.isSafeToken(it) }
            .ifEmpty { listOf("cubic", "reno") }

        val activeAlgo = activeRes.stdout.trim().takeIf { ShellExecutor.isSafeToken(it) }.orEmpty()
        if (originalCongestionAlgo == null && activeAlgo.isNotEmpty()) {
            originalCongestionAlgo = activeAlgo
        }

        // Snapshot initial buffer values once so Restore Defaults can revert accurately
        val rmemMax = ShellExecutor.exec("sysctl -n net.core.rmem_max", mode).stdout.trim()
        val wmemMax = ShellExecutor.exec("sysctl -n net.core.wmem_max", mode).stdout.trim()
        val tcpRmem = ShellExecutor.exec("sysctl -n net.ipv4.tcp_rmem", mode).stdout.trim().replace(Regex("\\s+"), " ")
        val tcpWmem = ShellExecutor.exec("sysctl -n net.ipv4.tcp_wmem", mode).stdout.trim().replace(Regex("\\s+"), " ")
        val lowLatRes = ShellExecutor.exec("sysctl -n net.ipv4.tcp_low_latency", mode)
        val fastOpenRes = ShellExecutor.exec("sysctl -n net.ipv4.tcp_fastopen", mode)

        if (savedBufferDefaults == null && rmemMax.isNotEmpty() && wmemMax.isNotEmpty()) {
            savedBufferDefaults = KernelBufferDefaults(
                rmemMax = rmemMax,
                wmemMax = wmemMax,
                tcpRmem = tcpRmem.ifBlank { DEFAULT_TCP_RMEM },
                tcpWmem = tcpWmem.ifBlank { DEFAULT_TCP_WMEM },
                tcpLowLatency = if (lowLatRes.isSuccess) lowLatRes.stdout.trim() else null,
                tcpFastopen = if (fastOpenRes.isSuccess) fastOpenRes.stdout.trim() else null
            )
        }

        val bufferOptimized = rmemMax == OPT_RMEM_MAX && wmemMax == OPT_WMEM_MAX

        _uiState.update {
            it.copy(
                availableCongestionAlgos = algos,
                activeCongestionAlgo = activeAlgo,
                congestionStatusNote = when {
                    activeAlgo.isNotEmpty() -> "Active algorithm: $activeAlgo"
                    else -> "Unable to read active algorithm"
                },
                bufferProfileEnabled = bufferOptimized,
                bufferStatusNote = if (bufferOptimized) {
                    "High-throughput 16MB buffers active"
                } else if (rmemMax.isNotEmpty()) {
                    "Current rmem_max: $rmemMax bytes"
                } else {
                    "Read-only or restricted sysctl access"
                }
            )
        }
    }

    fun onTxPowerSliderChanged(dbm: Int) {
        val clamped = dbm.coerceIn(10, 30)
        _uiState.update { it.copy(txPowerDbm = clamped) }
    }

    fun applyTxPower(auto: Boolean, dbm: Int = _uiState.value.txPowerDbm) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = state.wifiInterface.takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"
        val clampedDbm = dbm.coerceIn(10, 30)
        val mBm = clampedDbm * 100

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    txPowerAuto = auto,
                    txPowerDbm = clampedDbm,
                    isTxPowerBusy = true,
                    txPowerStatusNote = if (auto) "Setting TX power to auto…" else "Applying $clampedDbm dBm ($mBm mBm)…"
                )
            }

            if (mode == ExecutionMode.READ_ONLY) {
                val msg = "Requires Root or Shizuku ADB mode to modify radio TX power."
                appendLog(
                    command = if (auto) "iw dev $iface set txpower auto" else "iw dev $iface set txpower fixed $mBm",
                    exitCode = 126,
                    output = msg,
                    isError = true,
                    mode = mode
                )
                _uiState.update { it.copy(isTxPowerBusy = false, txPowerStatusNote = msg, bannerFeedback = msg) }
                return@launch
            }

            val iwCmd = if (auto) {
                "iw dev $iface set txpower auto"
            } else {
                "iw dev $iface set txpower fixed $mBm"
            }
            val iwRes = ShellExecutor.exec(iwCmd, mode)
            logCommandResult(iwRes)

            if (iwRes.isSuccess) {
                val note = if (auto) "TX power set to Auto (driver managed)" else "TX power locked to $clampedDbm dBm ($mBm mBm)"
                _uiState.update { it.copy(isTxPowerBusy = false, txPowerStatusNote = note, bannerFeedback = note) }
                pollRadioStatsOnce()
                return@launch
            }

            // Fallback to legacy iwconfig
            val iwcfgCmd = if (auto) {
                "iwconfig $iface txpower auto"
            } else {
                "iwconfig $iface txpower $clampedDbm"
            }
            val iwcfgRes = ShellExecutor.exec(iwcfgCmd, mode)
            logCommandResult(iwcfgRes)

            val note = if (iwcfgRes.isSuccess) {
                if (auto) "TX power reset to Auto (via iwconfig)" else "TX power set to $clampedDbm dBm (via iwconfig)"
            } else {
                val errDetail = (iwRes.stderr.ifBlank { iwcfgRes.stderr }).ifBlank {
                    "Operation not supported by Wi-Fi driver/firmware"
                }
                "Driver locked TX power: $errDetail"
            }

            _uiState.update {
                it.copy(
                    isTxPowerBusy = false,
                    txPowerStatusNote = note,
                    bannerFeedback = note
                )
            }
            pollRadioStatsOnce()
        }
    }

    fun setForce40Mhz(enabled: Boolean) {
        val state = _uiState.value
        val mode = state.executionMode
        val iface = state.wifiInterface.takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"
        val ht40Value = if (enabled) "1" else "0"

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isHt40Busy = true,
                    ht40StatusNote = if (enabled) "Backing up config & enabling 40MHz HT40…" else "Reverting 2.4GHz channel width…"
                )
            }

            if (mode == ExecutionMode.READ_ONLY) {
                val msg = "Requires Root or Shizuku ADB mode to run wpa_cli."
                appendLog("wpa_cli -i $iface set ht40 $ht40Value", 126, msg, true, mode)
                _uiState.update {
                    it.copy(isHt40Busy = false, force40MhzEnabled = false, ht40StatusNote = msg, bannerFeedback = msg)
                }
                return@launch
            }

            // Safe backup of wpa_supplicant.conf before modifying any Wi-Fi config
            var backupPath = state.ht40BackupPath
            if (enabled && backupPath == null) {
                val checkCmd = "for f in /data/misc/wifi/wpa_supplicant.conf /data/vendor/wifi/wpa/wpa_supplicant.conf; do if [ -f \"\$f\" ]; then cp -p \"\$f\" \"\${f}.apkex.bak\" && echo \"\${f}.apkex.bak\"; break; fi; done"
                val bakRes = ShellExecutor.exec(checkCmd, mode)
                logCommandResult(bakRes)
                if (bakRes.isSuccess && bakRes.stdout.isNotBlank()) {
                    backupPath = bakRes.stdout.trim().lines().firstOrNull()
                }
            }

            val setRes = ShellExecutor.exec("wpa_cli -i $iface set ht40 $ht40Value", mode)
            logCommandResult(setRes)

            val reconfigRes = ShellExecutor.exec("wpa_cli -i $iface reconfigure", mode)
            logCommandResult(reconfigRes)

            val ok = setRes.isSuccess && !setRes.stdout.contains("FAIL", ignoreCase = true)
            val note = when {
                ok && enabled -> {
                    val bakInfo = if (backupPath != null) " (backup saved)" else ""
                    "HT40 40MHz bonding enabled on $iface$bakInfo"
                }
                ok && !enabled -> "HT40 40MHz bonding disabled (default 20MHz/auto)"
                else -> {
                    val reason = (setRes.stderr.ifBlank { setRes.stdout }).ifBlank {
                        reconfigRes.stderr.ifBlank { "wpa_cli unavailable or denied" }
                    }
                    "HT40 failed: $reason"
                }
            }

            _uiState.update {
                it.copy(
                    isHt40Busy = false,
                    force40MhzEnabled = if (ok) enabled else it.force40MhzEnabled,
                    ht40BackupPath = backupPath,
                    ht40StatusNote = note,
                    bannerFeedback = note
                )
            }
            pollRadioStatsOnce()
        }
    }

    fun selectCongestionControl(algo: String) {
        val cleanAlgo = algo.trim()
        if (!ShellExecutor.isSafeToken(cleanAlgo)) return
        val mode = _uiState.value.executionMode

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isCongestionBusy = true,
                    congestionStatusNote = "Switching congestion control to $cleanAlgo…"
                )
            }

            if (mode == ExecutionMode.READ_ONLY) {
                val msg = "Requires Root mode (su) to write kernel sysctl parameters."
                appendLog("sysctl -w net.ipv4.tcp_congestion_control=$cleanAlgo", 126, msg, true, mode)
                _uiState.update {
                    it.copy(isCongestionBusy = false, congestionStatusNote = msg, bannerFeedback = msg)
                }
                return@launch
            }

            val cmd = "sysctl -w net.ipv4.tcp_congestion_control=$cleanAlgo"
            val res = ShellExecutor.exec(cmd, mode)
            logCommandResult(res)

            val verify = ShellExecutor.exec("sysctl -n net.ipv4.tcp_congestion_control", mode)
            val confirmed = verify.stdout.trim().takeIf { ShellExecutor.isSafeToken(it) }
                ?: _uiState.value.activeCongestionAlgo

            val success = res.isSuccess && confirmed == cleanAlgo
            val note = if (success) {
                "Active algorithm switched to $confirmed"
            } else {
                val err = res.stderr.ifBlank { "Permission denied (SELinux/UID restriction or unsupported module)" }
                "Failed to switch to $cleanAlgo: $err"
            }

            _uiState.update {
                it.copy(
                    isCongestionBusy = false,
                    activeCongestionAlgo = confirmed,
                    congestionStatusNote = note,
                    bannerFeedback = note
                )
            }
        }
    }

    fun setBufferProfileEnabled(enabled: Boolean) {
        val mode = _uiState.value.executionMode

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBufferBusy = true,
                    bufferStatusNote = if (enabled) "Applying 16MB low-latency buffer profile…" else "Reverting socket buffers to defaults…"
                )
            }

            val defaults = savedBufferDefaults
            val commands = if (enabled) {
                listOf(
                    "sysctl -w net.core.rmem_max=$OPT_RMEM_MAX",
                    "sysctl -w net.core.wmem_max=$OPT_WMEM_MAX",
                    "sysctl -w net.ipv4.tcp_rmem=\"$OPT_TCP_RMEM\"",
                    "sysctl -w net.ipv4.tcp_wmem=\"$OPT_TCP_WMEM\"",
                    "sysctl -w net.ipv4.tcp_low_latency=$OPT_LOW_LATENCY",
                    "sysctl -w net.ipv4.tcp_fastopen=$OPT_FASTOPEN"
                )
            } else {
                listOfNotNull(
                    "sysctl -w net.core.rmem_max=${defaults?.rmemMax ?: DEFAULT_RMEM_MAX}",
                    "sysctl -w net.core.wmem_max=${defaults?.wmemMax ?: DEFAULT_WMEM_MAX}",
                    "sysctl -w net.ipv4.tcp_rmem=\"${defaults?.tcpRmem ?: DEFAULT_TCP_RMEM}\"",
                    "sysctl -w net.ipv4.tcp_wmem=\"${defaults?.tcpWmem ?: DEFAULT_TCP_WMEM}\"",
                    "sysctl -w net.ipv4.tcp_low_latency=${defaults?.tcpLowLatency ?: DEFAULT_LOW_LATENCY}",
                    "sysctl -w net.ipv4.tcp_fastopen=${defaults?.tcpFastopen ?: DEFAULT_FASTOPEN}"
                )
            }

            if (mode == ExecutionMode.READ_ONLY) {
                val msg = "Requires Root mode (su) to tune Linux kernel socket buffers."
                appendLog(commands.first(), 126, msg, true, mode)
                _uiState.update {
                    it.copy(isBufferBusy = false, bufferStatusNote = msg, bannerFeedback = msg)
                }
                return@launch
            }

            var successCount = 0
            var failCount = 0
            for (cmd in commands) {
                val res = ShellExecutor.exec(cmd, mode)
                logCommandResult(res)
                if (res.isSuccess) successCount++ else failCount++
            }

            val applied = successCount > 0 && if (enabled) successCount >= 4 else true
            val note = when {
                enabled && failCount == 0 -> "All 6 low-latency / 16MB buffer tweaks active"
                enabled && successCount > 0 -> "Applied $successCount/${commands.size} tweaks ($failCount unsupported by kernel)"
                !enabled && successCount > 0 -> "Reverted socket buffers to system defaults"
                else -> "Kernel denied sysctl writes (Root/SELinux required)"
            }

            _uiState.update {
                it.copy(
                    isBufferBusy = false,
                    bufferProfileEnabled = if (enabled) applied else false,
                    bufferStatusNote = note,
                    bannerFeedback = note
                )
            }
        }
    }

    fun restoreDefaults() {
        if (_uiState.value.isRestoringDefaults) return
        val state = _uiState.value
        val mode = state.executionMode
        val iface = state.wifiInterface.takeIf { ShellExecutor.isSafeToken(it) } ?: "wlan0"

        viewModelScope.launch {
            _uiState.update { it.copy(isRestoringDefaults = true) }

            if (mode == ExecutionMode.READ_ONLY) {
                val msg = "No privileged mode active; nothing was modified."
                appendLog("restore.defaults()", 0, msg, false, mode)
                _uiState.update {
                    it.copy(
                        isRestoringDefaults = false,
                        txPowerAuto = true,
                        force40MhzEnabled = false,
                        bufferProfileEnabled = false,
                        bannerFeedback = msg
                    )
                }
                return@launch
            }

            val targetAlgo = when {
                "cubic" in state.availableCongestionAlgos -> "cubic"
                !originalCongestionAlgo.isNullOrBlank() -> originalCongestionAlgo!!
                else -> "cubic"
            }
            val defaults = savedBufferDefaults

            val cmds = buildList {
                add("iw dev $iface set txpower auto")
                if (state.force40MhzEnabled) {
                    add("wpa_cli -i $iface set ht40 0")
                    add("wpa_cli -i $iface reconfigure")
                }
                add("sysctl -w net.ipv4.tcp_congestion_control=$targetAlgo")
                add("sysctl -w net.core.rmem_max=${defaults?.rmemMax ?: DEFAULT_RMEM_MAX}")
                add("sysctl -w net.core.wmem_max=${defaults?.wmemMax ?: DEFAULT_WMEM_MAX}")
                add("sysctl -w net.ipv4.tcp_rmem=\"${defaults?.tcpRmem ?: DEFAULT_TCP_RMEM}\"")
                add("sysctl -w net.ipv4.tcp_wmem=\"${defaults?.tcpWmem ?: DEFAULT_TCP_WMEM}\"")
                add("sysctl -w net.ipv4.tcp_low_latency=${defaults?.tcpLowLatency ?: DEFAULT_LOW_LATENCY}")
                add("sysctl -w net.ipv4.tcp_fastopen=${defaults?.tcpFastopen ?: DEFAULT_FASTOPEN}")
            }

            var okCount = 0
            for (cmd in cmds) {
                val res = ShellExecutor.exec(cmd, mode)
                logCommandResult(res)
                if (res.isSuccess) okCount++
            }

            loadKernelNetworkState(mode)
            pollRadioStatsOnce()

            val summary = "Restore complete ($okCount/${cmds.size} commands succeeded)."
            _uiState.update {
                it.copy(
                    isRestoringDefaults = false,
                    txPowerAuto = true,
                    txPowerStatusNote = "Reset to Auto (driver controlled)",
                    force40MhzEnabled = false,
                    ht40StatusNote = "Standard channel width",
                    bufferProfileEnabled = false,
                    bufferStatusNote = "System default socket buffers",
                    bannerFeedback = summary
                )
            }
        }
    }

    fun toggleTerminalExpanded() {
        _uiState.update { it.copy(isTerminalExpanded = !it.isTerminalExpanded) }
    }

    fun clearTerminalLogs() {
        _uiState.update { it.copy(terminalLogs = emptyList()) }
    }

    fun consumeBannerFeedback() {
        _uiState.update { it.copy(bannerFeedback = null) }
    }

    fun formatLogsForCopy(): String {
        return _uiState.value.terminalLogs.joinToString("\n\n") { entry ->
            buildString {
                append("[${entry.timeLabel}] [${entry.modeTag}] $ ${entry.command} (rc=${entry.exitCode})")
                if (entry.output.isNotBlank()) {
                    append('\n').append(entry.output)
                }
            }
        }
    }

    private fun logCommandResult(res: CommandResult) {
        val output = res.combinedOutput.ifBlank { if (res.isSuccess) "OK" else "(no output)" }
        appendLog(
            command = res.command,
            exitCode = res.exitCode,
            output = output,
            isError = !res.isSuccess,
            mode = res.modeUsed
        )
    }

    private fun appendLog(
        command: String,
        exitCode: Int,
        output: String,
        isError: Boolean,
        mode: ExecutionMode
    ) {
        val entry = TerminalLogEntry(
            timeLabel = timeFormatter.format(Date()),
            command = command,
            exitCode = exitCode,
            output = output,
            isError = isError,
            modeTag = when (mode) {
                ExecutionMode.ROOT -> "SU"
                ExecutionMode.SHIZUKU -> "ADB"
                ExecutionMode.READ_ONLY -> "RO"
            }
        )
        _uiState.update { current ->
            val updated = (current.terminalLogs + entry).takeLast(MAX_LOG_ENTRIES)
            current.copy(terminalLogs = updated)
        }
    }

    override fun onCleared() {
        stopTelemetryPolling()
        super.onCleared()
    }
}
