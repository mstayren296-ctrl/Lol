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

data class TitanLogEntry(
    val timeLabel: String,
    val modeTag: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean
)

data class TitanBenchmarkSnapshot(
    val dnsLookupMs: Double? = null,
    val httpsHandshakeMs: Double? = null,
    val peakThroughputMBs: Double? = null,
    val timestampLabel: String = "",
    val statusNote: String = ""
)

data class SiliconSnapshot(
    val cpuGovernors: Map<String, String> = emptyMap(),
    val gpuGovernor: String? = null,
    val sdaReadAhead: String? = null,
    val mmcReadAhead: String? = null,
    val irqNumbers: List<String> = emptyList(),
    val irqOriginalAffinity: Map<String, String> = emptyMap()
)

/**
 * Asynchronous kernel & hardware execution bridge for QUANTUM OVERDRIVE ENGINE (0000ms TITAN VIP).
 *
 * Priority: ROOT (su) -> SHIZUKU / ADB SHELL -> READ-ONLY.
 * Streams every non-silent command and kernel response live to [logStream].
 */
object QuantumTitanBridge {

    private val _logStream = MutableSharedFlow<TitanLogEntry>(
        replay = 0,
        extraBufferCapacity = 96
    )
    val logStream: SharedFlow<TitanLogEntry> = _logStream.asSharedFlow()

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

    fun emitInfo(message: String, mode: ExecutionMode, tag: String = "quantum.titan()") {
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
            TitanLogEntry(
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
     * Reads active CPU clock frequencies across online cores (returns formatted summary like "2.84 GHz peak").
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
     * Snapshots original CPU/GPU governors, storage read_ahead_kb, and Wi-Fi IRQ affinities
     * before applying Silicon Overdrive so Safe Restore reverts accurately.
     */
    suspend fun captureSiliconSnapshot(iface: String, mode: ExecutionMode): SiliconSnapshot =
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

            val gpuRes = exec("cat /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null", mode, silent = true)
            val gpuGov = gpuRes.stdout.trim().takeIf { it.isNotEmpty() && isSafeToken(it) }

            val sdaRes = exec("cat /sys/block/sda/queue/read_ahead_kb 2>/dev/null", mode, silent = true)
            val sdaVal = sdaRes.stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }

            val mmcRes = exec("cat /sys/block/mmcblk0/queue/read_ahead_kb 2>/dev/null", mode, silent = true)
            val mmcVal = mmcRes.stdout.trim().takeIf { it.matches(Regex("^\\d+$")) }

            val irqInfo = PhantomKernelBridge.discoverWifiIrqAndBigCores(iface, mode)

            SiliconSnapshot(
                cpuGovernors = cpuGovMap,
                gpuGovernor = gpuGov,
                sdaReadAhead = sdaVal,
                mmcReadAhead = mmcVal,
                irqNumbers = irqInfo.irqNumbers,
                irqOriginalAffinity = irqInfo.originalAffinities
            )
        }

    /**
     * Runs the real "0000ms Titan Proof" network benchmark:
     * 1. DNS lookup latency to `www.youtube.com`
     * 2. TCP + TLS handshake latency to `www.youtube.com:443`
     * 3. Peak download burst throughput (MB/s) using a 2 MB Cloudflare test stream
     */
    suspend fun runTitanProofBenchmark(): TitanBenchmarkSnapshot = withContext(Dispatchers.IO) {
        var dnsMs: Double? = null
        var tlsMs: Double? = null
        var throughputMBs: Double? = null
        val notes = mutableListOf<String>()

        // 1. DNS Lookup
        try {
            val start = System.nanoTime()
            val addr = InetAddress.getByName("www.youtube.com")
            dnsMs = (System.nanoTime() - start) / 1_000_000.0
            if (addr.hostAddress.isNullOrBlank()) notes.add("DNS empty")
        } catch (e: Exception) {
            notes.add("DNS err")
        }

        // 2. YouTube HTTPS Handshake (TCP + TLS)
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
        } catch (e: Exception) {
            notes.add("TLS err")
        }

        // 3. Peak Stream Throughput (2MB test burst)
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
        } catch (e: Exception) {
            notes.add("Stream err")
        } finally {
            conn?.disconnect()
        }

        TitanBenchmarkSnapshot(
            dnsLookupMs = dnsMs,
            httpsHandshakeMs = tlsMs,
            peakThroughputMBs = throughputMBs,
            timestampLabel = shortTimeFmt.format(Date()),
            statusNote = if (notes.isEmpty()) "Verified live @ ${shortTimeFmt.format(Date())}" else notes.joinToString(" • ")
        )
    }
}
