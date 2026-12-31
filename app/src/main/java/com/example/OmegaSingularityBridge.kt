package com.example

import android.app.ActivityManager
import android.content.Context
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

data class OmegaLogEntry(
    val timeLabel: String,
    val modeTag: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean
)

data class OmegaBenchmarkSnapshot(
    val dnsMs: Double? = null,
    val ttfbMs: Double? = null,
    val peakCombinedMBs: Double? = null,
    val timestampLabel: String = "",
    val statusNote: String = ""
)

data class OmegaFactorySnapshot(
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
    val animatorDurationScale: String? = null,
    val sfLatchUnsignaled: String? = null
)

/**
 * Asynchronous HFT & Data-Center Kernel Bridge for
 * OMEGA-SINGULARITY HFT KERNEL ENGINE (ULTIMATE VIP).
 *
 * Priority: ROOT (su) -> SHIZUKU / ADB SHELL -> READ-ONLY.
 * Streams every non-silent command and kernel response live to [logStream].
 */
object OmegaSingularityBridge {

    private val _logStream = MutableSharedFlow<OmegaLogEntry>(
        replay = 0,
        extraBufferCapacity = 160
    )
    val logStream: SharedFlow<OmegaLogEntry> = _logStream.asSharedFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    private val shortTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    suspend fun detectMode(): ExecutionMode = ShellExecutor.detectMode()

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

    fun emitInfo(message: String, mode: ExecutionMode, tag: String = "omega.singularity()") {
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
            OmegaLogEntry(
                timeLabel = timeFmt.format(Date()),
                modeTag = when (mode) {
                    ExecutionMode.ROOT -> "SU"
                    ExecutionMode.SHIZUKU -> "ADB"
                    ExecutionMode.READ_ONLY -> "RO"
                },
                command = command,
                exitCode = exitCode,
                output = output,
                isError = isError
            )
        )
    }

    /**
     * Detects the active cellular WAN interface (`rmnet_data0`, `ccmni0`, `rmnet0`, etc.).
     */
    suspend fun detectCellularInterface(mode: ExecutionMode): String = withContext(Dispatchers.IO) {
        val upRes = exec("ip -o link show up 2>/dev/null", mode, silent = true)
        val pattern = Regex("""^\d+:\s*([a-zA-Z0-9_.-]+):""", RegexOption.MULTILINE)
        val preferred = listOf("rmnet_data0", "rmnet_data1", "ccmni0", "ccmni1", "rmnet0", "pdp_ip0")
        val upNames = pattern.findAll(upRes.stdout).map { it.groupValues[1] }.toList()
        preferred.firstOrNull { it in upNames }
            ?: upNames.firstOrNull {
                it.startsWith("rmnet") || it.startsWith("ccmni") || it.startsWith("wwan")
            }
            ?: "rmnet_data0"
    }

    /**
     * Reads combined cumulative `(rxBytes, txBytes)` across both [wifiIface] and [cellIface]
     * from `/proc/net/dev` for real combined Dual-Radio burst MB/s telemetry.
     */
    suspend fun readCombinedDualRadioBytes(
        wifiIface: String,
        cellIface: String,
        mode: ExecutionMode
    ): Pair<Long, Long>? = withContext(Dispatchers.IO) {
        val res = exec("cat /proc/net/dev", mode, silent = true)
        var totalRx = 0L
        var totalTx = 0L
        var found = false
        val targets = setOf(wifiIface, cellIface)
        res.stdout.lineSequence().forEach { line ->
            val trimmed = line.trim()
            val iface = trimmed.substringBefore(':', "").trim()
            if (iface in targets) {
                val cols = trimmed.substringAfter(":").trim().split(Regex("\\s+"))
                if (cols.size >= 10) {
                    val rx = cols[0].toLongOrNull() ?: return@forEach
                    val tx = cols[8].toLongOrNull() ?: return@forEach
                    totalRx += rx
                    totalTx += tx
                    found = true
                }
            }
        }
        if (found) totalRx to totalTx else null
    }

    /**
     * Reads active CPU clock frequencies across online cores (returns e.g. "2840MHz (1980 avg)").
     */
    suspend fun readCpuClockSummary(mode: ExecutionMode): String = withContext(Dispatchers.IO) {
        val res = exec(
            "cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq 2>/dev/null",
            mode,
            silent = true
        )
        val khzList = res.stdout.lineSequence()
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { it > 0L }
            .toList()
        if (khzList.isEmpty()) return@withContext "—"
        val peakMhz = khzList.max() / 1000L
        val avgMhz = khzList.average().toLong() / 1000L
        "${peakMhz}MHz (${avgMhz} avg)"
    }

    fun readAvailableRamLabel(context: Context): String {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024L * 1024L)
            val totalMb = mi.totalMem / (1024L * 1024L)
            if (totalMb >= 1024L) {
                String.format(Locale.ROOT, "%.1f / %.1f GB", availMb / 1024.0, totalMb / 1024.0)
            } else {
                "$availMb / $totalMb MB"
            }
        } catch (_: Exception) {
            "—"
        }
    }

    /**
     * Snapshots original factory routing, governors, RPS/RFS, IRQ affinities, animation scales,
     * and SurfaceFlinger prop before applying Omega-Singularity overdrive.
     */
    suspend fun captureFactorySnapshot(wifiIface: String, mode: ExecutionMode): OmegaFactorySnapshot =
        withContext(Dispatchers.IO) {
            val routeLine = exec("ip route show default 2>/dev/null | head -n 1", mode, silent = true)
                .stdout.trim().takeIf { it.startsWith("default ") }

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
            val sfProp = exec("getprop debug.sf.latch_unsignaled", mode, silent = true)
                .stdout.trim().takeIf { it == "0" || it == "1" }

            val irqInfo = PhantomKernelBridge.discoverWifiIrqAndBigCores(wifiIface, mode)

            OmegaFactorySnapshot(
                defaultRoute = routeLine,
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
                animatorDurationScale = durAnim,
                sfLatchUnsignaled = sfProp
            )
        }

    /**
     * Multi-threaded **"Singularity 0000ms Verification"** benchmark:
     * 1. DNS Resolution latency (ms) for `www.youtube.com`
     * 2. YouTube HTTPS Time-To-First-Byte (TTFB ms)
     * 3. Peak Combined Throughput (MB/s) across 2 parallel 1.5 MB Cloudflare streams
     */
    suspend fun runSingularityBenchmark(): OmegaBenchmarkSnapshot = withContext(Dispatchers.IO) {
        var dnsMs: Double? = null
        var ttfbMs: Double? = null
        var peakMBs: Double? = null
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

        // 2. YouTube HTTPS First-Byte Time (TTFB)
        var ttfbConn: HttpURLConnection? = null
        try {
            val url = URL("https://www.youtube.com/generate_204")
            ttfbConn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Connection", "close")
            }
            val start = System.nanoTime()
            ttfbConn.responseCode // Forces connect + TLS + request + first status/header byte
            ttfbMs = (System.nanoTime() - start) / 1_000_000.0
        } catch (_: Exception) {
            notes.add("TTFB err")
        } finally {
            ttfbConn?.disconnect()
        }

        // 3. Multi-threaded Peak Combined Throughput (2 parallel 1.5 MB streams)
        try {
            val wallStart = System.nanoTime()
            val streamBytes = coroutineScope {
                listOf(1, 2).map {
                    async(Dispatchers.IO) {
                        downloadChunkBytes("https://speed.cloudflare.com/__down?bytes=1500000")
                    }
                }.awaitAll()
            }
            val totalBytes = streamBytes.sum()
            val elapsedSec = ((System.nanoTime() - wallStart) / 1_000_000_000.0).coerceAtLeast(0.001)
            if (totalBytes > 0L) {
                peakMBs = (totalBytes / (1024.0 * 1024.0)) / elapsedSec
            } else {
                notes.add("Stream err")
            }
        } catch (_: Exception) {
            notes.add("Stream err")
        }

        val now = shortTimeFmt.format(Date())
        OmegaBenchmarkSnapshot(
            dnsMs = dnsMs,
            ttfbMs = ttfbMs,
            peakCombinedMBs = peakMBs,
            timestampLabel = now,
            statusNote = if (notes.isEmpty()) "Verified live @ $now" else notes.joinToString(" • ")
        )
    }

    private fun downloadChunkBytes(urlString: String): Long {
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
