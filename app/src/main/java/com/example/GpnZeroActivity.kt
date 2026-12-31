package com.example

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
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
import com.example.databinding.ActivityGpnZeroBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

/**
 * GPN-ZERO: TRUE PING REDUCER & EDGE RELAY ENGINE.
 * Combines parallel Anycast Edge node racing, private VPS relay support,
 * ultra-light `tun0` [GpnVpnService] with `IPTOS_LOWDELAY`, and HFT Linux
 * kernel overdrive underneath (Root / Shizuku).
 */
class GpnZeroActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGpnZeroBinding
    private val viewModel: GpnViewModel by viewModels()

    private var suppressCallbacks = false
    private var pendingConnectNode: GpnEdgeNode? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            pendingConnectNode?.let { startGpnTunnel(it) }
        } else {
            Toast.makeText(this, "VPN permission denied.", Toast.LENGTH_SHORT).show()
        }
        pendingConnectNode = null
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ShellExecutor.bindShizukuIfPermitted { viewModel.refreshPrivilege() }
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityGpnZeroBinding.inflate(layoutInflater)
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
        val initialBottom = binding.scrollGpn.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootGpn) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarGpn.updatePadding(top = sysBars.top)
            binding.scrollGpn.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.toolbarGpn.setNavigationOnClickListener { finish() }
        binding.btnGpnRefresh.setOnClickListener { viewModel.refreshPrivilege() }
        binding.btnGpnGrantShizuku.setOnClickListener { viewModel.requestShizukuPermission() }

        binding.btnGpnRaceConnect.setOnClickListener {
            viewModel.runPingRace(connectOnWin = true) { winningNode ->
                requestAndStartTunnel(winningNode)
            }
        }

        binding.btnGpnDisconnect.setOnClickListener {
            stopGpnTunnel()
            if (viewModel.uiState.value.kernelBoostActive) {
                viewModel.applyKernelOverdrive(false)
            }
        }

        binding.btnGpnAddRelay.setOnClickListener { showAddPrivateRelayDialog() }

        binding.switchGpnKernel.setOnCheckedChangeListener { _, checked ->
            if (!suppressCallbacks) viewModel.applyKernelOverdrive(checked)
        }
    }

    private fun requestAndStartTunnel(node: GpnEdgeNode) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingConnectNode = node
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startGpnTunnel(node)
        }
    }

    private fun startGpnTunnel(node: GpnEdgeNode) {
        val intent = Intent(this, GpnVpnService::class.java).apply {
            action = GpnVpnService.ACTION_START
            putExtra(GpnVpnService.EXTRA_NODE_NAME, node.name)
            putExtra(GpnVpnService.EXTRA_NODE_HOST, node.host)
            putExtra(GpnVpnService.EXTRA_NODE_PORT, node.port)
            putExtra(GpnVpnService.EXTRA_NODE_DNS, node.dnsServer)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopGpnTunnel() {
        if (!GpnVpnService.isRunning.value) return
        val intent = Intent(this, GpnVpnService::class.java).apply {
            action = GpnVpnService.ACTION_STOP
        }
        startService(intent)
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
            .setPositiveButton("Add Relay") { _, _ ->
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

    private fun render(state: GpnUiState) {
        val modeColor = when (state.executionMode) {
            ExecutionMode.ROOT -> Color.parseColor("#00F0B5")
            ExecutionMode.SHIZUKU -> Color.parseColor("#8B5CF6")
            ExecutionMode.READ_ONLY -> Color.parseColor("#38BDF8")
        }
        binding.tvGpnModeBadge.text = when (state.executionMode) {
            ExecutionMode.ROOT -> "● ROOT (SU)"
            ExecutionMode.SHIZUKU -> "● SHIZUKU ADB"
            ExecutionMode.READ_ONLY -> "● VPN RELAY MODE"
        }
        binding.tvGpnModeBadge.setTextColor(modeColor)
        binding.tvGpnTunnelBadge.text = if (state.vpnRunning) "tun0: ACTIVE" else "tun0: STANDBY"
        binding.tvGpnTunnelBadge.setTextColor(
            if (state.vpnRunning) Color.parseColor("#00F0B5") else Color.parseColor("#38BDF8")
        )
        binding.btnGpnGrantShizuku.visibility = if (state.shizukuPromptAvailable) View.VISIBLE else View.GONE

        binding.tvGpnActiveNode.text = state.activeTunnelLabel
        binding.tvGpnTunnelNote.text = state.tunnelStatusNote
        binding.btnGpnRaceConnect.isEnabled = !state.isRacing
        binding.btnGpnRaceConnect.text = if (state.isRacing) "RACING NODES…" else getString(R.string.gpn_race_connect_btn)
        binding.btnGpnDisconnect.isEnabled = state.vpnRunning || state.kernelBoostActive

        // Direct ISP vs GPN Comparison Proof
        binding.tvGpnRaceStatus.text = state.raceStatusNote
        binding.tvGpnIspPing.text = state.directIspPingMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        binding.tvGpnFastPing.text = state.gpnActivePingMs?.let { String.format(Locale.ROOT, "%.1f ms", it) } ?: "—"
        val delta = state.latencyDeltaMs
        val loss = state.packetLossPct
        binding.tvGpnDeltaLoss.text = when {
            delta != null && loss != null -> {
                val sign = if (delta >= 0) "-" else "+"
                String.format(Locale.ROOT, "%s%.1fms / %.0f%%", sign, kotlin.math.abs(delta), loss)
            }
            loss != null -> String.format(Locale.ROOT, "Loss %.0f%%", loss)
            else -> "—"
        }

        // Ranked Edge Nodes Leaderboard
        renderNodeList(state.rankedNodes, state.selectedNode?.id)

        // Kernel overdrive switch
        suppressCallbacks = true
        binding.switchGpnKernel.isChecked = state.kernelBoostActive
        binding.switchGpnKernel.isEnabled = !state.isApplyingKernel
        binding.tvGpnKernelNote.text = state.kernelBoostNote
        suppressCallbacks = false

        // Logs
        binding.tvGpnLogs.text = if (state.consoleLogs.isEmpty()) {
            getString(R.string.gpn_console_idle)
        } else {
            state.consoleLogs.joinToString("\n")
        }
        binding.scrollGpnLogs.post {
            binding.scrollGpnLogs.fullScroll(View.FOCUS_DOWN)
        }

        state.toastMessage?.let { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    private fun renderNodeList(nodes: List<GpnNodeProbeResult>, selectedId: String?) {
        val container = binding.layoutGpnNodesContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        for (item in nodes) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_gpn_tile)
                val padH = (12 * dp).toInt()
                val padV = (10 * dp).toInt()
                setPadding(padH, padV, padH, padV)
                minimumHeight = (48 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    viewModel.selectNode(item.node)
                    requestAndStartTunnel(item.node)
                }
                setOnLongClickListener {
                    if (item.node.isPrivate) {
                        MaterialAlertDialogBuilder(this@GpnZeroActivity)
                            .setTitle("Remove Private Relay?")
                            .setMessage("Remove ${item.node.name} (${item.node.host}:${item.node.port})?")
                            .setPositiveButton("Remove") { _, _ -> viewModel.removePrivateRelay(item.node.id) }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                        true
                    } else false
                }
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val badgePrefix = when {
                item.isFastest -> "★ "
                item.node.id == selectedId -> "● "
                item.node.isPrivate -> "◆ "
                else -> ""
            }
            val tvName = TextView(this).apply {
                text = "$badgePrefix${item.node.name}"
                setTextColor(
                    when {
                        item.isFastest -> Color.parseColor("#00F0B5")
                        item.node.isPrivate -> Color.parseColor("#C4B5FD")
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
            infoCol.addView(tvName)
            infoCol.addView(tvMeta)

            val tvRtt = TextView(this).apply {
                text = item.rttMs?.let { String.format(Locale.ROOT, "%.1f ms", it) }
                    ?: if (item.lossPct >= 100.0) "TIMEOUT" else "—"
                setTextColor(
                    when {
                        item.rttMs == null -> Color.parseColor("#64748B")
                        item.isFastest -> Color.parseColor("#00F0B5")
                        item.rttMs < 60.0 -> Color.parseColor("#38BDF8")
                        else -> Color.parseColor("#F59E0B")
                    }
                )
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                paint.isFakeBoldText = true
            }

            row.addView(infoCol)
            row.addView(tvRtt)
            container.addView(row)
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
