package com.example

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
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
import com.example.databinding.ActivityUnifiedNetHubBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * **Unified Internet Turbo Hub** — single-screen, one-tap Start/Stop controller combining:
 *   - Parallel Anycast Edge Ping Race (`GpnRouteOptimizer`)
 *   - Low-Latency Edge Relay VPN `tun0` (`GpnVpnService`, `IPTOS_LOWDELAY 0x10`)
 *   - CPU WakeLock + Wi-Fi Low-Latency Lock (`ImmortalPowerHelper`)
 *   - 24/7 Persistent Daemon & Boot Guard (`ImmortalZeroService`)
 *   - Optional silent Kernel BBR / DSCP EF Boost (zero root prompts on non-root phones)
 */
class UnifiedNetHubActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUnifiedNetHubBinding
    private val viewModel: UnifiedNetHubViewModel by viewModels()

    private var pendingVpnNode: GpnEdgeNode? = null

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        triggerMasterStart()
    }

    private val vpnPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val node = pendingVpnNode
        pendingVpnNode = null
        if (result.resultCode == Activity.RESULT_OK && node != null) {
            viewModel.onVpnPermissionGranted(node)
        } else {
            viewModel.onVpnPermissionDenied()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityUnifiedNetHubBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        applyWindowInsets()
        setupListeners()
        observeState()
        viewModel.initialize()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshDozeStatus()
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.scrollHub.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootHub) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarHub.updatePadding(top = sysBars.top)
            binding.scrollHub.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarHub.setNavigationOnClickListener { finish() }
        binding.btnHubRefresh.setOnClickListener {
            viewModel.refreshDozeStatus()
            viewModel.reRaceRoutesOnly()
        }

        binding.btnHubMasterPower.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isTransitioning) return@setOnClickListener
            if (state.isMasterActive) {
                viewModel.stopAllEngines()
            } else {
                requestNotifThenStart()
            }
        }

        binding.btnHubBattery.setOnClickListener {
            val launched = ImmortalPowerHelper.requestIgnoreBatteryOptimizations(this)
            if (!launched) {
                Toast.makeText(this, "Could not open battery settings.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnHubReRace.setOnClickListener {
            viewModel.reRaceRoutesOnly()
        }

        binding.btnHubVerifyApps.setOnClickListener {
            viewModel.verifyInternetAndApps()
        }

        binding.btnHubAddVps.setOnClickListener {
            showAddPrivateRelayDialog()
        }

        binding.btnHubCopyLogs.setOnClickListener {
            val logs = binding.tvHubLogs.text?.toString().orEmpty()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("internet_turbo_logs", logs))
            Toast.makeText(this, "Logs copied.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotifThenStart() {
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
        triggerMasterStart()
    }

    private fun triggerMasterStart() {
        viewModel.startAllEngines { prepareIntent, node ->
            pendingVpnNode = node
            vpnPermLauncher.launch(prepareIntent)
        }
    }

    private fun showAddPrivateRelayDialog() {
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val etLabel = EditText(this).apply {
            hint = "Relay Name (e.g. Singapore VPS)"
            setSingleLine(true)
        }
        val etEndpoint = EditText(this).apply {
            hint = "IP:Port (e.g. 203.0.113.10:51820)"
            setSingleLine(true)
        }
        container.addView(etLabel)
        container.addView(etEndpoint)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.gpn_add_relay_dialog_title)
            .setMessage(R.string.gpn_add_relay_dialog_msg)
            .setView(container)
            .setPositiveButton("Add") { _, _ ->
                viewModel.addPrivateRelay(etLabel.text.toString(), etEndpoint.text.toString())
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    private fun render(state: UnifiedNetHubState) {
        val emerald = Color.parseColor("#10B981")
        val cyan = Color.parseColor("#38BDF8")
        val amber = Color.parseColor("#F59E0B")
        val muted = Color.parseColor("#94A3B8")

        // Top mode & active engine badges — friendly non-root wording
        binding.tvHubModeBadge.text = when (state.executionMode) {
            ExecutionMode.ROOT -> "● ROOT + TURBO"
            ExecutionMode.SHIZUKU -> "● SHIZUKU + TURBO"
            ExecutionMode.READ_ONLY -> "● NON-ROOT SAFE"
        }
        binding.tvHubModeBadge.setTextColor(
            when (state.executionMode) {
                ExecutionMode.ROOT, ExecutionMode.READ_ONLY -> emerald
                ExecutionMode.SHIZUKU -> amber
            }
        )
        val count = state.activeEngineCount
        binding.tvHubEngineCountBadge.text = "$count/12 ACTIVE"
        binding.tvHubEngineCountBadge.setTextColor(if (state.isMasterActive) emerald else muted)

        // Hero Master Power Button
        when {
            state.isTransitioning -> {
                binding.btnHubMasterPower.setBackgroundResource(R.drawable.bg_hub_power_off)
                binding.ivHubPowerIcon.setColorFilter(amber)
                binding.tvHubPowerLabel.text = if (state.isMasterActive) "STOPPING…" else "STARTING…"
                binding.tvHubPowerSub.text = "Please wait…"
                binding.tvHubStateKicker.text = "SWITCHING ENGINES…"
                binding.tvHubStateKicker.setTextColor(amber)
            }
            state.isMasterActive -> {
                binding.btnHubMasterPower.setBackgroundResource(R.drawable.bg_hub_power_on)
                binding.ivHubPowerIcon.setColorFilter(emerald)
                binding.tvHubPowerLabel.text = getString(R.string.hub_power_stop)
                binding.tvHubPowerSub.text = getString(R.string.hub_power_sub_on)
                binding.tvHubStateKicker.text = getString(R.string.hub_kicker_active)
                binding.tvHubStateKicker.setTextColor(emerald)
            }
            else -> {
                binding.btnHubMasterPower.setBackgroundResource(R.drawable.bg_hub_power_off)
                binding.ivHubPowerIcon.setColorFilter(cyan)
                binding.tvHubPowerLabel.text = getString(R.string.hub_power_start)
                binding.tvHubPowerSub.text = getString(R.string.hub_power_sub_off)
                binding.tvHubStateKicker.text = getString(R.string.hub_kicker_standby)
                binding.tvHubStateKicker.setTextColor(cyan)
            }
        }

        // Live Ping & metrics
        val ping = state.livePingMs
        binding.tvHubLivePingHero.text = if (ping != null) {
            String.format(Locale.ROOT, "%.1f ms", ping)
        } else {
            "-- ms"
        }
        binding.tvHubLivePingHero.setTextColor(
            when {
                ping == null -> Color.parseColor("#F8FAFC")
                ping < 35.0 -> emerald
                ping < 75.0 -> amber
                else -> Color.parseColor("#F87171")
            }
        )

        binding.tvHubActiveNodeLine.text = if (state.isMasterActive && state.activeNode != null) {
            "Locked Route: ${state.activeNode.name} (${state.activeNode.host})"
        } else {
            getString(R.string.hub_hero_hint)
        }

        binding.tvHubIspPing.text = state.directIspPingMs?.let { String.format(Locale.ROOT, "%.0fms", it) } ?: "—"
        val minTxt = state.minPingMs?.let { String.format(Locale.ROOT, "%.0f", it) }
        val maxTxt = state.maxPingMs?.let { String.format(Locale.ROOT, "%.0f", it) }
        binding.tvHubMinMax.text = if (minTxt != null && maxTxt != null) "$minTxt/$maxTxt" else "—"

        val delta = state.latencyDeltaMs
        val loss = state.packetLossPct
        binding.tvHubDeltaLoss.text = when {
            delta != null && loss != null -> {
                val sign = if (delta >= 0) "-" else "+"
                String.format(Locale.ROOT, "%s%.0fms/%.0f%%", sign, kotlin.math.abs(delta), loss)
            }
            loss != null -> String.format(Locale.ROOT, "%.0f%% loss", loss)
            else -> "—"
        }

        // Quick action states
        binding.btnHubBattery.isEnabled = !state.dozeWhitelisted
        binding.btnHubBattery.text = if (state.dozeWhitelisted) "Doze OK ✓" else getString(R.string.hub_battery_btn)
        binding.btnHubReRace.isEnabled = !state.isRacing
        binding.btnHubReRace.text = if (state.isRacing) "Racing…" else getString(R.string.hub_rerace_btn)

        // Live YouTube & App verification strip
        binding.tvHubVerifySummary.text = state.verifySummary
        binding.btnHubVerifyApps.isEnabled = !state.isVerifying
        binding.btnHubVerifyApps.text = if (state.isVerifying) "Testing…" else getString(R.string.hub_verify_btn)

        // All 12 Unified Engines Status
        binding.tvHubKernelNote.text = state.kernelStatusNote
        renderEngineList(state.engines)

        // Ranked Edge Nodes
        renderNodeList(state.rankedNodes, state.activeNode?.id)

        // Console logs
        binding.tvHubLogs.text = if (state.consoleLogs.isEmpty()) {
            getString(R.string.hub_console_idle)
        } else {
            state.consoleLogs.joinToString("\n")
        }
        binding.scrollHubLogs.post {
            binding.scrollHubLogs.fullScroll(View.FOCUS_DOWN)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun renderEngineList(engines: List<HubEngineItem>) {
        val container = binding.layoutHubEnginesContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val emerald = Color.parseColor("#10B981")
        val cyan = Color.parseColor("#38BDF8")
        val muted = Color.parseColor("#94A3B8")

        for (item in engines) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_hub_tile)
                val padH = (10 * dp).toInt()
                val padV = (8 * dp).toInt()
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (5 * dp).toInt() }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(this).apply {
                text = (if (item.isActive) "● " else "○ ") + item.title
                setTextColor(
                    when {
                        item.isActive -> emerald
                        item.isOptionalPrivileged -> cyan
                        else -> Color.parseColor("#E2E8F0")
                    }
                )
                textSize = 11.5f
                paint.isFakeBoldText = true
            }
            val tvDetail = TextView(this).apply {
                text = item.detail
                setTextColor(muted)
                textSize = 10f
            }
            col.addView(tvTitle)
            col.addView(tvDetail)

            val tvBadge = TextView(this).apply {
                text = when {
                    item.isActive -> "ON"
                    item.isOptionalPrivileged -> "AUTO"
                    else -> "OFF"
                }
                setTextColor(
                    when {
                        item.isActive -> emerald
                        item.isOptionalPrivileged -> cyan
                        else -> Color.parseColor("#64748B")
                    }
                )
                textSize = 10f
                typeface = android.graphics.Typeface.MONOSPACE
                paint.isFakeBoldText = true
            }

            row.addView(col)
            row.addView(tvBadge)
            container.addView(row)
        }
    }

    private fun renderNodeList(nodes: List<GpnNodeProbeResult>, activeId: String?) {
        val container = binding.layoutHubNodesContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        for (item in nodes) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_hub_tile)
                val padH = (12 * dp).toInt()
                val padV = (9 * dp).toInt()
                setPadding(padH, padV, padH, padV)
                minimumHeight = (48 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    viewModel.switchToNode(item.node) { prepareIntent, node ->
                        pendingVpnNode = node
                        vpnPermLauncher.launch(prepareIntent)
                    }
                }
                setOnLongClickListener {
                    if (item.node.isPrivate) {
                        MaterialAlertDialogBuilder(this@UnifiedNetHubActivity)
                            .setTitle("Remove Private Relay?")
                            .setMessage("Remove ${item.node.name} (${item.node.host}:${item.node.port})?")
                            .setPositiveButton("Remove") { _, _ -> viewModel.removePrivateRelay(item.node.id) }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                        true
                    } else false
                }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val prefix = when {
                item.node.id == activeId -> "● "
                item.isFastest -> "★ "
                item.node.isPrivate -> "◆ "
                else -> ""
            }
            val tvName = TextView(this).apply {
                text = "$prefix${item.node.name}"
                setTextColor(
                    when {
                        item.node.id == activeId -> Color.parseColor("#10B981")
                        item.isFastest -> Color.parseColor("#38BDF8")
                        else -> Color.parseColor("#F8FAFC")
                    }
                )
                textSize = 12.5f
                paint.isFakeBoldText = true
            }
            val tvMeta = TextView(this).apply {
                text = "${item.node.region} • ${item.node.host}:${item.node.port}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 10.5f
                typeface = android.graphics.Typeface.MONOSPACE
            }
            col.addView(tvName)
            col.addView(tvMeta)

            val tvRtt = TextView(this).apply {
                text = item.rttMs?.let { String.format(Locale.ROOT, "%.1f ms", it) }
                    ?: if (item.lossPct >= 100.0) "TIMEOUT" else "—"
                setTextColor(
                    when {
                        item.rttMs == null -> Color.parseColor("#64748B")
                        item.isFastest -> Color.parseColor("#10B981")
                        item.rttMs < 60.0 -> Color.parseColor("#38BDF8")
                        else -> Color.parseColor("#F59E0B")
                    }
                )
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                paint.isFakeBoldText = true
            }

            row.addView(col)
            row.addView(tvRtt)
            container.addView(row)
        }
    }
}
