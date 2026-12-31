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
import com.example.databinding.ActivityNexusZeroBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * NEXUS-ZERO ENTERPRISE KERNEL ENGINE (GOOGLE & META EDITION).
 *
 * Unifies:
 *  - Pillar 1: Google Production Chrome/YouTube Stack (BBR + tcp_notsent_lowat + ECN + CAKE/fq_codel)
 *  - Pillar 2: Meta Multi-Core RPS / RFS Packet Steering + Prime-Core IRQ Affinity
 *  - Pillar 3: Global App & YouTube QUIC Hardware Fast-Lane (DSCP EF / WMM AC_VO + Direct-DNS NAT)
 *  - Pillar 4: Wi-Fi Radio Overclock + Silicon CPU/GPU/RAM/I/O + Linux Real-Time SCHED_FIFO 99
 */
class NexusZeroActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNexusZeroBinding
    private val viewModel: NexusViewModel by viewModels()

    private var suppressCallbacks = false
    private var lastLogCount = -1

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                NexusKernelBridge.bindShizuku { viewModel.refreshSystemState() }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityNexusZeroBinding.inflate(layoutInflater)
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
        val initialBottom = binding.scrollNexus.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootNexus) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarNexus.updatePadding(top = sysBars.top)
            binding.scrollNexus.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarNexus.setNavigationOnClickListener { finish() }
        binding.btnNexusRefresh.setOnClickListener { viewModel.refreshSystemState() }
        binding.btnNexusGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }
        binding.btnNexusEngageAll.setOnClickListener { viewModel.engageNexusEnterprise() }
        binding.btnRunNexusProof.setOnClickListener { viewModel.runEnterpriseBenchmark() }

        // Pillar 1: Google Stack
        binding.switchNexusGoogleStack.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setGoogleStackEnabled(checked)
        }
        binding.switchNexusCake.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setCakeQdiscEnabled(checked)
        }

        // Pillar 2: Meta RPS / RFS + IRQ
        binding.switchNexusRps.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setMetaRpsRfsEnabled(checked)
        }
        binding.switchNexusIrq.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setIrqPrimePinning(checked)
        }

        // Pillar 3: DSCP EF / AC_VO + Direct-DNS NAT
        binding.switchNexusDscp.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDscpAcVoEnabled(checked)
        }
        binding.switchNexusDns.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDirectDnsNatEnabled(checked)
        }

        // Pillar 4: Radio OC, TX Power, Silicon Perf, SCHED_FIFO
        binding.switchNexusRadio.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setRadioOverclockEnabled(checked)
        }
        binding.switchNexusTxAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            binding.sliderNexusTx.isEnabled = !checked
            binding.btnNexusApplyTx.isEnabled = !checked
            if (checked) viewModel.applyTxPower(auto = true)
        }
        binding.sliderNexusTx.addOnChangeListener { _, value, fromUser ->
            val dbm = value.toInt()
            binding.tvNexusTxReadout.text = "$dbm dBm (${dbm * 100} mBm)"
            if (fromUser) viewModel.onTxSliderChanged(dbm)
        }
        binding.btnNexusApplyTx.setOnClickListener {
            viewModel.applyTxPower(auto = false, dbm = binding.sliderNexusTx.value.toInt())
        }
        binding.switchNexusSilicon.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setSiliconPerfEnabled(checked)
        }
        binding.etNexusRtTarget.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.onRealtimeTargetChanged(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        binding.btnNexusBoostRt.setOnClickListener { viewModel.boostRealtimePriority() }
        binding.btnNexusResetRt.setOnClickListener { viewModel.resetRealtimePriority() }

        // Enterprise Console
        binding.layoutNexusConsoleHeader.setOnClickListener { viewModel.toggleConsoleExpanded() }
        binding.btnNexusCopyLogs.setOnClickListener {
            val logs = viewModel.formatLogsForCopy()
            if (logs.isBlank()) {
                Toast.makeText(this, "No enterprise logs to copy yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("NEXUS-ZERO Kernel Logs", logs))
            Toast.makeText(this, "Enterprise console copied.", Toast.LENGTH_SHORT).show()
        }
        binding.btnNexusClearLogs.setOnClickListener { viewModel.clearConsole() }

        // Safe Restore Enterprise Defaults
        binding.btnNexusRestore.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.nexus_restore_btn)
                .setMessage(R.string.nexus_restore_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.safeRestoreEnterpriseDefaults()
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

    private fun render(state: NexusUiState) {
        val modeColor = when (state.executionMode) {
            ExecutionMode.ROOT -> Color.parseColor("#00E676")
            ExecutionMode.SHIZUKU -> Color.parseColor("#4285F4")
            ExecutionMode.READ_ONLY -> Color.parseColor("#FF4569")
        }
        binding.tvNexusModeBadge.text = when (state.executionMode) {
            ExecutionMode.ROOT -> "● ROOT (SU)"
            ExecutionMode.SHIZUKU -> "● SHIZUKU ADB"
            ExecutionMode.READ_ONLY -> "● READ-ONLY"
        }
        binding.tvNexusModeBadge.setTextColor(modeColor)
        binding.tvNexusIfaceBadge.text = state.wifiInterface
        binding.btnNexusGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        // Live Packet Queue Badge & Hero Button
        binding.tvNexusQueueBadge.text = state.queueStatusBadge
        binding.btnNexusEngageAll.isEnabled = !state.isEngagingAll && !state.isRestoring
        binding.btnNexusEngageAll.text = if (state.isEngagingAll) {
            "ENGAGING 4 ENTERPRISE PILLARS…"
        } else {
            getString(R.string.nexus_engage_all)
        }

        // Telemetry HUD
        val r = state.radar
        binding.tvNexusLinkBanner.text = "${r.wifiFreqMhz} • ${r.linkSpeedMbps}"
        binding.tvNexusPing.text = r.pingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "LOSS"
        binding.tvNexusJitter.text = r.jitterMs?.let { String.format(Locale.ROOT, "±%.1fms", it) } ?: "—"
        binding.tvNexusBurst.text = String.format(Locale.ROOT, "%.2f / %.2f MB/s", r.dlBurstMBs, r.ulBurstMBs)
        binding.tvNexusCpuClock.text = r.cpuClockLabel
        binding.tvNexusRpsQdisc.text = "${r.rpsMaskLabel} / ${r.activeQdiscLabel}"
        binding.tvNexusRam.text = r.availableRamLabel
        binding.nexusWaveform.setSamples(r.waveformSamples, r.avgPingMs)

        // Enterprise Benchmark Proof
        binding.btnRunNexusProof.isEnabled = !state.isBenchmarking
        binding.btnRunNexusProof.text = if (state.isBenchmarking) "Testing…" else getString(R.string.nexus_proof_btn)
        binding.tvNexusProofStatus.text = state.proofStatusText
        binding.tvNexusBefore.text = formatBenchmarkBlock("BEFORE", state.beforeProof)
        binding.tvNexusAfter.text = formatBenchmarkBlock("AFTER", state.afterProof)

        // Sync Pillar Switches
        suppressCallbacks = true
        binding.switchNexusGoogleStack.isChecked = state.googleStackEnabled
        binding.tvNexusGoogleNote.text = state.googleStackNote
        binding.switchNexusCake.isChecked = state.qdiscBoostEnabled
        binding.tvNexusQdiscNote.text = state.qdiscNote

        binding.switchNexusRps.isChecked = state.metaRpsEnabled
        binding.tvNexusRpsNote.text = state.metaRpsNote
        binding.switchNexusIrq.isChecked = state.irqPinned
        binding.tvNexusIrqNote.text = state.irqNote

        binding.switchNexusDscp.isChecked = state.dscpAcVoEnabled
        binding.tvNexusDscpNote.text = state.dscpAcVoNote
        binding.switchNexusDns.isChecked = state.directDnsNatEnabled
        binding.tvNexusDnsNote.text = state.directDnsNatNote

        binding.switchNexusRadio.isChecked = state.radioOverclockEnabled
        binding.tvNexusRadioNote.text = state.radioOverclockNote
        binding.switchNexusTxAuto.isChecked = state.txPowerAuto
        binding.sliderNexusTx.isEnabled = !state.txPowerAuto
        binding.btnNexusApplyTx.isEnabled = !state.txPowerAuto
        if (binding.sliderNexusTx.value.toInt() != state.txPowerDbm) {
            binding.sliderNexusTx.value = state.txPowerDbm.toFloat()
        }
        binding.tvNexusTxReadout.text = "${state.txPowerDbm} dBm (${state.txPowerDbm * 100} mBm)"
        binding.tvNexusTxNote.text = state.txPowerNote

        binding.switchNexusSilicon.isChecked = state.siliconPerfEnabled
        binding.tvNexusSiliconNote.text = state.siliconPerfNote
        binding.tvNexusRtNote.text = state.realtimeNote
        binding.btnNexusResetRt.isEnabled = state.realtimeBoostedPid != null
        suppressCallbacks = false

        // Console
        binding.scrollNexusLogs.visibility = if (state.isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvNexusConsoleTitle.text = if (state.isConsoleExpanded) {
            "Enterprise Console (${state.consoleLogs.size}) ▾"
        } else {
            "Enterprise Console (${state.consoleLogs.size}) ▸"
        }
        if (state.consoleLogs.size != lastLogCount) {
            renderConsole(state.consoleLogs)
            lastLogCount = state.consoleLogs.size
        }

        binding.btnNexusRestore.isEnabled = !state.isRestoring && !state.isEngagingAll
        binding.btnNexusRestore.text = if (state.isRestoring) {
            "RESTORING DEFAULTS…"
        } else {
            getString(R.string.nexus_restore_btn)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun formatBenchmarkBlock(title: String, snap: NexusBenchmarkSnapshot?): String {
        val dns = snap?.dnsLookupMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val tls = snap?.httpsHandshakeMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val peak = snap?.peakThroughputMBs?.let { String.format(Locale.ROOT, "%.2f MB/s", it) } ?: "—"
        return "$title\nDNS: $dns\nTLS: $tls\nPeak: $peak"
    }

    private fun renderConsole(logs: List<NexusLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvNexusLogs.text = getString(R.string.nexus_console_idle)
            return
        }
        val sb = SpannableStringBuilder()
        val blue = Color.parseColor("#60A5FA")
        val green = Color.parseColor("#00E676")
        val red = Color.parseColor("#FF4569")
        val slate = Color.parseColor("#94A3B8")
        val dim = Color.parseColor("#475569")

        logs.forEachIndexed { idx, e ->
            if (idx > 0) sb.append("\n\n")
            val t0 = sb.length
            sb.append("[${e.timeLabel}][${e.modeTag}] ")
            sb.setSpan(ForegroundColorSpan(dim), t0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val c0 = sb.length
            sb.append("$ ${e.command}")
            sb.setSpan(ForegroundColorSpan(blue), c0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val r0 = sb.length
            sb.append(" (rc=${e.exitCode})\n")
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else green), r0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val o0 = sb.length
            sb.append(e.output)
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else slate), o0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.tvNexusLogs.text = sb
        binding.scrollNexusLogs.post {
            binding.scrollNexusLogs.fullScroll(View.FOCUS_DOWN)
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
