package com.example

import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Privileged UserService executed inside Shizuku's shell (UID 2000) process.
 * Grants safe, user-authorized access to /Android/data/, /Android/obb/, and /data/app/.
 */
class ShizukuShellService : IShellService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun execCommand(command: String?): String {
        if (command.isNullOrBlank()) return ""
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.appendLine(line)
                }
            }
            val exitCode = process.waitFor()
            if (exitCode != 0 && output.isEmpty()) {
                "__EXIT__:$exitCode"
            } else {
                output.toString()
            }
        } catch (e: Exception) {
            "__ERR__:${e.localizedMessage ?: "Command failed"}"
        }
    }
}
