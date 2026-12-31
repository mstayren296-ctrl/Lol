package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PhantomLogEntry(
    val timeLabel: String,
    val modeTag: String,
    val command: String,
    val exitCode: Int,
    val output: String,
    val isError: Boolean
)

data class IrqDiscovery(
    val irqNumbers: List<String>,
    val bigCoreMaskHex: String,
    val bigCoreDescription: String,
    val originalAffinities: Map<String, String>
)

/**
 * Privilege & asynchronous kernel bridge for PHANTOM ZERO-LATENCY ENGINE (VIP).
 *
 * Delegates privilege detection and execution to [ShellExecutor] with priority:
 *   ROOT (su) -> SHIZUKU / ADB SHELL -> READ-ONLY
 *
 * Every executed command and kernel response is streamed live to [logStream].
 */
object PhantomKernelBridge {

    private val _logStream = MutableSharedFlow<PhantomLogEntry>(
        replay = 0,
        extraBufferCapacity = 64
    )
    val logStream: SharedFlow<PhantomLogEntry> = _logStream.asSharedFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    suspend fun detectMode(): ExecutionMode = ShellExecutor.detectMode()

    suspend fun detectWifiInterface(mode: ExecutionMode): String =
        ShellExecutor.detectWifiInterface(mode)

    fun isShizukuRunning(): Boolean = ShellExecutor.isShizukuInstalledAndRunning()

    fun hasShizukuPermission(): Boolean = ShellExecutor.hasShizukuPermission()

    fun requestShizukuPermission() = ShellExecutor.requestShizukuPermission()

    fun bindShizuku(onChanged: (Boolean) -> Unit) = ShellExecutor.bindShizukuIfPermitted(onChanged)

    /**
     * Executes [command] asynchronously on [Dispatchers.IO].
     * Set [silent] = true for high-frequency 500ms radar polling so the terminal feed stays readable.
     */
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

    fun emitInfo(message: String, mode: ExecutionMode, tag: String = "phantom.engine()") {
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
        val entry = PhantomLogEntry(
            timeLabel = timeFormat.format(Date()),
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
        _logStream.tryEmit(entry)
    }

    /**
     * Discovers Wi-Fi network IRQ numbers from `/proc/interrupts` and calculates
     * the highest-frequency big/prime CPU core smp_affinity hex bitmask.
     */
    suspend fun discoverWifiIrqAndBigCores(
        iface: String,
        mode: ExecutionMode
    ): IrqDiscovery = withContext(Dispatchers.IO) {
        val interruptsRes = exec("cat /proc/interrupts", mode, silent = true)
        val keywords = listOf(iface.lowercase(Locale.ROOT), "wlan", "qcom_wlan", "cnss", "wcn", "mt76", "bcmdhd", "icss")
        val irqNumbers = mutableListOf<String>()
        interruptsRes.stdout.lineSequence().forEach { line ->
            val lower = line.lowercase(Locale.ROOT)
            if (keywords.any { kw -> lower.contains(kw) }) {
                val irqToken = line.trim().substringBefore(':').trim()
                if (irqToken.matches(Regex("^\\d+$")) && irqToken !in irqNumbers) {
                    irqNumbers.add(irqToken)
                }
            }
        }

        // Determine highest-performance CPU core(s) from cpufreq max frequencies
        val freqRes = exec(
            "for c in /sys/devices/system/cpu/cpu[0-9]*; do id=\${c##*cpu}; f=\$(cat \$c/cpufreq/cpuinfo_max_freq 2>/dev/null || echo 0); echo \"\$id:\$f\"; done",
            mode,
            silent = true
        )
        val coreFreqs = mutableListOf<Pair<Int, Long>>()
        freqRes.stdout.lineSequence().forEach { line ->
            val parts = line.trim().split(":")
            if (parts.size == 2) {
                val id = parts[0].toIntOrNull()
                val freq = parts[1].toLongOrNull() ?: 0L
                if (id != null && id in 0..31) coreFreqs.add(id to freq)
            }
        }

        val (maskHex, desc) = if (coreFreqs.isNotEmpty()) {
            val maxFreq = coreFreqs.maxOf { it.second }
            if (maxFreq > 0L) {
                val primeCores = coreFreqs.filter { it.second == maxFreq }.map { it.first }
                val bigCores = if (primeCores.size == 1 && coreFreqs.size >= 8) {
                    // Use top prime core (bitmask e.g. 0x80 for cpu7)
                    primeCores
                } else {
                    primeCores
                }
                var mask = 0
                bigCores.forEach { coreId -> mask = mask or (1 shl coreId) }
                mask.toString(16) to "CPU${bigCores.joinToString(",")} (${maxFreq / 1000} MHz)"
            } else {
                val cpuCount = coreFreqs.size
                if (cpuCount >= 8) "80" to "CPU7 (big core)" else "f0" to "High cores (0xF0)"
            }
        } else {
            "80" to "Prime Core (0x80)"
        }

        val originalAffinities = mutableMapOf<String, String>()
        for (irq in irqNumbers) {
            val affRes = exec("cat /proc/irq/$irq/smp_affinity", mode, silent = true)
            val valTrim = affRes.stdout.trim()
            if (affRes.isSuccess && valTrim.isNotEmpty()) {
                originalAffinities[irq] = valTrim
            }
        }

        IrqDiscovery(
            irqNumbers = irqNumbers,
            bigCoreMaskHex = maskHex,
            bigCoreDescription = desc,
            originalAffinities = originalAffinities
        )
    }

    fun isSafeToken(value: String): Boolean = ShellExecutor.isSafeToken(value)
}
