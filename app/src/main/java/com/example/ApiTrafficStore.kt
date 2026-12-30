package com.example

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class WebSocketFrame(
    val id: Long = System.nanoTime(),
    val isIncoming: Boolean, // true = server -> client, false = client -> server
    val payload: String,
    val isBinary: Boolean = false,
    val timestampMillis: Long = System.currentTimeMillis()
) {
    fun formattedTime(): String {
        return SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(timestampMillis))
    }
}

data class FormFieldPart(
    val name: String,
    val value: String,
    val isFile: Boolean = false,
    val fileName: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long = 0L
)

data class ApiRequestLog(
    val id: Long,
    val method: String,
    val url: String,
    val host: String,
    val port: Int,
    val isHttpsTunnel: Boolean = false,
    val isDnsEvent: Boolean = false,
    val isWebSocket: Boolean = false,
    val isVideoUpload: Boolean = false,
    val extractedVideoUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val requestBody: String = "",
    val statusCode: Int = 0,
    val statusLine: String = "Pending…",
    val responseHeaders: Map<String, String> = emptyMap(),
    val responseBody: String = "",
    val durationMs: Long = 0L,
    val bytesTransferred: Long = 0L,
    val timestampMillis: Long = System.currentTimeMillis(),
    val targetPackage: String = "",
    val queryParams: List<Pair<String, String>> = emptyList(),
    val cookies: List<Pair<String, String>> = emptyList(),
    val formParts: List<FormFieldPart> = emptyList(),
    val webSocketFrames: List<WebSocketFrame> = emptyList()
) {
    fun formattedTime(): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        return fmt.format(Date(timestampMillis))
    }

    fun uploadSpeedKbps(): Double {
        if (durationMs <= 0L) return 0.0
        return (bytesTransferred.toDouble() / 1024.0) / (durationMs.toDouble() / 1000.0)
    }

    fun toCurlCommand(): String = buildString {
        append("curl -X ").append(method.ifBlank { "GET" })
        append(" \"").append(url).append("\"")
        requestHeaders.forEach { (k, v) ->
            if (!k.equals("Proxy-Connection", true) && !k.equals("Connection", true)) {
                append(" \\\n  -H \"").append(k).append(": ").append(v.replace("\"", "\\\"")).append("\"")
            }
        }
        if (requestBody.isNotBlank()) {
            val escapedBody = requestBody.replace("'", "'\\''")
            append(" \\\n  --data '").append(escapedBody).append("'")
        }
    }

    fun toJsonObject(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("method", method)
        json.put("url", url)
        json.put("host", host)
        json.put("port", port)
        json.put("statusCode", statusCode)
        json.put("statusLine", statusLine)
        json.put("durationMs", durationMs)
        json.put("bytesTransferred", bytesTransferred)
        json.put("timestamp", formattedTime())
        json.put("targetPackage", targetPackage)
        json.put("isWebSocket", isWebSocket)
        json.put("isVideoUpload", isVideoUpload)
        extractedVideoUrl?.let { json.put("extractedVideoUrl", it) }
        return json
    }

    fun formattedReport(): String = buildString {
        appendLine("=== API Request Report ===")
        appendLine("Method: $method")
        appendLine("URL: $url")
        appendLine("Host: $host:$port")
        appendLine("Status: $statusLine")
        appendLine("Time: ${formattedTime()} (${durationMs} ms, ${bytesTransferred} B)")
        if (isVideoUpload) {
            appendLine("Video Upload Telemetry: Size = ${ApkUtils.formatEntrySize(bytesTransferred)}, Speed = %.1f KB/s".format(uploadSpeedKbps()))
            if (!extractedVideoUrl.isNullOrBlank()) appendLine("Extracted Playback URL: $extractedVideoUrl")
        }
        if (targetPackage.isNotBlank()) appendLine("Target App: $targetPackage")
        appendLine()
        appendLine("--- cURL Equivalent ---")
        appendLine(toCurlCommand())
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

    private val idCounter = AtomicLong(1000L)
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

    fun nextId(): Long = idCounter.incrementAndGet()

    fun setServiceState(running: Boolean, port: Int, targetPkg: String?, error: String?) {
        _isRunning.value = running
        _activePort.value = port
        _targetPackage.value = targetPkg
        _lastError.value = error
    }

    fun addLog(log: ApiRequestLog) {
        val enhanced = enrichParsedFields(log)
        _logs.update { current ->
            val updated = listOf(enhanced) + current
            if (updated.size > MAX_LOGS) updated.take(MAX_LOGS) else updated
        }
    }

    fun updateLog(id: Long, updateFn: (ApiRequestLog) -> ApiRequestLog) {
        _logs.update { current ->
            current.map { item ->
                if (item.id == id) {
                    enrichParsedFields(updateFn(item))
                } else {
                    item
                }
            }
        }
    }

    fun addWebSocketFrame(logId: Long, frame: WebSocketFrame) {
        _logs.update { current ->
            current.map { item ->
                if (item.id == logId) {
                    val updatedFrames = item.webSocketFrames + frame
                    item.copy(isWebSocket = true, webSocketFrames = updatedFrames)
                } else {
                    item
                }
            }
        }
    }

    fun clear() {
        _logs.value = emptyList()
    }

    private fun enrichParsedFields(log: ApiRequestLog): ApiRequestLog {
        val qp = parseQueryParams(log.url)
        val cookies = parseCookies(log.requestHeaders, log.responseHeaders)
        val formParts = if (log.method.equals("POST", true) || log.method.equals("PUT", true)) {
            parseMultipartOrUrlEncoded(log.requestHeaders, log.requestBody)
        } else {
            emptyList()
        }
        val isWs = log.isWebSocket ||
            log.requestHeaders.entries.any { it.key.equals("Upgrade", true) && it.value.equals("websocket", true) } ||
            log.statusLine.contains("101", ignoreCase = true)

        // Check if video upload
        val isVideoUpload = log.isVideoUpload ||
            log.method.equals("POST", true) || log.method.equals("PUT", true) && (
                log.requestHeaders.entries.any {
                    (it.key.equals("Content-Type", true) && (it.value.contains("video/", true) || it.value.contains("octet-stream", true))) ||
                        it.key.equals("X-Upload-Video", true)
                } ||
                    log.url.contains("upload", true) || log.url.contains("video", true) ||
                    formParts.any { it.isFile && (it.mimeType?.contains("video/", true) == true || it.fileName?.endsWith(".mp4", true) == true) }
            )

        val extractedUrl = extractVideoUrl(log.responseBody)

        return log.copy(
            isWebSocket = isWs,
            isVideoUpload = isVideoUpload,
            extractedVideoUrl = extractedUrl ?: log.extractedVideoUrl,
            queryParams = qp,
            cookies = cookies,
            formParts = formParts
        )
    }

    private fun extractVideoUrl(responseBody: String): String? {
        if (responseBody.isBlank()) return null
        val urlRegex = Regex("https?://[a-zA-Z0-9][-a-zA-Z0-9@:%._+~#=]{1,256}\\.[a-zA-Z0-9()]{1,6}\\b([-a-zA-Z0-9()@:%_+.~#?&/=]*\\.(mp4|m3u8|mov|webm|avi))")
        val match = urlRegex.find(responseBody)
        if (match != null) return match.value

        return try {
            val json = JSONObject(responseBody.trim())
            findJsonValueForKey(json, listOf("url", "video_url", "playback_url", "file_url", "cdn_url", "download_url"))
        } catch (_: Exception) {
            null
        }
    }

    private fun findJsonValueForKey(json: JSONObject, keys: List<String>): String? {
        for (key in keys) {
            if (json.has(key)) {
                val v = json.optString(key, "")
                if (v.startsWith("http")) return v
            }
        }
        val iter = json.keys()
        while (iter.hasNext()) {
            val k = iter.next()
            val sub = json.optJSONObject(k)
            if (sub != null) {
                val res = findJsonValueForKey(sub, keys)
                if (res != null) return res
            }
        }
        return null
    }

    private fun parseQueryParams(url: String): List<Pair<String, String>> {
        val qIdx = url.indexOf('?')
        if (qIdx == -1 || qIdx >= url.length - 1) return emptyList()
        val queryStr = url.substring(qIdx + 1).substringBefore('#')
        val pairs = mutableListOf<Pair<String, String>>()
        for (param in queryStr.split('&')) {
            val eq = param.indexOf('=')
            if (eq > 0) {
                val key = java.net.URLDecoder.decode(param.substring(0, eq), "UTF-8")
                val value = java.net.URLDecoder.decode(param.substring(eq + 1), "UTF-8")
                pairs.add(key to value)
            } else if (param.isNotEmpty()) {
                pairs.add(java.net.URLDecoder.decode(param, "UTF-8") to "")
            }
        }
        return pairs
    }

    private fun parseCookies(reqHeaders: Map<String, String>, respHeaders: Map<String, String>): List<Pair<String, String>> {
        val cookies = mutableListOf<Pair<String, String>>()
        reqHeaders.entries.firstOrNull { it.key.equals("Cookie", true) }?.value?.let { cookieStr ->
            for (c in cookieStr.split(';')) {
                val eq = c.indexOf('=')
                if (eq > 0) {
                    cookies.add(c.substring(0, eq).trim() to c.substring(eq + 1).trim())
                }
            }
        }
        respHeaders.entries.filter { it.key.equals("Set-Cookie", true) }.forEach { entry ->
            val cookieVal = entry.value.substringBefore(';')
            val eq = cookieVal.indexOf('=')
            if (eq > 0) {
                cookies.add(cookieVal.substring(0, eq).trim() to cookieVal.substring(eq + 1).trim())
            }
        }
        return cookies
    }

    private fun parseMultipartOrUrlEncoded(headers: Map<String, String>, body: String): List<FormFieldPart> {
        if (body.isBlank()) return emptyList()
        val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value.orEmpty()
        val parts = mutableListOf<FormFieldPart>()

        if (contentType.contains("multipart/form-data", true)) {
            val boundary = contentType.substringAfter("boundary=", "").trim().trim('"')
            if (boundary.isNotEmpty()) {
                val delimiter = "--$boundary"
                for (section in body.split(delimiter)) {
                    if (section.isBlank() || section.trim() == "--") continue
                    val headerEnd = section.indexOf("\r\n\r\n").takeIf { it != -1 } ?: section.indexOf("\n\n").takeIf { it != -1 } ?: continue
                    val partHeaders = section.substring(0, headerEnd).trim()
                    val partBody = section.substring(headerEnd + if (section.contains("\r\n\r\n")) 4 else 2).trimEnd('\r', '\n')

                    var fieldName = "field"
                    var fileName: String? = null
                    var mimeType: String? = null

                    for (line in partHeaders.lines()) {
                        if (line.contains("Content-Disposition", true)) {
                            val nameMatch = Regex("name=\"([^\"]+)\"").find(line)
                            if (nameMatch != null) fieldName = nameMatch.groupValues[1]
                            val fileMatch = Regex("filename=\"([^\"]+)\"").find(line)
                            if (fileMatch != null) fileName = fileMatch.groupValues[1]
                        }
                        if (line.contains("Content-Type", true)) {
                            mimeType = line.substringAfter(":").trim()
                        }
                    }

                    if (fileName != null || (mimeType != null && mimeType.contains("video/", true))) {
                        parts.add(FormFieldPart(fieldName, "[Video File Binary]", true, fileName ?: "upload.mp4", mimeType ?: "video/mp4", partBody.length.toLong()))
                    } else {
                        parts.add(FormFieldPart(fieldName, partBody))
                    }
                }
            }
        } else if (contentType.contains("application/x-www-form-urlencoded", true)) {
            for (pair in body.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                    val v = java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    parts.add(FormFieldPart(k, v))
                }
            }
        }
        return parts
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

    suspend fun exportLogs(
        context: Context,
        asJson: Boolean,
        customLogs: List<ApiRequestLog>? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val list = customLogs ?: _logs.value
            val timeTag = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
            val outDir = ApkUtils.getPublicExtractorDir(context).apply { mkdirs() }
            val fileName = if (asJson) "api_traffic_$timeTag.json" else "api_traffic_$timeTag.txt"
            val outFile = File(outDir, fileName)

            if (asJson) {
                val array = JSONArray()
                list.forEach { array.put(it.toJsonObject()) }
                outFile.writeText(array.toString(2), Charsets.UTF_8)
            } else {
                outFile.bufferedWriter(Charsets.UTF_8).use { w ->
                    list.forEach { item ->
                        w.write(item.formattedReport())
                        w.write("\n" + "=".repeat(60) + "\n\n")
                    }
                }
            }
            outFile.absolutePath
        }
    }
}
