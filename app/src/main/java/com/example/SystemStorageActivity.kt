package com.example

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ActivitySystemStorageBinding
import com.example.databinding.DialogProgressBinding
import com.example.databinding.ItemStorageEntryBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.File
import java.util.Locale

/**
 * Privileged file browser supporting Shizuku (non-root UID 2000), Root (libsu),
 * and Standard access modes for /Android/data/, /Android/obb/, and /data/app/.
 */
class SystemStorageActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySystemStorageBinding
    private lateinit var adapter: StorageEntryAdapter

    private var currentMode: StorageAccessMode = StorageAccessMode.SHIZUKU
    private var currentPath: String = DEFAULT_ANDROID_DATA
    private var clipboardPath: String? = null
    private var clipboardIsMove: Boolean = false
    private var progressDialog: AlertDialog? = null

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { reqCode, grantResult ->
        if (reqCode == PrivilegedStorageManager.SHIZUKU_PERMISSION_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                connectShizukuAndReload()
            } else {
                Toast.makeText(this, "Shizuku permission denied.", Toast.LENGTH_SHORT).show()
                updateStatusBanner()
            }
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread {
            if (currentMode == StorageAccessMode.SHIZUKU) {
                connectShizukuAndReload()
            } else {
                updateStatusBanner()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySystemStorageBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)

        applyWindowInsets()
        setupUi()
        detectBestModeAndLoad()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSystemStorage) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarStorage.updatePadding(top = sysBars.top)
            binding.recyclerStorage.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarStorage.setNavigationOnClickListener { handleBackOrFinish() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBackOrFinish()
        })

        adapter = StorageEntryAdapter(
            onClick = { entry -> onEntryClicked(entry) },
            onMoreClick = { entry -> showEntryActionsDialog(entry) }
        )
        val lm = LinearLayoutManager(this)
        binding.recyclerStorage.apply {
            layoutManager = lm
            adapter = this@SystemStorageActivity.adapter
            addItemDecoration(DividerItemDecoration(this@SystemStorageActivity, lm.orientation))
        }

        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val selected = when {
                checkedIds.contains(R.id.chipModeRoot) -> StorageAccessMode.ROOT
                checkedIds.contains(R.id.chipModeStandard) -> StorageAccessMode.STANDARD
                else -> StorageAccessMode.SHIZUKU
            }
            if (selected != currentMode) {
                currentMode = selected
                onModeSelected(selected)
            }
        }

        binding.btnStorageGrant.setOnClickListener {
            when (currentMode) {
                StorageAccessMode.SHIZUKU -> {
                    if (!PrivilegedStorageManager.isShizukuRunning()) {
                        Toast.makeText(
                            this,
                            "Start the Shizuku app first, then tap Grant.",
                            Toast.LENGTH_LONG
                        ).show()
                    } else if (!PrivilegedStorageManager.hasShizukuPermission()) {
                        PrivilegedStorageManager.requestShizukuPermission()
                    } else {
                        connectShizukuAndReload()
                    }
                }
                StorageAccessMode.ROOT -> {
                    onModeSelected(StorageAccessMode.ROOT)
                }
                StorageAccessMode.STANDARD -> {
                    binding.chipModeShizuku.isChecked = true
                }
            }
        }

        binding.chipJumpData.setOnClickListener { loadDirectory(DEFAULT_ANDROID_DATA) }
        binding.chipJumpObb.setOnClickListener { loadDirectory(DEFAULT_ANDROID_OBB) }
        binding.chipJumpDataApp.setOnClickListener { loadDirectory("/data/app") }
        binding.chipJumpDownloads.setOnClickListener {
            loadDirectory(ApkUtils.getPublicExtractorDir(this).absolutePath)
        }

        binding.btnStorageNewFolder.setOnClickListener { showCreateFolderDialog() }
        binding.btnStorageRefresh.setOnClickListener { loadDirectory(currentPath) }

        binding.btnClipboardPaste.setOnClickListener { pasteClipboardHere() }
        binding.btnClipboardClear.setOnClickListener {
            clipboardPath = null
            binding.layoutClipboardBar.visibility = View.GONE
        }
    }

    private fun detectBestModeAndLoad() {
        when {
            PrivilegedStorageManager.isShizukuRunning() -> {
                currentMode = StorageAccessMode.SHIZUKU
                binding.chipModeShizuku.isChecked = true
                if (PrivilegedStorageManager.hasShizukuPermission()) {
                    connectShizukuAndReload()
                } else {
                    updateStatusBanner()
                    loadDirectory(DEFAULT_ANDROID_DATA)
                }
            }
            else -> {
                lifecycleScope.launch {
                    val hasRoot = PrivilegedStorageManager.checkRootAvailable()
                    if (hasRoot) {
                        currentMode = StorageAccessMode.ROOT
                        binding.chipModeRoot.isChecked = true
                    } else {
                        currentMode = StorageAccessMode.SHIZUKU
                        binding.chipModeShizuku.isChecked = true
                    }
                    updateStatusBanner()
                    loadDirectory(currentPath)
                }
            }
        }
    }

    private fun onModeSelected(mode: StorageAccessMode) {
        when (mode) {
            StorageAccessMode.SHIZUKU -> {
                if (PrivilegedStorageManager.hasShizukuPermission()) {
                    connectShizukuAndReload()
                } else {
                    updateStatusBanner()
                    loadDirectory(currentPath)
                }
            }
            StorageAccessMode.ROOT -> {
                showProgressDialog(getString(R.string.storage_mode_root), "Checking root shell (libsu)…")
                lifecycleScope.launch {
                    val ok = PrivilegedStorageManager.checkRootAvailable()
                    dismissProgressDialog()
                    updateStatusBanner(rootReady = ok)
                    loadDirectory(currentPath)
                }
            }
            StorageAccessMode.STANDARD -> {
                updateStatusBanner()
                loadDirectory(currentPath)
            }
        }
    }

    private fun connectShizukuAndReload() {
        PrivilegedStorageManager.bindShizukuService { ready ->
            runOnUiThread {
                updateStatusBanner()
                if (ready) {
                    loadDirectory(currentPath)
                }
            }
        }
    }

    private fun updateStatusBanner(rootReady: Boolean? = null) {
        when (currentMode) {
            StorageAccessMode.SHIZUKU -> {
                when {
                    PrivilegedStorageManager.isShizukuServiceReady() -> {
                        binding.tvStorageStatus.setText(R.string.storage_status_shizuku_ready)
                        binding.btnStorageGrant.visibility = View.GONE
                    }
                    PrivilegedStorageManager.hasShizukuPermission() -> {
                        binding.tvStorageStatus.setText(R.string.storage_status_shizuku_ready)
                        binding.btnStorageGrant.visibility = View.VISIBLE
                        binding.btnStorageGrant.text = "Bind"
                    }
                    PrivilegedStorageManager.isShizukuRunning() -> {
                        binding.tvStorageStatus.setText(R.string.storage_status_shizuku_need_perm)
                        binding.btnStorageGrant.visibility = View.VISIBLE
                        binding.btnStorageGrant.text = getString(R.string.storage_grant_btn)
                    }
                    else -> {
                        binding.tvStorageStatus.setText(R.string.storage_status_shizuku_not_running)
                        binding.btnStorageGrant.visibility = View.VISIBLE
                        binding.btnStorageGrant.text = getString(R.string.storage_grant_btn)
                    }
                }
            }
            StorageAccessMode.ROOT -> {
                val active = rootReady ?: com.topjohnwu.superuser.Shell.isAppGrantedRoot() == true
                binding.tvStorageStatus.setText(
                    if (active) R.string.storage_status_root_ready else R.string.storage_status_root_unavailable
                )
                binding.btnStorageGrant.visibility = if (active) View.GONE else View.VISIBLE
                binding.btnStorageGrant.text = getString(R.string.storage_grant_btn)
            }
            StorageAccessMode.STANDARD -> {
                binding.tvStorageStatus.setText(R.string.storage_status_standard)
                binding.btnStorageGrant.visibility = View.GONE
            }
        }
    }

    private fun handleBackOrFinish() {
        val parent = PrivilegedStorageManager.getParentPath(currentPath)
        if (currentPath != "/" && currentPath != DEFAULT_ANDROID_DATA && currentPath != parent) {
            loadDirectory(parent)
        } else {
            finish()
        }
    }

    private fun loadDirectory(path: String) {
        currentPath = path
        binding.tvStoragePath.text = path
        binding.layoutStorageLoading.visibility = View.VISIBLE
        binding.layoutStorageEmpty.visibility = View.GONE
        binding.recyclerStorage.visibility = View.GONE

        lifecycleScope.launch {
            val result = PrivilegedStorageManager.listDirectory(currentMode, path)
            binding.layoutStorageLoading.visibility = View.GONE
            result.onSuccess { entries ->
                val list = mutableListOf<StorageFileEntry>()
                if (path != "/") {
                    list.add(
                        StorageFileEntry(
                            name = "..",
                            fullPath = PrivilegedStorageManager.getParentPath(path),
                            isDirectory = true,
                            isParentItem = true
                        )
                    )
                }
                list.addAll(entries)
                adapter.submit(list)
                binding.toolbarStorage.subtitle = getString(
                    R.string.viewer_counts,
                    entries.count { it.isDirectory },
                    entries.count { !it.isDirectory }
                )
                if (entries.isEmpty()) {
                    binding.tvStorageEmptyTitle.setText(R.string.empty_folder_title)
                    binding.tvStorageEmptySubtitle.setText(R.string.storage_empty_subtitle)
                    binding.layoutStorageEmpty.visibility = View.VISIBLE
                }
                binding.recyclerStorage.visibility = View.VISIBLE
            }.onFailure { err ->
                adapter.submit(
                    if (path != "/") {
                        listOf(
                            StorageFileEntry(
                                name = "..",
                                fullPath = PrivilegedStorageManager.getParentPath(path),
                                isDirectory = true,
                                isParentItem = true
                            )
                        )
                    } else emptyList()
                )
                binding.recyclerStorage.visibility = if (path != "/") View.VISIBLE else View.GONE
                binding.tvStorageEmptyTitle.setText(R.string.storage_empty_title)
                binding.tvStorageEmptySubtitle.text = err.localizedMessage
                    ?: getString(R.string.storage_empty_subtitle)
                binding.layoutStorageEmpty.visibility = View.VISIBLE
            }
        }
    }

    private fun onEntryClicked(entry: StorageFileEntry) {
        if (entry.isParentItem || entry.isDirectory) {
            loadDirectory(entry.fullPath)
            return
        }
        val lower = entry.name.lowercase(Locale.ROOT)
        if (lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk")) {
            openApkFromSystemStorage(entry)
        } else {
            showEntryActionsDialog(entry)
        }
    }

    private fun showEntryActionsDialog(entry: StorageFileEntry) {
        if (entry.isParentItem) return
        val actions = mutableListOf<String>()
        val isApk = !entry.isDirectory && entry.name.lowercase(Locale.ROOT).let {
            it.endsWith(".apk") || it.endsWith(".apks") || it.endsWith(".xapk")
        }
        val isText = !entry.isDirectory && AxmlUtils.hasKnownTextExtension(entry.name)

        if (isApk) actions.add(getString(R.string.storage_open_apk))
        if (isText) actions.add(getString(R.string.storage_edit_text))
        actions.add(getString(R.string.storage_copy))
        actions.add(getString(R.string.storage_cut))
        actions.add(getString(R.string.storage_export_downloads))
        actions.add(getString(R.string.storage_rename))
        actions.add(getString(R.string.storage_delete))

        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(actions.toTypedArray()) { _, idx ->
                when (actions[idx]) {
                    getString(R.string.storage_open_apk) -> openApkFromSystemStorage(entry)
                    getString(R.string.storage_edit_text) -> openTextFileInEditor(entry)
                    getString(R.string.storage_copy) -> stageClipboard(entry.fullPath, isMove = false)
                    getString(R.string.storage_cut) -> stageClipboard(entry.fullPath, isMove = true)
                    getString(R.string.storage_export_downloads) -> exportToDownloads(entry)
                    getString(R.string.storage_rename) -> showRenameDialog(entry)
                    getString(R.string.storage_delete) -> confirmDelete(entry)
                }
            }
            .show()
    }

    private fun stageClipboard(path: String, isMove: Boolean) {
        clipboardPath = path
        clipboardIsMove = isMove
        val actionLabel = if (isMove) getString(R.string.storage_cut) else getString(R.string.storage_copy)
        binding.tvClipboardInfo.text = getString(
            R.string.storage_clipboard_ready,
            actionLabel,
            path.substringAfterLast('/')
        )
        binding.layoutClipboardBar.visibility = View.VISIBLE
    }

    private fun pasteClipboardHere() {
        val src = clipboardPath ?: return
        showProgressDialog(
            title = if (clipboardIsMove) "Moving…" else "Copying…",
            subtitle = src.substringAfterLast('/')
        )
        lifecycleScope.launch {
            val res = PrivilegedStorageManager.copyOrMove(currentMode, src, currentPath, clipboardIsMove)
            dismissProgressDialog()
            res.onSuccess {
                Toast.makeText(this@SystemStorageActivity, "Saved to $it", Toast.LENGTH_SHORT).show()
                if (clipboardIsMove) {
                    clipboardPath = null
                    binding.layoutClipboardBar.visibility = View.GONE
                }
                loadDirectory(currentPath)
            }.onFailure { err ->
                Toast.makeText(
                    this@SystemStorageActivity,
                    err.localizedMessage ?: "Paste failed.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun exportToDownloads(entry: StorageFileEntry) {
        showProgressDialog("Exporting…", entry.name)
        lifecycleScope.launch {
            val res = PrivilegedStorageManager.exportToPublicDownloads(this@SystemStorageActivity, currentMode, entry.fullPath)
            dismissProgressDialog()
            res.onSuccess { saved ->
                Toast.makeText(
                    this@SystemStorageActivity,
                    getString(R.string.toast_extracted_to, saved),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@SystemStorageActivity,
                    err.localizedMessage ?: "Export failed.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openApkFromSystemStorage(entry: StorageFileEntry) {
        showProgressDialog("Staging APK…", entry.name)
        lifecycleScope.launch {
            val res = PrivilegedStorageManager.copyToCache(this@SystemStorageActivity, currentMode, entry.fullPath)
            dismissProgressDialog()
            res.onSuccess { staged ->
                val intent = Intent(this@SystemStorageActivity, ApkViewerActivity::class.java).apply {
                    putExtra(ApkViewerActivity.EXTRA_APK_PATH, staged.absolutePath)
                    putExtra(ApkViewerActivity.EXTRA_APP_NAME, staged.nameWithoutExtension)
                    putExtra(
                        ApkViewerActivity.EXTRA_IS_BUNDLE,
                        entry.name.endsWith(".apks", true) || entry.name.endsWith(".xapk", true)
                    )
                }
                startActivity(intent)
            }.onFailure { err ->
                Toast.makeText(
                    this@SystemStorageActivity,
                    err.localizedMessage ?: "Cannot stage APK.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openTextFileInEditor(entry: StorageFileEntry) {
        showProgressDialog("Loading file…", entry.name)
        lifecycleScope.launch {
            val res = PrivilegedStorageManager.copyToCache(this@SystemStorageActivity, currentMode, entry.fullPath)
            dismissProgressDialog()
            res.onSuccess { staged ->
                val intent = Intent(this@SystemStorageActivity, CodeEditorActivity::class.java).apply {
                    putExtra(CodeEditorActivity.EXTRA_APK_PATH, staged.absolutePath)
                    putExtra(CodeEditorActivity.EXTRA_APP_NAME, entry.name)
                    putExtra(CodeEditorActivity.EXTRA_ENTRY_PATH, entry.fullPath)
                    putExtra(CodeEditorActivity.EXTRA_MODE, CodeEditorActivity.MODE_TEXT)
                    putExtra(CodeEditorActivity.EXTRA_CONTENT_FILE_PATH, staged.absolutePath)
                    putExtra(CodeEditorActivity.EXTRA_DISPLAY_TITLE, entry.name)
                }
                startActivity(intent)
            }.onFailure { err ->
                Toast.makeText(
                    this@SystemStorageActivity,
                    err.localizedMessage ?: "Cannot open file.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showCreateFolderDialog() {
        val input = TextInputEditText(this).apply {
            hint = getString(R.string.storage_new_folder_hint)
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.storage_new_folder)
            .setView(input)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    val res = PrivilegedStorageManager.createDirectory(currentMode, currentPath, name)
                    res.onSuccess {
                        loadDirectory(currentPath)
                    }.onFailure { err ->
                        Toast.makeText(
                            this@SystemStorageActivity,
                            err.localizedMessage ?: "Failed to create folder.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showRenameDialog(entry: StorageFileEntry) {
        val input = TextInputEditText(this).apply {
            hint = getString(R.string.storage_rename_hint)
            setText(entry.name)
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.storage_rename)
            .setView(input)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isEmpty() || newName == entry.name) return@setPositiveButton
                lifecycleScope.launch {
                    val res = PrivilegedStorageManager.renameEntry(currentMode, entry.fullPath, newName)
                    res.onSuccess {
                        loadDirectory(currentPath)
                    }.onFailure { err ->
                        Toast.makeText(
                            this@SystemStorageActivity,
                            err.localizedMessage ?: "Rename failed.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun confirmDelete(entry: StorageFileEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.storage_delete_confirm_title)
            .setMessage(getString(R.string.storage_delete_confirm_msg, entry.name))
            .setPositiveButton(R.string.storage_delete) { _, _ ->
                lifecycleScope.launch {
                    val res = PrivilegedStorageManager.deleteEntry(currentMode, entry.fullPath)
                    res.onSuccess {
                        loadDirectory(currentPath)
                    }.onFailure { err ->
                        Toast.makeText(
                            this@SystemStorageActivity,
                            err.localizedMessage ?: "Delete failed.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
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
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        dismissProgressDialog()
        super.onDestroy()
    }

    private class StorageEntryAdapter(
        private val onClick: (StorageFileEntry) -> Unit,
        private val onMoreClick: (StorageFileEntry) -> Unit
    ) : RecyclerView.Adapter<StorageEntryAdapter.ViewHolder>() {

        private var items: List<StorageFileEntry> = emptyList()

        fun submit(newItems: List<StorageFileEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemStorageEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ViewHolder(private val b: ItemStorageEntryBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: StorageFileEntry) {
                val ctx = b.root.context
                b.tvStorageName.text = item.name
                val iconRes: Int
                val tintRes: Int
                when {
                    item.isParentItem -> {
                        iconRes = R.drawable.ic_folder_up
                        tintRes = R.color.md_theme_primary
                        b.tvStorageMeta.text = ctx.getString(R.string.parent_directory_subtitle)
                        b.btnStorageMore.visibility = View.GONE
                    }
                    item.isDirectory -> {
                        iconRes = R.drawable.ic_folder
                        tintRes = R.color.file_folder
                        b.tvStorageMeta.text = listOf(item.permissions, item.modifiedText)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                        b.btnStorageMore.visibility = View.VISIBLE
                    }
                    else -> {
                        val lower = item.name.lowercase(Locale.ROOT)
                        when {
                            lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk") -> {
                                iconRes = R.drawable.ic_file_archive
                                tintRes = R.color.file_archive
                            }
                            lower.endsWith(".xml") -> {
                                iconRes = R.drawable.ic_file_xml
                                tintRes = R.color.file_xml
                            }
                            lower.endsWith(".dex") -> {
                                iconRes = R.drawable.ic_file_dex
                                tintRes = R.color.file_dex
                            }
                            else -> {
                                iconRes = R.drawable.ic_file_text
                                tintRes = R.color.file_text
                            }
                        }
                        b.tvStorageMeta.text = listOf(
                            ApkUtils.formatEntrySize(item.sizeBytes),
                            item.permissions,
                            item.modifiedText
                        ).filter { it.isNotBlank() }.joinToString(" · ")
                        b.btnStorageMore.visibility = View.VISIBLE
                    }
                }
                b.ivStorageIcon.setImageResource(iconRes)
                b.ivStorageIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, tintRes))
                b.root.setOnClickListener { onClick(item) }
                b.btnStorageMore.setOnClickListener { onMoreClick(item) }
            }
        }
    }

    companion object {
        private val DEFAULT_ANDROID_DATA = File(Environment.getExternalStorageDirectory(), "Android/data").absolutePath
        private val DEFAULT_ANDROID_OBB = File(Environment.getExternalStorageDirectory(), "Android/obb").absolutePath
    }
}
