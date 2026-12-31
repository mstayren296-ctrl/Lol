package com.example

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

data class ParsedDnsPacket(
    val clientIp: ByteArray,
    val virtualDnsIp: ByteArray,
    val clientPort: Int,
    val serverPort: Int,
    val queryPayload: ByteArray,
    val hostname: String,
    val recordType: String,
    val cacheKey: String?
)

/**
 * Pure-Kotlin IPv4/UDP/DNS codec supporting BOTH heap and Direct Native [ByteBuffer]s,
 * with RFC 1071 IPv4 checksums, DSCP EF (`0xB8`) header tagging, and zero-copy inspection.
 */
object DnsPacketCodec {

    private const val DNS_PORT = 53
    private const val DSCP_EF_TOS = 0xB8
    private val ipIdCounter = AtomicInteger(1)

    fun parseIncomingDnsQuery(raw: ByteArray, length: Int): ParsedDnsPacket? {
        if (length < 28) return null
        val version = (raw[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihl = (raw[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl + 8) return null

        val protocol = raw[9].toInt() and 0xFF
        if (protocol != 17) return null // UDP only

        val dstPort = readUInt16(raw, ihl + 2)
        if (dstPort != DNS_PORT) return null

        val udpLen = readUInt16(raw, ihl + 4)
        val dnsLen = udpLen - 8
        if (dnsLen < 12 || ihl + 8 + dnsLen > length) return null

        val clientIp = raw.copyOfRange(12, 16)
        val virtualDnsIp = raw.copyOfRange(16, 20)
        val clientPort = readUInt16(raw, ihl)
        val query = raw.copyOfRange(ihl + 8, ihl + 8 + dnsLen)

        val (hostname, recordType, cacheKey) = inspectQuestion(query)
        return ParsedDnsPacket(
            clientIp = clientIp,
            virtualDnsIp = virtualDnsIp,
            clientPort = clientPort,
            serverPort = dstPort,
            queryPayload = query,
            hostname = hostname,
            recordType = recordType,
            cacheKey = cacheKey
        )
    }

    /**
     * Builds an IPv4 + UDP DNS reply safely into either a Direct Native [ByteBuffer]
     * (no `.array()` call) or a heap [ByteBuffer], returning the total byte length.
     */
    fun buildUdpReply(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        dnsPayload: ByteArray,
        outBuffer: ByteBuffer
    ): Int {
        val ipHeaderLen = 20
        val udpHeaderLen = 8
        val udpLen = udpHeaderLen + dnsPayload.size
        val totalLen = ipHeaderLen + udpLen
        if (totalLen > outBuffer.capacity()) return -1

        val header = ByteArray(ipHeaderLen + udpHeaderLen)

        // IPv4 header tagged with DSCP EF (0xB8)
        header[0] = 0x45.toByte()
        header[1] = DSCP_EF_TOS.toByte()
        writeUInt16(header, 2, totalLen)
        writeUInt16(header, 4, ipIdCounter.getAndIncrement() and 0xFFFF)
        writeUInt16(header, 6, 0)
        header[8] = 64.toByte() // TTL
        header[9] = 17.toByte() // UDP
        writeUInt16(header, 10, 0)
        System.arraycopy(srcIp, 0, header, 12, 4)
        System.arraycopy(dstIp, 0, header, 16, 4)
        writeUInt16(header, 10, computeIpv4Checksum(header, ipHeaderLen))

        // UDP header (checksum 0 valid per RFC 768 on IPv4)
        writeUInt16(header, ipHeaderLen, srcPort)
        writeUInt16(header, ipHeaderLen + 2, dstPort)
        writeUInt16(header, ipHeaderLen + 4, udpLen)
        writeUInt16(header, ipHeaderLen + 6, 0)

        outBuffer.clear()
        outBuffer.put(header)
        outBuffer.put(dnsPayload)
        outBuffer.flip()
        return totalLen
    }

    fun isCacheableResponse(response: ByteArray): Boolean {
        if (response.size < 12) return false
        val rcode = response[3].toInt() and 0x0F
        val anCount = readUInt16(response, 6)
        return rcode == 0 && anCount > 0
    }

    private fun inspectQuestion(query: ByteArray): Triple<String, String, String?> {
        if (query.size < 17) return Triple("unknown", "?", null)
        val qdCount = readUInt16(query, 4)
        if (qdCount < 1) return Triple("unknown", "?", null)
        var idx = 12
        val sb = StringBuilder(48)
        while (idx < query.size) {
            val len = query[idx].toInt() and 0xFF
            if (len == 0) {
                idx++
                break
            }
            if ((len and 0xC0) != 0 || idx + 1 + len > query.size) {
                return Triple("compressed", "?", null)
            }
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 0 until len) {
                sb.append((query[idx + 1 + i].toInt() and 0xFF).toChar().lowercaseChar())
            }
            idx += 1 + len
        }
        val host = sb.toString().ifBlank { "unknown" }
        if (idx + 4 > query.size) return Triple(host, "?", null)
        val qType = readUInt16(query, idx)
        val qClass = readUInt16(query, idx + 2)
        val typeLabel = when (qType) {
            1 -> "A"
            28 -> "AAAA"
            5 -> "CNAME"
            16 -> "TXT"
            33 -> "SRV"
            65 -> "HTTPS"
            64 -> "SVCB"
            else -> "T$qType"
        }
        val key = if (qdCount == 1) "$host|$qType|$qClass" else null
        return Triple(host, typeLabel, key)
    }

    fun readUInt16(data: ByteArray, offset: Int): Int {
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
            sum += ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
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
}
