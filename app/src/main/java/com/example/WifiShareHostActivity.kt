package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.example.databinding.ActivityWifiShareHostBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sender / Server screen for local Wi-Fi & Mobile Hotspot sharing.
 * Starts a read-only NanoHTTPD HTTP server strictly upon user tap and stops it cleanly
 * when the user taps Stop Sharing or leaves this screen.
 */
class WifiShareHostActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWifiShareHostBinding
    private var shareServer: LocalWifiShareServer? = null
    private var activeIpAddress: String? = null
    private var activePort: Int = WifiShareUtils.DEFAULT_PORT
    private val logLines = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityWifiShareHostBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()
        setupToolbar()
        setupActions()
        refreshDeviceSnapshot()
        updateUiState(isRunning = false)
    }

    override fun onDestroy() {
        stopServerInternal(updateUi = false)
        super.onDestroy()
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.scrollContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootWifiHost) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = sysBars.top)
            binding.scrollContent.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }
    }

    private fun setupActions() {
        binding.btnStartSharing.setOnClickListener {
            startSharing()
        }
        binding.btnStopSharing.setOnClickListener {
            stopServerInternal(updateUi = true)
            appendLog("Server stopped by user")
        }
        binding.btnCopyAddress.setOnClickListener {
            val ip = activeIpAddress ?: WifiShareUtils.getLocalWifiIpAddress()
            if (ip.isNullOrBlank()) {
                Toast.makeText(this, getString(R.string.wifi_share_no_wifi_ip), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val url = "http://$ip:$activePort"
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Local Wi-Fi Share URL", url))
            Toast.makeText(this, getString(R.string.wifi_share_copied_url, url), Toast.LENGTH_SHORT).show()
        }
        binding.btnClearLogs.setOnClickListener {
            logLines.clear()
            binding.tvServerLogs.text = getString(R.string.wifi_share_log_empty)
        }
        binding.btnSwitchToClient.setOnClickListener {
            startActivity(Intent(this, WifiShareClientActivity::class.java))
        }
    }

    private fun refreshDeviceSnapshot() {
        lifecycleScope.launch {
            val (info, localIp) = withContext(Dispatchers.IO) {
                val appCount = LocalWifiShareServer.queryUserApps(this@WifiShareHostActivity).size
                val deviceInfo = WifiShareUtils.buildDeviceInfo(
                    this@WifiShareHostActivity,
                    appCount,
                    activePort
                )
                deviceInfo to WifiShareUtils.getLocalWifiIpAddress()
            }
            activeIpAddress = localIp
            val chargeTag = if (info.isCharging) " (Charging)" else ""
            val batteryText = if (info.batteryPercent >= 0) "${info.batteryPercent}%$chargeTag" else "Unknown"
            binding.tvDeviceSnapshot.text = getString(
                R.string.wifi_share_device_snapshot_fmt,
                "${info.manufacturer} ${info.model}",
                "${info.androidVersion} (API ${info.sdkInt})",
                batteryText,
                info.appCount
            )
            if (shareServer == null) {
                binding.tvLocalAddress.text = if (!localIp.isNullOrBlank()) {
                    "http://$localIp:${WifiShareUtils.DEFAULT_PORT}"
                } else {
                    getString(R.string.wifi_share_ip_placeholder)
                }
            }
        }
    }

    private fun startSharing() {
        if (shareServer != null) return
        binding.btnStartSharing.isEnabled = false
        binding.tvServerSubtitle.text = getString(R.string.wifi_share_starting)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                LocalWifiShareServer.startOnAvailablePort(this@WifiShareHostActivity) { entry ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            appendLog("[${entry.timestamp}] ${entry.method} ${entry.endpoint} → ${entry.statusCode} · ${entry.detail}")
                        }
                    }
                }
            }

            result.onSuccess { server ->
                shareServer = server
                activePort = server.listeningPort
                activeIpAddress = withContext(Dispatchers.IO) {
                    WifiShareUtils.getLocalWifiIpAddress()
                }
                updateUiState(isRunning = true)
                refreshDeviceSnapshot()
                val ipText = activeIpAddress ?: "localhost"
                appendLog("Started local HTTP server on http://$ipText:$activePort")
                if (activeIpAddress.isNullOrBlank()) {
                    Toast.makeText(
                        this@WifiShareHostActivity,
                        getString(R.string.wifi_share_no_wifi_ip),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.onFailure { err ->
                updateUiState(isRunning = false)
                val msg = err.message ?: "Unable to start server"
                appendLog("ERROR: $msg")
                Toast.makeText(
                    this@WifiShareHostActivity,
                    getString(R.string.wifi_share_start_failed, msg),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun stopServerInternal(updateUi: Boolean) {
        val current = shareServer
        shareServer = null
        if (current != null) {
            runCatching { current.stop() }
        }
        if (updateUi && !isFinishing && !isDestroyed) {
            updateUiState(isRunning = false)
        }
    }

    private fun updateUiState(isRunning: Boolean) {
        binding.btnStartSharing.isEnabled = !isRunning
        binding.btnStopSharing.isEnabled = isRunning

        if (isRunning) {
            binding.tvServerStatusBadge.text = getString(R.string.wifi_share_status_active)
            binding.tvServerStatusBadge.setTextColor(
                ContextCompat.getColor(this, R.color.status_success_fg)
            )
            binding.tvServerStatusBadge.background.mutate().setTint(
                ContextCompat.getColor(this, R.color.status_success_bg)
            )
            val ipDisplay = activeIpAddress
            binding.tvLocalAddress.text = if (!ipDisplay.isNullOrBlank()) {
                "http://$ipDisplay:$activePort"
            } else {
                "http://127.0.0.1:$activePort"
            }
            binding.tvServerSubtitle.text = if (!ipDisplay.isNullOrBlank()) {
                getString(R.string.wifi_share_host_active_hint, ipDisplay, activePort)
            } else {
                getString(R.string.wifi_share_no_wifi_ip)
            }
        } else {
            binding.tvServerStatusBadge.text = getString(R.string.wifi_share_status_stopped)
            binding.tvServerStatusBadge.setTextColor(
                ContextCompat.getColor(this, R.color.md_theme_onSurfaceVariant)
            )
            binding.tvServerStatusBadge.background.mutate().setTint(
                ContextCompat.getColor(this, R.color.md_theme_surfaceVariant)
            )
            binding.tvServerSubtitle.text = getString(R.string.wifi_share_host_idle_hint)
        }
    }

    private fun appendLog(line: String) {
        logLines.addFirst(line)
        while (logLines.size > MAX_LOG_LINES) {
            logLines.removeLast()
        }
        binding.tvServerLogs.text = logLines.joinToString("\n")
    }

    companion object {
        private const val MAX_LOG_LINES = 60
    }
}
