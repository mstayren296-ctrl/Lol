package com.example

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityApexGodmodeBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * APEX-GODMODE: SILICON & EDGE RELAY ENGINE.
 * Supports 3 execution tiers:
 *  - TIER 1: ROOT SILICON + KERNEL (`su`)
 *  - TIER 2: SHIZUKU / ADB SHELL
 *  - TIER 3: NON-ROOT CLOUDFLARE EDGE DNS RELAY (`VpnService`)
 */
class ApexGodmodeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApexGodmodeBinding
    private val viewModel: ApexGodmodeViewModel by viewModels()

    private var suppressCallbacks = false
    private var lastLogCount = -1

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startEdgeRelayService()
        } else {
            Toast.makeText(this, "VPN permission denied.", Toast.LENGTH_SHORT).show()
            suppressCallbacks = true
            binding.switchApexEdgeVpn.isChecked = false
            suppressCallbacks = false
        }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ApexGodmodeBridge.bindShizuku { viewModel.refreshSystemState() }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityApexGodmodeBinding.inflate(layoutInflater)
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
        val initialBottom = binding.scrollApex.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootApex) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarApex.updatePadding(top = sysBars.top)
            binding.scrollApex.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarApex.setNavigationOnClickListener { finish() }
        binding.btnApexRefresh.setOnClickListener { viewModel.refreshSystemState() }
        binding.btnApexGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }
        binding.btnApexEngageAll.setOnClickListener { viewModel.engageApexGodmode() }
        binding.btnRunApexProof.setOnClickListener { viewModel.runApexProofBenchmark() }

        // Pillar 1
        binding.switchApexInitCwnd.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setInitCwnd32Enabled(checked)
        }
        binding.switchApexHft.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setHftGoogleStackEnabled(checked)
        }
        binding.switchApexCake.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setCakeQdiscEnabled(checked)
        }

        // Pillar 2
        binding.switchApexDualWan.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDualWanBondingEnabled(checked)
        }
        binding.switchApexRps.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setMetaRpsRfsEnabled(checked)
        }
        binding.switchApexIrq.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setIrqPrimePinning(checked)
        }

        // Pillar 3
        binding.switchApexIsolate.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setAppIsolationEnabled(checked)
        }
        binding.switchApexDscp.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDscpAcVoEnabled(checked)
        }
        binding.switchApexDns.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setDnsNatEnabled(checked)
        }

        // Pillar 4: Non-Root Edge Relay + Radio OC + Silicon/UI
        binding.switchApexEdgeVpn.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            if (checked) {
                val prepareIntent = VpnService.prepare(this)
                if (prepareIntent != null) {
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    startEdgeRelayService()
                }
            } else {
                stopEdgeRelayService()
            }
        }
        binding.switchApexRadio.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setRadioOverclockEnabled(checked)
        }
        binding.switchApexTxAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            binding.sliderApexTx.isEnabled = !checked
            binding.btnApexApplyTx.isEnabled = !checked
            if (checked) viewModel.applyTxPower(auto = true)
        }
        binding.sliderApexTx.addOnChangeListener { _, value, fromUser ->
            val dbm = value.toInt()
            binding.tvApexTxReadout.text = "$dbm dBm (${dbm * 100} mBm)"
            if (fromUser) viewModel.onTxSliderChanged(dbm)
        }
        binding.btnApexApplyTx.setOnClickListener {
            viewModel.applyTxPower(auto = false, dbm = binding.sliderApexTx.value.toInt())
        }
        binding.switchApexSilicon.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.setSiliconUiEnabled(checked)
        }

        // Console
        binding.layoutApexConsoleHeader.setOnClickListener { viewModel.toggleConsoleExpanded() }
        binding.btnApexCopyLogs.setOnClickListener {
            val logs = viewModel.formatLogsForCopy()
            if (logs.isBlank()) {
                Toast.makeText(this, "No Apex logs to copy yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("APEX-GODMODE Logs", logs))
            Toast.makeText(this, "Apex console copied.", Toast.LENGTH_SHORT).show()
        }
        binding.btnApexClearLogs.setOnClickListener { viewModel.clearConsole() }

        // Safe Factory Restore
        binding.btnApexRestore.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.apex_restore_btn)
                .setMessage(R.string.apex_restore_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.safeRestoreFactoryDefaults { stopEdgeRelayService() }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun startEdgeRelayService() {
        val intent = Intent(this, ApexEdgeRelayVpnService::class.java).apply {
            action = ApexEdgeRelayVpnService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopEdgeRelayService() {
        if (!ApexEdgeRelayVpnService.isRunning.value) return
        val intent = Intent(this, ApexEdgeRelayVpnService::class.java).apply {
            action = ApexEdgeRelayVpnService.ACTION_STOP
        }
        startService(intent)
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

    private fun render(state: ApexUiState) {
        val tierColor = when (state.activeTier) {
            ApexTier.TIER_1_ROOT -> Color.parseColor("#00E676")
            ApexTier.TIER_2_SHIZUKU -> Color.parseColor("#FFB800")
            ApexTier.TIER_3_EDGE_VPN -> Color.parseColor("#00F5D4")
        }
        binding.tvApexTierBadge.text = state.activeTier.badgeLabel
        binding.tvApexTierBadge.setTextColor(tierColor)
        binding.btnApexGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        binding.tvApexModulesBadge.text = state.activeModulesBadge
        binding.btnApexEngageAll.isEnabled = !state.isEngagingAll && !state.isRestoring
        binding.btnApexEngageAll.text = if (state.isEngagingAll) {
            "ENGAGING APEX-GODMODE…"
        } else {
            getString(R.string.apex_engage_all)
        }

        // Radar
        val r = state.radar
        binding.tvApexLinkBanner.text = "${r.wifiFreqMhz} • ${r.linkSpeedMbps}"
        binding.tvApexPing.text = r.pingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "LOSS"
        binding.tvApexJitter.text = r.jitterMs?.let { String.format(Locale.ROOT, "±%.1fms", it) } ?: "—"
        binding.tvApexLoss.text = String.format(Locale.ROOT, "%.1f%%", r.packetLossPct)
        binding.tvApexLoss.setTextColor(
            if (r.packetLossPct <= 0.1) Color.parseColor("#00E676") else Color.parseColor("#FF3366")
        )
        binding.tvApexDualSpeed.text = String.format(Locale.ROOT, "%.2f / %.2f MB/s", r.combinedDlMBs, r.combinedUlMBs)
        binding.apexWaveform.setSamples(r.waveformSamples, r.avgPingMs)

        // Proof Benchmark
        binding.btnRunApexProof.isEnabled = !state.isBenchmarking
        binding.btnRunApexProof.text = if (state.isBenchmarking) "Testing…" else getString(R.string.apex_proof_btn)
        binding.tvApexProofStatus.text = state.proofStatusText
        binding.tvApexBefore.text = formatProof("BEFORE", state.beforeProof)
        binding.tvApexAfter.text = formatProof("AFTER", state.afterProof)

        // Sync switches
        suppressCallbacks = true
        binding.switchApexInitCwnd.isChecked = state.initCwndEnabled
        binding.tvApexInitCwndNote.text = state.initCwndNote
        binding.switchApexHft.isChecked = state.hftGoogleStackEnabled
        binding.tvApexHftNote.text = state.hftGoogleStackNote
        binding.switchApexCake.isChecked = state.qdiscEnabled
        binding.tvApexQdiscNote.text = state.qdiscNote

        binding.switchApexDualWan.isChecked = state.dualWanEnabled
        binding.tvApexDualWanNote.text = state.dualWanNote
        binding.switchApexRps.isChecked = state.metaRpsEnabled
        binding.tvApexRpsNote.text = state.metaRpsNote
        binding.switchApexIrq.isChecked = state.irqPinned
        binding.tvApexIrqNote.text = state.irqNote

        binding.switchApexIsolate.isChecked = state.appIsolationEnabled
        binding.tvApexIsolateNote.text = state.appIsolationNote
        binding.switchApexDscp.isChecked = state.dscpAcVoEnabled
        binding.tvApexDscpNote.text = state.dscpAcVoNote
        binding.switchApexDns.isChecked = state.dnsNatEnabled
        binding.tvApexDnsNote.text = state.dnsNatNote

        binding.switchApexEdgeVpn.isChecked = state.edgeRelayActive
        binding.tvApexEdgeNote.text = state.edgeRelayNote
        binding.switchApexRadio.isChecked = state.radioOcEnabled
        binding.tvApexRadioNote.text = state.radioOcNote
        binding.switchApexTxAuto.isChecked = state.txPowerAuto
        binding.sliderApexTx.isEnabled = !state.txPowerAuto
        binding.btnApexApplyTx.isEnabled = !state.txPowerAuto
        if (binding.sliderApexTx.value.toInt() != state.txPowerDbm) {
            binding.sliderApexTx.value = state.txPowerDbm.toFloat()
        }
        binding.tvApexTxReadout.text = "${state.txPowerDbm} dBm (${state.txPowerDbm * 100} mBm)"
        binding.tvApexTxNote.text = state.txPowerNote
        binding.switchApexSilicon.isChecked = state.siliconUiEnabled
        binding.tvApexSiliconNote.text = state.siliconUiNote
        suppressCallbacks = false

        // Console
        binding.scrollApexLogs.visibility = if (state.isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvApexConsoleTitle.text = if (state.isConsoleExpanded) {
            "Apex Console (${state.consoleLogs.size}) ▾"
        } else {
            "Apex Console (${state.consoleLogs.size}) ▸"
        }
        if (state.consoleLogs.size != lastLogCount) {
            renderConsole(state.consoleLogs)
            lastLogCount = state.consoleLogs.size
        }

        binding.btnApexRestore.isEnabled = !state.isRestoring && !state.isEngagingAll
        binding.btnApexRestore.text = if (state.isRestoring) {
            "RESTORING FACTORY…"
        } else {
            getString(R.string.apex_restore_btn)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun formatProof(title: String, snap: ApexBenchmarkSnapshot?): String {
        val dns = snap?.dnsMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val ttfb = snap?.ttfbMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val loss = snap?.packetLossPct?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "—"
        val burst = snap?.burstMBs?.let { String.format(Locale.ROOT, "%.2f MB/s", it) } ?: "—"
        return "$title\nDNS: $dns\nTTFB: $ttfb\nLoss: $loss\nBurst: $burst"
    }

    private fun renderConsole(logs: List<ApexLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvApexLogs.text = getString(R.string.apex_console_idle)
            return
        }
        val sb = SpannableStringBuilder()
        val gold = Color.parseColor("#FFB800")
        val green = Color.parseColor("#00E676")
        val red = Color.parseColor("#FF3366")
        val slate = Color.parseColor("#94A3B8")
        val dim = Color.parseColor("#475569")

        logs.forEachIndexed { idx, e ->
            if (idx > 0) sb.append("\n\n")
            val t0 = sb.length
            sb.append("[${e.timeLabel}][${e.tierTag}] ")
            sb.setSpan(ForegroundColorSpan(dim), t0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val c0 = sb.length
            sb.append("$ ${e.command}")
            sb.setSpan(ForegroundColorSpan(gold), c0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val r0 = sb.length
            sb.append(" (rc=${e.exitCode})\n")
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else green), r0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val o0 = sb.length
            sb.append(e.output)
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else slate), o0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.tvApexLogs.text = sb
        binding.scrollApexLogs.post {
            binding.scrollApexLogs.fullScroll(View.FOCUS_DOWN)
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
