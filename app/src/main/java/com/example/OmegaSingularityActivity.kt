package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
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
import com.example.databinding.ActivityOmegaSingularityBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * OMEGA-SINGULARITY HFT KERNEL ENGINE (ULTIMATE VIP).
 * Combines HFT busy_poll socket polling, Dual-Radio parallel multi-WAN routing,
 * Google BBR + tcp_notsent_lowat + CAKE/fq_codel, Meta 8-core RPS/RFS steering,
 * Hardware DSCP EF / WMM AC_VO locking, Silicon SCHED_FIFO 99, and SurfaceFlinger
 * zero-frame-latency UI overdrive.
 */
class OmegaSingularityActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOmegaSingularityBinding
    private val viewModel: OmegaSingularityViewModel by viewModels()

    private var suppressCallbacks = false
    private var lastLogCount = -1

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                OmegaSingularityBridge.bindShizuku { viewModel.refreshSystemState() }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityOmegaSingularityBinding.inflate(layoutInflater)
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
        val initialBottom = binding.scrollOmega.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootOmega) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarOmega.updatePadding(top = sysBars.top)
            binding.scrollOmega.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarOmega.setNavigationOnClickListener { finish() }
        binding.btnOmegaRefresh.setOnClickListener { viewModel.refreshSystemState() }
        binding.btnOmegaGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }
        binding.btnOmegaEngageAll.setOnClickListener { viewModel.engageOmegaSingularity() }
        binding.btnRunOmegaProof.setOnClickListener { viewModel.runSingularityVerification() }

        // Pillar 1
        binding.switchOmegaBusyPoll.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setHftBusyPollEnabled(checked)
        }
        binding.switchOmegaGoogleStack.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setGoogleStackEnabled(checked)
        }
        binding.switchOmegaCake.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setCakeQdiscEnabled(checked)
        }

        // Pillar 2
        binding.switchOmegaDualWan.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDualWanBondingEnabled(checked)
        }
        binding.switchOmegaRps.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setMetaRpsRfsEnabled(checked)
        }
        binding.switchOmegaIrq.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setIrqPrimePinning(checked)
        }

        // Pillar 3
        binding.switchOmegaDscp.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDscpAcVoEnabled(checked)
        }
        binding.switchOmegaDns.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDnsNatEnabled(checked)
        }

        // Pillar 4
        binding.switchOmegaRadio.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setRadioOverclockEnabled(checked)
        }
        binding.switchOmegaTxAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            binding.sliderOmegaTx.isEnabled = !checked
            binding.btnOmegaApplyTx.isEnabled = !checked
            if (checked) viewModel.applyTxPower(auto = true)
        }
        binding.sliderOmegaTx.addOnChangeListener { _, value, fromUser ->
            val dbm = value.toInt()
            binding.tvOmegaTxReadout.text = "$dbm dBm (${dbm * 100} mBm)"
            if (fromUser) viewModel.onTxSliderChanged(dbm)
        }
        binding.btnOmegaApplyTx.setOnClickListener {
            viewModel.applyTxPower(auto = false, dbm = binding.sliderOmegaTx.value.toInt())
        }
        binding.switchOmegaSilicon.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setSiliconPerfEnabled(checked)
        }
        binding.switchOmegaZeroUi.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setZeroUiLatencyEnabled(checked)
        }
        binding.etOmegaRtTarget.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.onRealtimeTargetChanged(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        binding.btnOmegaBoostRt.setOnClickListener { viewModel.boostRealtimePriority() }
        binding.btnOmegaResetRt.setOnClickListener { viewModel.resetRealtimePriority() }

        // Console
        binding.layoutOmegaConsoleHeader.setOnClickListener { viewModel.toggleConsoleExpanded() }
        binding.btnOmegaCopyLogs.setOnClickListener {
            val logs = viewModel.formatLogsForCopy()
            if (logs.isBlank()) {
                Toast.makeText(this, "No Singularity logs to copy yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OMEGA-SINGULARITY Logs", logs))
            Toast.makeText(this, "Singularity console copied.", Toast.LENGTH_SHORT).show()
        }
        binding.btnOmegaClearLogs.setOnClickListener { viewModel.clearConsole() }

        // Safe Factory Restore
        binding.btnOmegaRestore.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.omega_restore_btn)
                .setMessage(R.string.omega_restore_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.safeRestoreFactoryKernelAndRadio()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.startRadar()
                try {
                    viewModel.uiState.collect { render(it) }
                } finally {
                    viewModel.stopRadar()
                }
            }
        }
    }

    private fun render(state: OmegaUiState) {
        val modeColor = when (state.executionMode) {
            ExecutionMode.ROOT -> Color.parseColor("#00FF9C")
            ExecutionMode.SHIZUKU -> Color.parseColor("#00F0FF")
            ExecutionMode.READ_ONLY -> Color.parseColor("#FF2A5F")
        }
        binding.tvOmegaModeBadge.text = when (state.executionMode) {
            ExecutionMode.ROOT -> "● ROOT (SU)"
            ExecutionMode.SHIZUKU -> "● SHIZUKU ADB"
            ExecutionMode.READ_ONLY -> "● READ-ONLY"
        }
        binding.tvOmegaModeBadge.setTextColor(modeColor)
        binding.tvOmegaIfacesBadge.text = "${state.wifiInterface} + ${state.cellInterface}"
        binding.btnOmegaGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        // Hero Strip & Engage Button
        binding.tvOmegaActiveStrip.text = state.activeAcceleratorsBadge
        binding.btnOmegaEngageAll.isEnabled = !state.isEngagingAll && !state.isRestoring
        binding.btnOmegaEngageAll.text = if (state.isEngagingAll) {
            "ENGAGING HFT SINGULARITY…"
        } else {
            getString(R.string.omega_engage_all)
        }

        // Radar HUD
        val r = state.radar
        binding.tvOmegaLinkBanner.text = "${r.wifiFreqMhz} • ${r.linkSpeedMbps}"
        binding.tvOmegaPing.text = r.pingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "LOSS"
        binding.tvOmegaJitter.text = r.jitterMs?.let { String.format(Locale.ROOT, "±%.1fms", it) } ?: "—"
        binding.tvOmegaBurst.text = String.format(Locale.ROOT, "%.2f / %.2f MB/s", r.combinedDlMBs, r.combinedUlMBs)
        binding.tvOmegaCpuClock.text = r.cpuClockLabel
        binding.tvOmegaRam.text = r.availableRamLabel
        binding.omegaWaveform.setSamples(r.waveformSamples, r.avgPingMs)

        // Verification Benchmark
        binding.btnRunOmegaProof.isEnabled = !state.isBenchmarking
        binding.btnRunOmegaProof.text = if (state.isBenchmarking) "Testing…" else getString(R.string.omega_proof_btn)
        binding.tvOmegaProofStatus.text = state.proofStatusText
        binding.tvOmegaBefore.text = formatBenchmark("BEFORE", state.beforeProof)
        binding.tvOmegaAfter.text = formatBenchmark("AFTER", state.afterProof)

        // Sync Pillar Switches
        suppressCallbacks = true
        binding.switchOmegaBusyPoll.isChecked = state.busyPollEnabled
        binding.tvOmegaBusyPollNote.text = state.busyPollNote
        binding.switchOmegaGoogleStack.isChecked = state.googleStackEnabled
        binding.tvOmegaGoogleNote.text = state.googleStackNote
        binding.switchOmegaCake.isChecked = state.qdiscEnabled
        binding.tvOmegaQdiscNote.text = state.qdiscNote

        binding.switchOmegaDualWan.isChecked = state.dualWanEnabled
        binding.tvOmegaDualWanNote.text = state.dualWanNote
        binding.switchOmegaRps.isChecked = state.metaRpsEnabled
        binding.tvOmegaRpsNote.text = state.metaRpsNote
        binding.switchOmegaIrq.isChecked = state.irqPinned
        binding.tvOmegaIrqNote.text = state.irqNote

        binding.switchOmegaDscp.isChecked = state.dscpAcVoEnabled
        binding.tvOmegaDscpNote.text = state.dscpAcVoNote
        binding.switchOmegaDns.isChecked = state.dnsNatEnabled
        binding.tvOmegaDnsNote.text = state.dnsNatNote

        binding.switchOmegaRadio.isChecked = state.radioOcEnabled
        binding.tvOmegaRadioNote.text = state.radioOcNote
        binding.switchOmegaTxAuto.isChecked = state.txPowerAuto
        binding.sliderOmegaTx.isEnabled = !state.txPowerAuto
        binding.btnOmegaApplyTx.isEnabled = !state.txPowerAuto
        if (binding.sliderOmegaTx.value.toInt() != state.txPowerDbm) {
            binding.sliderOmegaTx.value = state.txPowerDbm.toFloat()
        }
        binding.tvOmegaTxReadout.text = "${state.txPowerDbm} dBm (${state.txPowerDbm * 100} mBm)"
        binding.tvOmegaTxNote.text = state.txPowerNote
        binding.switchOmegaSilicon.isChecked = state.siliconPerfEnabled
        binding.tvOmegaSiliconNote.text = state.siliconPerfNote
        binding.switchOmegaZeroUi.isChecked = state.zeroUiLatencyEnabled
        binding.tvOmegaZeroUiNote.text = state.zeroUiLatencyNote
        binding.tvOmegaRtNote.text = state.realtimeNote
        binding.btnOmegaResetRt.isEnabled = state.realtimeBoostedPid != null
        suppressCallbacks = false

        // Console
        binding.scrollOmegaLogs.visibility = if (state.isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvOmegaConsoleTitle.text = if (state.isConsoleExpanded) {
            "Singularity Console (${state.consoleLogs.size}) ▾"
        } else {
            "Singularity Console (${state.consoleLogs.size}) ▸"
        }
        if (state.consoleLogs.size != lastLogCount) {
            renderConsole(state.consoleLogs)
            lastLogCount = state.consoleLogs.size
        }

        binding.btnOmegaRestore.isEnabled = !state.isRestoring && !state.isEngagingAll
        binding.btnOmegaRestore.text = if (state.isRestoring) {
            "RESTORING FACTORY…"
        } else {
            getString(R.string.omega_restore_btn)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun formatBenchmark(title: String, snap: OmegaBenchmarkSnapshot?): String {
        val dns = snap?.dnsMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val ttfb = snap?.ttfbMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val peak = snap?.peakCombinedMBs?.let { String.format(Locale.ROOT, "%.2f MB/s", it) } ?: "—"
        return "$title\nDNS: $dns\nTTFB: $ttfb\nPeak: $peak"
    }

    private fun renderConsole(logs: List<OmegaLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvOmegaLogs.text = getString(R.string.omega_console_idle)
            return
        }
        val sb = SpannableStringBuilder()
        val cyan = Color.parseColor("#00F0FF")
        val green = Color.parseColor("#00FF9C")
        val red = Color.parseColor("#FF2A5F")
        val slate = Color.parseColor("#94A3B8")
        val dim = Color.parseColor("#475569")

        logs.forEachIndexed { idx, e ->
            if (idx > 0) sb.append("\n\n")
            val t0 = sb.length
            sb.append("[${e.timeLabel}][${e.modeTag}] ")
            sb.setSpan(ForegroundColorSpan(dim), t0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val c0 = sb.length
            sb.append("$ ${e.command}")
            sb.setSpan(ForegroundColorSpan(cyan), c0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val r0 = sb.length
            sb.append(" (rc=${e.exitCode})\n")
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else green), r0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val o0 = sb.length
            sb.append(e.output)
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else slate), o0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.tvOmegaLogs.text = sb
        binding.scrollOmegaLogs.post {
            binding.scrollOmegaLogs.fullScroll(View.FOCUS_DOWN)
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
