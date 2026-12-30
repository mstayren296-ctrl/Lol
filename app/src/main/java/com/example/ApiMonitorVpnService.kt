package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Local developer debugging VPN & HTTP/HTTPS proxy service.
 * - Binds local proxy server at 127.0.0.1:8888 (auto-fallback to 8899 if busy).
 * - Configures TUN interface at 10.0.0.2/32, route 0.0.0.0/0, DNS 8.8.8.8.
 * - Uses addAllowedApplication(selectedPackageName) when a target app is selected,
 *   or addDisallowedApplication(packageName) to prevent self-traffic loops.
 * - Parses plaintext HTTP requests/responses (method, URL, headers, body, status, JSON)
 *   and safely relays HTTPS CONNECT tunnels while logging endpoint host, SNI, timing & bytes
 *   without bypassing TLS encryption or installing root CA certificates.
 */
class ApiMonitorVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var vpnInterface: ParcelFileDescriptor? = null
    private var proxyServerSocket: ServerSocket? = null
    private var proxyAcceptJob: Job? = null
    private var tunReaderJob: Job? = null

    private var activePort: Int = ApiTrafficStore.PRIMARY_PROXY_PORT
    private var targetPackage: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCapture()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val requestedPkg = intent?.getStringExtra(EXTRA_TARGET_PACKAGE)?.takeIf { it.isNotBlank() }
                targetPackage = if (requestedPkg == packageName) null else requestedPkg
                startCapture()
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startCapture() {
        stopCaptureInternal()
        ensureNotificationChannel()

        // 1. Bind local HTTP proxy server at 127.0.0.1:8888 (fallback 8899)
        val server = bindProxyServer()
        if (server == null) {
            ApiTrafficStore.setServiceState(
                running = false,
                port = activePort,
                targetPkg = targetPackage,
                error = "Ports 8888 and 8899 are both busy."
            )
            stopSelf()
            return
        }
        proxyServerSocket = server

        // 2. Enter foreground with persistent notification showing active local port
        val notif = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        // 3. Configure VPN TUN interface (10.0.0.2/32, route 0.0.0.0/0, DNS 8.8.8.8)
        val established = try {
            val builder = Builder()
                .setSession("APK Extractor Live API Monitor")
                .setMtu(1500)
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("8.8.8.8")

            val pkgFilter = targetPackage
            if (pkgFilter != null && pkgFilter != packageName) {
                // VpnService.Builder forbids calling both addAllowedApplication and addDisallowedApplication.
                // Selecting a specific third-party app automatically excludes our own package.
                builder.addAllowedApplication(pkgFilter)
            } else {
                builder.addDisallowedApplication(packageName)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setHttpProxy(
                    ProxyInfo.buildDirectProxy(ApiTrafficStore.PROXY_HOST, activePort)
                )
            }

            builder.establish()
        } catch (e: Exception) {
            ApiTrafficStore.setServiceState(
                running = false,
                port = activePort,
                targetPkg = targetPackage,
                error = e.localizedMessage ?: "Failed to establish VPN interface."
            )
            stopCaptureInternal()
            stopSelf()
            return
        }

        vpnInterface = established
        if (established == null) {
            ApiTrafficStore.setServiceState(
                running = false,
                port = activePort,
                targetPkg = targetPackage,
                error = "VPN permission revoked or unavailable."
            )
            stopCaptureInternal()
            stopSelf()
            return
        }

        ApiTrafficStore.setServiceState(
            running = true,
            port = activePort,
            targetPkg = targetPackage,
            error = null
        )

        // 4. Start proxy accept loop & passive TUN DNS/endpoint inspector
        proxyAcceptJob = serviceScope.launch {
            runProxyAcceptLoop(server)
        }
        tunReaderJob = serviceScope.launch {
            runTunPacketInspector(established)
        }
    }

    private fun bindProxyServer(): ServerSocket? {
        val candidates = intArrayOf(
            ApiTrafficStore.PRIMARY_PROXY_PORT,
            ApiTrafficStore.FALLBACK_PROXY_PORT
        )
        for (port in candidates) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(InetAddress.getByName(ApiTrafficStore.PROXY_HOST), port), 64)
                activePort = port
                return ss
            } catch (_: IOException) {
                // Port busy, try fallback
            }
        }
        return null
    }

    private suspend fun runProxyAcceptLoop(server: ServerSocket) {
        while (serviceScope.isActive && !server.isClosed) {
            val clientSocket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            serviceScope.launch {
                clientSocket.use { handleProxyClient(it) }
            }
        }
    }

    private fun handleProxyClient(client: Socket) {
        val startNs = System.nanoTime()
        try {
            client.soTimeout = 20_000
            val clientIn = BufferedInputStream(client.getInputStream())
            val clientOut = client.getOutputStream()

            val headerBytes = readUntilHeaderEnd(clientIn) ?: return
            if (headerBytes.isEmpty()) return

            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestLineParts = lines[0].split(" ")
            if (requestLineParts.size < 2) return

            val method = requestLineParts[0].uppercase(Locale.ROOT)
            val rawTarget = requestLineParts[1]
            val httpVersion = if (requestLineParts.size >= 3) requestLineParts[2] else "HTTP/1.1"

            val reqHeaders = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val colon = lines[i].indexOf(':')
                if (colon > 0) {
                    val key = lines[i].substring(0, colon).trim()
                    val value = lines[i].substring(colon + 1).trim()
                    reqHeaders[key] = value
                }
            }

            if (method == "CONNECT") {
                handleHttpsTunnel(
                    rawTarget = rawTarget,
                    reqHeaders = reqHeaders,
                    clientIn = clientIn,
                    clientOut = clientOut,
                    startNs = startNs
                )
            } else {
                handlePlainHttpRequest(
                    method = method,
                    rawTarget = rawTarget,
                    httpVersion = httpVersion,
                    reqHeaders = reqHeaders,
                    clientIn = clientIn,
                    clientOut = clientOut,
                    startNs = startNs
                )
            }
        } catch (_: Exception) {
            // Client closed early or timed out
        }
    }

    private fun handleHttpsTunnel(
        rawTarget: String,
        reqHeaders: Map<String, String>,
        clientIn: InputStream,
        clientOut: OutputStream,
        startNs: Long
    ) {
        val hostPort = rawTarget.split(":")
        val host = hostPort[0]
        val port = hostPort.getOrNull(1)?.toIntOrNull() ?: 443
        val logId = ApiTrafficStore.nextId()

        ApiTrafficStore.addLog(
            ApiRequestLog(
                id = logId,
                method = "CONNECT",
                url = "https://$host:$port",
                host = host,
                port = port,
                isHttpsTunnel = true,
                requestHeaders = reqHeaders,
                statusLine = "Connecting…",
                targetPackage = targetPackage ?: "All Apps"
            )
        )

        val upstream = Socket()
        try {
            protect(upstream)
            upstream.connect(InetSocketAddress(host, port), 10_000)
            upstream.soTimeout = 30_000

            clientOut.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: APKExtractor-Monitor\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            val connectElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ApiTrafficStore.updateLog(logId) { old ->
                old.copy(
                    statusCode = 200,
                    statusLine = "200 Connection Established",
                    durationMs = connectElapsedMs
                )
            }

            val upIn = upstream.getInputStream()
            val upOut = upstream.getOutputStream()

            // Peek first client packet to extract optional TLS ClientHello SNI hostname
            val firstBuf = ByteArray(16 * 1024)
            var sniHost = host
            var totalBytes = 0L

            val c2uJob = serviceScope.launch {
                try {
                    val firstRead = clientIn.read(firstBuf)
                    if (firstRead > 0) {
                        extractTlsSni(firstBuf, firstRead)?.let { parsed ->
                            sniHost = parsed
                            ApiTrafficStore.updateLog(logId) { old ->
                                old.copy(
                                    host = parsed,
                                    url = "https://$parsed${if (port != 443) ":$port" else ""}"
                                )
                            }
                        }
                        upOut.write(firstBuf, 0, firstRead)
                        upOut.flush()
                        totalBytes += firstRead
                    }
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = clientIn.read(buf)
                        if (n <= 0) break
                        upOut.write(buf, 0, n)
                        upOut.flush()
                        totalBytes += n
                    }
                } catch (_: IOException) {
                } finally {
                    try { upstream.shutdownOutput() } catch (_: Exception) {}
                }
            }

            try {
                val buf = ByteArray(8192)
                while (true) {
                    val n = upIn.read(buf)
                    if (n <= 0) break
                    clientOut.write(buf, 0, n)
                    clientOut.flush()
                    totalBytes += n
                }
            } catch (_: IOException) {
            } finally {
                c2uJob.cancel()
                try { clientOut.flush() } catch (_: Exception) {}
            }

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ApiTrafficStore.updateLog(logId) { old ->
                old.copy(
                    host = sniHost,
                    url = "https://$sniHost${if (port != 443) ":$port" else ""}",
                    statusCode = 200,
                    statusLine = "200 OK (Tunnel)",
                    durationMs = elapsedMs,
                    bytesTransferred = totalBytes,
                    responseBody = "Full-duplex TLS tunnel: $totalBytes bytes relayed in $elapsedMs ms.\nEndpoint: $sniHost:$port"
                )
            }
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ApiTrafficStore.updateLog(logId) { old ->
                old.copy(
                    statusCode = 502,
                    statusLine = "502 Tunnel Error",
                    durationMs = elapsedMs,
                    responseBody = e.localizedMessage ?: "Failed to connect to $host:$port"
                )
            }
            try {
                clientOut.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
            } catch (_: IOException) {
            }
        } finally {
            try {
                upstream.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun handlePlainHttpRequest(
        method: String,
        rawTarget: String,
        httpVersion: String,
        reqHeaders: LinkedHashMap<String, String>,
        clientIn: InputStream,
        clientOut: OutputStream,
        startNs: Long
    ) {
        val parsedUri = try {
            URI(rawTarget)
        } catch (_: Exception) {
            null
        }
        val hostHeader = reqHeaders.entries.firstOrNull { it.key.equals("Host", true) }?.value.orEmpty()
        val host = parsedUri?.host
            ?: hostHeader.substringBefore(':').ifBlank { return }
        val port = when {
            parsedUri != null && parsedUri.port > 0 -> parsedUri.port
            hostHeader.contains(':') -> hostHeader.substringAfter(':').toIntOrNull() ?: 80
            else -> 80
        }
        val pathAndQuery = if (parsedUri != null && parsedUri.isAbsolute) {
            val p = parsedUri.rawPath.orEmpty().ifEmpty { "/" }
            val q = parsedUri.rawQuery
            if (q.isNullOrEmpty()) p else "$p?$q"
        } else {
            rawTarget
        }
        val fullUrl = if (rawTarget.startsWith("http://", true) || rawTarget.startsWith("https://", true)) {
            rawTarget
        } else {
            "http://$host${if (port != 80) ":$port" else ""}$pathAndQuery"
        }

        val contentLength = reqHeaders.entries
            .firstOrNull { it.key.equals("Content-Length", true) }
            ?.value?.toIntOrNull() ?: 0
        val reqBodyBytes = if (contentLength > 0) {
            readFixedBytes(clientIn, minOf(contentLength, MAX_CAPTURE_BODY_BYTES))
        } else {
            ByteArray(0)
        }
        val reqBodyText = reqBodyBytes.toString(Charsets.UTF_8)

        val logId = ApiTrafficStore.nextId()
        ApiTrafficStore.addLog(
            ApiRequestLog(
                id = logId,
                method = method,
                url = fullUrl,
                host = host,
                port = port,
                requestHeaders = reqHeaders,
                requestBody = reqBodyText,
                statusLine = "Pending…",
                targetPackage = targetPackage ?: "All Apps"
            )
        )

        val upstream = Socket()
        try {
            protect(upstream)
            upstream.connect(InetSocketAddress(host, port), 10_000)
            upstream.soTimeout = 20_000

            val upOut = upstream.getOutputStream()
            val upIn = BufferedInputStream(upstream.getInputStream())

            val rebuiltReq = buildString {
                append("$method $pathAndQuery $httpVersion\r\n")
                for ((k, v) in reqHeaders) {
                    if (k.equals("Proxy-Connection", true) || k.equals("Proxy-Authorization", true)) continue
                    append("$k: $v\r\n")
                }
                if (reqHeaders.keys.none { it.equals("Connection", true) }) {
                    append("Connection: close\r\n")
                }
                append("\r\n")
            }
            upOut.write(rebuiltReq.toByteArray(Charsets.ISO_8859_1))
            if (reqBodyBytes.isNotEmpty()) {
                upOut.write(reqBodyBytes)
            }
            upOut.flush()

            // Forward response headers + body while capturing copy for Inspector
            val respHeaderBytes = readUntilHeaderEnd(upIn) ?: ByteArray(0)
            if (respHeaderBytes.isNotEmpty()) {
                clientOut.write(respHeaderBytes)
                clientOut.flush()
            }

            val respHeaderText = String(respHeaderBytes, Charsets.ISO_8859_1)
            val respLines = respHeaderText.split("\r\n").filter { it.isNotEmpty() }
            val statusLine = respLines.firstOrNull() ?: "No Response"
            val statusCode = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            val respHeaders = LinkedHashMap<String, String>()
            for (i in 1 until respLines.size) {
                val colon = respLines[i].indexOf(':')
                if (colon > 0) {
                    respHeaders[respLines[i].substring(0, colon).trim()] =
                        respLines[i].substring(colon + 1).trim()
                }
            }

            // Immediately notify UI of HTTP status and response headers
            val headerElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ApiTrafficStore.updateLog(logId) { old ->
                old.copy(
                    statusCode = statusCode,
                    statusLine = statusLine,
                    responseHeaders = respHeaders,
                    durationMs = headerElapsedMs
                )
            }

            val captureStream = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var totalRespBytes = 0L
            while (true) {
                val n = upIn.read(buf)
                if (n <= 0) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
                totalRespBytes += n
                if (captureStream.size() < MAX_CAPTURE_BODY_BYTES) {
                    val allowed = minOf(n, MAX_CAPTURE_BODY_BYTES - captureStream.size())
                    captureStream.write(buf, 0, allowed)
                }
            }

            val rawRespBody = captureStream.toByteArray()
            val encoding = respHeaders.entries.firstOrNull { it.key.equals("Content-Encoding", true) }?.value.orEmpty()
            val transfer = respHeaders.entries.firstOrNull { it.key.equals("Transfer-Encoding", true) }?.value.orEmpty()
            val dechunked = if (transfer.contains("chunked", true)) decodeChunked(rawRespBody) else rawRespBody
            val decodedBytes = if (encoding.contains("gzip", true)) gunzipSafe(dechunked) else dechunked
            val respBodyText = decodedBytes.toString(Charsets.UTF_8)

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ApiTrafficStore.updateLog(logId) { old ->
                old.copy(
                    statusCode = statusCode,
                    statusLine = statusLine,
                    responseHeaders = respHeaders,
                    responseBody = respBodyText,
                    durationMs = elapsedMs,
                    bytesTransferred = reqBodyBytes.size.toLong() + totalRespBytes
                )
            }
        } catch (e: Exception) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            ApiTrafficStore.updateLog(logId) { old ->
                old.copy(
                    statusCode = 502,
                    statusLine = "502 Proxy Error",
                    durationMs = elapsedMs,
                    responseBody = e.localizedMessage ?: "Upstream request failed"
                )
            }
        } finally {
            try {
                upstream.close()
            } catch (_: IOException) {
            }
        }
    }

    /**
     * Passive IPv4 DNS query reader on the VPN TUN interface so DNS lookups appear in the monitor.
     */
    private suspend fun runTunPacketInspector(pfd: ParcelFileDescriptor) {
        val seenHosts = LinkedHashSet<String>()
        try {
            FileInputStream(pfd.fileDescriptor).use { input ->
                val packet = ByteArray(32767)
                while (serviceScope.isActive) {
                    val length = try {
                        input.read(packet)
                    } catch (_: IOException) {
                        break
                    }
                    if (length < 28) continue
                    val version = (packet[0].toInt() shr 4) and 0x0F
                    if (version != 4) continue
                    val ihl = (packet[0].toInt() and 0x0F) * 4
                    val protocol = packet[9].toInt() and 0xFF
                    if (protocol == 17 && length > ihl + 20) {
                        // UDP packet -> check destination port 53 (DNS)
                        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or
                            (packet[ihl + 3].toInt() and 0xFF)
                        if (dstPort == 53) {
                            val domain = parseDnsQuestionName(packet, ihl + 8 + 12, length)
                            if (!domain.isNullOrBlank() && seenHosts.add(domain)) {
                                if (seenHosts.size > 100) seenHosts.remove(seenHosts.first())
                                ApiTrafficStore.addLog(
                                    ApiRequestLog(
                                        id = ApiTrafficStore.nextId(),
                                        method = "DNS",
                                        url = "dns://$domain",
                                        host = domain,
                                        port = 53,
                                        isDnsEvent = true,
                                        statusCode = 0,
                                        statusLine = "DNS Lookup",
                                        targetPackage = targetPackage ?: "All Apps"
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // TUN closed
        }
    }

    private fun readUntilHeaderEnd(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 64 * 1024) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return out.toByteArray()
    }

    private fun readFixedBytes(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == count) out else out.copyOf(offset)
    }

    private fun decodeChunked(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < input.size) {
            var lineEnd = -1
            for (i in pos until input.size - 1) {
                if (input[i] == '\r'.code.toByte() && input[i + 1] == '\n'.code.toByte()) {
                    lineEnd = i
                    break
                }
            }
            if (lineEnd == -1) break
            val sizeStr = String(input, pos, lineEnd - pos, Charsets.ISO_8859_1)
                .substringBefore(';').trim()
            val chunkSize = sizeStr.toIntOrNull(16) ?: break
            if (chunkSize <= 0) break
            pos = lineEnd + 2
            val available = minOf(chunkSize, input.size - pos)
            if (available > 0) out.write(input, pos, available)
            pos += available + 2
        }
        return if (out.size() > 0) out.toByteArray() else input
    }

    private fun gunzipSafe(bytes: ByteArray): ByteArray {
        return try {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
        } catch (_: Exception) {
            try {
                java.util.zip.InflaterInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            } catch (_: Exception) {
                bytes
            }
        }
    }

    private fun extractTlsSni(buf: ByteArray, len: Int): String? {
        if (len < 43) return null
        if (buf[0].toInt() != 0x16) return null // TLS Handshake record
        var pos = 5
        if (pos >= len || buf[pos].toInt() != 0x01) return null // ClientHello
        pos += 4 + 2 + 32 // header + version + random
        if (pos >= len) return null
        val sessionIdLen = buf[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > len) return null
        val cipherLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2 + cipherLen
        if (pos >= len) return null
        val compLen = buf[pos].toInt() and 0xFF
        pos += 1 + compLen
        if (pos + 2 > len) return null
        val extTotalLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        val end = minOf(pos + extTotalLen, len)
        while (pos + 4 <= end) {
            val extType = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val extLen = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
            pos += 4
            if (extType == 0 && pos + 5 <= end) {
                val nameLen = ((buf[pos + 3].toInt() and 0xFF) shl 8) or (buf[pos + 4].toInt() and 0xFF)
                val nameStart = pos + 5
                if (nameStart + nameLen <= end) {
                    return String(buf, nameStart, nameLen, Charsets.US_ASCII)
                }
            }
            pos += extLen
        }
        return null
    }

    private fun parseDnsQuestionName(buf: ByteArray, start: Int, len: Int): String? {
        var pos = start
        val parts = mutableListOf<String>()
        while (pos < len) {
            val labelLen = buf[pos].toInt() and 0xFF
            if (labelLen == 0) break
            if (labelLen > 63 || pos + 1 + labelLen > len) return null
            parts.add(String(buf, pos + 1, labelLen, Charsets.US_ASCII))
            pos += 1 + labelLen
        }
        return if (parts.isEmpty()) null else parts.joinToString(".")
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.api_monitor_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.api_monitor_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = Intent(this, LiveApiMonitorActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ApiMonitorVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            11,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val targetLabel = targetPackage ?: getString(R.string.api_monitor_target_all)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_network_monitor)
            .setContentTitle(getString(R.string.api_monitor_notif_title))
            .setContentText(
                getString(
                    R.string.api_monitor_notif_text,
                    ApiTrafficStore.PROXY_HOST,
                    activePort,
                    targetLabel
                )
            )
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(
                R.drawable.ic_close,
                getString(R.string.api_monitor_notif_stop),
                stopPi
            )
            .build()
    }

    private fun stopCapture() {
        stopCaptureInternal()
        ApiTrafficStore.setServiceState(
            running = false,
            port = activePort,
            targetPkg = targetPackage,
            error = null
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun stopCaptureInternal() {
        proxyAcceptJob?.cancel()
        proxyAcceptJob = null
        tunReaderJob?.cancel()
        tunReaderJob = null
        try {
            proxyServerSocket?.close()
        } catch (_: IOException) {
        }
        proxyServerSocket = null
        try {
            vpnInterface?.close()
        } catch (_: IOException) {
        }
        vpnInterface = null
    }

    override fun onRevoke() {
        stopCapture()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopCapture()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.example.action.START_API_MONITOR"
        const val ACTION_STOP = "com.example.action.STOP_API_MONITOR"
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"

        private const val CHANNEL_ID = "api_monitor_channel"
        private const val NOTIFICATION_ID = 2001
        private const val MAX_CAPTURE_BODY_BYTES = 512 * 1024
    }
}
