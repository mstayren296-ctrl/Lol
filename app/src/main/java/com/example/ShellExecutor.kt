package com.example

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

enum class ExecutionMode(val badgeLabel: String) {
    ROOT("ROOT BOOST"),
    SHIZUKU("SHIZUKU BOOST"),
    READ_ONLY("NON-ROOT MODE")
}

data class CommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val command: String = "",
    val modeUsed: ExecutionMode = ExecutionMode.READ_ONLY,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val isSuccess: Boolean get() = exitCode == 0

    val combinedOutput: String
        get() = buildString {
            if (stdout.isNotBlank()) append(stdout.trimEnd())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append("[stderr] ").append(stderr.trimEnd())
            }
        }
}

/**
 * Unified privilege detection & async shell execution engine for hardware Wi-Fi tuning
 * and Linux kernel sysctl optimization.
 *
 * Non-root safe by default: never triggers an unsolicited `su` popup.
 * Priority order:
 *   1. Already-granted Root (cached libsu shell only)
 *   2. Shizuku API (ADB shell UID 2000 UserService)
 *   3. Non-Root Safe Mode (all VPN, WakeLock, Wi-Fi lock & ping race features run natively)
 */
object ShellExecutor {

    private const val SHIZUKU_EXIT_MARKER = "__APKEX_RC__:"
    private const val SHIZUKU_ERR_MARKER = "__APKEX_STDERR__:"
    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/system/su",
        "/system/bin/.ext/.su",
        "/data/local/su",
        "/data/local/bin/su",
        "/data/local/xbin/su"
    )

    /**
     * Detects the highest privilege execution mode currently available WITHOUT prompting for root.
     */
    suspend fun detectMode(): ExecutionMode = withContext(Dispatchers.IO) {
        if (isRootAvailable()) return@withContext ExecutionMode.ROOT
        if (isShizukuReady()) return@withContext ExecutionMode.SHIZUKU
        ExecutionMode.READ_ONLY
    }

    fun hasSuBinary(): Boolean = SU_PATHS.any { path ->
        try {
            java.io.File(path).exists()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Returns true ONLY if an `su` binary exists AND a root shell is already cached/granted.
     * Never spawns a new `su` process, avoiding unsolicited root dialogs on normal phones.
     */
    fun isRootAvailable(): Boolean {
        if (!hasSuBinary()) return false
        return try {
            Shell.getCachedShell()?.isRoot == true
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuReady(): Boolean = PrivilegedStorageManager.isShizukuServiceReady()

    fun isShizukuInstalledAndRunning(): Boolean = PrivilegedStorageManager.isShizukuRunning()

    fun hasShizukuPermission(): Boolean = PrivilegedStorageManager.hasShizukuPermission()

    fun requestShizukuPermission() = PrivilegedStorageManager.requestShizukuPermission()

    fun bindShizukuIfPermitted(onChanged: (Boolean) -> Unit) {
        PrivilegedStorageManager.bindShizukuService(onChanged)
    }

    /**
     * Detects the active Wi-Fi interface name (defaults to `wlan0`).
     */
    suspend fun detectWifiInterface(mode: ExecutionMode): String = withContext(Dispatchers.IO) {
        val candidates = mutableListOf<String>()
        val iwOut = exec("iw dev", mode)
        if (iwOut.stdout.isNotBlank()) {
            val regex = Regex("""Interface\s+([a-zA-Z0-9_.-]+)""")
            regex.findAll(iwOut.stdout).forEach { m ->
                val name = m.groupValues[1].trim()
                if (name.isNotEmpty() && name !in candidates) candidates.add(name)
            }
        }
        if (candidates.isEmpty()) {
            val procOut = exec("cat /proc/net/wireless", mode)
            procOut.stdout.lineSequence().drop(2).forEach { line ->
                val iface = line.trim().substringBefore(':').trim()
                if (iface.isNotEmpty() && iface !in candidates) candidates.add(iface)
            }
        }
        candidates.firstOrNull { it.equals("wlan0", ignoreCase = true) }
            ?: candidates.firstOrNull { it.lowercase(Locale.ROOT).startsWith("wlan") }
            ?: candidates.firstOrNull()
            ?: "wlan0"
    }

    /**
     * Executes [command] asynchronously on [Dispatchers.IO] using the specified [mode]
     * (or auto-detects privilege mode when [mode] is null).
     */
    suspend fun exec(
        command: String,
        mode: ExecutionMode? = null
    ): CommandResult = withContext(Dispatchers.IO) {
        val resolvedMode = mode ?: detectMode()
        val now = System.currentTimeMillis()
        when (resolvedMode) {
            ExecutionMode.ROOT -> execViaRoot(command, now)
            ExecutionMode.SHIZUKU -> execViaShizuku(command, now)
            ExecutionMode.READ_ONLY -> execUnprivileged(command, now)
        }
    }

    private fun execViaRoot(command: String, timestampMs: Long): CommandResult {
        return try {
            val result = Shell.cmd(command).exec()
            CommandResult(
                exitCode = result.code,
                stdout = result.out.joinToString("\n"),
                stderr = result.err.joinToString("\n"),
                command = command,
                modeUsed = ExecutionMode.ROOT,
                timestampMs = timestampMs
            )
        } catch (e: Throwable) {
            CommandResult(
                exitCode = -1,
                stdout = "",
                stderr = e.localizedMessage ?: "Root shell execution failed.",
                command = command,
                modeUsed = ExecutionMode.ROOT,
                timestampMs = timestampMs
            )
        }
    }

    private fun execViaShizuku(command: String, timestampMs: Long): CommandResult {
        // Wrap command so we recover exact stdout, stderr, and exit code via existing IShellService AIDL
        val errTemp = "/data/local/tmp/.apkex_err_${timestampMs}"
        val wrapped = """
            ($command) 2>"$errTemp"
            _rc=$?
            if [ -s "$errTemp" ]; then
              echo "$SHIZUKU_ERR_MARKER"
              cat "$errTemp"
            fi
            rm -f "$errTemp"
            echo "$SHIZUKU_EXIT_MARKER${'$'}_rc"
        """.trimIndent()

        val rawResult = PrivilegedStorageManager.execShizukuRaw(wrapped)
        if (rawResult.isFailure) {
            return execUnprivileged(command, timestampMs).copy(
                stderr = rawResult.exceptionOrNull()?.localizedMessage ?: "Shizuku execution failed."
            )
        }

        val raw = rawResult.getOrDefault("")
        val rcIndex = raw.lastIndexOf(SHIZUKU_EXIT_MARKER)
        val exitCode: Int
        val body: String
        if (rcIndex >= 0) {
            val rcStr = raw.substring(rcIndex + SHIZUKU_EXIT_MARKER.length).trim().lines().firstOrNull().orEmpty()
            exitCode = rcStr.toIntOrNull() ?: 0
            body = raw.substring(0, rcIndex).trimEnd()
        } else {
            exitCode = if (raw.startsWith("__EXIT__:")) raw.removePrefix("__EXIT__:").trim().toIntOrNull() ?: 1 else 0
            body = if (raw.startsWith("__EXIT__:") || raw.startsWith("__ERR__:")) "" else raw.trimEnd()
        }

        val errIndex = body.indexOf(SHIZUKU_ERR_MARKER)
        val stdout: String
        val stderr: String
        if (errIndex >= 0) {
            stdout = body.substring(0, errIndex).trimEnd()
            stderr = body.substring(errIndex + SHIZUKU_ERR_MARKER.length).trim()
        } else {
            stdout = body
            stderr = if (raw.startsWith("__ERR__:")) raw.removePrefix("__ERR__:").trim() else ""
        }

        return CommandResult(
            exitCode = exitCode,
            stdout = stdout,
            stderr = stderr,
            command = command,
            modeUsed = ExecutionMode.SHIZUKU,
            timestampMs = timestampMs
        )
    }

    private fun execUnprivileged(command: String, timestampMs: Long): CommandResult {
        return try {
            val process = ProcessBuilder("sh", "-c", command).start()
            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()

            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { r ->
                        var line: String?
                        while (r.readLine().also { line = it } != null) {
                            stderrBuf.appendLine(line)
                        }
                    }
                } catch (_: Exception) {
                }
            }
            errThread.start()

            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { r ->
                var line: String?
                while (r.readLine().also { line = it } != null) {
                    stdoutBuf.appendLine(line)
                }
            }
            errThread.join(1500)
            val exitCode = process.waitFor()

            CommandResult(
                exitCode = exitCode,
                stdout = stdoutBuf.toString().trimEnd(),
                stderr = stderrBuf.toString().trimEnd(),
                command = command,
                modeUsed = ExecutionMode.READ_ONLY,
                timestampMs = timestampMs
            )
        } catch (e: Exception) {
            CommandResult(
                exitCode = -1,
                stdout = "",
                stderr = e.localizedMessage ?: "Command failed.",
                command = command,
                modeUsed = ExecutionMode.READ_ONLY,
                timestampMs = timestampMs
            )
        }
    }

    /**
     * Validates Linux interface or sysctl algorithm tokens before interpolating into shell commands.
     */
    fun isSafeToken(value: String): Boolean {
        return value.matches(Regex("^[a-zA-Z0-9_.-]+$"))
    }
}
