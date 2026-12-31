package com.example

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class NexusLogEntry(
    val timeLabel: String,
    val modeTag: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean
)

data class NexusBenchmarkSnapshot(
    val dnsLookupMs: Double? = null,
    val httpsHandshakeMs: Double? = null,
    val peakThroughputMBs: Double? = null,
    val timestampLabel: String = "",
    val statusNote: String = ""
)

data class NexusSiliconSnapshot(
    val cpuGovernors: Map<String, String> = emptyMap(),
    val gpuGovernor: String? = null,
    val sdaReadAhead: String? = null,
    val mmcReadAhead: String? = null,
    val rpsCpus: String? = null,
    val rpsFlowCnt: String? = null,
    val rpsSockFlowEntries: String? = null,
    val irqNumbers: List<String> = emptyList(),
    val irqOriginalAffinity: Map<String, String> = emptyMap()
)

data class RealtimeTargetInfo(
    val pid: Int,
    val processName: String
)

/**
 * Asynchronous Enterprise Kernel & Hardware Execution Bridge for
 * NEXUS-ZERO ENTERPRISE KERNEL ENGINE (GOOGLE & META EDITION).
 *
 * Priority order: ROOT (su) -> SHIZUKU / ADB SHELL -> READ-ONLY.
 * Streams every non-silent command and kernel response live to [logStream].
 */
object NexusKernelBridge {

    private val _logStream = MutableSharedFlow<NexusLogEntry>(
        replay = 0,
        extraBufferCapacity = 128
    )
    val logStream: SharedFlow<NexusLogEntry> = _logStream.asSharedFlow()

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

    fun emitInfo(message: String, mode: ExecutionMode, tag: String = "nexus.zero()") {
        emitLog(
            command = tag,
            exitCode = 0,
            output = message,
            isError = false,
            mode = mode
        )
    }

    private fun emitLog(
        command: String,
        exitCode: Int,
        output: String,
        isError: Boolean,
        mode: ExecutionMode
    ) {
        _logStream.tryEmit(
            NexusLogEntry(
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
     * Reads active CPU clock frequencies across online cores (e.g., "2840MHz (1920 avg)").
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

    /**
     * Reads available and total device RAM via Android [ActivityManager].
     */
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
     * Reads cumulative rx/tx bytes for [iface] from `/proc/net/dev` for live burst MB/s calculation.
     */
    suspend fun readInterfaceBytes(iface: String, mode: ExecutionMode): Pair<Long, Long>? =
        withContext(Dispatchers.IO) {
            val res = exec("cat /proc/net/dev", mode, silent = true)
            res.stdout.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("$iface:")) {
                    val cols = trimmed.substringAfter(":").trim().split(Regex("\\s+"))
                    if (cols.size >= 10) {
                        val rx = cols[0].toLongOrNull() ?: return@forEach
                        val tx = cols[8].toLongOrNull() ?: return@forEach
                        return@withContext rx to tx
                    }
                }
            }
            null
        }

    /**
     * Reads the active root qdisc algorithm (`cake`, `fq_codel`, `pfifo_fast`, etc.) for [iface].
     */
    suspend fun readActiveQdisc(iface: String, mode: ExecutionMode): String =
        withContext(Dispatchers.IO) {
            val res = exec("tc qdisc show dev $iface 2>/dev/null", mode, silent = true)
            val match = Regex("""qdisc\s+([a-zA-Z0-9_]+)\s+""").find(res.stdout)
            match?.groupValues?.get(1)?.uppercase(Locale.ROOT) ?: "UNKNOWN"
        }

    /**
     * Reads live RPS CPU mask for [iface] (`rx-0/rps_cpus`).
     */
    suspend fun readRpsMask(iface: String, mode: ExecutionMode): String? =
        withContext(Dispatchers.IO) {
            val res = exec("cat /sys/class/net/$iface/queues/rx-0/rps_cpus 2>/dev/null", mode, silent = true)
            res.stdout.trim().takeIf { it.isNotEmpty() && it.matches(Regex("^[0-9a-fA-F,]+$")) }
        }

    /**
     * Snapshots original CPU/GPU governors, storage read_ahead_kb, RPS/RFS entries,
     * and Wi-Fi IRQs prior to applying optimizations so Safe Restore reverts accurately.
     */
    suspend fun captureSiliconSnapshot(iface: String, mode: ExecutionMode): NexusSiliconSnapshot =
        withContext(Dispatchers.IO) {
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

            val rpsCpus = exec("cat /sys/class/net/$iface/queues/rx-0/rps_cpus 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.isNotEmpty() && it.matches(Regex("^[0-9a-fA-F,]+$")) }

            val rpsFlowCnt = exec("cat /sys/class/net/$iface/queues/rx-0/rps_flow_cnt 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }

            val rpsSockFlow = exec("sysctl -n net.core.rps_sock_flow_entries 2>/dev/null", mode, silent = true)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }

            val irqInfo = PhantomKernelBridge.discoverWifiIrqAndBigCores(iface, mode)

            NexusSiliconSnapshot(
                cpuGovernors = cpuGovMap,
                gpuGovernor = gpuGov,
                sdaReadAhead = sdaVal,
                mmcReadAhead = mmcVal,
                rpsCpus = rpsCpus,
                rpsFlowCnt = rpsFlowCnt,
                rpsSockFlowEntries = rpsSockFlow,
                irqNumbers = irqInfo.irqNumbers,
                irqOriginalAffinity = irqInfo.originalAffinities
            )
        }

    /**
     * Resolves a target process PID for Linux Real-Time (`SCHED_FIFO`) priority boosting.
     * If [explicitTarget] is blank, inspects common YouTube / network daemon processes first,
     * then falls back to the top resumed foreground activity package from `dumpsys`.
     */
    suspend fun resolveRealtimeTarget(
        explicitTarget: String,
        mode: ExecutionMode
    ): RealtimeTargetInfo? = withContext(Dispatchers.IO) {
        val trimmed = explicitTarget.trim()
        if (trimmed.isNotEmpty()) {
            val numericPid = trimmed.toIntOrNull()
            if (numericPid != null && numericPid > 1) {
                return@withContext RealtimeTargetInfo(numericPid, "PID $numericPid")
            }
            if (isSafeToken(trimmed)) {
                val res = exec("pidof $trimmed", mode, silent = true)
                val pid = res.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
                if (pid != null && pid > 1) {
                    return@withContext RealtimeTargetInfo(pid, trimmed)
                }
            }
            return@withContext null
        }

        // Auto-detect top resumed package via dumpsys activity activities
        val topRes = exec(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 1",
            mode,
            silent = true
        )
        val pkgMatch = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/""").find(topRes.stdout)
        val candidates = buildList {
            pkgMatch?.groupValues?.get(1)?.let { add(it) }
            add("com.google.android.youtube")
            add("wpa_supplicant")
            add("wificond")
            add("netd")
        }.distinct()

        for (proc in candidates) {
            if (!isSafeToken(proc)) continue
            val pidRes = exec("pidof $proc", mode, silent = true)
            val pid = pidRes.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
            if (pid != null && pid > 1) {
                return@withContext RealtimeTargetInfo(pid, proc)
            }
        }
        null
    }

    /**
     * Runs the real **Enterprise Benchmark Proof**:
     * 1. DNS Lookup Time (ms) for `www.youtube.com`
     * 2. YouTube HTTPS/TLS Handshake Latency (ms) to `www.youtube.com:443`
     * 3. Peak Stream Throughput (MB/s) using a 2 MB Cloudflare download stream
     */
    suspend fun runEnterpriseBenchmark(): NexusBenchmarkSnapshot = withContext(Dispatchers.IO) {
        var dnsMs: Double? = null
        var tlsMs: Double? = null
        var throughputMBs: Double? = null
        val notes = mutableListOf<String>()

        // 1. DNS Lookup Time
        try {
            val start = System.nanoTime()
            val addr = InetAddress.getByName("www.youtube.com")
            dnsMs = (System.nanoTime() - start) / 1_000_000.0
            if (addr.hostAddress.isNullOrBlank()) notes.add("DNS empty")
        } catch (_: Exception) {
            notes.add("DNS err")
        }

        // 2. YouTube HTTPS/TLS Handshake Latency
        try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val start = System.nanoTime()
            val sslSocket = factory.createSocket() as SSLSocket
            sslSocket.use { sock ->
                sock.soTimeout = 4000
                sock.connect(InetSocketAddress("www.youtube.com", 443), 4000)
                sock.startHandshake()
            }
            tlsMs = (System.nanoTime() - start) / 1_000_000.0
        } catch (_: Exception) {
            notes.add("TLS err")
        }

        // 3. Peak Stream Throughput (2 MB test burst)
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://speed.cloudflare.com/__down?bytes=2000000")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            val start = System.nanoTime()
            var totalBytes = 0L
            val buffer = ByteArray(32 * 1024)
            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    totalBytes += read.toLong()
                }
            }
            val elapsedSec = ((System.nanoTime() - start) / 1_000_000_000.0).coerceAtLeast(0.001)
            if (totalBytes > 0L) {
                throughputMBs = (totalBytes / (1024.0 * 1024.0)) / elapsedSec
            }
        } catch (_: Exception) {
            notes.add("Stream err")
        } finally {
            conn?.disconnect()
        }

        val now = shortTimeFmt.format(Date())
        NexusBenchmarkSnapshot(
            dnsLookupMs = dnsMs,
            httpsHandshakeMs = tlsMs,
            peakThroughputMBs = throughputMBs,
            timestampLabel = now,
            statusNote = if (notes.isEmpty()) "Verified live @ $now" else notes.joinToString(" • ")
        )
    }
}
