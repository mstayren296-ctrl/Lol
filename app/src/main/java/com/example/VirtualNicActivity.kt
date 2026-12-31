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
import com.example.databinding.ActivityVirtualNicBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * VIRTUAL WIRED-NIC PLUGIN (CABLE-FREE 0000ms ENGINE).
 *
 * Single-tap cable-free software-defined virtual NIC manager supporting:
 *  - ROOT (`su`): `vnic0` dummy interface + `fq pacing`/`cake`/`fq_codel` + BBR + busy_poll + DSCP EF + RPS
 *  - SHIZUKU / ADB SHELL: supported shell subset
 *  - NON-ROOT: lightweight `tun0` [VirtualNicVpnService]
 */
class VirtualNicActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVirtualNicBinding
    private val viewModel: VirtualNicViewModel by viewModels()

    private var lastLogCount = -1

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVirtualNicVpn()
        } else {
            Toast.makeText(this, "VPN permission denied.", Toast.LENGTH_SHORT).show()
        }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                VirtualNicPluginManager.bindShizuku { viewModel.refreshSystemState() }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityVirtualNicBinding.inflate(layoutInflater)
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
        val initialBottom = binding.scrollVnic.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootVnic) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarVnic.updatePadding(top = sysBars.top)
            binding.scrollVnic.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarVnic.setNavigationOnClickListener { finish() }
        binding.btnVnicRefresh.setOnClickListener { viewModel.refreshSystemState() }
        binding.btnVnicGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }

        binding.btnVnicActivate.setOnClickListener {
            viewModel.activatePlugin {
                val prepareIntent = VpnService.prepare(this)
                if (prepareIntent != null) {
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    startVirtualNicVpn()
                }
            }
        }

        binding.btnVnicDeactivate.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.vnic_deactivate_btn)
                .setMessage(R.string.vnic_deactivate_confirm_msg)
                .setPositiveButton(R.string.radio_restore_confirm_action) { _, _ ->
                    viewModel.deactivateAndClean { stopVirtualNicVpn() }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        binding.layoutVnicConsoleHeader.setOnClickListener { viewModel.toggleConsoleExpanded() }
        binding.btnVnicCopyLogs.setOnClickListener {
            val logs = viewModel.formatLogsForCopy()
            if (logs.isBlank()) {
                Toast.makeText(this, "No plugin logs to copy yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Virtual Wired-NIC Logs", logs))
            Toast.makeText(this, "Plugin console copied.", Toast.LENGTH_SHORT).show()
        }
        binding.btnVnicClearLogs.setOnClickListener { viewModel.clearConsole() }
    }

    private fun startVirtualNicVpn() {
        val intent = Intent(this, VirtualNicVpnService::class.java).apply {
            action = VirtualNicVpnService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopVirtualNicVpn() {
        if (!VirtualNicVpnService.isRunning.value) return
        val intent = Intent(this, VirtualNicVpnService::class.java).apply {
            action = VirtualNicVpnService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.startTelemetry()
                try {
                    viewModel.uiState.collect { render(it) }
                } finally {
                    viewModel.stopTelemetry()
                }
            }
        }
    }

    private fun render(state: VirtualNicUiState) {
        val modeColor = when (state.pluginMode) {
            VirtualNicMode.ROOT -> Color.parseColor("#00FFAA")
            VirtualNicMode.SHIZUKU -> Color.parseColor("#22D3EE")
            VirtualNicMode.NON_ROOT_VPN -> Color.parseColor("#818CF8")
        }
        binding.tvVnicModeBadge.text = state.pluginMode.badgeLabel
        binding.tvVnicModeBadge.setTextColor(modeColor)
        binding.tvVnicIfaceBadge.text = state.wifiInterface
        binding.btnVnicGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        // Hero status card
        if (state.isPluginActive) {
            binding.cardVnicHero.setBackgroundResource(R.drawable.bg_vnic_hero_active)
            binding.tvVnicStatusHeadline.text = getString(R.string.vnic_status_active)
            binding.tvVnicStatusHeadline.setTextColor(Color.parseColor("#00FFAA"))
        } else {
            binding.cardVnicHero.setBackgroundResource(R.drawable.bg_vnic_hero_idle)
            binding.tvVnicStatusHeadline.text = getString(R.string.vnic_status_standby)
            binding.tvVnicStatusHeadline.setTextColor(Color.parseColor("#22D3EE"))
        }

        binding.btnVnicActivate.isEnabled = !state.isBusy
        binding.btnVnicActivate.text = if (state.isBusy) "APPLYING PLUGIN…" else getString(R.string.vnic_activate_btn)
        binding.btnVnicDeactivate.isEnabled = !state.isBusy

        // Live telemetry
        val t = state.telemetry
        binding.tvVnicPing.text = t.pingMs?.let { String.format(Locale.ROOT, "%.1fms", it) } ?: "LOSS"
        binding.tvVnicJitter.text = t.jitterMs?.let { String.format(Locale.ROOT, "±%.1fms", it) } ?: "—"
        binding.tvVnicPacing.text = t.pacingStatus
        binding.tvVnicBurst.text = String.format(Locale.ROOT, "%.2f / %.2f MB/s", t.burstDlMBs, t.burstUlMBs)
        binding.vnicWaveform.setSamples(t.waveformSamples, t.avgPingMs)

        // Status Matrix
        binding.tvVnicRowLink.text = statusLine(state.vnicUp, state.vnicNote)
        binding.tvVnicRowPacing.text = statusLine(state.pacingOk, state.pacingNote)
        binding.tvVnicRowSysctl.text = statusLine(state.sysctlOk, state.sysctlNote)
        binding.tvVnicRowDscp.text = statusLine(state.dscpOk, state.dscpNote)
        binding.tvVnicRowRps.text = statusLine(state.rpsRadioOk, state.rpsRadioNote)
        binding.tvVnicRowVpn.text = statusLine(state.vpnActive, state.vpnNote)

        // Console
        binding.scrollVnicLogs.visibility = if (state.isConsoleExpanded) View.VISIBLE else View.GONE
        binding.tvVnicConsoleTitle.text = if (state.isConsoleExpanded) {
            "Plugin Console (${state.consoleLogs.size}) ▾"
        } else {
            "Plugin Console (${state.consoleLogs.size}) ▸"
        }
        if (state.consoleLogs.size != lastLogCount) {
            renderConsole(state.consoleLogs)
            lastLogCount = state.consoleLogs.size
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun statusLine(active: Boolean, note: String): String {
        return "${if (active) "●" else "○"} $note"
    }

    private fun renderConsole(logs: List<VirtualNicLogEntry>) {
        if (logs.isEmpty()) {
            binding.tvVnicLogs.text = getString(R.string.vnic_console_idle)
            return
        }
        val sb = SpannableStringBuilder()
        val emerald = Color.parseColor("#00FFAA")
        val cyan = Color.parseColor("#22D3EE")
        val red = Color.parseColor("#FF4D6D")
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
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else emerald), r0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val o0 = sb.length
            sb.append(e.output)
            sb.setSpan(ForegroundColorSpan(if (e.isError) red else slate), o0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.tvVnicLogs.text = sb
        binding.scrollVnicLogs.post {
            binding.scrollVnicLogs.fullScroll(View.FOCUS_DOWN)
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
