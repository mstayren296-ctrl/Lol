package com.example

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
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
 * Single unified, 100% NO-ROOT Material 3 control hub for [UnifiedMasterForegroundService].
 * Displays an animated central START/STOP button, 19/19 simultaneous engine health badges,
 * live Ping/Jitter/Bandwidth/Loss telemetry, Wi-Fi + Cellular bonding status, live YouTube/App
 * verification, Anycast DNS switcher, and a collapsible Live API & Traffic Inspector.
 */
class UnifiedNetHubActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUnifiedNetHubBinding
    private val viewModel: UnifiedNetHubViewModel by viewModels()

    private var pendingVpnNode: GpnEdgeNode? = null
    private var pulseAnimator: AnimatorSet? = null

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        triggerStart()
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
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshDozeStatus()
    }

    override fun onStop() {
        stopPulseAnimation()
        super.onStop()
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
            viewModel.reRaceNodes()
        }

        binding.btnHubMasterPower.setOnClickListener {
            val m = viewModel.uiState.value.master
            if (m.isTransitioning) return@setOnClickListener
            if (m.isRunning) {
                viewModel.stopUnifiedEngine()
            } else {
                requestNotifThenStart()
            }
        }

        binding.btnHubBattery.setOnClickListener {
            if (!ImmortalPowerHelper.requestIgnoreBatteryOptimizations(this)) {
                Toast.makeText(this, "Could not open battery settings.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnHubReRace.setOnClickListener { viewModel.reRaceNodes() }
        binding.btnHubVerifyApps.setOnClickListener { viewModel.verifyInternetAndApps() }
        binding.btnHubAddVps.setOnClickListener { showAddPrivateRelayDialog() }

        binding.layoutInspectorHeader.setOnClickListener {
            viewModel.toggleInspectorExpanded()
        }

        binding.btnHubCopyLogs.setOnClickListener {
            val logs = binding.tvHubLogs.text?.toString().orEmpty()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("unified_inspector_logs", logs))
            Toast.makeText(this, "Inspector logs copied.", Toast.LENGTH_SHORT).show()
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
        triggerStart()
    }

    private fun triggerStart() {
        viewModel.startUnifiedEngine { prepareIntent, node ->
            pendingVpnNode = node
            vpnPermLauncher.launch(prepareIntent)
        }
    }

    private fun startPulseAnimation() {
        if (pulseAnimator?.isRunning == true) return
        val ring = binding.viewHubPulseRing
        val sx = ObjectAnimator.ofFloat(ring, View.SCALE_X, 0.92f, 1.08f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            duration = 1400L
        }
        val sy = ObjectAnimator.ofFloat(ring, View.SCALE_Y, 0.92f, 1.08f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            duration = 1400L
        }
        val alpha = ObjectAnimator.ofFloat(ring, View.ALPHA, 0.55f, 0.0f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            duration = 1400L
        }
        pulseAnimator = AnimatorSet().apply {
            playTogether(sx, sy, alpha)
            start()
        }
    }

    private fun stopPulseAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        binding.viewHubPulseRing.alpha = 0f
        binding.viewHubPulseRing.scaleX = 1f
        binding.viewHubPulseRing.scaleY = 1f
    }

    private fun showAddPrivateRelayDialog() {
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val etLabel = EditText(this).apply {
            hint = "Node Name (e.g. Custom DNS)"
            setSingleLine(true)
        }
        val etEndpoint = EditText(this).apply {
            hint = "IP:Port (e.g. 1.1.1.1:53)"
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

    private fun render(ui: UnifiedHubUiState) {
        val m = ui.master
        val emerald = Color.parseColor("#10B981")
        val cyan = Color.parseColor("#38BDF8")
        val amber = Color.parseColor("#F59E0B")
        val muted = Color.parseColor("#94A3B8")

        // Top badges
        val activeCount = m.activeEngineCount
        val totalCount = m.totalEngineCount
        binding.tvHubEngineCountBadge.text = "$activeCount/$totalCount ACTIVE"
        binding.tvHubEngineCountBadge.setTextColor(if (activeCount == totalCount) emerald else if (activeCount > 0) amber else muted)

        // Hero animated START / STOP button
        when {
            m.isTransitioning || ui.isRacing -> {
                stopPulseAnimation()
                binding.btnHubMasterPower.setBackgroundResource(R.drawable.bg_hub_power_off)
                binding.ivHubPowerIcon.setColorFilter(amber)
                binding.tvHubPowerLabel.text = if (ui.isRacing) "RACING…" else if (m.isRunning) "BOOTING…" else "STOPPING…"
                binding.tvHubPowerSub.text = "128KB Direct NIO"
                binding.tvHubStateKicker.text = "STARTING ALL $totalCount ENGINES…"
                binding.tvHubStateKicker.setTextColor(amber)
            }
            m.isRunning -> {
                startPulseAnimation()
                binding.btnHubMasterPower.setBackgroundResource(R.drawable.bg_hub_power_on)
                binding.ivHubPowerIcon.setColorFilter(emerald)
                binding.tvHubPowerLabel.text = getString(R.string.hub_power_stop)
                binding.tvHubPowerSub.text = getString(R.string.hub_power_sub_on)
                binding.tvHubStateKicker.text = if (activeCount == totalCount) {
                    "ALL $totalCount/$totalCount ENGINES ACTIVE"
                } else {
                    "$activeCount/$totalCount ACTIVE • AUTO-HEALING"
                }
                binding.tvHubStateKicker.setTextColor(if (activeCount == totalCount) emerald else amber)
            }
            else -> {
                stopPulseAnimation()
                binding.btnHubMasterPower.setBackgroundResource(R.drawable.bg_hub_power_off)
                binding.ivHubPowerIcon.setColorFilter(cyan)
                binding.tvHubPowerLabel.text = getString(R.string.hub_power_start)
                binding.tvHubPowerSub.text = getString(R.string.hub_power_sub_off)
                binding.tvHubStateKicker.text = getString(R.string.hub_kicker_standby)
                binding.tvHubStateKicker.setTextColor(cyan)
            }
        }

        binding.tvHubStatusNote.text = m.statusNote

        // Direct-Memory Bus & Local Loop metrics (real measured values)
        binding.tvHubMemoryBus.text = if (m.memoryBusMbps > 0.0) {
            String.format(Locale.ROOT, "%,.0f Mbps", m.memoryBusMbps)
        } else {
            "—"
        }
        binding.tvHubLocalLoop.text = m.localLoopLatencyMs?.let {
            String.format(Locale.ROOT, "%.2f ms", it)
        } ?: "—"

        // Real-time Telemetry Strip
        val pStr = m.livePingMs?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "—"
        val jStr = m.jitterMs?.let { String.format(Locale.ROOT, "±%.0f", it) } ?: "—"
        binding.tvHubPingJitter.text = if (m.livePingMs != null) "${pStr}ms / $jStr" else "—"
        binding.tvHubBandwidth.text = if (m.downBandwidthMbps > 0.0) {
            String.format(Locale.ROOT, "↓%.0f ↑%.0f", m.downBandwidthMbps, m.upBandwidthMbps)
        } else {
            "—"
        }
        binding.tvHubLoss.text = String.format(Locale.ROOT, "%.1f%%", m.packetLossPct)
        binding.tvHubLoss.setTextColor(
            when {
                m.packetLossPct <= 1.0 -> emerald
                m.packetLossPct <= 5.0 -> amber
                else -> Color.parseColor("#F87171")
            }
        )

        val rssiStr = if (m.wifiRssiDbm != 0) "${m.wifiRssiDbm} dBm" else "—"
        val grantedKb = if (m.grantedSocketBufBytes > 0) "${m.grantedSocketBufBytes / 1024}KB" else "—"
        binding.tvHubHardwareLine.text =
            "${m.bondingModeLabel} • ${m.wifiBandLabel} ${m.wifiLinkSpeedMbps} Mbps • $rssiStr • BUF $grantedKb • MTU ${m.activeMtu}"

        // Quick Actions
        binding.btnHubBattery.isEnabled = !ui.dozeWhitelisted
        binding.btnHubBattery.text = if (ui.dozeWhitelisted) "Doze OK ✓" else getString(R.string.hub_battery_btn)
        binding.btnHubReRace.isEnabled = !ui.isRacing
        binding.btnHubReRace.text = if (ui.isRacing) "Racing…" else getString(R.string.hub_rerace_btn)
        binding.tvHubVerifySummary.text = ui.verifySummary
        binding.btnHubVerifyApps.isEnabled = !ui.isVerifying
        binding.btnHubVerifyApps.text = if (ui.isVerifying) "Testing…" else getString(R.string.hub_verify_btn)

        // 19/19 Engine Health Monitor
        renderEngineHealth(m.engines)

        // Ranked Anycast Nodes
        renderNodeList(ui.rankedNodes, m.activeUpstreamDns)

        // Collapsible Live API & Traffic Inspector
        val arrow = if (ui.inspectorExpanded) "▾" else "▸"
        binding.tvHubInspectorTitle.text = "$arrow LIVE API & TRAFFIC INSPECTOR (${m.totalQueries} • ${m.cacheHits} hits)"
        binding.scrollHubLogs.visibility = if (ui.inspectorExpanded) View.VISIBLE else View.GONE
        if (ui.inspectorExpanded) {
            binding.tvHubLogs.text = if (m.inspectorLogs.isEmpty()) {
                getString(R.string.hub_console_idle)
            } else {
                m.inspectorLogs.takeLast(60).joinToString("\n") { log ->
                    val tag = if (log.isCacheHit) "CACHE" else log.path
                    String.format(
                        Locale.ROOT,
                        "[%s] %-4s %-10s %5.1fms  %s",
                        log.timestamp,
                        log.recordType,
                        tag,
                        log.latencyMs,
                        log.hostname
                    )
                }
            }
            binding.scrollHubLogs.post {
                binding.scrollHubLogs.fullScroll(View.FOCUS_DOWN)
            }
        }

        ui.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun renderEngineHealth(engines: List<EngineStatus>) {
        val container = binding.layoutHubEnginesContainer
        val dp = resources.displayMetrics.density
        val emerald = Color.parseColor("#10B981")
        val amber = Color.parseColor("#F59E0B")
        val muted = Color.parseColor("#94A3B8")
        val white = Color.parseColor("#E2E8F0")

        // Reuse row views in-place to avoid flicker during 1s watchdog updates
        if (container.childCount != engines.size) {
            container.removeAllViews()
            repeat(engines.size) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_hub_tile)
                    val padH = (11 * dp).toInt()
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
                    textSize = 11.5f
                    paint.isFakeBoldText = true
                }
                val tvDetail = TextView(this).apply {
                    setTextColor(muted)
                    textSize = 10f
                }
                col.addView(tvTitle)
                col.addView(tvDetail)
                val tvBadge = TextView(this).apply {
                    textSize = 10f
                    typeface = android.graphics.Typeface.MONOSPACE
                    paint.isFakeBoldText = true
                }
                row.addView(col)
                row.addView(tvBadge)
                container.addView(row)
            }
        }

        engines.forEachIndexed { idx, engine ->
            val row = container.getChildAt(idx) as? LinearLayout ?: return@forEachIndexed
            val col = row.getChildAt(0) as? LinearLayout ?: return@forEachIndexed
            val tvTitle = col.getChildAt(0) as? TextView ?: return@forEachIndexed
            val tvDetail = col.getChildAt(1) as? TextView ?: return@forEachIndexed
            val tvBadge = row.getChildAt(1) as? TextView ?: return@forEachIndexed

            val dotColor = when (engine.health) {
                EngineHealth.ACTIVE -> emerald
                EngineHealth.STARTING -> amber
                EngineHealth.DEGRADED -> amber
                EngineHealth.OFF -> muted
            }
            tvTitle.text = "● ${engine.number}. ${engine.name}"
            tvTitle.setTextColor(if (engine.health == EngineHealth.ACTIVE) emerald else white)
            tvDetail.text = engine.metricLine
            tvBadge.text = when (engine.health) {
                EngineHealth.ACTIVE -> "ACTIVE"
                EngineHealth.STARTING -> "INIT"
                EngineHealth.DEGRADED -> "HEAL"
                EngineHealth.OFF -> "OFF"
            }
            tvBadge.setTextColor(dotColor)
        }
    }

    private fun renderNodeList(nodes: List<GpnNodeProbeResult>, activeDns: String) {
        val container = binding.layoutHubNodesContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        for (item in nodes) {
            val isActive = item.node.dnsServer == activeDns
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
                ).apply { topMargin = (5 * dp).toInt() }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    viewModel.switchUpstreamNode(item.node) { prepareIntent, node ->
                        pendingVpnNode = node
                        vpnPermLauncher.launch(prepareIntent)
                    }
                }
                setOnLongClickListener {
                    if (item.node.isPrivate) {
                        MaterialAlertDialogBuilder(this@UnifiedNetHubActivity)
                            .setTitle("Remove Private Node?")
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
                isActive -> "● "
                item.isFastest -> "★ "
                item.node.isPrivate -> "◆ "
                else -> ""
            }
            val tvName = TextView(this).apply {
                text = "$prefix${item.node.name}"
                setTextColor(
                    when {
                        isActive -> Color.parseColor("#10B981")
                        item.isFastest -> Color.parseColor("#38BDF8")
                        else -> Color.parseColor("#F8FAFC")
                    }
                )
                textSize = 12f
                paint.isFakeBoldText = true
            }
            val tvMeta = TextView(this).apply {
                text = "${item.node.region} • ${item.node.dnsServer}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 10f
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
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                paint.isFakeBoldText = true
            }

            row.addView(col)
            row.addView(tvRtt)
            container.addView(row)
        }
    }
}
