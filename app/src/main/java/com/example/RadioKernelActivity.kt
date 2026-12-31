package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityRadioKernelBinding
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * Pro Radio & Kernel Network Engine ("APK Extra"):
 * Combines hardware Wi-Fi radio tuning (TX power, 40MHz HT40) with Linux kernel
 * TCP/IP congestion control & socket buffer optimization, backed by Root/Shizuku.
 */
class RadioKernelActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRadioKernelBinding
    private val viewModel: RadioKernelViewModel by viewModels()

    private var suppressSwitchCallbacks = false
    private var lastRenderedAlgos: List<String> = emptyList()
    private var lastRenderedActiveAlgo: String = ""

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ShellExecutor.bindShizukuIfPermitted {
                    viewModel.refreshPrivilegeAndState()
                }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityRadioKernelBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Force dark obsidian light-on-dark system bar icons
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        applyWindowInsets()
        setupListeners()
        observeState()

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
            // Shizuku unavailable
        }

        viewModel.initializeEngine()
    }

    private fun applyWindowInsets() {
        val initialScrollBottom = binding.scrollRadio.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootRadioKernel) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarRadio.updatePadding(top = sysBars.top)
            binding.scrollRadio.updatePadding(bottom = initialScrollBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarRadio.setNavigationOnClickListener { finish() }

        binding.btnRefreshMode.setOnClickListener {
            viewModel.refreshPrivilegeAndState()
        }

        binding.btnGrantShizuku.setOnClickListener {
            viewModel.requestShizukuAuthorization()
        }

        binding.btnTestLatency.setOnClickListener {
            viewModel.runPingBenchmark()
        }

        binding.switchTxAuto.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            binding.sliderTxPower.isEnabled = !isChecked
            binding.btnApplyTxPower.isEnabled = !isChecked
            if (isChecked) {
                viewModel.applyTxPower(auto = true)
            }
        }

        binding.sliderTxPower.addOnChangeListener { _, value, fromUser ->
            val dbm = value.toInt()
            binding.tvTxSliderReadout.text = "$dbm dBm (${dbm * 100} mBm)"
            if (fromUser) {
                viewModel.onTxPowerSliderChanged(dbm)
            }
        }

        binding.btnApplyTxPower.setOnClickListener {
            viewModel.applyTxPower(auto = false, dbm = binding.sliderTxPower.value.toInt())
        }

        binding.switchForce40Mhz.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            viewModel.setForce40Mhz(isChecked)
        }

        binding.switchBufferProfile.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            viewModel.setBufferProfileEnabled(isChecked)
        }

        binding.layoutTerminalHeader.setOnClickListener {
            viewModel.toggleTerminalExpanded()
        }

        binding.btnCopyLogs.setOnClickListener {
            val text = viewModel.formatLogsForCopy()
            if (text.isBlank()) {
                Toast.makeText(this, "No logs to copy yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Kernel Console Logs", text))
            Toast.makeText(this, "Terminal logs copied.", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            viewModel.clearTerminalLogs()
        }

        binding.btnRestoreDefaults.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.radio_restore_defaults)
                .setMessage(R.string.radio_restore_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.restoreDefaults()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.startTelemetryPolling()
                try {
                    viewModel.uiState.collect { state ->
                        renderState(state)
                    }
                } finally {
                    viewModel.stopTelemetryPolling()
                }
            }
        }
    }

    private fun renderState(state: RadioKernelUiState) {
        // Header status badges
        val modeColor = when (state.executionMode) {
            ExecutionMode.ROOT -> Color.parseColor("#34D399")
            ExecutionMode.SHIZUKU -> Color.parseColor("#FBBF24")
            ExecutionMode.READ_ONLY -> Color.parseColor("#F87171")
        }
        binding.tvPrivilegeBadge.text = "● ${state.executionMode.badgeLabel}"
        binding.tvPrivilegeBadge.setTextColor(modeColor)
        binding.tvInterfaceBadge.text = "IFACE: ${state.wifiInterface}"
        binding.btnGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        // Live Radio Telemetry
        val stats = state.radioStats
        binding.tvFreqValue.text = stats.frequencyMhz
        binding.tvWidthValue.text = stats.channelWidth
        binding.tvLinkSpeedValue.text = stats.linkSpeedMbps
        binding.tvTxPowerLive.text = stats.txPowerDbm
        binding.tvRssiValue.text = stats.signalRssiDbm
        binding.tvSsidTag.text = if (stats.ssid.isNotBlank()) "● ${stats.ssid}" else "● LIVE • 2s"

        // Ping & Jitter benchmark
        val ping = state.pingBenchmark
        binding.btnTestLatency.isEnabled = !ping.isTesting
        binding.btnTestLatency.text = if (ping.isTesting) "Testing…" else getString(R.string.radio_test_latency)
        binding.tvAvgPingValue.text = if (ping.avgPingMs != null) {
            String.format(Locale.ROOT, "%.1f ms", ping.avgPingMs)
        } else {
            "— ms"
        }
        binding.tvJitterValue.text = if (ping.jitterMs != null) {
            String.format(Locale.ROOT, "Jitter %.1f ms", ping.jitterMs)
        } else {
            "Jitter — ms"
        }
        binding.tvPingStatus.text = ping.statusText

        // Section A: TX Power & HT40
        suppressSwitchCallbacks = true
        binding.switchTxAuto.isChecked = state.txPowerAuto
        binding.switchTxAuto.isEnabled = !state.isTxPowerBusy
        binding.sliderTxPower.isEnabled = !state.txPowerAuto && !state.isTxPowerBusy
        binding.btnApplyTxPower.isEnabled = !state.txPowerAuto && !state.isTxPowerBusy
        if (binding.sliderTxPower.value.toInt() != state.txPowerDbm) {
            binding.sliderTxPower.value = state.txPowerDbm.toFloat()
        }
        binding.tvTxSliderReadout.text = "${state.txPowerDbm} dBm (${state.txPowerDbm * 100} mBm)"
        binding.tvTxStatusNote.text = state.txPowerStatusNote

        binding.switchForce40Mhz.isChecked = state.force40MhzEnabled
        binding.switchForce40Mhz.isEnabled = !state.isHt40Busy
        binding.tvHt40StatusNote.text = state.ht40StatusNote

        // Section B: Buffer profile
        binding.switchBufferProfile.isChecked = state.bufferProfileEnabled
        binding.switchBufferProfile.isEnabled = !state.isBufferBusy
        binding.tvBufferStatusNote.text = state.bufferStatusNote
        suppressSwitchCallbacks = false

        // Section B: Dynamic Congestion Control chips
        binding.tvCongestionStatusNote.text = state.congestionStatusNote
        if (state.availableCongestionAlgos != lastRenderedAlgos ||
            state.activeCongestionAlgo != lastRenderedActiveAlgo
        ) {
            renderCongestionChips(state.availableCongestionAlgos, state.activeCongestionAlgo, !state.isCongestionBusy)
            lastRenderedAlgos = state.availableCongestionAlgos
            lastRenderedActiveAlgo = state.activeCongestionAlgo
        }

        // Terminal Console
        binding.scrollTerminalLogs.visibility = if (state.isTerminalExpanded) View.VISIBLE else View.GONE
        binding.tvTerminalTitle.text = if (state.isTerminalExpanded) {
            "Kernel Console (${state.terminalLogs.size}) ▾"
        } else {
            "Kernel Console (${state.terminalLogs.size}) ▸"
        }
        renderTerminalLogs(state.terminalLogs)

        // Restore Defaults button
        binding.btnRestoreDefaults.isEnabled = !state.isRestoringDefaults
        binding.btnRestoreDefaults.text = if (state.isRestoringDefaults) {
            "Restoring Defaults…"
        } else {
            getString(R.string.radio_restore_defaults)
        }

        // Transient Toast feedback
        state.bannerFeedback?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeBannerFeedback()
        }
    }

    private fun renderCongestionChips(algos: List<String>, activeAlgo: String, enabled: Boolean) {
        val group = binding.chipGroupCongestion
        group.removeAllViews()
        for (algo in algos) {
            val isActive = algo == activeAlgo
            val chip = Chip(this).apply {
                text = algo.uppercase(Locale.ROOT)
                isCheckable = true
                isChecked = isActive
                isEnabled = enabled
                minHeight = (48 * resources.displayMetrics.density).toInt()
                chipCornerRadius = 10 * resources.displayMetrics.density
                textSize = 12f
                chipStrokeWidth = resources.displayMetrics.density
                setTextColor(if (isActive) Color.parseColor("#06121A") else Color.parseColor("#CBD5E1"))
                chipBackgroundColor = ColorStateList.valueOf(
                    if (isActive) Color.parseColor("#22D3EE") else Color.parseColor("#192534")
                )
                chipStrokeColor = ColorStateList.valueOf(
                    if (isActive) Color.parseColor("#22D3EE") else Color.parseColor("#2A3C52")
                )
                checkedIcon = null
                setOnClickListener {
                    if (algo != lastRenderedActiveAlgo) {
                        viewModel.selectCongestionControl(algo)
                    } else {
                        isChecked = true
                    }
                }
            }
            group.addView(chip)
        }
    }

    private fun renderTerminalLogs(logs: List<TerminalLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvTerminalLogs.text = getString(R.string.radio_terminal_empty)
            return
        }
        val sb = SpannableStringBuilder()
        val cyan = Color.parseColor("#22D3EE")
        val green = Color.parseColor("#34D399")
        val red = Color.parseColor("#F87171")
        val slate = Color.parseColor("#94A3B8")
        val dim = Color.parseColor("#64748B")

        logs.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append("\n\n")
            val headerStart = sb.length
            sb.append("[${entry.timeLabel}][${entry.modeTag}] ")
            sb.setSpan(ForegroundColorSpan(dim), headerStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val cmdStart = sb.length
            sb.append("$ ${entry.command}")
            sb.setSpan(ForegroundColorSpan(cyan), cmdStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val rcStart = sb.length
            sb.append("  (rc=${entry.exitCode})\n")
            sb.setSpan(
                ForegroundColorSpan(if (entry.isError) red else green),
                rcStart,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            val outStart = sb.length
            sb.append(entry.output)
            sb.setSpan(
                ForegroundColorSpan(if (entry.isError) red else slate),
                outStart,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.tvTerminalLogs.text = sb
        binding.scrollTerminalLogs.post {
            binding.scrollTerminalLogs.fullScroll(View.FOCUS_DOWN)
        }
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
            // ignore
        }
        super.onDestroy()
    }
}
