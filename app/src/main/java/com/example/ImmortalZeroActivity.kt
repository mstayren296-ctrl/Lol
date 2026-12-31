package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityImmortalZeroBinding
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Control & telemetry dashboard for **IMMORTAL-ZERO PERSISTENT DAEMON**.
 * Lets users start/stop the persistent `SPECIAL_USE` foreground daemon, exempt
 * the app from Android Doze battery optimization, grant exact alarm recovery,
 * select the saved GOD-MODE kernel profile, and configure auto-start on reboot.
 */
class ImmortalZeroActivity : AppCompatActivity() {

    private lateinit var binding: ActivityImmortalZeroBinding
    private var suppressCallbacks = false

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "Notification permission denied — status bar ping may be hidden.", Toast.LENGTH_LONG).show()
        }
        ImmortalZeroService.startDaemon(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityImmortalZeroBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        applyWindowInsets()
        loadSavedSettings()
        setupListeners()
        observeDaemon()
        refreshSystemImmunityStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemImmunityStatus()
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.scrollImmortal.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootImmortal) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarImmortal.updatePadding(top = sysBars.top)
            binding.scrollImmortal.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun loadSavedSettings() {
        suppressCallbacks = true
        when (ImmortalDaemonPrefs.getKernelProfile(this)) {
            ImmortalKernelProfile.GOD_MODE -> binding.rbProfileGodMode.isChecked = true
            ImmortalKernelProfile.BBR_LOW_LATENCY -> binding.rbProfileBbr.isChecked = true
            ImmortalKernelProfile.WIFI_LOCK_ONLY -> binding.rbProfileLockOnly.isChecked = true
        }
        binding.switchImmortalBoot.isChecked = ImmortalDaemonPrefs.isBootAutoStartEnabled(this)
        binding.switchImmortalVpnRestore.isChecked = ImmortalDaemonPrefs.isRestartVpnIfPreparedEnabled(this)
        suppressCallbacks = false
    }

    private fun setupListeners() {
        binding.toolbarImmortal.setNavigationOnClickListener { finish() }
        binding.btnImmortalRefresh.setOnClickListener { refreshSystemImmunityStatus() }

        binding.btnImmortalStart.setOnClickListener {
            ensureNotificationPermissionAndStart()
        }

        binding.btnImmortalStop.setOnClickListener {
            ImmortalZeroService.stopDaemon(this)
            Toast.makeText(this, "IMMORTAL-ZERO Daemon stopped.", Toast.LENGTH_SHORT).show()
        }

        binding.btnImmortalBatteryWhitelist.setOnClickListener {
            val launched = ImmortalPowerHelper.requestIgnoreBatteryOptimizations(this)
            if (!launched) {
                Toast.makeText(this, "Unable to open battery optimization settings.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnImmortalExactAlarm.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ImmortalPowerHelper.openExactAlarmSettings(this)
            } else {
                Toast.makeText(this, "Exact alarms are automatically allowed on this Android version.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.rgImmortalProfile.setOnCheckedChangeListener { _, checkedId ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            val profile = when (checkedId) {
                R.id.rbProfileBbr -> ImmortalKernelProfile.BBR_LOW_LATENCY
                R.id.rbProfileLockOnly -> ImmortalKernelProfile.WIFI_LOCK_ONLY
                else -> ImmortalKernelProfile.GOD_MODE
            }
            ImmortalDaemonPrefs.setKernelProfile(this, profile)
            Toast.makeText(this, "Saved profile: ${profile.displayName}", Toast.LENGTH_SHORT).show()
        }

        binding.switchImmortalBoot.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) {
                ImmortalDaemonPrefs.setBootAutoStartEnabled(this, checked)
            }
        }

        binding.switchImmortalVpnRestore.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) {
                ImmortalDaemonPrefs.setRestartVpnIfPreparedEnabled(this, checked)
            }
        }

        binding.btnImmortalReapply.setOnClickListener {
            if (ImmortalZeroService.daemonState.value.isRunning) {
                ImmortalZeroService.reapplyProfileNow(this)
            } else {
                ensureNotificationPermissionAndStart()
            }
        }

        binding.btnImmortalCopyLogs.setOnClickListener {
            val logs = binding.tvImmortalLogs.text?.toString().orEmpty()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("immortal_zero_logs", logs))
            Toast.makeText(this, "Daemon logs copied.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun ensureNotificationPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        ImmortalZeroService.startDaemon(this)
    }

    private fun refreshSystemImmunityStatus() {
        val dozeIgnored = ImmortalPowerHelper.isIgnoringBatteryOptimizations(this)
        binding.tvImmortalDozeStatus.text = if (dozeIgnored) {
            "Doze Battery Immunity: WHITELISTED ✓"
        } else {
            "Doze Battery Immunity: NOT EXEMPT (tap Whitelist Battery)"
        }
        binding.tvImmortalDozeStatus.setTextColor(
            if (dozeIgnored) Color.parseColor("#10B981") else Color.parseColor("#F59E0B")
        )
        binding.btnImmortalBatteryWhitelist.isEnabled = !dozeIgnored

        val exactAllowed = ImmortalPowerHelper.canScheduleExactAlarms(this)
        binding.tvImmortalAlarmStatus.text = if (exactAllowed) {
            "Exact Task-Removed Restart Alarm: ALLOWED ✓"
        } else {
            "Exact Restart Alarm: FALLBACK (inexact while idle)"
        }
        binding.tvImmortalAlarmStatus.setTextColor(
            if (exactAllowed) Color.parseColor("#38BDF8") else Color.parseColor("#F59E0B")
        )
        binding.btnImmortalExactAlarm.isEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !exactAllowed

        val savedRestarts = ImmortalDaemonPrefs.getRestartCount(this)
        binding.tvImmortalRestarts.text = savedRestarts.toString()
    }

    private fun observeDaemon() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ImmortalZeroService.daemonState.collect { render(it) }
            }
        }
    }

    private fun render(state: ImmortalDaemonState) {
        val activeColor = Color.parseColor("#10B981")
        val idleColor = Color.parseColor("#94A3B8")

        binding.tvImmortalStatusBadge.text = if (state.isRunning) {
            "● DAEMON: LOCKED ACTIVE"
        } else {
            "○ DAEMON: STANDBY"
        }
        binding.tvImmortalStatusBadge.setTextColor(if (state.isRunning) activeColor else idleColor)

        binding.tvImmortalModeBadge.text = state.executionMode.badgeLabel
        binding.tvImmortalModeBadge.setTextColor(
            when (state.executionMode) {
                ExecutionMode.ROOT -> Color.parseColor("#10B981")
                ExecutionMode.SHIZUKU -> Color.parseColor("#F59E0B")
                ExecutionMode.READ_ONLY -> Color.parseColor("#38BDF8")
            }
        )

        val livePing = state.livePingMs
        binding.tvImmortalHeroPing.text = if (livePing != null) {
            String.format(Locale.ROOT, "%.1f ms", livePing)
        } else {
            "-- ms"
        }
        binding.tvImmortalHeroPing.setTextColor(
            when {
                livePing == null -> idleColor
                livePing < 35.0 -> activeColor
                livePing < 75.0 -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#F87171")
            }
        )

        binding.btnImmortalStart.isEnabled = !state.isRunning
        binding.btnImmortalStop.isEnabled = state.isRunning

        binding.tvImmortalWakeLock.text = if (state.wakeLockHeld) "HELD ✓" else "IDLE"
        binding.tvImmortalWakeLock.setTextColor(if (state.wakeLockHeld) activeColor else idleColor)

        binding.tvImmortalWifiLock.text = if (state.wifiLockHeld) "LOW-LAT ✓" else "IDLE"
        binding.tvImmortalWifiLock.setTextColor(if (state.wifiLockHeld) activeColor else idleColor)

        val restarts = maxOf(state.restartCount, ImmortalDaemonPrefs.getRestartCount(this))
        binding.tvImmortalRestarts.text = restarts.toString()

        val minTxt = state.minPingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "—"
        val maxTxt = state.maxPingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "—"
        val target = ImmortalDaemonPrefs.getPingTarget(this)
        binding.tvImmortalRangeStats.text = "Min: $minTxt  |  Max: $maxTxt  |  Probe: $target:443"
        binding.tvImmortalKernelSummary.text = "Kernel: ${state.kernelApplySummary}  •  Last: ${state.lastRestartReason}"

        binding.tvImmortalLogs.text = if (state.consoleLogs.isEmpty()) {
            getString(R.string.immortal_console_idle)
        } else {
            state.consoleLogs.joinToString("\n")
        }
        binding.scrollImmortalLogs.post {
            binding.scrollImmortalLogs.fullScroll(View.FOCUS_DOWN)
        }
    }
}
