package com.example

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Helper utilities for CPU WakeLock, Wi-Fi Low-Latency Lock, Android Doze
 * battery-optimization exemption, and exact alarm checks.
 */
object ImmortalPowerHelper {

    private const val WAKE_LOCK_TAG = "ApkExtra:ImmortalZeroWakeLock"
    private const val WIFI_LOCK_TAG = "ApkExtra:ImmortalZeroWifiLock"

    /**
     * Returns true if this app is already whitelisted from Android Doze / battery optimization.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Launches the system dialog prompting the user to exempt APK Extra from Doze battery
     * optimization ([Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS]).
     * Falls back to the general Battery Optimization Settings list if unavailable.
     */
    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context): Boolean {
        return try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            try {
                val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Checks whether the app may schedule exact alarms for immediate task-removed recovery
     * on Android 12+ (API 31+).
     */
    fun canScheduleExactAlarms(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            alarmManager?.canScheduleExactAlarms() == true
        } else {
            true
        }
    }

    /**
     * Opens system Exact Alarm permission settings on Android 12+ (API 31+).
     */
    fun openExactAlarmSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Creates and acquires a partial CPU [PowerManager.WakeLock] so the watchdog loop and
     * socket keepalive do not suspend when the screen turns off.
     */
    fun acquireCpuWakeLock(context: Context): PowerManager.WakeLock? {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Creates and acquires a [WifiManager.WifiLock] using [WifiManager.WIFI_MODE_FULL_LOW_LATENCY]
     * on Android 10+ (API 29+) or [WifiManager.WIFI_MODE_FULL_HIGH_PERF] on earlier APIs.
     */
    @Suppress("DEPRECATION")
    fun acquireWifiLowLatencyLock(context: Context): WifiManager.WifiLock? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm.createWifiLock(lockMode, WIFI_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun releaseWakeLock(lock: PowerManager.WakeLock?) {
        try {
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Exception) {
            // already released
        }
    }

    fun releaseWifiLock(lock: WifiManager.WifiLock?) {
        try {
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (_: Exception) {
            // already released
        }
    }
}
