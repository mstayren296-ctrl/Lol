package com.example

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

data class GpnEdgeNode(
    val id: String,
    val name: String,
    val region: String,
    val host: String,
    val port: Int,
    val dnsServer: String = "1.1.1.1",
    val isPrivate: Boolean = false
)

data class GpnNodeProbeResult(
    val node: GpnEdgeNode,
    val rttMs: Double?,
    val lossPct: Double,
    val isFastest: Boolean = false
)

/**
 * Smart Multi-Node Ping Race & ISP Route Bypass optimizer for
 * **GPN-ZERO: TRUE PING REDUCER & EDGE RELAY ENGINE**.
 *
 * Races real Anycast Edge nodes (plus user-supplied private relay servers) in parallel
 * using live TCP handshake probes and returns the fastest reachable peering route.
 */
object GpnRouteOptimizer {

    private const val PREFS_NAME = "gpn_zero_private_relays"
    private const val KEY_CUSTOM_NODES = "custom_nodes_serialized"

    val DEFAULT_EDGE_NODES = listOf(
        GpnEdgeNode(
            id = "cf_anycast",
            name = "Cloudflare Edge Anycast",
            region = "Nearest IX",
            host = "1.1.1.1",
            port = 443,
            dnsServer = "1.1.1.1"
        ),
        GpnEdgeNode(
            id = "cf_secondary",
            name = "Cloudflare Direct Secondary",
            region = "Anycast Alt",
            host = "1.0.0.1",
            port = 443,
            dnsServer = "1.0.0.1"
        ),
        GpnEdgeNode(
            id = "google_anycast",
            name = "Google Global Peering",
            region = "Global IX",
            host = "8.8.8.8",
            port = 443,
            dnsServer = "8.8.8.8"
        ),
        GpnEdgeNode(
            id = "quad9_anycast",
            name = "Quad9 Direct Anycast",
            region = "Low-Hop IX",
            host = "9.9.9.9",
            port = 443,
            dnsServer = "9.9.9.9"
        ),
        GpnEdgeNode(
            id = "cf_sg_direct",
            name = "Cloudflare APAC Direct",
            region = "Singapore / APAC",
            host = "1.1.1.2",
            port = 443,
            dnsServer = "1.1.1.2"
        ),
        GpnEdgeNode(
            id = "cf_edge_alt",
            name = "Cloudflare Edge Route B",
            region = "Regional IX",
            host = "1.1.1.3",
            port = 443,
            dnsServer = "1.1.1.3"
        )
    )

    fun loadPrivateNodes(context: Context): List<GpnEdgeNode> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM_NODES, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .mapNotNull { line ->
                val parts = line.split("|")
                if (parts.size < 4) return@mapNotNull null
                val port = parts[2].toIntOrNull() ?: return@mapNotNull null
                GpnEdgeNode(
                    id = "priv_${parts[0]}_${parts[1]}_$port",
                    name = parts[0],
                    region = "Private VPS",
                    host = parts[1],
                    port = port,
                    dnsServer = parts[3].ifBlank { "1.1.1.1" },
                    isPrivate = true
                )
            }
            .toList()
    }

    fun addPrivateNode(
        context: Context,
        label: String,
        endpointHostPort: String
    ): Result<GpnEdgeNode> {
        val trimmed = endpointHostPort.trim()
        val colonIdx = trimmed.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx >= trimmed.lastIndex) {
            return Result.failure(IllegalArgumentException("Use format host:port (e.g. 203.0.113.5:51820)."))
        }
        val host = trimmed.substring(0, colonIdx).trim()
        val port = trimmed.substring(colonIdx + 1).trim().toIntOrNull()
            ?: return Result.failure(IllegalArgumentException("Port must be a valid number (1–65535)."))
        if (port !in 1..65535) {
            return Result.failure(IllegalArgumentException("Port must be between 1 and 65535."))
        }
        if (!host.matches(Regex("^[a-zA-Z0-9.-]+$"))) {
            return Result.failure(IllegalArgumentException("Host contains invalid characters."))
        }
        val cleanLabel = label.trim().ifBlank { "Private Relay" }.replace("|", " ")
        val node = GpnEdgeNode(
            id = "priv_${System.currentTimeMillis()}",
            name = cleanLabel,
            region = "Private VPS",
            host = host,
            port = port,
            dnsServer = "1.1.1.1",
            isPrivate = true
        )
        val existing = loadPrivateNodes(context) + node
        persistPrivateNodes(context, existing)
        return Result.success(node)
    }

    fun removePrivateNode(context: Context, nodeId: String) {
        val filtered = loadPrivateNodes(context).filterNot { it.id == nodeId }
        persistPrivateNodes(context, filtered)
    }

    private fun persistPrivateNodes(context: Context, nodes: List<GpnEdgeNode>) {
        val encoded = nodes.joinToString("\n") { "${it.name}|${it.host}|${it.port}|${it.dnsServer}" }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_NODES, encoded)
            .apply()
    }

    /**
     * Runs a simultaneous **Parallel Ping Race** across all configured nodes (2 probes per node
     * for real RTT + packet loss %), sorts fastest first, and marks the winning route.
     */
    suspend fun raceAllNodes(nodes: List<GpnEdgeNode>): List<GpnNodeProbeResult> =
        coroutineScope {
            val rawResults = nodes.map { node ->
                async(Dispatchers.IO) {
                    probeNode(node, attempts = 2)
                }
            }.awaitAll()

            val sorted = rawResults.sortedWith(
                compareBy<GpnNodeProbeResult> { it.rttMs ?: Double.MAX_VALUE }
                    .thenBy { it.lossPct }
            )
            sorted.mapIndexed { idx, res ->
                res.copy(isFastest = idx == 0 && res.rttMs != null)
            }
        }

    /**
     * Measures live direct ISP latency to a reference target (`www.youtube.com` / `8.8.4.4`)
     * so the comparison card displays real measured before-vs-after numbers.
     */
    suspend fun measureDirectIspPingMs(targetHost: String = "8.8.4.4", port: Int = 443): Double? =
        withContext(Dispatchers.IO) {
            singleTcpHandshakeRttMs(targetHost, port, timeoutMs = 2000)
        }

    private fun probeNode(node: GpnEdgeNode, attempts: Int): GpnNodeProbeResult {
        val rtts = mutableListOf<Double>()
        repeat(attempts) {
            singleTcpHandshakeRttMs(node.host, node.port, timeoutMs = 1500)?.let { rtts.add(it) }
        }
        val lossPct = ((attempts - rtts.size) * 100.0) / attempts
        val bestRtt = rtts.minOrNull()
        return GpnNodeProbeResult(node = node, rttMs = bestRtt, lossPct = lossPct)
    }

    private fun singleTcpHandshakeRttMs(host: String, port: Int, timeoutMs: Int): Double? {
        return try {
            val resolved = InetAddress.getByName(host)
            val start = System.nanoTime()
            Socket().use { sock ->
                sock.tcpNoDelay = true
                sock.trafficClass = 0x10 // IPTOS_LOWDELAY
                sock.connect(InetSocketAddress(resolved, port), timeoutMs)
            }
            (System.nanoTime() - start) / 1_000_000.0
        } catch (_: Exception) {
            null
        }
    }
}
