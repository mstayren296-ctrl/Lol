package com.example

import android.content.Context
import android.content.SharedPreferences
import android.os.Build

enum class ImmortalKernelProfile(
    val id: String,
    val displayName: String,
    val description: String,
    val shellCommands: (iface: String) -> List<String>
) {
    GOD_MODE(
        id = "god_mode",
        displayName = "GOD-MODE (BBR + DSCP EF + Radio Lock)",
        description = "Applies busy_poll=50, BBR, tcp_notsent_lowat=16384, power_save off, and UDP DSCP EF / TOS 0xb8.",
        shellCommands = { iface ->
            listOf(
                "sysctl -w net.core.busy_poll=50",
                "sysctl -w net.core.busy_read=50",
                "sysctl -w net.ipv4.tcp_congestion_control=bbr",
                "sysctl -w net.ipv4.tcp_notsent_lowat=16384",
                "sysctl -w net.ipv4.tcp_low_latency=1",
                "sysctl -w net.ipv4.tcp_fastopen=3",
                "iw dev $iface set power_save off",
                "iptables -t mangle -C OUTPUT -p udp --dport 1:65535 -j DSCP --set-dscp-class EF 2>/dev/null || iptables -t mangle -A OUTPUT -p udp --dport 1:65535 -j DSCP --set-dscp-class EF",
                "iptables -t mangle -C OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8 2>/dev/null || iptables -t mangle -A OUTPUT -p udp --dport 1:65535 -j TOS --set-tos 0xb8"
            )
        }
    ),
    BBR_LOW_LATENCY(
        id = "bbr_low_latency",
        displayName = "BBR Low-Latency (No iptables)",
        description = "Applies busy_poll=50, BBR, tcp_notsent_lowat=16384, tcp_low_latency=1, and Wi-Fi power_save off.",
        shellCommands = { iface ->
            listOf(
                "sysctl -w net.core.busy_poll=50",
                "sysctl -w net.core.busy_read=50",
                "sysctl -w net.ipv4.tcp_congestion_control=bbr",
                "sysctl -w net.ipv4.tcp_notsent_lowat=16384",
                "sysctl -w net.ipv4.tcp_low_latency=1",
                "iw dev $iface set power_save off"
            )
        }
    ),
    WIFI_LOCK_ONLY(
        id = "wifi_lock_only",
        displayName = "WakeLock + Wi-Fi Low-Latency Only",
        description = "Non-root safe mode: holds WakeLock and WIFI_MODE_FULL_LOW_LATENCY without kernel writes.",
        shellCommands = { emptyList() }
    );

    companion object {
        fun fromId(id: String?): ImmortalKernelProfile {
            return entries.firstOrNull { it.id == id } ?: GOD_MODE
        }
    }
}

/**
 * Direct-Boot-safe persistent configuration store for [ImmortalZeroService] and
 * [BootPersistenceReceiver]. Uses device-protected storage on API 24+ so
 * `LOCKED_BOOT_COMPLETED` can read the saved profile before first unlock.
 */
object ImmortalDaemonPrefs {

    private const val PREFS_NAME = "immortal_zero_daemon_prefs"
    private const val KEY_DAEMON_ENABLED = "daemon_enabled"
    private const val KEY_BOOT_AUTO_START = "boot_auto_start"
    private const val KEY_REAPPLY_KERNEL_ON_BOOT = "reapply_kernel_on_boot"
    private const val KEY_RESTART_VPN_IF_PREPARED = "restart_vpn_if_prepared"
    private const val KEY_KEEPALIVE_INTERVAL_SEC = "keepalive_interval_sec"
    private const val KEY_KERNEL_PROFILE = "kernel_profile"
    private const val KEY_PING_TARGET = "ping_target"
    private const val KEY_RESTART_COUNT = "restart_count"
    private const val KEY_LAST_RESTART_REASON = "last_restart_reason"
    private const val KEY_LAST_START_TIME = "last_start_time_ms"
    private const val KEY_LAST_PING_MS = "last_ping_ms"

    private fun prefs(context: Context): SharedPreferences {
        val storageContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createDeviceProtectedStorageContext()
        } else {
            context.applicationContext
        }
        return storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun isDaemonEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DAEMON_ENABLED, false)

    fun setDaemonEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DAEMON_ENABLED, enabled).apply()
    }

    fun isBootAutoStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BOOT_AUTO_START, true)

    fun setBootAutoStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BOOT_AUTO_START, enabled).apply()
    }

    fun isReapplyKernelOnBootEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REAPPLY_KERNEL_ON_BOOT, true)

    fun setReapplyKernelOnBootEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REAPPLY_KERNEL_ON_BOOT, enabled).apply()
    }

    fun isRestartVpnIfPreparedEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RESTART_VPN_IF_PREPARED, false)

    fun setRestartVpnIfPreparedEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESTART_VPN_IF_PREPARED, enabled).apply()
    }

    fun getKeepaliveIntervalSec(context: Context): Int =
        prefs(context).getInt(KEY_KEEPALIVE_INTERVAL_SEC, 5).coerceIn(3, 60)

    fun setKeepaliveIntervalSec(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_KEEPALIVE_INTERVAL_SEC, seconds.coerceIn(3, 60)).apply()
    }

    fun getKernelProfile(context: Context): ImmortalKernelProfile =
        ImmortalKernelProfile.fromId(prefs(context).getString(KEY_KERNEL_PROFILE, ImmortalKernelProfile.GOD_MODE.id))

    fun setKernelProfile(context: Context, profile: ImmortalKernelProfile) {
        prefs(context).edit().putString(KEY_KERNEL_PROFILE, profile.id).apply()
    }

    fun getPingTarget(context: Context): String =
        prefs(context).getString(KEY_PING_TARGET, "1.1.1.1").orEmpty().ifBlank { "1.1.1.1" }

    fun setPingTarget(context: Context, host: String) {
        val cleaned = host.trim().ifBlank { "1.1.1.1" }
        prefs(context).edit().putString(KEY_PING_TARGET, cleaned).apply()
    }

    fun getRestartCount(context: Context): Int =
        prefs(context).getInt(KEY_RESTART_COUNT, 0)

    fun recordRestart(context: Context, reason: String) {
        val p = prefs(context)
        val count = p.getInt(KEY_RESTART_COUNT, 0) + 1
        p.edit()
            .putInt(KEY_RESTART_COUNT, count)
            .putString(KEY_LAST_RESTART_REASON, reason)
            .putLong(KEY_LAST_START_TIME, System.currentTimeMillis())
            .apply()
    }

    fun resetRestartStats(context: Context) {
        prefs(context).edit()
            .putInt(KEY_RESTART_COUNT, 0)
            .putString(KEY_LAST_RESTART_REASON, "None")
            .apply()
    }

    fun getLastRestartReason(context: Context): String =
        prefs(context).getString(KEY_LAST_RESTART_REASON, "Manual start").orEmpty().ifBlank { "Manual start" }

    fun getLastStartTimeMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_START_TIME, 0L)

    fun getLastPingMs(context: Context): Double =
        Double.fromBits(prefs(context).getLong(KEY_LAST_PING_MS, (-1.0).toRawBits()))

    fun setLastPingMs(context: Context, pingMs: Double?) {
        val bits = (pingMs ?: -1.0).toRawBits()
        prefs(context).edit().putLong(KEY_LAST_PING_MS, bits).apply()
    }
}
