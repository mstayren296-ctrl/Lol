package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class VirtualNicMode(val badgeLabel: String) {
    ROOT("ROOT (SU) • vnic0"),
    SHIZUKU("SHIZUKU ADB • vnic0"),
    NON_ROOT_VPN("NON-ROOT • tun0 VPN")
}

data class VirtualNicLogEntry(
    val timeLabel: String,
    val modeTag: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean
)

data class VirtualNicActivationReport(
    val vnicUp: Boolean,
    val vnicNote: String,
    val pacingAlgo: String,
    val pacingNote: String,
    val sysctlCount: Int,
    val sysctlNote: String,
    val dscpCount: Int,
    val dscpNote: String,
    val rpsAndRadioOk: Boolean,
    val rpsAndRadioNote: String
)

/**
 * Dynamic Plugin Manager & Execution Core for
 * **VIRTUAL WIRED-NIC PLUGIN (CABLE-FREE 0000ms ENGINE)**.
 *
 * Manages zero-cable software-defined virtual network acceleration across:
 *  - ROOT (`su`) -> `vnic0` dummy link + `fq pacing`/`cake`/`fq_codel` + BBR + busy_poll + DSCP EF + RPS
 *  - SHIZUKU / ADB SHELL -> runs supported subset with live diagnostics
 *  - NON-ROOT -> local `tun0` [VirtualNicVpnService]
 */
object VirtualNicPluginManager {

    private val _logStream = MutableSharedFlow<VirtualNicLogEntry>(
        replay = 0,
        extraBufferCapacity = 128
    )
    val logStream: SharedFlow<VirtualNicLogEntry> = _logStream.asSharedFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    val PLUGIN_SYSCTLS = listOf(
        "net.ipv4.tcp_congestion_control" to "bbr",
        "net.ipv4.tcp_notsent_lowat" to "16384",
        "net.core.busy_poll" to "50",
        "net.core.busy_read" to "50",
        "net.ipv4.tcp_slow_start_after_idle" to "0"
    )

    val MANGLE_ACVO_RULES = listOf(
        "OUTPUT -p udp --dport 53 -j DSCP --set-dscp-class EF",
        "OUTPUT -p udp --dport 443 -j DSCP --set-dscp-class EF",
        "OUTPUT -p tcp --dport 443 -j DSCP --set-dscp-class EF",
        "OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8",
        "OUTPUT -p tcp --dport 1:65535 -j TOS --set-tos 0xb8"
    )

    val FALLBACK_SYSCTLS = mapOf(
        "net.ipv4.tcp_congestion_control" to "cubic",
        "net.ipv4.tcp_notsent_lowat" to "4294967295",
        "net.core.busy_poll" to "0",
        "net.core.busy_read" to "0",
        "net.ipv4.tcp_slow_start_after_idle" to "1"
    )

    suspend fun detectMode(): Pair<VirtualNicMode, ExecutionMode> = withContext(Dispatchers.IO) {
        when (val execMode = ShellExecutor.detectMode()) {
            ExecutionMode.ROOT -> VirtualNicMode.ROOT to execMode
            ExecutionMode.SHIZUKU -> VirtualNicMode.SHIZUKU to execMode
            ExecutionMode.READ_ONLY -> VirtualNicMode.NON_ROOT_VPN to execMode
        }
    }

    suspend fun detectWifiInterface(mode: ExecutionMode): String =
        ShellExecutor.detectWifiInterface(mode)

    fun isShizukuRunning(): Boolean = ShellExecutor.isShizukuInstalledAndRunning()
    fun hasShizukuPermission(): Boolean = ShellExecutor.hasShizukuPermission()
    fun requestShizukuPermission() = ShellExecutor.requestShizukuPermission()
    fun bindShizuku(onChanged: (Boolean) -> Unit) = ShellExecutor.bindShizukuIfPermitted(onChanged)
    fun isSafeToken(value: String): Boolean = ShellExecutor.isSafeToken(value)

    suspend fun exec(
        command: String,
        mode: ExecutionMode,
        silent: Boolean = false
    ): CommandResult = withContext(Dispatchers.IO) {
        val result = ShellExecutor.exec(command, mode)
        if (!silent) {
            emitLog(
                command = command,
                exitCode = result.exitCode,
                output = result.combinedOutput.ifBlank { if (result.isSuccess) "OK" else "(no output)" },
                isError = !result.isSuccess,
                mode = result.modeUsed
            )
        }
        result
    }

    fun emitInfo(message: String, mode: ExecutionMode, tag: String = "vnic.plugin()") {
        emitLog(command = tag, exitCode = 0, output = message, isError = false, mode = mode)
    }

    private fun emitLog(
        command: String,
        exitCode: Int,
        output: String,
        isError: Boolean,
        mode: ExecutionMode
    ) {
        _logStream.tryEmit(
            VirtualNicLogEntry(
                timeLabel = timeFmt.format(Date()),
                modeTag = when (mode) {
                    ExecutionMode.ROOT -> "SU"
                    ExecutionMode.SHIZUKU -> "ADB"
                    ExecutionMode.READ_ONLY -> "VPN"
                },
                command = command,
                exitCode = exitCode,
                output = output,
                isError = isError
            )
        )
    }

    suspend fun readInterfaceBytes(iface: String, mode: ExecutionMode): Pair<Long, Long>? =
        QuantumTitanBridge.readInterfaceBytes(iface, mode)

    /**
     * Reads the active root qdisc & optional pacing rate label on [iface] from `tc qdisc show`.
     */
    suspend fun readQdiscPacingStatus(iface: String, mode: ExecutionMode): String =
        withContext(Dispatchers.IO) {
            val res = exec("tc qdisc show dev $iface 2>/dev/null", mode, silent = true)
            val firstLine = res.stdout.lineSequence().firstOrNull { it.contains("qdisc ") } ?: return@withContext "—"
            val algo = Regex("""qdisc\s+([a-zA-Z0-9_]+)""").find(firstLine)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
                ?: return@withContext "—"
            val maxRate = Regex("""maxrate\s+([0-9a-zA-Z.]+)""").find(firstLine)?.groupValues?.get(1)
            val pacingFlag = if (firstLine.contains("pacing", ignoreCase = true) || algo == "FQ") " PACING" else ""
            if (maxRate != null) "$algo$pacingFlag ($maxRate)" else "$algo$pacingFlag"
        }

    /**
     * Checks whether the virtual `vnic0` interface is currently present and UP.
     */
    suspend fun isVnic0Up(mode: ExecutionMode): Boolean = withContext(Dispatchers.IO) {
        val res = exec("ip link show vnic0 2>/dev/null", mode, silent = true)
        res.isSuccess && res.stdout.contains("vnic0")
    }

    /**
     * Captures original sysctl values and RPS mask before activating the plugin.
     */
    suspend fun captureOriginalSysctls(iface: String, mode: ExecutionMode): Pair<Map<String, String>, String?> =
        withContext(Dispatchers.IO) {
            val map = mutableMapOf<String, String>()
            for ((key, _) in PLUGIN_SYSCTLS) {
                val res = exec("sysctl -n $key", mode, silent = true)
                val v = res.stdout.trim()
                if (res.isSuccess && v.isNotEmpty()) map[key] = v
            }
            val origRps = exec("cat /sys/class/net/$iface/queues/rx-0/rps_cpus 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.isNotEmpty() && it.matches(Regex("^[0-9a-fA-F,]+$")) }
            map to origRps
        }

    /**
     * Single-tap **Install / Activate Virtual Wired-NIC Plugin** pipeline for Root/Shizuku.
     */
    suspend fun activateKernelPlugin(
        iface: String,
        mode: ExecutionMode
    ): VirtualNicActivationReport = withContext(Dispatchers.IO) {
        val safeIface = iface.takeIf { isSafeToken(it) } ?: "wlan0"
        emitInfo("ACTIVATING VIRTUAL WIRED-NIC PLUGIN on $safeIface…", mode)

        // 1. Create & bring up virtual high-speed dummy interface vnic0 (idempotent)
        val exists = exec("ip link show vnic0 2>/dev/null", mode, silent = true)
        val vnicOk = if (exists.isSuccess && exists.stdout.contains("vnic0")) {
            exec("ip link set vnic0 up", mode).isSuccess
        } else {
            val addRes = exec("ip link add vnic0 type dummy && ip link set vnic0 up", mode)
            addRes.isSuccess
        }
        val vnicNote = if (vnicOk) "vnic0 UP (software-defined virtual NIC active)"
        else "vnic0 dummy module blocked (Root/CONFIG_DUMMY required)"

        // 2. Kernel Packet Pacing: fq pacing -> fallback cake -> fallback fq_codel
        var pacingAlgo = "pfifo_fast"
        var pacingNote = "tc pacing unavailable"
        val fqPacing = exec("tc qdisc replace dev $safeIface root fq pacing", mode)
        if (fqPacing.isSuccess) {
            pacingAlgo = "fq pacing"
            pacingNote = "FQ PACING active on $safeIface"
        } else {
            val cake = exec("tc qdisc replace dev $safeIface root cake", mode)
            if (cake.isSuccess) {
                pacingAlgo = "cake"
                pacingNote = "CAKE pacing fallback active on $safeIface"
            } else {
                val fqCodel = exec("tc qdisc replace dev $safeIface root fq_codel", mode)
                if (fqCodel.isSuccess) {
                    pacingAlgo = "fq_codel"
                    pacingNote = "FQ_CODEL fallback active on $safeIface"
                } else {
                    pacingNote = "tc qdisc denied: ${fqPacing.stderr.ifBlank { "unsupported" }}"
                }
            }
        }

        // 3. BBR + notsent_lowat + HFT busy_poll + slow_start_after_idle=0
        var sysctlOk = 0
        for ((key, value) in PLUGIN_SYSCTLS) {
            if (exec("sysctl -w $key=$value", mode).isSuccess) sysctlOk++
        }
        val sysctlNote = "Applied $sysctlOk/${PLUGIN_SYSCTLS.size} wired-grade TCP/HFT sysctls"

        // 4. Hardware DSCP EF + WMM AC_VO Queue Lock (duplicate-safe)
        var dscpOk = 0
        for (rule in MANGLE_ACVO_RULES) {
            val check = exec("iptables -t mangle -C $rule", mode, silent = true)
            val res = if (check.isSuccess) check else exec("iptables -t mangle -A $rule", mode)
            if (res.isSuccess) dscpOk++
        }
        val dscpNote = if (dscpOk == MANGLE_ACVO_RULES.size) {
            "WMM AC_VO LOCKED (5/5 DSCP EF / TOS 0xb8 rules)"
        } else {
            "Applied $dscpOk/${MANGLE_ACVO_RULES.size} DSCP/TOS rules"
        }

        // 5. Meta Multi-Core RPS (0xFF) + Wi-Fi power_save off
        val rpsRes = exec("echo ff > /sys/class/net/$safeIface/queues/rx-0/rps_cpus", mode)
        val psRes = exec("iw dev $safeIface set power_save off", mode)
        val rpsRadioOk = rpsRes.isSuccess || psRes.isSuccess
        val rpsRadioNote = buildString {
            append(if (rpsRes.isSuccess) "RPS 0xFF ON" else "RPS denied")
            append(" • ")
            append(if (psRes.isSuccess) "power_save OFF" else "power_save restricted")
        }

        VirtualNicActivationReport(
            vnicUp = vnicOk,
            vnicNote = vnicNote,
            pacingAlgo = pacingAlgo,
            pacingNote = pacingNote,
            sysctlCount = sysctlOk,
            sysctlNote = sysctlNote,
            dscpCount = dscpOk,
            dscpNote = dscpNote,
            rpsAndRadioOk = rpsRadioOk,
            rpsAndRadioNote = rpsRadioNote
        )
    }

    /**
     * Cleanly deactivates and removes `vnic0`, flushes added iptables rules, restores
     * default `pfifo_fast` qdisc, reverts `cubic` TCP & saved sysctls, resets RPS, and
     * re-enables Wi-Fi power_save.
     */
    suspend fun deactivateAndCleanKernelPlugin(
        iface: String,
        mode: ExecutionMode,
        savedSysctls: Map<String, String>,
        savedRps: String?
    ) = withContext(Dispatchers.IO) {
        val safeIface = iface.takeIf { isSafeToken(it) } ?: "wlan0"
        emitInfo("DEACTIVATING & CLEANING VIRTUAL WIRED-NIC PLUGIN…", mode)

        // 1. Delete virtual interface vnic0
        exec("ip link del vnic0", mode)

        // 2. Delete added iptables mangle rules
        for (rule in MANGLE_ACVO_RULES) {
            exec("iptables -t mangle -D $rule", mode)
        }

        // 3. Restore default qdisc
        exec("tc qdisc replace dev $safeIface root pfifo_fast", mode)

        // 4. Restore cubic TCP & saved sysctl defaults
        for ((key, _) in PLUGIN_SYSCTLS) {
            val target = if (key == "net.ipv4.tcp_congestion_control") {
                "cubic"
            } else {
                savedSysctls[key] ?: FALLBACK_SYSCTLS[key] ?: continue
            }
            exec("sysctl -w $key=$target", mode)
        }

        // 5. Reset RPS mask & Wi-Fi power_save
        val rpsRestore = savedRps ?: "0"
        exec("echo $rpsRestore > /sys/class/net/$safeIface/queues/rx-0/rps_cpus", mode)
        exec("iw dev $safeIface set power_save on", mode)

        emitInfo("Virtual Wired-NIC Plugin cleaned & defaults restored.", mode)
    }
}
