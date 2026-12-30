package com.example

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.databinding.ActivityMainBinding
import com.example.databinding.DialogApkInfoBinding
import com.example.databinding.DialogProgressBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var appAdapter: AppAdapter

    private var allApps: List<AppItem> = emptyList()
    private var showSystemApps: Boolean = false
    private var sortBySize: Boolean = false
    private var searchQuery: String = ""

    private var pendingExtractApp: AppItem? = null
    private var progressDialog: AlertDialog? = null

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val app = pendingExtractApp
        pendingExtractApp = null
        if (!granted) {
            Toast.makeText(this, R.string.storage_permission_denied, Toast.LENGTH_LONG).show()
        }
        if (app != null) {
            extractAndShowInfo(app)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()
        setupToolbar()
        setupRecyclerView()
        setupSearchAndFilters()
        loadApps()
    }

    private fun applyWindowInsets() {
        val initialRecyclerBottom = binding.recyclerApps.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootMain) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = sysBars.top)
            binding.recyclerApps.updatePadding(bottom = initialRecyclerBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_refresh -> {
                    loadApps()
                    true
                }
                R.id.action_sort -> {
                    sortBySize = !sortBySize
                    binding.tvSortBadge.setText(
                        if (sortBySize) R.string.sort_by_size else R.string.sort_by_name
                    )
                    applyFilters()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupRecyclerView() {
        appAdapter = AppAdapter { app ->
            onAppSelected(app)
        }
        binding.recyclerApps.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = appAdapter
            setHasFixedSize(false)
        }
    }

    private fun setupSearchAndFilters() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty().trim()
                binding.btnClearSearch.visibility =
                    if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnClearSearch.setOnClickListener {
            binding.etSearch.text?.clear()
        }

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            showSystemApps = checkedIds.contains(R.id.chipSystemApps)
            applyFilters()
        }
    }

    private fun loadApps() {
        binding.layoutLoading.visibility = View.VISIBLE
        binding.layoutEmpty.visibility = View.GONE
        binding.recyclerApps.visibility = View.GONE

        lifecycleScope.launch {
            val loaded = ApkUtils.loadInstalledApps(this@MainActivity)
            allApps = loaded
            val userCount = loaded.count { !it.isSystemApp }
            val systemCount = loaded.count { it.isSystemApp }
            binding.chipUserApps.text = "${getString(R.string.tab_user_apps)} ($userCount)"
            binding.chipSystemApps.text = "${getString(R.string.tab_system_apps)} ($systemCount)"
            binding.layoutLoading.visibility = View.GONE
            applyFilters()
        }
    }

    private fun applyFilters() {
        val query = searchQuery.lowercase(Locale.getDefault())
        val filtered = allApps.asSequence()
            .filter { it.isSystemApp == showSystemApps }
            .filter {
                query.isEmpty() ||
                    it.appName.lowercase(Locale.getDefault()).contains(query) ||
                    it.packageName.lowercase(Locale.getDefault()).contains(query)
            }
            .let { seq ->
                if (sortBySize) {
                    seq.sortedByDescending { it.totalSizeBytes }
                } else {
                    seq.sortedBy { it.appName.lowercase(Locale.getDefault()) }
                }
            }
            .toList()

        appAdapter.submitList(filtered) {
            if (filtered.isNotEmpty()) {
                binding.recyclerApps.scrollToPosition(0)
            }
        }
        val isEmpty = filtered.isEmpty() && binding.layoutLoading.visibility != View.VISIBLE
        binding.layoutEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.recyclerApps.visibility = if (isEmpty || binding.layoutLoading.visibility == View.VISIBLE) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    private fun onAppSelected(app: AppItem) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingExtractApp = app
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        extractAndShowInfo(app)
    }

    private fun extractAndShowInfo(app: AppItem) {
        showProgressDialog(
            title = getString(
                if (app.isSplitApk) R.string.extracting_split_title else R.string.extracting_title
            ),
            subtitle = app.appName
        )

        lifecycleScope.launch {
            val result = ApkUtils.extractApp(this@MainActivity, app)
            dismissProgressDialog()
            result.onSuccess { info ->
                showApkInfoDialog(info)
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Unknown error"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showApkInfoDialog(info: ExtractedApkInfo) {
        val dialogBinding = DialogApkInfoBinding.inflate(LayoutInflater.from(this))
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.ivDialogIcon.setImageDrawable(info.app.icon)
        dialogBinding.tvDialogAppName.text = info.app.appName
        dialogBinding.tvDialogVersion.text = "v${info.app.versionName}"
        if (info.isBundle) {
            dialogBinding.tvDialogFormatBadge.visibility = View.VISIBLE
            dialogBinding.tvDialogFormatBadge.text = "APKS · ${info.app.partCount}"
        } else {
            dialogBinding.tvDialogFormatBadge.visibility = View.GONE
        }

        dialogBinding.tvSavedBanner.text = getString(
            R.string.extracted_saved_banner,
            info.displayPath
        )

        dialogBinding.tvDetailPackage.text = info.app.packageName
        dialogBinding.tvDetailVersionCode.text = info.app.versionCode.toString()
        dialogBinding.tvDetailSize.text = ApkUtils.formatSizeDetailed(info.fileSizeBytes)
        dialogBinding.tvDetailSignature.text = info.signatureScheme
        dialogBinding.tvDetailStatus.text = when {
            info.app.isSplitApk -> getString(R.string.status_installed_split, info.app.partCount)
            info.app.isSystemApp -> getString(R.string.status_installed_system)
            else -> getString(R.string.status_installed_user)
        }
        dialogBinding.tvDetailPath.text = info.displayPath

        dialogBinding.rowPackage.setOnClickListener {
            copyToClipboard("package_name", info.app.packageName, R.string.toast_copied_package)
        }
        dialogBinding.rowApkPath.setOnClickListener {
            copyToClipboard("apk_path", info.displayPath, R.string.toast_copied_path)
        }
        dialogBinding.btnDialogClose.setOnClickListener { dialog.dismiss() }

        dialogBinding.btnExtractShare.setOnClickListener {
            shareApk(info)
        }

        dialogBinding.btnViewApk.setOnClickListener {
            dialog.dismiss()
            val intent = Intent(this, ApkViewerActivity::class.java).apply {
                putExtra(ApkViewerActivity.EXTRA_APK_PATH, info.savedFile.absolutePath)
                putExtra(ApkViewerActivity.EXTRA_APP_NAME, info.app.appName)
                putExtra(ApkViewerActivity.EXTRA_IS_BUNDLE, info.isBundle)
            }
            startActivity(intent)
        }

        dialogBinding.btnInstallApk.setOnClickListener {
            if (info.isBundle) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.split_install_note_title)
                    .setMessage(R.string.split_install_note_message)
                    .setPositiveButton(R.string.action_view) { _, _ ->
                        dialog.dismiss()
                        val intent = Intent(this, ApkViewerActivity::class.java).apply {
                            putExtra(ApkViewerActivity.EXTRA_APK_PATH, info.savedFile.absolutePath)
                            putExtra(ApkViewerActivity.EXTRA_APP_NAME, info.app.appName)
                            putExtra(ApkViewerActivity.EXTRA_IS_BUNDLE, true)
                        }
                        startActivity(intent)
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            } else {
                installApk(info)
            }
        }

        dialog.show()
    }

    private fun shareApk(info: ExtractedApkInfo) {
        try {
            val uri = ApkUtils.getFileProviderUri(this, info.savedFile)
            val mimeType = if (info.isBundle) "application/zip" else "application/vnd.android.package-archive"
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, info.savedFile.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, info.savedFile.name))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_no_share_app, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.toast_extract_failed, e.localizedMessage ?: "Share failed"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun installApk(info: ExtractedApkInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.install_unknown_apps_title)
                .setMessage(R.string.install_unknown_apps_message)
                .setPositiveButton(R.string.action_open_settings) { _, _ ->
                    val settingsIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                    try {
                        startActivity(settingsIntent)
                    } catch (_: Exception) {
                        Toast.makeText(this, R.string.toast_no_install_app, Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return
        }

        try {
            val uri = ApkUtils.getFileProviderUri(this, info.savedFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_no_install_app, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(R.string.toast_extract_failed, e.localizedMessage ?: "Install failed"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun copyToClipboard(label: String, text: String, toastRes: Int) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show()
    }

    private fun showProgressDialog(title: String, subtitle: String) {
        dismissProgressDialog()
        val pb = DialogProgressBinding.inflate(LayoutInflater.from(this))
        pb.tvProgressTitle.text = title
        pb.tvProgressSubtitle.text = subtitle
        progressDialog = MaterialAlertDialogBuilder(this)
            .setView(pb.root)
            .setCancelable(false)
            .create()
        progressDialog?.show()
    }

    private fun dismissProgressDialog() {
        progressDialog?.dismiss()
        progressDialog = null
    }

    override fun onDestroy() {
        dismissProgressDialog()
        super.onDestroy()
    }
}
