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
import com.example.databinding.ActivityPhantomEngineBinding
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * PHANTOM ZERO-LATENCY ENGINE (VIP) — eSports/Cyberpunk Dark HUD.
 * Combines hardware Wi-Fi power-save kill, TX amplifier, HT40 bonding,
 * iptables DSCP EF / TOS 0xb8 AC_VO priority, fq_codel/cake anti-bufferbloat,
 * 12-parameter sub-ms kernel TCP/UDP tuning, Wi-Fi IRQ big-core pinning,
 * dynamic gaming MTU presets, and a 500ms live jitter waveform radar.
 */
class PhantomEngineActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPhantomEngineBinding
    private val viewModel: PhantomViewModel by viewModels()

    private var suppressCallbacks = false
    private var lastLogCount = -1

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                PhantomKernelBridge.bindShizuku {
                    viewModel.refreshPrivilegeAndBaseline()
                }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityPhantomEngineBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        applyWindowInsets()
        setupListeners()
        observeState()

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {
            // Shizuku unavailable
        }

        viewModel.initialize()
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.scrollPhantom.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootPhantom) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarPhantom.updatePadding(top = sysBars.top)
            binding.scrollPhantom.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarPhantom.setNavigationOnClickListener { finish() }
        binding.btnPhantomRefresh.setOnClickListener { viewModel.refreshPrivilegeAndBaseline() }
        binding.btnPhantomGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }
        binding.btnLockBaseline.setOnClickListener { viewModel.snapshotCurrentAsBaseline() }
        binding.btnEngagePhantomAll.setOnClickListener { viewModel.engagePhantomVipAll() }

        // Module A
        binding.switchPowerSaveKill.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setModemPowerSaveKilled(checked)
        }
        binding.switchPhantomTxAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            binding.sliderPhantomTx.isEnabled = !checked
            binding.btnPhantomApplyTx.isEnabled = !checked
            if (checked) viewModel.applyTxPower(auto = true)
        }
        binding.sliderPhantomTx.addOnChangeListener { _, value, fromUser ->
            val dbm = value.toInt()
            binding.tvPhantomTxReadout.text = "$dbm dBm (${dbm * 100} mBm)"
            if (fromUser) viewModel.onTxPowerSliderChanged(dbm)
        }
        binding.btnPhantomApplyTx.setOnClickListener {
            viewModel.applyTxPower(auto = false, dbm = binding.sliderPhantomTx.value.toInt())
        }
        binding.switchPhantomHt40.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setForce40Mhz(checked)
        }

        // Module B
        binding.switchDscpFastLane.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDscpFastLane(checked)
        }
        binding.switchQdisc.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setAntiBufferbloatScheduler(checked)
        }
        binding.switchSubMsKernel.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setSubMsKernelProfile(checked)
        }
        binding.switchIrqPin.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setIrqBigCorePinning(checked)
        }

        binding.chipMtu1500.setOnClickListener { viewModel.applyMtuPreset(MtuPreset.DEFAULT) }
        binding.chipMtu1492.setOnClickListener { viewModel.applyMtuPreset(MtuPreset.PPPOE) }
        binding.chipMtu1420.setOnClickListener { viewModel.applyMtuPreset(MtuPreset.GAMING) }
        binding.chipMtu1380.setOnClickListener { viewModel.applyMtuPreset(MtuPreset.VPN) }

        // Terminal Console
        binding.layoutPhantomConsoleHeader.setOnClickListener { viewModel.toggleConsoleExpanded() }
        binding.btnPhantomCopyLogs.setOnClickListener {
            val text = viewModel.formatLogsForCopy()
            if (text.isBlank()) {
                Toast.makeText(this, "No telemetry logs yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Phantom Kernel Logs", text))
            Toast.makeText(this, "Telemetry console copied.", Toast.LENGTH_SHORT).show()
        }
        binding.btnPhantomClearLogs.setOnClickListener { viewModel.clearConsoleLogs() }

        // Safe Factory Restore
        binding.btnPhantomRestore.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.phantom_restore_btn)
                .setMessage(R.string.phantom_restore_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.safeFactoryRestore()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.startRadarLoop()
                try {
                    viewModel.uiState.collect { render(it) }
                } finally {
                    viewModel.stopRadarLoop()
                }
            }
        }
    }

    private fun render(state: PhantomUiState) {
        // Header Badges
        val modeColor = when (state.executionMode) {
            ExecutionMode.ROOT -> Color.parseColor("#39FF14")
            ExecutionMode.SHIZUKU -> Color.parseColor("#FFB800")
            ExecutionMode.READ_ONLY -> Color.parseColor("#FF2E54")
        }
        val modeShort = when (state.executionMode) {
            ExecutionMode.ROOT -> "● ROOT (SU)"
            ExecutionMode.SHIZUKU -> "● SHIZUKU ADB"
            ExecutionMode.READ_ONLY -> "● READ-ONLY"
        }
        binding.tvPhantomModeBadge.text = modeShort
        binding.tvPhantomModeBadge.setTextColor(modeColor)
        binding.tvPhantomIfaceBadge.text = state.wifiInterface
        binding.btnPhantomGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE
        binding.tvPhantomVipBadge.text = if (state.isVipUnlocked) "VIP UNLOCKED" else "STANDARD"

        // Before vs After Latency Proof Banner
        binding.tvProofJitterDelta.text = state.proof.jitterDeltaLabel
        binding.tvProofJitterDelta.setTextColor(
            if (state.proof.jitterImproved) Color.parseColor("#39FF14") else Color.parseColor("#E2E8F0")
        )
        binding.tvProofQueueState.text = state.proof.queueStatusLabel
        binding.tvProofQueueState.setTextColor(
            if (state.dscpFastLaneEnabled) Color.parseColor("#39FF14") else Color.parseColor("#00F0FF")
        )

        // Radar Metrics & Live Waveform
        val r = state.radar
        binding.tvRadarFreqLink.text = "${r.wifiFreqMhz} • ${r.linkSpeedMbps}"
        binding.tvPhantomPing.text = r.currentPingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "LOSS"
        binding.tvPhantomPing.setTextColor(
            when {
                r.currentPingMs == null -> Color.parseColor("#FF2E54")
                r.currentPingMs <= 35.0 -> Color.parseColor("#39FF14")
                r.currentPingMs <= 70.0 -> Color.parseColor("#00F0FF")
                else -> Color.parseColor("#FFB800")
            }
        )
        binding.tvPhantomJitter.text = r.jitterVarianceMs?.let { String.format(Locale.ROOT, "±%.1fms", it) } ?: "—"
        binding.tvPhantomLoss.text = String.format(Locale.ROOT, "%.1f%%", r.packetLossPct)
        binding.tvPhantomAvg.text = r.avgPingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "—"
        binding.waveformView.setSamples(r.waveformSamples, r.avgPingMs)

        // Hero Button State
        binding.btnEngagePhantomAll.isEnabled = !state.isEngagingAll && !state.isRestoring
        binding.btnEngagePhantomAll.text = if (state.isEngagingAll) {
            "ENGAGING PHANTOM…"
        } else {
            getString(R.string.phantom_engage_all)
        }

        // Sync Switches & Slider without triggering listener recursion
        suppressCallbacks = true
        binding.switchPowerSaveKill.isChecked = state.powerSaveKilled
        binding.tvPhantomPowerSaveNote.text = state.powerSaveNote

        binding.switchPhantomTxAuto.isChecked = state.txPowerAuto
        binding.sliderPhantomTx.isEnabled = !state.txPowerAuto
        binding.btnPhantomApplyTx.isEnabled = !state.txPowerAuto
        if (binding.sliderPhantomTx.value.toInt() != state.txPowerDbm) {
            binding.sliderPhantomTx.value = state.txPowerDbm.toFloat()
        }
        binding.tvPhantomTxReadout.text = "${state.txPowerDbm} dBm (${state.txPowerDbm * 100} mBm)"
        binding.tvPhantomTxNote.text = state.txPowerNote

        binding.switchPhantomHt40.isChecked = state.force40Mhz
        binding.tvPhantomHt40Note.text = state.ht40Note

        binding.switchDscpFastLane.isChecked = state.dscpFastLaneEnabled
        binding.tvPhantomDscpNote.text = state.dscpNote

        binding.switchQdisc.isChecked = state.qdiscEnabled
        binding.tvPhantomQdiscNote.text = state.qdiscNote

        binding.switchSubMsKernel.isChecked = state.subMsKernelEnabled
        binding.tvPhantomKernelNote.text = state.subMsKernelNote

        binding.switchIrqPin.isChecked = state.irqPinned
        binding.tvPhantomIrqNote.text = state.irqNote
        suppressCallbacks = false

        // MTU Chips Styling
        binding.tvPhantomMtuNote.text = state.mtuNote
        styleMtuChip(binding.chipMtu1500, state.activeMtu == 1500)
        styleMtuChip(binding.chipMtu1492, state.activeMtu == 1492)
        styleMtuChip(binding.chipMtu1420, state.activeMtu == 1420)
        styleMtuChip(binding.chipMtu1380, state.activeMtu == 1380)

        // Terminal Console
        binding.scrollPhantomLogs.visibility = if (state.isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvPhantomConsoleTitle.text = if (state.isConsoleExpanded) {
            "Live Telemetry Console (${state.consoleLogs.size}) ▾"
        } else {
            "Live Telemetry Console (${state.consoleLogs.size}) ▸"
        }
        if (state.consoleLogs.size != lastLogCount) {
            renderConsole(state.consoleLogs)
            lastLogCount = state.consoleLogs.size
        }

        // Restore Button
        binding.btnPhantomRestore.isEnabled = !state.isRestoring && !state.isEngagingAll
        binding.btnPhantomRestore.text = if (state.isRestoring) {
            "RESTORING DEFAULTS…"
        } else {
            getString(R.string.phantom_restore_btn)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun styleMtuChip(chip: Chip, active: Boolean) {
        chip.isChecked = active
        chip.checkedIcon = null
        chip.setTextColor(if (active) Color.parseColor("#05070C") else Color.parseColor("#CBD5E1"))
        chip.chipBackgroundColor = ColorStateList.valueOf(
            if (active) Color.parseColor("#00F0FF") else Color.parseColor("#111A29")
        )
        chip.chipStrokeColor = ColorStateList.valueOf(
            if (active) Color.parseColor("#00F0FF") else Color.parseColor("#233752")
        )
        chip.chipStrokeWidth = resources.displayMetrics.density
    }

    private fun renderConsole(logs: List<PhantomLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvPhantomLogs.text = getString(R.string.phantom_console_idle)
            return
        }
        val sb = SpannableStringBuilder()
        val cyan = Color.parseColor("#00F0FF")
        val green = Color.parseColor("#39FF14")
        val red = Color.parseColor("#FF2E54")
        val slate = Color.parseColor("#94A3B8")
        val dim = Color.parseColor("#475569")

        logs.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append("\n\n")
            val tStart = sb.length
            sb.append("[${entry.timeLabel}][${entry.modeTag}] ")
            sb.setSpan(ForegroundColorSpan(dim), tStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val cStart = sb.length
            sb.append("$ ${entry.command}")
            sb.setSpan(ForegroundColorSpan(cyan), cStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val rStart = sb.length
            sb.append(" (rc=${entry.exitCode})\n")
            sb.setSpan(
                ForegroundColorSpan(if (entry.isError) red else green),
                rStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            val oStart = sb.length
            sb.append(entry.output)
            sb.setSpan(
                ForegroundColorSpan(if (entry.isError) red else slate),
                oStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.tvPhantomLogs.text = sb
        binding.scrollPhantomLogs.post {
            binding.scrollPhantomLogs.fullScroll(View.FOCUS_DOWN)
        }
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        } catch (_: Throwable) {
            // ignore
        }
        super.onDestroy()
    }
}
