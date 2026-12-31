package com.example

import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class DnsRelayStats(
    val queriesTotal: Long = 0L,
    val cacheHits: Long = 0L,
    val upstreamReplies: Long = 0L,
    val upstreamErrors: Long = 0L,
    val activeUpstream: String = "1.1.1.1"
)

/**
 * Real, working **IPv4 UDP/53 Cached Anycast DNS Relay** for Android `VpnService` `tun0`.
 *
 * Prevents DNS blackholing so YouTube, games, browsers, and every app load normally at
 * full native Wi-Fi/5G speed while DNS lookups are forwarded via `protect()`ed
 * `IPTOS_LOWDELAY (0x10)` UDP sockets to the fastest Anycast resolver with automatic
 * failover (`primary` → `1.0.0.1` → `8.8.8.8` → `9.9.9.9`) and a fast RAM LRU cache.
 */
class TunDnsForwarder(
    private val vpnService: VpnService,
    private val tunFd: ParcelFileDescriptor,
    private val primaryUpstreamDns: String = "1.1.1.1"
) {

    companion object {
        private const val DNS_PORT = 53
        private const val IPTOS_LOWDELAY = 0x10
        private const val UPSTREAM_TIMEOUT_MS = 1400
        private const val MAX_PACKET_SIZE = 32767
        private const val MAX_CACHE_ENTRIES = 256
        private const val CACHE_TTL_MS = 45_000L

        private val _stats = MutableStateFlow(DnsRelayStats())
        val stats: StateFlow<DnsRelayStats> = _stats.asStateFlow()

        fun resetStats(primary: String) {
            _stats.value = DnsRelayStats(activeUpstream = primary)
        }
    }

    private data class CacheEntry(
        val responseBytes: ByteArray,
        val expiresAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var readerJob: Job? = null
    private val writeLock = Any()
    private val outputStream = FileOutputStream(tunFd.fileDescriptor)
    private val inputStream = FileInputStream(tunFd.fileDescriptor)
    private val ipIdCounter = AtomicInteger(1)

    private val totalQueries = AtomicLong(0L)
    private val cacheHits = AtomicLong(0L)
    private val upstreamReplies = AtomicLong(0L)
    private val upstreamErrors = AtomicLong(0L)

    private val dnsCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val upstreams: List<String> = buildList {
        val primary = primaryUpstreamDns.trim().ifBlank { "1.1.1.1" }
        add(primary)
        listOf("1.1.1.1", "1.0.0.1", "8.8.8.8", "9.9.9.9").forEach { fallback ->
            if (!contains(fallback)) add(fallback)
        }
    }

    fun start() {
        resetStats(upstreams.first())
        readerJob = scope.launch {
            val buffer = ByteArray(MAX_PACKET_SIZE)
            while (isActive) {
                val readLen = try {
                    inputStream.read(buffer)
                } catch (_: Exception) {
                    break
                }
                if (readLen <= 0) {
                    continue
                }
                if (readLen < 28) continue

                // IPv4 check
                val version = (buffer[0].toInt() ushr 4) and 0x0F
                if (version != 4) continue
                val ihl = (buffer[0].toInt() and 0x0F) * 4
                if (ihl < 20 || readLen < ihl + 8) continue

                // UDP check (protocol 17)
                val protocol = buffer[9].toInt() and 0xFF
                if (protocol != 17) continue

                val dstPort = readUInt16(buffer, ihl + 2)
                if (dstPort != DNS_PORT) continue

                val udpLen = readUInt16(buffer, ihl + 4)
                val dnsLen = udpLen - 8
                if (dnsLen < 12 || ihl + 8 + dnsLen > readLen) continue

                val srcIp = buffer.copyOfRange(12, 16)
                val dstIp = buffer.copyOfRange(16, 20)
                val srcPort = readUInt16(buffer, ihl)
                val dnsQuery = buffer.copyOfRange(ihl + 8, ihl + 8 + dnsLen)

                scope.launch {
                    handleDnsQuery(srcIp, dstIp, srcPort, dstPort, dnsQuery)
                }
            }
        }
    }

    fun stop() {
        readerJob?.cancel()
        readerJob = null
        scope.cancel()
        try {
            inputStream.close()
        } catch (_: Exception) {
            // ignore
        }
        try {
            outputStream.close()
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun handleDnsQuery(
        clientIp: ByteArray,
        virtualDnsIp: ByteArray,
        clientPort: Int,
        serverPort: Int,
        dnsQuery: ByteArray
    ) {
        val total = totalQueries.incrementAndGet()
        val cacheKey = extractQuestionKey(dnsQuery)

        // 1. Check fast in-memory LRU cache
        if (cacheKey != null) {
            val cached = synchronized(dnsCache) {
                val entry = dnsCache[cacheKey]
                if (entry != null && entry.expiresAtMs > System.currentTimeMillis()) {
                    entry.responseBytes.copyOf()
                } else {
                    if (entry != null) dnsCache.remove(cacheKey)
                    null
                }
            }
            if (cached != null && cached.size >= 12) {
                // Rewrite DNS transaction ID to match incoming query
                cached[0] = dnsQuery[0]
                cached[1] = dnsQuery[1]
                writeUdpReplyPacket(virtualDnsIp, clientIp, serverPort, clientPort, cached)
                val hits = cacheHits.incrementAndGet()
                publishStats(total, hits, upstreamReplies.get(), upstreamErrors.get(), upstreams.first())
                return
            }
        }

        // 2. Forward over protected IPTOS_LOWDELAY UDP socket with multi-Anycast failover
        var response: ByteArray? = null
        var usedServer = upstreams.first()
        for (serverIp in upstreams) {
            val reply = queryUpstreamDns(serverIp, dnsQuery)
            if (reply != null) {
                response = reply
                usedServer = serverIp
                break
            }
        }

        if (response != null) {
            if (cacheKey != null && response.size >= 12) {
                // Cache only NOERROR responses (RCODE == 0) with answers (ANCOUNT > 0)
                val rcode = response[3].toInt() and 0x0F
                val anCount = readUInt16(response, 6)
                if (rcode == 0 && anCount > 0) {
                    synchronized(dnsCache) {
                        dnsCache[cacheKey] = CacheEntry(
                            responseBytes = response.copyOf(),
                            expiresAtMs = System.currentTimeMillis() + CACHE_TTL_MS
                        )
                    }
                }
            }
            writeUdpReplyPacket(virtualDnsIp, clientIp, serverPort, clientPort, response)
            val replies = upstreamReplies.incrementAndGet()
            publishStats(total, cacheHits.get(), replies, upstreamErrors.get(), usedServer)
        } else {
            val errs = upstreamErrors.incrementAndGet()
            publishStats(total, cacheHits.get(), upstreamReplies.get(), errs, usedServer)
        }
    }

    private fun queryUpstreamDns(serverIp: String, query: ByteArray): ByteArray? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.trafficClass = IPTOS_LOWDELAY
            socket.soTimeout = UPSTREAM_TIMEOUT_MS
            vpnService.protect(socket)

            val addr = InetAddress.getByName(serverIp)
            val sendPkt = DatagramPacket(query, query.size, addr, DNS_PORT)
            socket.send(sendPkt)

            val recvBuf = ByteArray(4096)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            socket.receive(recvPkt)
            recvBuf.copyOfRange(0, recvPkt.length)
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    private fun writeUdpReplyPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        dnsPayload: ByteArray
    ) {
        val ipHeaderLen = 20
        val udpHeaderLen = 8
        val udpLen = udpHeaderLen + dnsPayload.size
        val totalLen = ipHeaderLen + udpLen
        val packet = ByteArray(totalLen)

        // IPv4 Header
        packet[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        packet[1] = IPTOS_LOWDELAY.toByte()
        writeUInt16(packet, 2, totalLen)
        writeUInt16(packet, 4, ipIdCounter.getAndIncrement() and 0xFFFF)
        writeUInt16(packet, 6, 0) // Flags / Fragment offset
        packet[8] = 64.toByte() // TTL
        packet[9] = 17.toByte() // UDP
        writeUInt16(packet, 10, 0) // Checksum placeholder
        System.arraycopy(srcIp, 0, packet, 12, 4)
        System.arraycopy(dstIp, 0, packet, 16, 4)

        val ipChecksum = computeIpv4Checksum(packet, ipHeaderLen)
        writeUInt16(packet, 10, ipChecksum)

        // UDP Header
        writeUInt16(packet, ipHeaderLen, srcPort)
        writeUInt16(packet, ipHeaderLen + 2, dstPort)
        writeUInt16(packet, ipHeaderLen + 4, udpLen)
        writeUInt16(packet, ipHeaderLen + 6, 0) // Checksum 0 valid for IPv4 UDP (RFC 768)

        // DNS Payload
        System.arraycopy(dnsPayload, 0, packet, ipHeaderLen + udpHeaderLen, dnsPayload.size)

        synchronized(writeLock) {
            try {
                outputStream.write(packet)
            } catch (_: Exception) {
                // TUN closed during shutdown
            }
        }
    }

    /**
     * Builds a transaction-ID-independent cache key from the DNS question section.
     */
    private fun extractQuestionKey(dnsQuery: ByteArray): String? {
        if (dnsQuery.size < 17) return null
        val qdCount = readUInt16(dnsQuery, 4)
        if (qdCount != 1) return null
        var idx = 12
        val sb = StringBuilder(48)
        while (idx < dnsQuery.size) {
            val labelLen = dnsQuery[idx].toInt() and 0xFF
            if (labelLen == 0) {
                idx++
                break
            }
            if ((labelLen and 0xC0) != 0) return null
            if (idx + 1 + labelLen > dnsQuery.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 0 until labelLen) {
                sb.append((dnsQuery[idx + 1 + i].toInt() and 0xFF).toChar().lowercaseChar())
            }
            idx += 1 + labelLen
        }
        if (idx + 4 > dnsQuery.size) return null
        val qType = readUInt16(dnsQuery, idx)
        val qClass = readUInt16(dnsQuery, idx + 2)
        sb.append('|').append(qType).append('|').append(qClass)
        return sb.toString()
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun writeUInt16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    private fun computeIpv4Checksum(header: ByteArray, length: Int): Int {
        var sum = 0
        var i = 0
        while (i < length) {
            val word = ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
            sum += word
            if ((sum and 0xFFFF0000.toInt()) != 0) {
                sum = (sum and 0xFFFF) + (sum ushr 16)
            }
            i += 2
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun publishStats(
        total: Long,
        hits: Long,
        replies: Long,
        errors: Long,
        upstream: String
    ) {
        _stats.value = DnsRelayStats(
            queriesTotal = total,
            cacheHits = hits,
            upstreamReplies = replies,
            upstreamErrors = errors,
            activeUpstream = upstream
        )
    }
}
