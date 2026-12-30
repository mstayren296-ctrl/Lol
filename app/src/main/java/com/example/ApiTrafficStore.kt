package com.example

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class ApiRequestLog(
    val id: Long,
    val method: String,
    val url: String,
    val host: String,
    val port: Int,
    val isHttpsTunnel: Boolean = false,
    val isDnsEvent: Boolean = false,
    val requestHeaders: Map<String, String> = emptyMap(),
    val requestBody: String = "",
    val statusCode: Int = 0,
    val statusLine: String = "Pending…",
    val responseHeaders: Map<String, String> = emptyMap(),
    val responseBody: String = "",
    val durationMs: Long = 0L,
    val bytesTransferred: Long = 0L,
    val timestampMillis: Long = System.currentTimeMillis(),
    val targetPackage: String = ""
) {
    fun formattedTime(): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        return fmt.format(Date(timestampMillis))
    }

    fun formattedReport(): String = buildString {
        appendLine("=== API Request Report ===")
        appendLine("Method: $method")
        appendLine("URL: $url")
        appendLine("Host: $host:$port")
        appendLine("Status: $statusLine")
        appendLine("Time: ${formattedTime()} (${durationMs} ms, ${bytesTransferred} B)")
        if (targetPackage.isNotBlank()) appendLine("Target App: $targetPackage")
        appendLine()
        appendLine("--- Request Headers ---")
        if (requestHeaders.isEmpty()) appendLine("(none)")
        else requestHeaders.forEach { (k, v) -> appendLine("$k: $v") }
        appendLine()
        appendLine("--- Request Payload ---")
        appendLine(ApiTrafficStore.formatBodyPretty(requestBody).ifBlank { "(Empty body)" })
        appendLine()
        appendLine("--- Response Headers ---")
        if (responseHeaders.isEmpty()) appendLine("(none)")
        else responseHeaders.forEach { (k, v) -> appendLine("$k: $v") }
        appendLine()
        appendLine("--- Response Body ---")
        appendLine(ApiTrafficStore.formatBodyPretty(responseBody).ifBlank { "(Empty body)" })
    }
}

/**
 * Thread-safe in-memory store for live network requests captured by ApiMonitorVpnService.
 */
object ApiTrafficStore {

    const val PROXY_HOST = "127.0.0.1"
    const val PRIMARY_PROXY_PORT = 8888
    const val FALLBACK_PROXY_PORT = 8899
    private const val MAX_LOGS = 500

    private val idCounter = AtomicLong(1L)

    private val _logs = MutableStateFlow<List<ApiRequestLog>>(emptyList())
    val logs: StateFlow<List<ApiRequestLog>> = _logs.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _activePort = MutableStateFlow(PRIMARY_PROXY_PORT)
    val activePort: StateFlow<Int> = _activePort.asStateFlow()

    private val _targetPackage = MutableStateFlow<String?>(null)
    val targetPackage: StateFlow<String?> = _targetPackage.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun nextId(): Long = idCounter.getAndIncrement()

    fun setServiceState(running: Boolean, port: Int, targetPkg: String?, error: String? = null) {
        _isRunning.value = running
        _activePort.value = port
        _targetPackage.value = targetPkg
        _lastError.value = error
    }

    fun addLog(entry: ApiRequestLog) {
        _logs.update { current ->
            val updated = ArrayList<ApiRequestLog>(minOf(current.size + 1, MAX_LOGS))
            updated.add(entry)
            val limit = MAX_LOGS - 1
            for (i in 0 until minOf(current.size, limit)) {
                updated.add(current[i])
            }
            updated
        }
    }

    fun updateLog(id: Long, transform: (ApiRequestLog) -> ApiRequestLog) {
        _logs.update { current ->
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@update current
            val copy = current.toMutableList()
            copy[idx] = transform(copy[idx])
            copy
        }
    }

    fun clear() {
        _logs.value = emptyList()
    }

    fun formatBodyPretty(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> raw
            }
        } catch (_: Exception) {
            raw
        }
    }
}
