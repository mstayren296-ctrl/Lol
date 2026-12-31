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
import kotlin.math.abs

data class VirtualNicTelemetry(
    val pingMs: Double? = null,
    val avgPingMs: Double? = null,
    val jitterMs: Double? = null,
    val pacingStatus: String = "—",
    val burstDlMBs: Double = 0.0,
    val burstUlMBs: Double = 0.0,
    val waveformSamples: List<Float> = emptyList()
)

data class VirtualNicUiState(
    val pluginMode: VirtualNicMode = VirtualNicMode.NON_ROOT_VPN,
    val executionMode: ExecutionMode = ExecutionMode.READ_ONLY,
    val wifiInterface: String = "wlan0",
    val shizukuPromptAvailable: Boolean = false,
    val isPluginActive: Boolean = false,
    val isBusy: Boolean = false,

    // Per-module status rows
    val vnicUp: Boolean = false,
    val vnicNote: String = "vnic0 virtual NIC: inactive",
    val pacingOk: Boolean = false,
    val pacingNote: String = "Packet Pacing (fq / cake / fq_codel): default",
    val sysctlOk: Boolean = false,
    val sysctlNote: String = "BBR + notsent_lowat + busy_poll (5 sysctls): default",
    val dscpOk: Boolean = false,
    val dscpNote: String = "DSCP EF / WMM AC_VO (5 rules): default",
    val rpsRadioOk: Boolean = false,
    val rpsRadioNote: String = "Meta RPS (0xFF) + power_save off: default",
    val vpnActive: Boolean = false,
    val vpnNote: String = "tun0 Virtual Tunnel: Standby",

    // Telemetry
    val telemetry: VirtualNicTelemetry = VirtualNicTelemetry(),

    // Console
    val isConsoleExpanded: Boolean = true,
    val consoleLogs: List<VirtualNicLogEntry> = emptyList(),
    val toastMessage: String? = null
)

class VirtualNicViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(VirtualNicUiState())
    val uiState: StateFlow<VirtualNicUiState> = _uiState.asStateFlow()

    private var telemetryJob: Job? = null
    private var logJob: Job? = null
    private var lastNetBytes: Pair<Long, Long>? = null
    private var lastNetSampleNs: Long = 0L

    private var savedSysctls: Map<String, String> = emptyMap()
    private var savedRpsMask: String? = null
    private var kernelActivated = false

    private val recentWaveform = ArrayDeque<Float>(40)
    private val recentRtts = ArrayDeque<Double>(30)

    companion object {
        private const val MAX_LOGS = 150
        private const val MAX_WAVEFORM = 40
        private const val PING_TARGET = "1.1.1.1"
        private const val TELEMETRY_MS = 900L
    }

    init {
        logJob = viewModelScope.launch {
            VirtualNicPluginManager.logStream.collect { entry ->
                _uiState.update { state ->
                    state.copy(consoleLogs = (state.consoleLogs + entry).takeLast(MAX_LOGS))
                }
            }
        }
        viewModelScope.launch {
            VirtualNicVpnService.isRunning.collect { running ->
                _uiState.update { state ->
                    state.copy(
                        vpnActive = running,
                        isPluginActive = kernelActivated || running
                    )
                }
            }
        }
        viewModelScope.launch {
            VirtualNicVpnService.statusText.collect { note ->
                _uiState.update { it.copy(vpnNote = note) }
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            if (!ShellExecutor.isRootAvailable() &&
                VirtualNicPluginManager.isShizukuRunning() &&
                VirtualNicPluginManager.hasShizukuPermission()
            ) {
                VirtualNicPluginManager.bindShizuku { ready ->
                    if (ready) viewModelScope.launch { refreshSystemState() }
                }
            }
            refreshSystemState()
        }
    }

    fun refreshSystemState() {
        viewModelScope.launch {
            val (pluginMode, execMode) = VirtualNicPluginManager.detectMode()
            val promptShizuku = execMode == ExecutionMode.READ_ONLY &&
                VirtualNicPluginManager.isShizukuRunning() &&
                !VirtualNicPluginManager.hasShizukuPermission()
            val iface = VirtualNicPluginManager.detectWifiInterface(execMode)
            val vnicPresent = VirtualNicPluginManager.isVnic0Up(execMode)
            val pacing = VirtualNicPluginManager.readQdiscPacingStatus(iface, execMode)

            _uiState.update {
                it.copy(
                    pluginMode = pluginMode,
                    executionMode = execMode,
                    wifiInterface = iface,
                    shizukuPromptAvailable = promptShizuku,
                    vnicUp = vnicPresent,
                    isPluginActive = kernelActivated || vnicPresent || it.vpnActive,
                    telemetry = it.telemetry.copy(pacingStatus = pacing)
                )
            }

            if (savedSysctls.isEmpty() && execMode != ExecutionMode.READ_ONLY) {
                val (map, rps) = VirtualNicPluginManager.captureOriginalSysctls(iface, execMode)
                savedSysctls = map
                savedRpsMask = rps
            }

            VirtualNicPluginManager.emitInfo(
                "PLUGIN READY • ${pluginMode.badgeLabel} • iface=$iface • qdisc=$pacing",
                execMode
            )
        }
    }

    fun requestShizukuPermission() = VirtualNicPluginManager.requestShizukuPermission()

    fun startTelemetry() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                val mode = _uiState.value.executionMode
                val iface = _uiState.value.wifiInterface.takeIf { VirtualNicPluginManager.isSafeToken(it) } ?: "wlan0"

                val pingRes = VirtualNicPluginManager.exec("ping -c 1 -W 1 $PING_TARGET", mode, silent = true)
                val rtt = Regex("""time=([\d.]+)\s*ms""").find(pingRes.stdout)
                    ?.groupValues?.get(1)?.toDoubleOrNull()

                val nowNs = System.nanoTime()
                val cur = VirtualNicPluginManager.readInterfaceBytes(iface, mode)
                var dl = 0.0
                var ul = 0.0
                val prev = lastNetBytes
                if (prev != null && cur != null && lastNetSampleNs > 0L) {
                    val dt = ((nowNs - lastNetSampleNs) / 1_000_000_000.0).coerceAtLeast(0.1)
                    dl = ((cur.first - prev.first).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dt
                    ul = ((cur.second - prev.second).coerceAtLeast(0L) / (1024.0 * 1024.0)) / dt
                }
                if (cur != null) {
                    lastNetBytes = cur
                    lastNetSampleNs = nowNs
                }

                var pacing = _uiState.value.telemetry.pacingStatus
                if (tick % 3 == 0) {
                    pacing = VirtualNicPluginManager.readQdiscPacingStatus(iface, mode)
                }
                tick++

                if (recentWaveform.size >= MAX_WAVEFORM) recentWaveform.removeFirst()
                recentWaveform.addLast(rtt?.toFloat() ?: -1f)
                if (rtt != null) {
                    if (recentRtts.size >= 30) recentRtts.removeFirst()
                    recentRtts.addLast(rtt)
                }
                val avg = if (recentRtts.isNotEmpty()) recentRtts.average() else null
                val jit = if (recentRtts.size >= 2) {
                    val list = recentRtts.toList()
                    (1 until list.size).sumOf { abs(list[it] - list[it - 1]) } / (list.size - 1)
                } else null

                _uiState.update {
                    it.copy(
                        telemetry = VirtualNicTelemetry(
                            pingMs = rtt,
                            avgPingMs = avg,
                            jitterMs = jit,
                            pacingStatus = pacing,
                            burstDlMBs = dl,
                            burstUlMBs = ul,
                            waveformSamples = recentWaveform.toList()
                        )
                    )
                }
                delay(TELEMETRY_MS)
            }
        }
    }

    fun stopTelemetry() {
        telemetryJob?.cancel()
        telemetryJob = null
    }

    /**
     * Single-tap **Install / Activate Virtual Wired-NIC Plugin**.
     * Uses kernel `vnic0` + `fq pacing` pipeline when Root/Shizuku is available,
     * and invokes [startNonRootVpn] for non-root devices.
     */
    fun activatePlugin(startNonRootVpn: () -> Unit) {
        if (_uiState.value.isBusy) return
        val mode = _uiState.value.executionMode
        val iface = _uiState.value.wifiInterface

        if (mode == ExecutionMode.READ_ONLY) {
            VirtualNicPluginManager.emitInfo("Starting cable-free non-root tun0 Virtual Wired Tunnel…", mode)
            startNonRootVpn()
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val report = VirtualNicPluginManager.activateKernelPlugin(iface, mode)
            val pacing = VirtualNicPluginManager.readQdiscPacingStatus(iface, mode)
            kernelActivated = report.vnicUp || report.sysctlCount > 0 || report.dscpCount > 0 || report.rpsAndRadioOk

            _uiState.update {
                it.copy(
                    isBusy = false,
                    isPluginActive = kernelActivated || it.vpnActive,
                    vnicUp = report.vnicUp,
                    vnicNote = report.vnicNote,
                    pacingOk = report.pacingAlgo != "pfifo_fast",
                    pacingNote = report.pacingNote,
                    sysctlOk = report.sysctlCount > 0,
                    sysctlNote = report.sysctlNote,
                    dscpOk = report.dscpCount > 0,
                    dscpNote = report.dscpNote,
                    rpsRadioOk = report.rpsAndRadioOk,
                    rpsRadioNote = report.rpsAndRadioNote,
                    telemetry = it.telemetry.copy(pacingStatus = pacing),
                    toastMessage = "VIRTUAL WIRED-NIC ACTIVE (CABLE-FREE)"
                )
            }
        }
    }

    fun deactivateAndClean(stopNonRootVpn: () -> Unit) {
        if (_uiState.value.isBusy) return
        val mode = _uiState.value.executionMode
        val iface = _uiState.value.wifiInterface

        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            stopNonRootVpn()

            if (mode != ExecutionMode.READ_ONLY) {
                VirtualNicPluginManager.deactivateAndCleanKernelPlugin(
                    iface = iface,
                    mode = mode,
                    savedSysctls = savedSysctls,
                    savedRps = savedRpsMask
                )
            }
            kernelActivated = false
            val pacing = VirtualNicPluginManager.readQdiscPacingStatus(iface, mode)

            _uiState.update {
                it.copy(
                    isBusy = false,
                    isPluginActive = false,
                    vnicUp = false,
                    vnicNote = "vnic0 removed & cleaned",
                    pacingOk = false,
                    pacingNote = "qdisc restored to pfifo_fast",
                    sysctlOk = false,
                    sysctlNote = "TCP restored to cubic & default sysctls",
                    dscpOk = false,
                    dscpNote = "DSCP EF / AC_VO rules flushed",
                    rpsRadioOk = false,
                    rpsRadioNote = "RPS reset & power_save restored",
                    telemetry = it.telemetry.copy(pacingStatus = pacing),
                    toastMessage = "Virtual Wired-NIC Plugin deactivated & cleaned."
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

    override fun onCleared() {
        stopTelemetry()
        logJob?.cancel()
        super.onCleared()
    }
}
