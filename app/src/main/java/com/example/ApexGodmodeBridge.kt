package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ApexTier(val badgeLabel: String) {
    TIER_1_ROOT("TIER 1: ROOT SILICON + KERNEL"),
    TIER_2_SHIZUKU("TIER 2: SHIZUKU / ADB SHELL"),
    TIER_3_EDGE_VPN("TIER 3: NON-ROOT EDGE TUNNEL")
}

data class ApexLogEntry(
    val timeLabel: String,
    val tierTag: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean
)

data class ApexBenchmarkSnapshot(
    val dnsMs: Double? = null,
    val ttfbMs: Double? = null,
    val packetLossPct: Double? = null,
    val burstMBs: Double? = null,
    val timestampLabel: String = "",
    val statusNote: String = ""
)

data class ApexFactorySnapshot(
    val defaultRoute: String? = null,
    val cpuGovernors: Map<String, String> = emptyMap(),
    val gpuGovernor: String? = null,
    val sdaReadAhead: String? = null,
    val mmcReadAhead: String? = null,
    val rpsCpus: String? = null,
    val rpsFlowCnt: String? = null,
    val rpsSockFlowEntries: String? = null,
    val irqNumbers: List<String> = emptyList(),
    val irqOriginalAffinity: Map<String, String> = emptyMap(),
    val windowAnimScale: String? = null,
    val transitionAnimScale: String? = null,
    val animatorDurationScale: String? = null
)

/**
 * Multi-Tier Privilege & Execution Core for
 * **APEX-GODMODE: SILICON & EDGE RELAY ENGINE**.
 *
 * Tiers:
 *  - TIER 1: ROOT SILICON + KERNEL MODE (`su`)
 *  - TIER 2: SHIZUKU / ADB SHELL MODE
 *  - TIER 3: NON-ROOT EDGE TUNNEL MODE (`VpnService`)
 */
object ApexGodmodeBridge {

    private val _logStream = MutableSharedFlow<ApexLogEntry>(
        replay = 0,
        extraBufferCapacity = 160
    )
    val logStream: SharedFlow<ApexLogEntry> = _logStream.asSharedFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    private val shortTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    suspend fun detectTier(): Pair<ApexTier, ExecutionMode> = withContext(Dispatchers.IO) {
        when (val mode = ShellExecutor.detectMode()) {
            ExecutionMode.ROOT -> ApexTier.TIER_1_ROOT to mode
            ExecutionMode.SHIZUKU -> ApexTier.TIER_2_SHIZUKU to mode
            ExecutionMode.READ_ONLY -> ApexTier.TIER_3_EDGE_VPN to mode
        }
    }

    suspend fun detectWifiInterface(mode: ExecutionMode): String =
        ShellExecutor.detectWifiInterface(mode)

    suspend fun detectCellularInterface(mode: ExecutionMode): String =
        OmegaSingularityBridge.detectCellularInterface(mode)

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

    fun emitInfo(message: String, mode: ExecutionMode, tag: String = "apex.godmode()") {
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
            ApexLogEntry(
                timeLabel = timeFmt.format(Date()),
                tierTag = when (mode) {
                    ExecutionMode.ROOT -> "T1-SU"
                    ExecutionMode.SHIZUKU -> "T2-ADB"
                    ExecutionMode.READ_ONLY -> "T3-VPN"
                },
                command = command,
                exitCode = exitCode,
                output = output,
                isError = isError
            )
        )
    }

    suspend fun readCombinedDualRadioBytes(
        wifiIface: String,
        cellIface: String,
        mode: ExecutionMode
    ): Pair<Long, Long>? = OmegaSingularityBridge.readCombinedDualRadioBytes(wifiIface, cellIface, mode)

    /**
     * Captures the active default IPv4 route line (stripped of trailing `initcwnd`/`initrwnd`
     * so we can cleanly apply `ip route change <base> initcwnd 32 initrwnd 32`).
     */
    suspend fun readDefaultRouteBase(mode: ExecutionMode): String? = withContext(Dispatchers.IO) {
        val raw = exec("ip route show default 2>/dev/null | head -n 1", mode, silent = true)
            .stdout.trim()
        if (!raw.startsWith("default ")) return@withContext null
        raw.replace(Regex("""\s+initcwnd\s+\d+"""), "")
            .replace(Regex("""\s+initrwnd\s+\d+"""), "")
            .trim()
            .takeIf { it.isNotEmpty() && it.matches(Regex("^[a-zA-Z0-9_.:/\\s-]+$")) }
    }

    /**
     * Captures factory state snapshot prior to applying Apex-Godmode tweaks.
     */
    suspend fun captureFactorySnapshot(wifiIface: String, mode: ExecutionMode): ApexFactorySnapshot =
        withContext(Dispatchers.IO) {
            val baseRoute = readDefaultRouteBase(mode)

            val cpuGovMap = mutableMapOf<String, String>()
            val cpuRes = exec(
                "for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_governor; do [ -f \"\$f\" ] && echo \"\$f:\$(cat \$f 2>/dev/null)\"; done",
                mode,
                silent = true
            )
            cpuRes.stdout.lineSequence().forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val path = line.substring(0, idx).trim()
                    val gov = line.substring(idx + 1).trim()
                    if (gov.isNotEmpty() && isSafeToken(gov)) cpuGovMap[path] = gov
                }
            }

            val gpuGov = exec("cat /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.isNotEmpty() && isSafeToken(it) }
            val sdaVal = exec("cat /sys/block/sda/queue/read_ahead_kb 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }
            val mmcVal = exec("cat /sys/block/mmcblk0/queue/read_ahead_kb 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }
            val rpsCpus = exec("cat /sys/class/net/$wifiIface/queues/rx-0/rps_cpus 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.isNotEmpty() && it.matches(Regex("^[0-9a-fA-F,]+$")) }
            val rpsFlowCnt = exec("cat /sys/class/net/$wifiIface/queues/rx-0/rps_flow_cnt 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }
            val rpsSockFlow = exec("sysctl -n net.core.rps_sock_flow_entries 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }
            val winAnim = exec("settings get global window_animation_scale", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+(\\.\\d+)?$")) }
            val trAnim = exec("settings get global transition_animation_scale", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+(\\.\\d+)?$")) }
            val durAnim = exec("settings get global animator_duration_scale", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+(\\.\\d+)?$")) }
            val irqInfo = PhantomKernelBridge.discoverWifiIrqAndBigCores(wifiIface, mode)

            ApexFactorySnapshot(
                defaultRoute = baseRoute,
                cpuGovernors = cpuGovMap,
                gpuGovernor = gpuGov,
                sdaReadAhead = sdaVal,
                mmcReadAhead = mmcVal,
                rpsCpus = rpsCpus,
                rpsFlowCnt = rpsFlowCnt,
                rpsSockFlowEntries = rpsSockFlow,
                irqNumbers = irqInfo.irqNumbers,
                irqOriginalAffinity = irqInfo.originalAffinities,
                windowAnimScale = winAnim,
                transitionAnimScale = trAnim,
                animatorDurationScale = durAnim
            )
        }

    /**
     * Enumerates third-party background apps to isolate/restrict noise (excluding our app
     * and the currently focused foreground package).
     */
    suspend fun listBackgroundNoisePackages(
        selfPackage: String,
        foregroundPackage: String?,
        mode: ExecutionMode
    ): List<String> = withContext(Dispatchers.IO) {
        val res = exec("pm list packages -3 2>/dev/null", mode, silent = true)
        res.stdout.lineSequence()
            .map { it.removePrefix("package:").trim() }
            .filter {
                it.isNotEmpty() &&
                    isSafeToken(it) &&
                    it != selfPackage &&
                    it != foregroundPackage &&
                    it != "moe.shizuku.privileged.api"
            }
            .take(16)
            .toList()
    }

    /**
     * Runs the real **"Apex Godmode Proof"** benchmark:
     * 1. DNS Resolution latency (ms)
     * 2. YouTube HTTPS Time-To-First-Byte (TTFB ms)
     * 3. Real ICMP Packet Loss (%) via 5 packets to `1.1.1.1`
     * 4. Parallel Burst Download Speed (MB/s) across 2×1.5 MB Cloudflare streams
     */
    suspend fun runApexProofBenchmark(mode: ExecutionMode): ApexBenchmarkSnapshot =
        withContext(Dispatchers.IO) {
            var dnsMs: Double? = null
            var ttfbMs: Double? = null
            var lossPct: Double? = null
            var burstMBs: Double? = null
            val notes = mutableListOf<String>()

            // 1. DNS Resolution
            try {
                val start = System.nanoTime()
                val addr = InetAddress.getByName("www.youtube.com")
                dnsMs = (System.nanoTime() - start) / 1_000_000.0
                if (addr.hostAddress.isNullOrBlank()) notes.add("DNS empty")
            } catch (_: Exception) {
                notes.add("DNS err")
            }

            // 2. YouTube HTTPS TTFB
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://www.youtube.com/generate_204")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500
                    readTimeout = 4500
                    requestMethod = "GET"
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("Connection", "close")
                }
                val start = System.nanoTime()
                conn.responseCode
                ttfbMs = (System.nanoTime() - start) / 1_000_000.0
            } catch (_: Exception) {
                notes.add("TTFB err")
            } finally {
                conn?.disconnect()
            }

            // 3. Real Packet Loss (%) across 5 ICMP packets
            val pingOut = exec("ping -c 5 -i 0.2 -W 1 1.1.1.1", mode, silent = true)
            val lossMatch = Regex("""(\d+(?:\.\d+)?)%\s+packet\s+loss""").find(pingOut.stdout)
            lossPct = lossMatch?.groupValues?.get(1)?.toDoubleOrNull()
            if (lossPct == null) notes.add("Ping n/a")

            // 4. Parallel Burst Download Speed (2 x 1.5 MB)
            try {
                val wallStart = System.nanoTime()
                val bytes = coroutineScope {
                    listOf(1, 2).map {
                        async(Dispatchers.IO) {
                            downloadChunk("https://speed.cloudflare.com/__down?bytes=1500000")
                        }
                    }.awaitAll().sum()
                }
                val dt = ((System.nanoTime() - wallStart) / 1_000_000_000.0).coerceAtLeast(0.001)
                if (bytes > 0L) {
                    burstMBs = (bytes / (1024.0 * 1024.0)) / dt
                } else {
                    notes.add("Burst err")
                }
            } catch (_: Exception) {
                notes.add("Burst err")
            }

            val now = shortTimeFmt.format(Date())
            ApexBenchmarkSnapshot(
                dnsMs = dnsMs,
                ttfbMs = ttfbMs,
                packetLossPct = lossPct,
                burstMBs = burstMBs,
                timestampLabel = now,
                statusNote = if (notes.isEmpty()) "Verified live @ $now" else notes.joinToString(" • ")
            )
        }

    private fun downloadChunk(urlString: String): Long {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            var total = 0L
            val buf = ByteArray(32 * 1024)
            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read.toLong()
                }
            }
            total
        } catch (_: Exception) {
            0L
        } finally {
            conn?.disconnect()
        }
    }
}
