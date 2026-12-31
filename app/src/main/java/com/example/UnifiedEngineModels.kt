package com.example

enum class EngineHealth {
    OFF,
    STARTING,
    ACTIVE,
    DEGRADED
}

data class EngineStatus(
    val id: String,
    val number: Int,
    val name: String,
    val health: EngineHealth = EngineHealth.OFF,
    val metricLine: String = "Standby"
)

data class TrafficLogEntry(
    val timestamp: String,
    val hostname: String,
    val recordType: String,
    val path: String,
    val latencyMs: Double,
    val isCacheHit: Boolean
)

data class UnifiedMasterState(
    val isRunning: Boolean = false,
    val isTransitioning: Boolean = false,

    // Honest Real-Time Telemetry
    val livePingMs: Double? = null,
    val localLoopLatencyMs: Double? = null,
    val jitterMs: Double? = null,
    val packetLossPct: Double = 0.0,
    val downBandwidthMbps: Double = 0.0,
    val upBandwidthMbps: Double = 0.0,

    // Internal Direct-Memory Bus Benchmark (real measured off-heap RAM copy throughput)
    val memoryBusMbps: Double = 0.0,
    val requestedSocketBufBytes: Int = 16_777_216, // 16 MB requested
    val grantedSocketBufBytes: Int = 0,            // actual kernel-granted SO_RCVBUF

    // Wi-Fi Hardware Telemetry
    val wifiConnected: Boolean = false,
    val wifiLinkSpeedMbps: Int = 0,
    val wifiFrequencyMhz: Int = 0,
    val wifiRssiDbm: Int = 0,

    // Dual-Network Bonding Telemetry
    val cellularConnected: Boolean = false,
    val bondingModeLabel: String = "Standby",
    val dualRaceWinsWifi: Long = 0L,
    val dualRaceWinsCell: Long = 0L,

    // QoS / Bufferbloat / DNS Upstream
    val activeMtu: Int = 1380,
    val dscpHexLabel: String = "0xB8 (EF)",
    val activeUpstreamDns: String = "1.1.1.1",
    val activeUpstreamName: String = "Cloudflare Edge",

    // Live Inspector & Cache Metrics
    val totalQueries: Long = 0L,
    val cacheHits: Long = 0L,
    val upstreamReplies: Long = 0L,
    val inspectorLogs: List<TrafficLogEntry> = emptyList(),

    // Engine 7: Watchdog Telemetry (500ms heartbeat)
    val watchdogTicks: Long = 0L,
    val watchdogHeals: Long = 0L,

    // Lock State
    val wakeLockHeld: Boolean = false,
    val wifiHighPerfHeld: Boolean = false,
    val wifiLowLatencyHeld: Boolean = false,

    // All 7 Unified Engine Health Badges
    val engines: List<EngineStatus> = defaultEngines(),
    val statusNote: String = "Ready — 100% No-Root 7-Engine Unified NIO Core"
) {
    val activeEngineCount: Int
        get() = engines.count { it.health == EngineHealth.ACTIVE }

    val wifiBandLabel: String
        get() = when {
            wifiFrequencyMhz >= 5925 -> "6 GHz"
            wifiFrequencyMhz >= 4900 -> "5 GHz"
            wifiFrequencyMhz >= 2400 -> "2.4 GHz"
            else -> "—"
        }

    companion object {
        fun defaultEngines(
            health: EngineHealth = EngineHealth.OFF
        ): List<EngineStatus> = listOf(
            EngineStatus("hyper_bus", 1, "Direct-Memory 128KB Bus & Wi-Fi Lock", health, "Standby"),
            EngineStatus("tunnel", 2, "Zero-Copy Tunnel & DNS Relay (tun0)", health, "Standby"),
            EngineStatus("bonding", 3, "Dual-Network Multi-Path Bonding", health, "Standby"),
            EngineStatus("qos", 4, "QoS DSCP EF (0xB8) & Dynamic MTU", health, "Standby"),
            EngineStatus("socket", 5, "Multi-Socket 16MB Window Accelerator", health, "Standby"),
            EngineStatus("inspector", 6, "Live API & Traffic Inspector", health, "Standby"),
            EngineStatus("watchdog", 7, "Active Engine Watchdog (500ms Heal)", health, "Standby")
        )
    }
}
