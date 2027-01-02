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
import android.provider.OpenableColumns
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
import com.example.databinding.BottomSheetApkFunctionsBinding
import com.example.databinding.DialogApkInfoBinding
import com.example.databinding.DialogBuildSuccessBinding
import com.example.databinding.DialogProgressBinding
import com.example.databinding.DialogSettingsBinding
import com.example.databinding.DialogXmlBatchReplaceBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DecimalFormat
import java.util.Locale
import java.util.zip.ZipFile

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var appAdapter: AppAdapter

    private var allApps: List<AppItem> = emptyList()
    private var filterMode: Int = FILTER_ALL
    private var lastLoadedCount: Int = -1
    private var sortBySize: Boolean = false
    private var searchQuery: String = ""

    private var pendingExtractApp: AppItem? = null
    private var progressDialog: AlertDialog? = null
    private var pendingKeystoreUri: Uri? = null
    private var activeSettingsBinding: DialogSettingsBinding? = null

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

    private val keystorePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            pendingKeystoreUri = uri
            val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "keystore.jks"
            activeSettingsBinding?.let { sb ->
                sb.layoutCustomKsFields.visibility = View.VISIBLE
                sb.tvPickedKsName.text = name
            }
        }
    }

    private val splitBundlePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            mergeSplitBundleFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applySavedTheme(this)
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

    override fun onResume() {
        super.onResume()
        if (allApps.isNotEmpty()) {
            lifecycleScope.launch {
                val currentCount = withContext(Dispatchers.IO) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            packageManager.getInstalledPackages(
                                PackageManager.PackageInfoFlags.of(
                                    PackageManager.MATCH_DISABLED_COMPONENTS.toLong()
                                )
                            ).size
                        } else {
                            @Suppress("DEPRECATION")
                            packageManager.getInstalledPackages(
                                PackageManager.MATCH_DISABLED_COMPONENTS
                            ).size
                        }
                    } catch (_: Exception) {
                        lastLoadedCount
                    }
                }
                if (lastLoadedCount >= 0 && currentCount != lastLoadedCount) {
                    lastLoadedCount = currentCount
                    loadApps()
                }
            }
        }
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
                R.id.action_live_api_check -> {
                    startActivity(Intent(this, LiveApiMonitorActivity::class.java))
                    true
                }
                R.id.action_unified_net_hub -> {
                    startActivity(Intent(this, UnifiedNetHubActivity::class.java))
                    true
                }
                R.id.action_system_storage -> {
                    startActivity(Intent(this, SystemStorageActivity::class.java))
                    true
                }
                R.id.action_wifi_share -> {
                    val options = arrayOf(
                        getString(R.string.wifi_share_choose_host),
                        getString(R.string.wifi_share_choose_client)
                    )
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.wifi_share_choose_title)
                        .setItems(options) { _, which ->
                            val target = if (which == 0) {
                                WifiShareHostActivity::class.java
                            } else {
                                WifiShareClientActivity::class.java
                            }
                            startActivity(Intent(this, target))
                        }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                    true
                }
                R.id.action_game_launcher -> {
                    startActivity(Intent(this, GameLauncherActivity::class.java))
                    true
                }
                R.id.action_merge_split -> {
                    splitBundlePickerLauncher.launch(arrayOf("*/*"))
                    true
                }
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
                R.id.action_settings -> {
                    showSettingsDialog()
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
            filterMode = when {
                checkedIds.contains(R.id.chipUserApps) -> FILTER_USER
                checkedIds.contains(R.id.chipSystemApps) -> FILTER_SYSTEM
                else -> FILTER_ALL
            }
            applyFilters()
        }
    }

    private fun loadApps() {
        binding.layoutLoading.visibility = View.VISIBLE
        binding.layoutEmpty.visibility = View.GONE
        binding.recyclerApps.visibility = View.GONE

        lifecycleScope.launch {
            val loaded = ApkUtils.loadInstalledApps(this@MainActivity)
            val rawCount = withContext(Dispatchers.IO) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        packageManager.getInstalledPackages(
                            PackageManager.PackageInfoFlags.of(
                                PackageManager.MATCH_DISABLED_COMPONENTS.toLong()
                            )
                        ).size
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getInstalledPackages(
                            PackageManager.MATCH_DISABLED_COMPONENTS
                        ).size
                    }
                } catch (_: Exception) {
                    loaded.size
                }
            }
            allApps = loaded
            lastLoadedCount = rawCount
            val userCount = loaded.count { !it.isSystemApp }
            val systemCount = loaded.count { it.isSystemApp }
            binding.chipAllApps.text = "${getString(R.string.tab_all_apps)} (${loaded.size})"
            binding.chipUserApps.text = "${getString(R.string.tab_user_apps)} ($userCount)"
            binding.chipSystemApps.text = "${getString(R.string.tab_system_apps)} ($systemCount)"
            binding.layoutLoading.visibility = View.GONE
            applyFilters()
        }
    }

    private fun applyFilters() {
        val query = searchQuery.lowercase(Locale.getDefault())
        val filtered = allApps.asSequence()
            .filter { item ->
                // When actively typing a search query, search across ALL installed apps so nothing is hidden
                if (query.isNotEmpty()) {
                    item.appName.lowercase(Locale.getDefault()).contains(query) ||
                        item.packageName.lowercase(Locale.getDefault()).contains(query)
                } else {
                    when (filterMode) {
                        FILTER_USER -> !item.isSystemApp
                        FILTER_SYSTEM -> item.isSystemApp
                        else -> true
                    }
                }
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
        dialogBinding.btnDialogShare.setOnClickListener { shareApk(info) }

        dialogBinding.btnFunctionApk.setOnClickListener {
            showApkFunctionsSheet(info)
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

    private fun showSettingsDialog() {
        pendingKeystoreUri = null
        val sb = DialogSettingsBinding.inflate(LayoutInflater.from(this))
        activeSettingsBinding = sb

        // Theme radio state
        when (AppPrefs.getThemeMode(this)) {
            AppPrefs.THEME_LIGHT -> sb.rbThemeLight.isChecked = true
            AppPrefs.THEME_AMOLED_DARK -> sb.rbThemeAmoled.isChecked = true
            else -> sb.rbThemeSystem.isChecked = true
        }

        sb.rgThemeMode.setOnCheckedChangeListener { _, checkedId ->
            val selected = when (checkedId) {
                R.id.rbThemeLight -> AppPrefs.THEME_LIGHT
                R.id.rbThemeAmoled -> AppPrefs.THEME_AMOLED_DARK
                else -> AppPrefs.THEME_SYSTEM
            }
            if (selected != AppPrefs.getThemeMode(this)) {
                AppPrefs.setThemeMode(this, selected)
            }
        }

        fun refreshKeystoreStatus() {
            if (AppPrefs.isUsingCustomKeystore(this)) {
                sb.tvKeystoreStatus.text = getString(
                    R.string.settings_keystore_custom,
                    AppPrefs.getCustomKeystoreDisplayName(this)
                )
                sb.btnResetKeystore.visibility = View.VISIBLE
            } else {
                sb.tvKeystoreStatus.setText(R.string.settings_keystore_builtin)
                sb.btnResetKeystore.visibility = View.GONE
            }
        }
        refreshKeystoreStatus()

        sb.btnPickKeystore.setOnClickListener {
            keystorePickerLauncher.launch(arrayOf("*/*"))
        }

        sb.btnSaveKeystore.setOnClickListener {
            val uri = pendingKeystoreUri ?: return@setOnClickListener
            val alias = sb.etKsAlias.text?.toString()?.trim().orEmpty()
            val storePass = sb.etKsStorePass.text?.toString().orEmpty()
            val keyPass = sb.etKsKeyPass.text?.toString().orEmpty()
            val displayName = sb.tvPickedKsName.text?.toString().orEmpty().ifBlank { "custom.jks" }

            val importResult = AppPrefs.importAndValidateKeystore(
                context = this,
                sourceUri = uri,
                displayName = displayName,
                alias = alias,
                storePassword = storePass,
                keyPassword = keyPass
            )
            importResult.onSuccess {
                Toast.makeText(this, R.string.settings_ks_saved, Toast.LENGTH_SHORT).show()
                sb.layoutCustomKsFields.visibility = View.GONE
                sb.etKsStorePass.text?.clear()
                sb.etKsKeyPass.text?.clear()
                pendingKeystoreUri = null
                refreshKeystoreStatus()
            }.onFailure { err ->
                Toast.makeText(
                    this,
                    err.localizedMessage ?: "Invalid keystore or password.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        sb.btnResetKeystore.setOnClickListener {
            AppPrefs.clearCustomKeystore(this)
            refreshKeystoreStatus()
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_title)
            .setView(sb.root)
            .setPositiveButton(R.string.action_done, null)
            .create()
        dialog.setOnDismissListener {
            activeSettingsBinding = null
            pendingKeystoreUri = null
        }
        dialog.show()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showApkFunctionsSheet(info: ExtractedApkInfo) {
        val sheet = BottomSheetDialog(this)
        val fb = BottomSheetApkFunctionsBinding.inflate(LayoutInflater.from(this))
        sheet.setContentView(fb.root)
        fb.tvFunctionSubtitle.text = info.savedFile.name

        fb.fnSignApk.setOnClickListener {
            sheet.dismiss()
            runSignApk(info)
        }
        fb.fnCloneApk.setOnClickListener {
            sheet.dismiss()
            val intent = Intent(this, AppClonerActivity::class.java).apply {
                putExtra(AppClonerActivity.EXTRA_APK_PATH, info.savedFile.absolutePath)
                putExtra(AppClonerActivity.EXTRA_APP_NAME, info.app.appName)
                putExtra(AppClonerActivity.EXTRA_PACKAGE_NAME, info.app.packageName)
                putExtra(AppClonerActivity.EXTRA_IS_SPLIT_BUNDLE, info.isBundle)
            }
            startActivity(intent)
        }
        fb.fnOptimizeApk.setOnClickListener {
            sheet.dismiss()
            runOptimizeApk(info)
        }
        fb.fnDexRedivision.setOnClickListener {
            sheet.dismiss()
            runDexRedivision(info)
        }
        fb.fnResourcesMinify.setOnClickListener {
            sheet.dismiss()
            runResourcesMinification(info)
        }
        fb.fnXmlBatchReplace.setOnClickListener {
            sheet.dismiss()
            showXmlBatchReplaceDialog(info)
        }
        fb.fnXmlTranslation.setOnClickListener {
            sheet.dismiss()
            openXmlTranslationMode(info)
        }
        fb.fnMergeSplitApk.setOnClickListener {
            sheet.dismiss()
            if (info.isBundle) {
                runMergeSplitApk(info)
            } else {
                Toast.makeText(this, R.string.merge_not_split_note, Toast.LENGTH_LONG).show()
                splitBundlePickerLauncher.launch(arrayOf("*/*"))
            }
        }
        fb.fnArscEditor.setOnClickListener {
            sheet.dismiss()
            openArscTableEditor(info)
        }
        fb.fnStaticScan.setOnClickListener {
            sheet.dismiss()
            val intent = Intent(this, StaticScanActivity::class.java).apply {
                putExtra(StaticScanActivity.EXTRA_APK_PATH, info.savedFile.absolutePath)
            }
            startActivity(intent)
        }
        fb.fnLiveApiCheck.setOnClickListener {
            sheet.dismiss()
            val intent = Intent(this, LiveApiMonitorActivity::class.java).apply {
                putExtra(LiveApiMonitorActivity.EXTRA_TARGET_PACKAGE, info.app.packageName)
            }
            startActivity(intent)
        }

        sheet.show()
    }

    private fun runMergeSplitApk(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.fn_merge_split_apk), getString(R.string.fn_merging_splits))
        lifecycleScope.launch {
            val result = SplitApkMerger.mergeBundleFileToSingleApk(
                context = this@MainActivity,
                bundleFile = info.savedFile,
                appName = info.app.appName
            )
            dismissProgressDialog()
            result.onSuccess { merged ->
                val summary = "Merged Parts: ${merged.mergedPartCount}\n" +
                    merged.partNames.take(5).joinToString(", ") +
                    if (merged.partNames.size > 5) "…" else ""
                showFunctionSuccessDialog(merged.signed, summary)
            }.onFailure { err ->
                showFunctionErrorDialog("Split Merge Failed", err.localizedMessage)
            }
        }
    }

    private fun mergeSplitBundleFromUri(uri: Uri) {
        val label = queryDisplayName(uri) ?: "bundle.apks"
        showProgressDialog(getString(R.string.fn_merge_split_apk), label)
        lifecycleScope.launch {
            val result = SplitApkMerger.mergeBundleUriToSingleApk(this@MainActivity, uri)
            dismissProgressDialog()
            result.onSuccess { merged ->
                val summary = "Merged Parts: ${merged.mergedPartCount}\n" +
                    merged.partNames.take(5).joinToString(", ") +
                    if (merged.partNames.size > 5) "…" else ""
                showFunctionSuccessDialog(merged.signed, summary)
            }.onFailure { err ->
                showFunctionErrorDialog("Split Merge Failed", err.localizedMessage)
            }
        }
    }

    private fun openArscTableEditor(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.arsc_editor_title), info.app.appName)
        lifecycleScope.launch {
            val targetResult = runCatching { resolveSingleApkForFunction(info) }
            dismissProgressDialog()
            targetResult.onSuccess { targetApk ->
                val intent = Intent(this@MainActivity, ArscEditorActivity::class.java).apply {
                    putExtra(ArscEditorActivity.EXTRA_APK_PATH, targetApk.absolutePath)
                    putExtra(ArscEditorActivity.EXTRA_APP_NAME, info.app.appName)
                }
                startActivity(intent)
            }.onFailure { err ->
                showFunctionErrorDialog("Cannot Open ARSC Editor", err.localizedMessage)
            }
        }
    }

    private suspend fun resolveSingleApkForFunction(info: ExtractedApkInfo): File = withContext(Dispatchers.IO) {
        if (!info.isBundle) return@withContext info.savedFile
        val workDir = File(cacheDir, "fn_work").apply { mkdirs() }
        ZipFile(info.savedFile).use { zip ->
            val baseEntry = zip.getEntry("base.apk")
                ?: error("base.apk not found inside split APK bundle.")
            val outFile = File(workDir, "${info.savedFile.nameWithoutExtension}_base.apk")
            if (!outFile.exists() || outFile.length() != baseEntry.size) {
                zip.getInputStream(baseEntry).use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            outFile
        }
    }

    private fun runSignApk(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.fn_sign_apk), getString(R.string.fn_signing))
        lifecycleScope.launch {
            val result = runCatching {
                val target = resolveSingleApkForFunction(info)
                ApkOptimizerUtils.signApkDirectly(this@MainActivity, target, info.app.appName).getOrThrow()
            }
            dismissProgressDialog()
            result.onSuccess { signed ->
                showFunctionSuccessDialog(signed, null)
            }.onFailure { err ->
                showFunctionErrorDialog("Sign Failed", err.localizedMessage)
            }
        }
    }

    private fun runOptimizeApk(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.fn_optimize_apk), getString(R.string.fn_optimizing))
        lifecycleScope.launch {
            val result = runCatching {
                val target = resolveSingleApkForFunction(info)
                ApkOptimizerUtils.optimizeApk(this@MainActivity, target, info.app.appName).getOrThrow()
            }
            dismissProgressDialog()
            result.onSuccess { res ->
                val diff = res.originalSizeBytes - res.optimizedSizeBytes
                val pct = if (res.originalSizeBytes > 0) (diff * 100.0 / res.originalSizeBytes) else 0.0
                val summary = "Original: ${ApkUtils.formatSizeDetailed(res.originalSizeBytes)}\n" +
                    "Optimized: ${ApkUtils.formatSizeDetailed(res.optimizedSizeBytes)} (${DecimalFormat("0.0").format(pct)}% saved)"
                showFunctionSuccessDialog(res.signed, summary)
            }.onFailure { err ->
                showFunctionErrorDialog("Optimize Failed", err.localizedMessage)
            }
        }
    }

    private fun runDexRedivision(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.fn_dex_redivision), getString(R.string.fn_redividing))
        lifecycleScope.launch {
            val result = runCatching {
                val target = resolveSingleApkForFunction(info)
                ApkOptimizerUtils.redivideDexInApk(this@MainActivity, target, info.app.appName).getOrThrow()
            }
            dismissProgressDialog()
            result.onSuccess { res ->
                val summary = "DEX Files: ${res.originalDexCount} → ${res.newDexCount}\nTotal Classes: %,d".format(res.totalClassCount)
                showFunctionSuccessDialog(res.signed, summary)
            }.onFailure { err ->
                showFunctionErrorDialog("Dex Redivision Failed", err.localizedMessage)
            }
        }
    }

    private fun runResourcesMinification(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.fn_resources_minify), getString(R.string.fn_minifying))
        lifecycleScope.launch {
            val result = runCatching {
                val target = resolveSingleApkForFunction(info)
                ApkOptimizerUtils.minifyResourcesInApk(this@MainActivity, target, info.app.appName).getOrThrow()
            }
            dismissProgressDialog()
            result.onSuccess { res ->
                val diff = res.originalSizeBytes - res.minifiedSizeBytes
                val pct = if (res.originalSizeBytes > 0) (diff * 100.0 / res.originalSizeBytes) else 0.0
                val summary = "Shortened Paths: ${res.shortenedCount}\n" +
                    "Size: ${ApkUtils.formatSizeDetailed(res.originalSizeBytes)} → ${ApkUtils.formatSizeDetailed(res.minifiedSizeBytes)} (${DecimalFormat("0.0").format(pct)}% saved)"
                showFunctionSuccessDialog(res.signed, summary)
            }.onFailure { err ->
                showFunctionErrorDialog("Minification Failed", err.localizedMessage)
            }
        }
    }

    private fun showXmlBatchReplaceDialog(info: ExtractedApkInfo) {
        val db = DialogXmlBatchReplaceBinding.inflate(LayoutInflater.from(this))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fn_xml_batch_replace)
            .setView(db.root)
            .setPositiveButton(R.string.xml_batch_apply) { _, _ ->
                val find = db.etBatchFind.text?.toString().orEmpty()
                val replace = db.etBatchReplace.text?.toString().orEmpty()
                val ignoreCase = db.cbBatchIgnoreCase.isChecked
                if (find.isEmpty()) {
                    Toast.makeText(this, "Enter text to find.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                showProgressDialog(getString(R.string.fn_xml_batch_replace), getString(R.string.fn_xml_replacing))
                lifecycleScope.launch {
                    val result = runCatching {
                        val target = resolveSingleApkForFunction(info)
                        ApkOptimizerUtils.xmlBatchReplaceInApk(
                            context = this@MainActivity,
                            sourceApk = target,
                            appName = info.app.appName,
                            findText = find,
                            replaceText = replace,
                            ignoreCase = ignoreCase
                        ).getOrThrow()
                    }
                    dismissProgressDialog()
                    result.onSuccess { res ->
                        val summary = "Modified XML Files: ${res.modifiedFilesCount}\nTotal Replacements: ${res.totalReplacements}"
                        showFunctionSuccessDialog(res.signed, summary)
                    }.onFailure { err ->
                        showFunctionErrorDialog("Batch Replace Failed", err.localizedMessage)
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun openXmlTranslationMode(info: ExtractedApkInfo) {
        showProgressDialog(getString(R.string.fn_xml_translation), info.app.appName)
        lifecycleScope.launch {
            val targetResult = runCatching { resolveSingleApkForFunction(info) }
            dismissProgressDialog()
            targetResult.onSuccess { targetApk ->
                val intent = Intent(this@MainActivity, XmlTranslationActivity::class.java).apply {
                    putExtra(XmlTranslationActivity.EXTRA_APK_PATH, targetApk.absolutePath)
                    putExtra(XmlTranslationActivity.EXTRA_APP_NAME, info.app.appName)
                }
                startActivity(intent)
            }.onFailure { err ->
                showFunctionErrorDialog("Cannot Open Translator", err.localizedMessage)
            }
        }
    }

    private fun showFunctionSuccessDialog(result: SignedApkResult, extraSummary: String?) {
        val db = DialogBuildSuccessBinding.inflate(LayoutInflater.from(this))
        db.tvBuildDetails.text = buildString {
            appendLine("File: ${result.savedFile.name}")
            if (!extraSummary.isNullOrBlank()) {
                appendLine(extraSummary)
            }
            appendLine("Size: ${ApkUtils.formatSizeDetailed(result.fileSizeBytes)}")
            appendLine("Signature: ${result.signatureScheme}")
            if (!result.backupPath.isNullOrBlank()) {
                appendLine("Backup: ${result.backupPath}")
            }
            append("Path: ${result.displayPath}")
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(db.root)
            .setCancelable(true)
            .create()

        db.btnBuildShare.setOnClickListener { shareApkFile(result.savedFile) }
        db.btnBuildInstall.setOnClickListener { installApkFile(result.savedFile) }
        db.btnBuildDone.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun showFunctionErrorDialog(title: String, message: String?) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message ?: "Operation failed.")
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    private fun shareApkFile(file: File) {
        try {
            val uri = ApkUtils.getFileProviderUri(this, file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, file.name))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_no_share_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun installApkFile(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.install_unknown_apps_title)
                .setMessage(R.string.install_unknown_apps_message)
                .setPositiveButton(R.string.action_open_settings) { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                        Toast.makeText(this, R.string.toast_no_install_app, Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return
        }
        try {
            val uri = ApkUtils.getFileProviderUri(this, file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_no_install_app, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        activeSettingsBinding = null
        dismissProgressDialog()
        super.onDestroy()
    }

    companion object {
        private const val FILTER_ALL = 0
        private const val FILTER_USER = 1
        private const val FILTER_SYSTEM = 2
    }
}
