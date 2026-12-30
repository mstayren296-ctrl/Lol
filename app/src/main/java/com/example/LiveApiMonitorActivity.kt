package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ActivityLiveApiMonitorBinding
import com.example.databinding.BottomSheetApiInspectorBinding
import com.example.databinding.ItemApiRequestBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class TargetAppOption(
    val label: String,
    val packageName: String? // null = all apps except self
)

/**
 * Live API Check & Network Monitor screen.
 * Connects directly to ApiMonitorVpnService (127.0.0.1:8888, fallback 8899)
 * with per-app VPN filtering, real-time log list, URL filtering, and tabbed JSON Inspector.
 */
class LiveApiMonitorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLiveApiMonitorBinding
    private lateinit var adapter: ApiRequestAdapter

    private var appOptions: List<TargetAppOption> = emptyList()
    private var selectedTargetPackage: String? = null
    private var filterQuery: String = ""
    private var latestLogs: List<ApiRequestLog> = emptyList()

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpnServiceNow()
        } else {
            Toast.makeText(this, R.string.api_monitor_vpn_denied, Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with VPN permission request regardless of notification grant
        requestVpnAndStart()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityLiveApiMonitorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val preselected = intent.getStringExtra(EXTRA_TARGET_PACKAGE)?.takeIf { it.isNotBlank() && it != packageName }
        selectedTargetPackage = preselected ?: ApiTrafficStore.targetPackage.value

        applyWindowInsets()
        setupUi()
        loadTargetApps()
        observeTrafficStore()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootApiMonitor) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarApiMonitor.updatePadding(top = sysBars.top)
            binding.recyclerApiLogs.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarApiMonitor.setNavigationOnClickListener { finish() }

        adapter = ApiRequestAdapter { item ->
            showInspectorBottomSheet(item)
        }
        val lm = LinearLayoutManager(this)
        binding.recyclerApiLogs.apply {
            layoutManager = lm
            adapter = this@LiveApiMonitorActivity.adapter
            addItemDecoration(DividerItemDecoration(this@LiveApiMonitorActivity, lm.orientation))
        }

        binding.etFilterApi.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString().orEmpty().trim()
                renderFilteredLogs()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnClearLogs.setOnClickListener {
            ApiTrafficStore.clear()
        }

        binding.btnToggleCapture.setOnClickListener {
            if (ApiTrafficStore.isRunning.value) {
                stopVpnServiceNow()
            } else {
                checkNotificationThenStartVpn()
            }
        }
    }

    private fun loadTargetApps() {
        val defaultOption = TargetAppOption(getString(R.string.api_monitor_target_all), null)
        appOptions = listOf(defaultOption)
        binding.spinnerTargetApp.setText(defaultOption.label, false)

        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val pm = packageManager
                val apps = pm.getInstalledApplications(0)
                    .filter { it.packageName != packageName }
                    .mapNotNull { info ->
                        val label = try {
                            pm.getApplicationLabel(info).toString()
                        } catch (_: Exception) {
                            info.packageName
                        }
                        TargetAppOption("$label (${info.packageName})", info.packageName)
                    }
                    .sortedBy { it.label.lowercase(Locale.ROOT) }
                listOf(defaultOption) + apps
            }
            appOptions = loaded
            val labels = loaded.map { it.label }
            val dropdownAdapter = ArrayAdapter(
                this@LiveApiMonitorActivity,
                android.R.layout.simple_dropdown_item_1line,
                labels
            )
            binding.spinnerTargetApp.setAdapter(dropdownAdapter)
            binding.spinnerTargetApp.setOnItemClickListener { _, _, position, _ ->
                selectedTargetPackage = appOptions.getOrNull(position)?.packageName
                if (ApiTrafficStore.isRunning.value) {
                    // Restart VPN cleanly so the new per-app filter applies immediately
                    startVpnServiceNow()
                }
            }

            val match = loaded.firstOrNull { it.packageName == selectedTargetPackage } ?: defaultOption
            selectedTargetPackage = match.packageName
            binding.spinnerTargetApp.setText(match.label, false)
        }
    }

    private fun observeTrafficStore() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        ApiTrafficStore.isRunning,
                        ApiTrafficStore.activePort,
                        ApiTrafficStore.lastError
                    ) { running, port, err -> Triple(running, port, err) }
                        .collect { (running, port, err) ->
                            if (running) {
                                binding.tvProxyEndpoint.text = getString(
                                    R.string.api_monitor_proxy_label,
                                    ApiTrafficStore.PROXY_HOST,
                                    port
                                )
                                binding.viewProxyStatusDot.backgroundTintList = ColorStateList.valueOf(
                                    ContextCompat.getColor(this@LiveApiMonitorActivity, R.color.http_get_fg)
                                )
                                binding.btnToggleCapture.setText(R.string.api_monitor_stop)
                                binding.btnToggleCapture.backgroundTintList = ColorStateList.valueOf(
                                    ContextCompat.getColor(this@LiveApiMonitorActivity, R.color.http_delete_fg)
                                )
                            } else {
                                binding.tvProxyEndpoint.text = getString(
                                    R.string.api_monitor_proxy_stopped,
                                    ApiTrafficStore.PROXY_HOST,
                                    port
                                )
                                binding.viewProxyStatusDot.backgroundTintList = ColorStateList.valueOf(
                                    ContextCompat.getColor(this@LiveApiMonitorActivity, R.color.file_binary)
                                )
                                binding.btnToggleCapture.setText(R.string.api_monitor_start)
                                binding.btnToggleCapture.backgroundTintList = ColorStateList.valueOf(
                                    ContextCompat.getColor(this@LiveApiMonitorActivity, R.color.md_theme_primary)
                                )
                            }
                            if (!err.isNullOrBlank()) {
                                Toast.makeText(this@LiveApiMonitorActivity, err, Toast.LENGTH_LONG).show()
                            }
                        }
                }
                launch {
                    ApiTrafficStore.logs.collect { list ->
                        latestLogs = list
                        renderFilteredLogs()
                    }
                }
            }
        }
    }

    private fun renderFilteredLogs() {
        val q = filterQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            latestLogs
        } else {
            latestLogs.filter { entry ->
                entry.url.lowercase(Locale.ROOT).contains(q) ||
                    entry.host.lowercase(Locale.ROOT).contains(q) ||
                    entry.method.lowercase(Locale.ROOT).contains(q) ||
                    entry.statusLine.lowercase(Locale.ROOT).contains(q)
            }
        }
        adapter.submit(filtered)
        binding.toolbarApiMonitor.subtitle = getString(
            R.string.api_monitor_counts,
            latestLogs.size,
            filtered.size
        )
        val isEmpty = filtered.isEmpty()
        binding.layoutApiEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.recyclerApiLogs.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    private fun checkNotificationThenStartVpn() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        requestVpnAndStart()
    }

    private fun requestVpnAndStart() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpnServiceNow()
        }
    }

    private fun startVpnServiceNow() {
        val intent = Intent(this, ApiMonitorVpnService::class.java).apply {
            action = ApiMonitorVpnService.ACTION_START
            selectedTargetPackage?.let { putExtra(ApiMonitorVpnService.EXTRA_TARGET_PACKAGE, it) }
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopVpnServiceNow() {
        val intent = Intent(this, ApiMonitorVpnService::class.java).apply {
            action = ApiMonitorVpnService.ACTION_STOP
        }
        startService(intent)
    }

    private fun showInspectorBottomSheet(item: ApiRequestLog) {
        val sheet = BottomSheetDialog(this)
        val ib = BottomSheetApiInspectorBinding.inflate(LayoutInflater.from(this))
        sheet.setContentView(ib.root)

        val (bgRes, fgRes) = resolveMethodColors(item.method)
        ib.tvInspectorMethod.text = item.method
        ib.tvInspectorMethod.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        ib.tvInspectorMethod.setTextColor(ContextCompat.getColor(this, fgRes))
        ib.tvInspectorTitle.text = item.host
        ib.tvInspectorTlsNote.visibility = if (item.isHttpsTunnel) View.VISIBLE else View.GONE

        ib.btnInspectorClose.setOnClickListener { sheet.dismiss() }
        ib.btnCopyUrl.setOnClickListener {
            copyText("api_url", item.url, R.string.api_inspector_copied_url)
        }
        ib.btnCopyAll.setOnClickListener {
            copyText("api_report", item.formattedReport(), R.string.api_inspector_copied_all)
        }

        val headersText = buildString {
            appendLine("URL: ${item.url}")
            appendLine("Method: ${item.method}")
            appendLine("Status: ${item.statusLine}")
            appendLine("Time: ${item.formattedTime()}")
            appendLine("Duration: ${item.durationMs} ms · Size: ${ApkUtils.formatEntrySize(item.bytesTransferred)}")
            appendLine("Target: ${item.targetPackage.ifBlank { "All Apps" }}")
            appendLine()
            appendLine("── Request Headers ──")
            if (item.requestHeaders.isEmpty()) appendLine("(none)")
            else item.requestHeaders.forEach { (k, v) -> appendLine("$k: $v") }
            appendLine()
            appendLine("── Response Headers ──")
            if (item.responseHeaders.isEmpty()) appendLine("(none)")
            else item.responseHeaders.forEach { (k, v) -> appendLine("$k: $v") }
        }
        val requestPayloadText = ApiTrafficStore.formatBodyPretty(item.requestBody)
            .ifBlank { getString(R.string.api_inspector_no_body) }
        val responsePayloadText = ApiTrafficStore.formatBodyPretty(item.responseBody)
            .ifBlank { getString(R.string.api_inspector_no_body) }

        ib.tvInspectorContent.text = headersText
        ib.tabInspector.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                ib.tvInspectorContent.text = when (tab.position) {
                    0 -> headersText
                    1 -> requestPayloadText
                    else -> responsePayloadText
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        sheet.show()
    }

    private fun copyText(label: String, text: String, toastRes: Int) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show()
    }

    private fun resolveMethodColors(method: String): Pair<Int, Int> {
        return when (method.uppercase(Locale.ROOT)) {
            "GET", "HEAD" -> R.color.http_get_bg to R.color.http_get_fg
            "POST" -> R.color.http_post_bg to R.color.http_post_fg
            "PUT", "PATCH" -> R.color.http_put_bg to R.color.http_put_fg
            "DELETE" -> R.color.http_delete_bg to R.color.http_delete_fg
            "CONNECT" -> R.color.http_connect_bg to R.color.http_connect_fg
            else -> R.color.http_dns_bg to R.color.http_dns_fg
        }
    }

    private inner class ApiRequestAdapter(
        private val onClick: (ApiRequestLog) -> Unit
    ) : RecyclerView.Adapter<ApiRequestAdapter.ViewHolder>() {

        private var items: List<ApiRequestLog> = emptyList()

        fun submit(newItems: List<ApiRequestLog>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemApiRequestBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ViewHolder(private val b: ItemApiRequestBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: ApiRequestLog) {
                val ctx = b.root.context
                val (bgRes, fgRes) = resolveMethodColors(item.method)
                b.tvMethodBadge.text = item.method
                b.tvMethodBadge.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, bgRes))
                b.tvMethodBadge.setTextColor(ContextCompat.getColor(ctx, fgRes))

                b.tvStatusBadge.text = item.statusLine
                val statusColorRes = when {
                    item.statusCode in 200..299 -> R.color.http_get_fg
                    item.statusCode in 300..399 -> R.color.http_put_fg
                    item.statusCode >= 400 -> R.color.http_delete_fg
                    else -> R.color.md_theme_onSurfaceVariant
                }
                b.tvStatusBadge.setTextColor(ContextCompat.getColor(ctx, statusColorRes))

                b.tvRequestTime.text = item.formattedTime()
                b.tvRequestUrl.text = item.url
                b.tvRequestMeta.text = buildString {
                    append(item.host)
                    if (!item.isDnsEvent) {
                        append(" · ${item.durationMs} ms · ${ApkUtils.formatEntrySize(item.bytesTransferred)}")
                    }
                    if (item.targetPackage.isNotBlank()) {
                        append(" · ${item.targetPackage}")
                    }
                }
                b.root.setOnClickListener { onClick(item) }
            }
        }
    }

    companion object {
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"
    }
}
