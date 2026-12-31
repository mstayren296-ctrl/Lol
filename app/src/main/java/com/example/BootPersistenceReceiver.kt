package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Direct-Boot-aware [BroadcastReceiver] that automatically restarts [ImmortalZeroService]
 * and re-applies the saved GOD-MODE kernel / network profile after device reboot
 * (`BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`) or app update (`MY_PACKAGE_REPLACED`).
 */
class BootPersistenceReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootPersistenceReceiver"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val supported = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == ACTION_QUICKBOOT_POWERON

        if (!supported) return

        val daemonEnabled = ImmortalDaemonPrefs.isDaemonEnabled(context)
        val bootAutoStart = ImmortalDaemonPrefs.isBootAutoStartEnabled(context)
        if (!daemonEnabled || !bootAutoStart) {
            Log.i(TAG, "Skipping auto-start on $action (enabled=$daemonEnabled, autoStart=$bootAutoStart)")
            return
        }

        try {
            val vpnPrepared = try {
                android.net.VpnService.prepare(context) == null
            } catch (_: Exception) {
                false
            }
            val serviceIntent = if (vpnPrepared) {
                Intent(context, UnifiedMasterForegroundService::class.java).apply {
                    this.action = UnifiedMasterForegroundService.ACTION_START
                }
            } else {
                Intent(context, ImmortalZeroService::class.java).apply {
                    this.action = ImmortalZeroService.ACTION_BOOT_RESTORE
                }
            }
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(TAG, "Triggered boot restore (unifiedVpn=$vpnPrepared) from $action")
        } catch (e: Exception) {
            ImmortalDaemonPrefs.recordRestart(context, "Boot restore blocked: ${e.javaClass.simpleName}")
            Log.w(TAG, "Unable to start service on $action", e)
        }
    }
}
