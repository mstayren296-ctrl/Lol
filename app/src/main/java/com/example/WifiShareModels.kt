package com.example

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SharedDeviceInfo(
    val model: String,
    val manufacturer: String,
    val androidVersion: String,
    val sdkInt: Int,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val appCount: Int,
    val port: Int
)

data class SharedAppItem(
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sizeBytes: Long
)

data class WifiShareLogEntry(
    val timestamp: String,
    val method: String,
    val endpoint: String,
    val statusCode: Int,
    val detail: String
)

sealed class BackupStatus {
    data object Idle : BackupStatus()
    data class Downloading(val progressPercent: Int) : BackupStatus()
    data class Saved(val displayPath: String) : BackupStatus()
    data class Failed(val message: String) : BackupStatus()
}

object WifiShareUtils {
    const val DEFAULT_PORT = 8080
    val FALLBACK_PORTS = intArrayOf(8080, 8081, 8088, 0)

    private val ipv4Regex = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    fun nowTimestamp(): String {
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
    }

    /**
     * Parses a user-entered local host address such as "192.168.1.24" or "192.168.43.1:8080"
     * and validates that it points strictly to a private LAN / hotspot / loopback IPv4 address.
     */
    fun parseHostAndPort(rawInput: String): Pair<String, Int>? {
        val cleaned = rawInput.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
            .trim()
        if (cleaned.isEmpty()) return null

        val parts = cleaned.split(":")
        if (parts.size > 2) return null

        val host = parts[0].trim()
        val port = if (parts.size == 2) {
            val parsed = parts[1].trim().toIntOrNull() ?: return null
            if (parsed !in 1..65535) return null
            parsed
        } else {
            DEFAULT_PORT
        }

        if (!isPrivateLanHost(host)) return null
        val normalizedHost = if (host.equals("localhost", ignoreCase = true)) "127.0.0.1" else host
        return normalizedHost to port
    }

    fun isPrivateLanHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        val match = ipv4Regex.matchEntire(host) ?: return false
        val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false

        val (a, b, _, _) = octets
        return when {
            a == 10 -> true // 10.0.0.0/8 (Private LAN)
            a == 172 && b in 16..31 -> true // 172.16.0.0/12 (Private LAN)
            a == 192 && b == 168 -> true // 192.168.0.0/16 (Wi-Fi / Hotspot LAN)
            a == 127 -> true // 127.0.0.0/8 (Loopback testing)
            else -> false
        }
    }

    /**
     * Finds the device's active local Wi-Fi or Mobile Hotspot IPv4 address.
     */
    fun getLocalWifiIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()

            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.orEmpty().lowercase(Locale.ROOT)
                val priority = when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 1
                    name.startsWith("eth") || name.startsWith("rndis") -> 2
                    else -> 3
                }
                val addrs = ni.inetAddresses?.toList().orEmpty()
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) {
                            candidates.add(priority to ip)
                        }
                    }
                }
            }

            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    fun readBatteryInfo(context: Context): Pair<Int, Boolean> {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val percent = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            percent to charging
        } catch (_: Exception) {
            -1 to false
        }
    }

    fun buildDeviceInfo(context: Context, appCount: Int, port: Int): SharedDeviceInfo {
        val (batteryPercent, isCharging) = readBatteryInfo(context)
        return SharedDeviceInfo(
            model = Build.MODEL.orEmpty().ifBlank { "Android Device" },
            manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Unknown" },
            androidVersion = Build.VERSION.RELEASE.orEmpty().ifBlank { "?" },
            sdkInt = Build.VERSION.SDK_INT,
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            appCount = appCount,
            port = port
        )
    }
}
