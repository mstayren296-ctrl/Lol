package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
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
import com.example.databinding.ActivityQuantumTitanBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * QUANTUM OVERDRIVE ENGINE (0000ms TITAN VIP) — Flagship eSports/Developer HUD.
 * Synchronizes all 4 optimization pillars (Global DSCP EF/NAT DNS, 128MB BBR + fq_codel,
 * Wi-Fi Radio Overclock + Dual-Network Bonding, CPU/GPU/Zero-Swap RAM/IRQ Silicon Overdrive)
 * with live telemetry radar and the real DNS/TLS/Burst Titan Proof benchmark.
 */
class QuantumTitanActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQuantumTitanBinding
    private val viewModel: QuantumTitanViewModel by viewModels()

    private var suppressCallbacks = false
    private var lastLogCount = -1

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                QuantumTitanBridge.bindShizuku { viewModel.refreshSystemState() }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityQuantumTitanBinding.inflate(layoutInflater)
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
        val initialBottom = binding.scrollTitan.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootTitan) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarTitan.updatePadding(top = sysBars.top)
            binding.scrollTitan.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarTitan.setNavigationOnClickListener { finish() }
        binding.btnTitanRefresh.setOnClickListener { viewModel.refreshSystemState() }
        binding.btnTitanGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }
        binding.btnTitanIgniteAll.setOnClickListener { viewModel.igniteTitanOverdrive() }
        binding.btnRunTitanProof.setOnClickListener { viewModel.runTitanProofBenchmark() }

        // Pillar 1
        binding.switchTitanDscp.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setGlobalDscpFastLane(checked)
        }
        binding.switchTitanDnsNat.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDnsNatHijack(checked)
        }

        // Pillar 2
        binding.switchTitanBbr.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setBbr128MbProfile(checked)
        }
        binding.switchTitanFqCodel.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setFqCodelScheduler(checked)
        }

        // Pillar 3
        binding.switchTitanRadioOc.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setRadioOverclock(checked)
        }
        binding.switchTitanTxAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            binding.sliderTitanTx.isEnabled = !checked
            binding.btnTitanApplyTx.isEnabled = !checked
            if (checked) viewModel.applyTxPower(auto = true)
        }
        binding.sliderTitanTx.addOnChangeListener { _, value, fromUser ->
            val dbm = value.toInt()
            binding.tvTitanTxReadout.text = "$dbm dBm (${dbm * 100} mBm)"
            if (fromUser) viewModel.onTxSliderChanged(dbm)
        }
        binding.btnTitanApplyTx.setOnClickListener {
            viewModel.applyTxPower(auto = false, dbm = binding.sliderTitanTx.value.toInt())
        }
        binding.switchTitanDualNet.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDualNetworkFailover(checked)
        }

        // Pillar 4
        binding.switchTitanGov.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setCpuGpuPerformanceLock(checked)
        }
        binding.switchTitanRamIo.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setZeroSwapIoBoost(checked)
        }
        binding.switchTitanIrq.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setIrqPrimePinning(checked)
        }

        // Console
        binding.layoutTitanConsoleHeader.setOnClickListener { viewModel.toggleConsoleExpanded() }
        binding.btnTitanCopyLogs.setOnClickListener {
            val logs = viewModel.formatLogsForCopy()
            if (logs.isBlank()) {
                Toast.makeText(this, "No logs to copy yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Titan Kernel Logs", logs))
            Toast.makeText(this, "Hardware console copied.", Toast.LENGTH_SHORT).show()
        }
        binding.btnTitanClearLogs.setOnClickListener { viewModel.clearConsole() }

        // Safe Factory Restore
        binding.btnTitanRestore.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.titan_restore_btn)
                .setMessage(R.string.titan_restore_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.safeRestoreSystemDefaults()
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

    private fun render(state: TitanUiState) {
        // Header badges
        val modeColor = when (state.executionMode) {
            ExecutionMode.ROOT -> Color.parseColor("#00FFA3")
            ExecutionMode.SHIZUKU -> Color.parseColor("#FFD600")
            ExecutionMode.READ_ONLY -> Color.parseColor("#FF3D71")
        }
        binding.tvTitanModeBadge.text = when (state.executionMode) {
            ExecutionMode.ROOT -> "● ROOT (SU)"
            ExecutionMode.SHIZUKU -> "● SHIZUKU ADB"
            ExecutionMode.READ_ONLY -> "● READ-ONLY"
        }
        binding.tvTitanModeBadge.setTextColor(modeColor)
        binding.tvTitanIfaceBadge.text = state.wifiInterface
        binding.btnTitanGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        // Live HUD & Waveform
        val r = state.radar
        binding.tvTitanLinkBanner.text = "${r.wifiFreqMhz} • ${r.linkSpeedMbps}"
        binding.tvTitanPing.text = r.pingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "LOSS"
        binding.tvTitanJitter.text = r.jitterMs?.let { String.format(Locale.ROOT, "±%.1fms", it) } ?: "—"
        binding.tvTitanBurst.text = String.format(Locale.ROOT, "%.2f / %.2f MB/s", r.dlBurstMBs, r.ulBurstMBs)
        binding.tvTitanCpuClock.text = r.cpuClockLabel
        binding.tvTitanRam.text = r.availableRamLabel
        binding.titanWaveform.setSamples(r.waveformSamples, r.avgPingMs)

        // Hero Ignite Button
        binding.btnTitanIgniteAll.isEnabled = !state.isIgnitingAll && !state.isRestoring
        binding.btnTitanIgniteAll.text = if (state.isIgnitingAll) {
            "IGNITING 4 PILLARS…"
        } else {
            getString(R.string.titan_ignite_all)
        }

        // Benchmark Card
        binding.btnRunTitanProof.isEnabled = !state.isBenchmarking
        binding.btnRunTitanProof.text = if (state.isBenchmarking) "Testing…" else getString(R.string.titan_proof_btn)
        binding.tvTitanProofStatus.text = state.proofStatusText
        binding.tvProofBefore.text = formatBenchmarkBlock("BEFORE", state.beforeProof)
        binding.tvProofAfter.text = formatBenchmarkBlock("AFTER", state.afterProof)

        // Sync Pillar Switches safely
        suppressCallbacks = true
        binding.switchTitanDscp.isChecked = state.globalDscpEnabled
        binding.tvTitanDscpNote.text = state.globalDscpNote
        binding.switchTitanDnsNat.isChecked = state.dnsHijackEnabled
        binding.tvTitanDnsNote.text = state.dnsHijackNote

        binding.switchTitanBbr.isChecked = state.bbr128MbEnabled
        binding.tvTitanBbrNote.text = state.bbr128MbNote
        binding.switchTitanFqCodel.isChecked = state.fqCodelEnabled
        binding.tvTitanFqNote.text = state.fqCodelNote

        binding.switchTitanRadioOc.isChecked = state.radioOverclockEnabled
        binding.tvTitanRadioNote.text = state.radioOverclockNote
        binding.switchTitanTxAuto.isChecked = state.txPowerAuto
        binding.sliderTitanTx.isEnabled = !state.txPowerAuto
        binding.btnTitanApplyTx.isEnabled = !state.txPowerAuto
        if (binding.sliderTitanTx.value.toInt() != state.txPowerDbm) {
            binding.sliderTitanTx.value = state.txPowerDbm.toFloat()
        }
        binding.tvTitanTxReadout.text = "${state.txPowerDbm} dBm (${state.txPowerDbm * 100} mBm)"
        binding.tvTitanTxNote.text = state.txPowerNote
        binding.switchTitanDualNet.isChecked = state.dualNetworkEnabled
        binding.tvTitanDualNetNote.text = state.dualNetworkNote

        binding.switchTitanGov.isChecked = state.cpuGpuPerfLocked
        binding.tvTitanGovNote.text = state.cpuGpuNote
        binding.switchTitanRamIo.isChecked = state.zeroSwapIoEnabled
        binding.tvTitanRamIoNote.text = state.zeroSwapIoNote
        binding.switchTitanIrq.isChecked = state.irqPinned
        binding.tvTitanIrqNote.text = state.irqNote
        suppressCallbacks = false

        // Console
        binding.scrollTitanLogs.visibility = if (state.isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvTitanConsoleTitle.text = if (state.isConsoleExpanded) {
            "Hardware Console (${state.consoleLogs.size}) ▾"
        } else {
            "Hardware Console (${state.consoleLogs.size}) ▸"
        }
        if (state.consoleLogs.size != lastLogCount) {
            renderConsole(state.consoleLogs)
            lastLogCount = state.consoleLogs.size
        }

        binding.btnTitanRestore.isEnabled = !state.isRestoring && !state.isIgnitingAll
        binding.btnTitanRestore.text = if (state.isRestoring) {
            "RESTORING SYSTEM…"
        } else {
            getString(R.string.titan_restore_btn)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun formatBenchmarkBlock(title: String, snap: TitanBenchmarkSnapshot?): String {
        val dns = snap?.dnsLookupMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val tls = snap?.httpsHandshakeMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val peak = snap?.peakThroughputMBs?.let { String.format(Locale.ROOT, "%.2f MB/s", it) } ?: "—"
        return "$title\nDNS: $dns\nTLS: $tls\nPeak: $peak"
    }

    private fun renderConsole(logs: List<TitanLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvTitanLogs.text = getString(R.string.titan_console_idle)
            return
        }
        val sb = SpannableStringBuilder()
        val cyan = Color.parseColor("#00E5FF")
        val green = Color.parseColor("#00FFA3")
        val red = Color.parseColor("#FF3D71")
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
        binding.tvTitanLogs.text = sb
        binding.scrollTitanLogs.post {
            binding.scrollTitanLogs.fullScroll(View.FOCUS_DOWN)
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
