package com.example

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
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
import com.example.databinding.ActivityApkViewerBinding
import com.example.databinding.BottomSheetZipEntryBinding
import com.example.databinding.DialogBinaryInfoBinding
import com.example.databinding.DialogImagePreviewBinding
import com.example.databinding.DialogProgressBinding
import com.example.databinding.DialogZipPropertiesBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DecimalFormat
import java.util.Locale
import java.util.zip.ZipFile

class ApkViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApkViewerBinding
    private lateinit var zipAdapter: ZipItemAdapter

    private var apkPath: String = ""
    private var appName: String = ""
    private var isBundle: Boolean = false

    private var directoryMap: Map<String, List<ZipItemEntry>> = emptyMap()
    private var currentPath: String = ""
    private var filterQuery: String = ""
    private var progressDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityApkViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "APK" }
        isBundle = intent.getBooleanExtra(EXTRA_IS_BUNDLE, false) ||
            apkPath.lowercase(Locale.ROOT).endsWith(".apks")

        if (apkPath.isBlank() || !File(apkPath).exists()) {
            Toast.makeText(
                this,
                getString(R.string.toast_extract_failed, "Archive file not found"),
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        applyWindowInsets()
        setupToolbar()
        setupRecyclerView()
        setupFilter()
        setupBackNavigation()
        loadArchive()
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.recyclerZipEntries.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootViewer) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarViewer.updatePadding(top = sysBars.top)
            binding.recyclerZipEntries.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbarViewer.title = File(apkPath).name
        binding.tvArchiveBadge.text = if (isBundle) "APKS" else "APK"

        binding.toolbarViewer.setNavigationOnClickListener {
            handleNavigateUpOrFinish()
        }

        binding.toolbarViewer.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_extract_all -> {
                    extractEntireArchive()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupRecyclerView() {
        zipAdapter = ZipItemAdapter(
            onEntryClick = { entry ->
                when {
                    entry.isParentItem -> navigateToParent()
                    entry.isDirectory -> navigateInto(entry.fullPath)
                    else -> openEntrySmartly(entry)
                }
            },
            onEntryLongClick = { entry ->
                if (!entry.isParentItem) {
                    showEntryBottomSheet(entry)
                }
            }
        )
        val layoutMgr = LinearLayoutManager(this)
        binding.recyclerZipEntries.apply {
            layoutManager = layoutMgr
            adapter = zipAdapter
            addItemDecoration(DividerItemDecoration(this@ApkViewerActivity, layoutMgr.orientation))
        }
    }

    private fun setupFilter() {
        binding.etFilterFiles.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString().orEmpty().trim()
                binding.btnClearFileFilter.visibility =
                    if (filterQuery.isNotEmpty()) View.VISIBLE else View.GONE
                renderCurrentDirectory()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        binding.btnClearFileFilter.setOnClickListener {
            binding.etFilterFiles.text?.clear()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleNavigateUpOrFinish()
            }
        })
    }

    private fun handleNavigateUpOrFinish() {
        if (currentPath.isNotEmpty()) {
            navigateToParent()
        } else {
            finish()
        }
    }

    private fun navigateInto(dirPath: String) {
        currentPath = dirPath
        if (filterQuery.isNotEmpty()) {
            binding.etFilterFiles.text?.clear()
        } else {
            renderCurrentDirectory()
        }
    }

    private fun navigateToParent() {
        val trimmed = currentPath.trimEnd('/')
        val lastSlash = trimmed.lastIndexOf('/')
        currentPath = if (lastSlash >= 0) trimmed.substring(0, lastSlash + 1) else ""
        if (filterQuery.isNotEmpty()) {
            binding.etFilterFiles.text?.clear()
        } else {
            renderCurrentDirectory()
        }
    }

    private fun loadArchive() {
        binding.layoutViewerLoading.visibility = View.VISIBLE
        binding.recyclerZipEntries.visibility = View.GONE
        binding.layoutViewerEmpty.visibility = View.GONE

        lifecycleScope.launch {
            val result = ApkUtils.buildZipTree(apkPath)
            binding.layoutViewerLoading.visibility = View.GONE
            result.onSuccess { map ->
                directoryMap = map
                currentPath = ""
                renderCurrentDirectory()
            }.onFailure { err ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Failed to open archive"),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun renderCurrentDirectory() {
        val rawEntries = directoryMap[currentPath].orEmpty()
        val query = filterQuery.lowercase(Locale.getDefault())
        val filtered = if (query.isEmpty()) {
            rawEntries
        } else {
            rawEntries.filter { it.name.lowercase(Locale.getDefault()).contains(query) }
        }

        val folderCount = filtered.count { it.isDirectory }
        val fileCount = filtered.count { !it.isDirectory }

        binding.toolbarViewer.subtitle = getString(R.string.viewer_counts, folderCount, fileCount)
        binding.tvCurrentPath.text = if (currentPath.isEmpty()) "/" else "/$currentPath"

        val displayList = mutableListOf<ZipItemEntry>()
        if (currentPath.isNotEmpty()) {
            displayList.add(
                ZipItemEntry(
                    name = getString(R.string.parent_directory),
                    fullPath = "..",
                    isDirectory = true,
                    isParentItem = true
                )
            )
        }
        displayList.addAll(filtered)

        zipAdapter.submitList(displayList) {
            if (displayList.isNotEmpty()) {
                binding.recyclerZipEntries.scrollToPosition(0)
            }
        }

        val showEmpty = filtered.isEmpty()
        binding.layoutViewerEmpty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        binding.recyclerZipEntries.visibility = if (showEmpty) View.GONE else View.VISIBLE
    }

    /**
     * Smart File-Type Routing:
     * 1. Nested .apk -> open recursively inside ApkViewerActivity
     * 2. .dex -> extract to cache and open DexBrowserActivity (dexlib2 package/class tree -> Smali)
     * 3. Compiled Binary XML (magic 0x00080003) -> decode AXML -> open in Sora-Editor
     * 4. Images (.png/.jpg/.webp/.gif/.bmp) -> Image Preview Dialog
     * 5. Plain text files (no null bytes in first 512B) -> open directly in Sora-Editor
     * 6. Other binary files (.so, .arsc, null bytes) -> Binary / Hex Info Dialog (never garbage text!)
     */
    private fun openEntrySmartly(entry: ZipItemEntry) {
        val lowerName = entry.name.lowercase(Locale.ROOT)
        if (lowerName.endsWith(".apk")) {
            openNestedApk(entry)
            return
        }

        showProgressDialog(getString(R.string.axml_decoding), entry.name)
        lifecycleScope.launch {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    ZipFile(File(apkPath)).use { zip ->
                        val ze = zip.getEntry(entry.fullPath)
                            ?: error("Entry not found: ${entry.fullPath}")
                        // Safety cap for huge files so we don't OOM when inspecting magic header
                        if (entry.size > 12 * 1024 * 1024 && !AxmlUtils.isDexFile(entry.name)) {
                            zip.getInputStream(ze).use { input ->
                                val preview = ByteArray(minOf(entry.size, 1024L).toInt())
                                input.read(preview)
                                preview to true
                            }
                        } else {
                            zip.getInputStream(ze).use { it.readBytes() } to false
                        }
                    }
                }
            }

            dismissProgressDialog()
            readResult.onFailure { err ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Read failed"),
                    Toast.LENGTH_LONG
                ).show()
            }.onSuccess { (bytes, truncatedLargeFile) ->
                when {
                    // 1. DEX files -> DexBrowserActivity (dexlib2)
                    AxmlUtils.isDexFile(entry.name, bytes) -> {
                        val dexDir = File(cacheDir, "dex_cache").apply { mkdirs() }
                        val dexFile = File(dexDir, "${ApkUtils.sanitizeFileName(appName)}_${ApkUtils.sanitizeFileName(entry.name)}")
                        withContext(Dispatchers.IO) { dexFile.writeBytes(bytes) }
                        val intent = Intent(this@ApkViewerActivity, DexBrowserActivity::class.java).apply {
                            putExtra(DexBrowserActivity.EXTRA_APK_PATH, apkPath)
                            putExtra(DexBrowserActivity.EXTRA_APP_NAME, appName)
                            putExtra(DexBrowserActivity.EXTRA_DEX_ENTRY_PATH, entry.fullPath)
                            putExtra(DexBrowserActivity.EXTRA_DEX_FILE_PATH, dexFile.absolutePath)
                        }
                        startActivity(intent)
                    }

                    // 2. Compiled Binary XML (AXML magic 0x00080003)
                    AxmlUtils.isBinaryXml(bytes) -> {
                        if (truncatedLargeFile) {
                            showBinaryHexDialog(entry, bytes)
                            return@onSuccess
                        }
                        val decodedResult = withContext(Dispatchers.IO) {
                            AxmlUtils.decodeBinaryXml(bytes)
                        }
                        decodedResult.onSuccess { decodedXml ->
                            val bufDir = File(cacheDir, "editor_buffers").apply { mkdirs() }
                            val textFile = File(bufDir, "axml_${System.nanoTime()}.xml")
                            val rawBinFile = File(bufDir, "axml_raw_${System.nanoTime()}.bin")
                            withContext(Dispatchers.IO) {
                                textFile.writeText(decodedXml, Charsets.UTF_8)
                                rawBinFile.writeBytes(bytes)
                            }
                            launchCodeEditor(
                                entry = entry,
                                mode = CodeEditorActivity.MODE_AXML,
                                contentFile = textFile,
                                originalBinaryFile = rawBinFile
                            )
                        }.onFailure {
                            showBinaryHexDialog(entry, bytes)
                        }
                    }

                    // 3. Images -> Image Preview Dialog
                    AxmlUtils.isImageFile(entry.name) && !truncatedLargeFile -> {
                        showImagePreviewDialog(entry, bytes)
                    }

                    // 4. Non-editable Binary files (null bytes in first 512 bytes)
                    truncatedLargeFile || AxmlUtils.isLikelyBinary(bytes) -> {
                        showBinaryHexDialog(entry, bytes)
                    }

                    // 5. Plain Text files -> Sora-Editor directly
                    AxmlUtils.hasKnownTextExtension(entry.name) || !AxmlUtils.isLikelyBinary(bytes) -> {
                        val bufDir = File(cacheDir, "editor_buffers").apply { mkdirs() }
                        val textFile = File(bufDir, "txt_${System.nanoTime()}_${ApkUtils.sanitizeFileName(entry.name)}")
                        withContext(Dispatchers.IO) {
                            textFile.writeText(String(bytes, Charsets.UTF_8), Charsets.UTF_8)
                        }
                        launchCodeEditor(
                            entry = entry,
                            mode = CodeEditorActivity.MODE_TEXT,
                            contentFile = textFile,
                            originalBinaryFile = null
                        )
                    }
                }
            }
        }
    }

    private fun launchCodeEditor(
        entry: ZipItemEntry,
        mode: String,
        contentFile: File,
        originalBinaryFile: File?
    ) {
        val intent = Intent(this, CodeEditorActivity::class.java).apply {
            putExtra(CodeEditorActivity.EXTRA_APK_PATH, apkPath)
            putExtra(CodeEditorActivity.EXTRA_APP_NAME, appName)
            putExtra(CodeEditorActivity.EXTRA_ENTRY_PATH, entry.fullPath)
            putExtra(CodeEditorActivity.EXTRA_MODE, mode)
            putExtra(CodeEditorActivity.EXTRA_CONTENT_FILE_PATH, contentFile.absolutePath)
            putExtra(CodeEditorActivity.EXTRA_ORIGINAL_BINARY_PATH, originalBinaryFile?.absolutePath.orEmpty())
            putExtra(CodeEditorActivity.EXTRA_DISPLAY_TITLE, entry.name)
        }
        startActivity(intent)
    }

    private fun showImagePreviewDialog(entry: ZipItemEntry, bytes: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bitmap == null) {
            showBinaryHexDialog(entry, bytes)
            return
        }
        val ib = DialogImagePreviewBinding.inflate(LayoutInflater.from(this))
        ib.ivPreviewImage.setImageBitmap(bitmap)
        ib.tvImageMeta.text = "${entry.name} · ${bitmap.width}×${bitmap.height} px · ${ApkUtils.formatEntrySize(entry.size)}"

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.image_preview_title)
            .setView(ib.root)
            .setPositiveButton(R.string.action_extract_file) { _, _ -> extractSingleOrFolder(entry) }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showBinaryHexDialog(entry: ZipItemEntry, bytes: ByteArray) {
        val bb = DialogBinaryInfoBinding.inflate(LayoutInflater.from(this))
        val magic = AxmlUtils.detectMagicFormat(bytes)
        bb.tvBinaryMeta.text = buildString {
            appendLine("File: ${entry.name}")
            appendLine("Format: $magic")
            appendLine("Size: ${ApkUtils.formatSizeDetailed(entry.size)}")
            appendLine("Compressed: ${ApkUtils.formatSizeDetailed(entry.compressedSize)}")
            append("CRC32: ${ApkUtils.formatCrc32(entry.crc)}")
        }
        bb.tvHexDump.text = ApkSignerUtils.formatHexDump(bytes, 512)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.binary_info_title)
            .setView(bb.root)
            .setPositiveButton(R.string.action_extract_file) { _, _ -> extractSingleOrFolder(entry) }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showEntryBottomSheet(entry: ZipItemEntry) {
        val sheetDialog = BottomSheetDialog(this)
        val sheetBinding = BottomSheetZipEntryBinding.inflate(LayoutInflater.from(this))
        sheetDialog.setContentView(sheetBinding.root)

        val (iconRes, tintRes) = ZipItemAdapter.resolveIconAndTint(entry)
        sheetBinding.ivSheetIcon.setImageResource(iconRes)
        sheetBinding.ivSheetIcon.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, tintRes))
        sheetBinding.tvSheetName.text = entry.name
        sheetBinding.tvSheetPath.text = entry.fullPath

        sheetBinding.tvOptionExtractLabel.setText(
            if (entry.isDirectory) R.string.action_extract_folder else R.string.action_extract_file
        )

        val isNestedApk = !entry.isDirectory && entry.name.lowercase(Locale.ROOT).endsWith(".apk")
        sheetBinding.optionInspectNestedApk.visibility = if (isNestedApk) View.VISIBLE else View.GONE
        sheetBinding.optionInspectNestedApk.setOnClickListener {
            sheetDialog.dismiss()
            openNestedApk(entry)
        }

        val showOpenSmart = !entry.isDirectory && !isNestedApk
        sheetBinding.optionOpenSmart.visibility = if (showOpenSmart) View.VISIBLE else View.GONE
        sheetBinding.optionOpenSmart.setOnClickListener {
            sheetDialog.dismiss()
            openEntrySmartly(entry)
        }

        sheetBinding.optionExtract.setOnClickListener {
            sheetDialog.dismiss()
            extractSingleOrFolder(entry)
        }

        sheetBinding.optionProperties.setOnClickListener {
            sheetDialog.dismiss()
            showPropertiesDialog(entry)
        }

        sheetDialog.show()
    }

    private fun openNestedApk(entry: ZipItemEntry) {
        showProgressDialog(getString(R.string.extract_entry_title), entry.name)
        lifecycleScope.launch {
            val result = ApkUtils.extractNestedApkToCache(this@ApkViewerActivity, apkPath, entry.fullPath)
            dismissProgressDialog()
            result.onSuccess { nestedFile ->
                val intent = Intent(this@ApkViewerActivity, ApkViewerActivity::class.java).apply {
                    putExtra(EXTRA_APK_PATH, nestedFile.absolutePath)
                    putExtra(EXTRA_APP_NAME, "${appName}_${nestedFile.nameWithoutExtension}")
                    putExtra(EXTRA_IS_BUNDLE, false)
                }
                startActivity(intent)
            }.onFailure { err ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Failed to open APK"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun extractSingleOrFolder(entry: ZipItemEntry) {
        showProgressDialog(getString(R.string.extract_entry_title), entry.name)
        lifecycleScope.launch {
            val result = ApkUtils.extractEntry(this@ApkViewerActivity, apkPath, appName, entry)
            dismissProgressDialog()
            result.onSuccess { savedPath ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extracted_to, savedPath),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Unknown error"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun extractEntireArchive() {
        showProgressDialog(getString(R.string.extract_all_title), File(apkPath).name)
        lifecycleScope.launch {
            val result = ApkUtils.extractAll(this@ApkViewerActivity, apkPath, appName)
            dismissProgressDialog()
            result.onSuccess { savedDir ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extracted_to, savedDir),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@ApkViewerActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Unknown error"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showPropertiesDialog(entry: ZipItemEntry) {
        val pb = DialogZipPropertiesBinding.inflate(LayoutInflater.from(this))
        val ratioText = if (!entry.isDirectory && entry.size > 0L) {
            val pct = (1.0 - (entry.compressedSize.toDouble() / entry.size.toDouble())) * 100.0
            "${DecimalFormat("0.0").format(pct.coerceAtLeast(0.0))}%"
        } else {
            "—"
        }

        val lines = buildString {
            appendLine("${getString(R.string.prop_name)}: ${entry.name}")
            appendLine("${getString(R.string.prop_path)}: ${entry.fullPath}")
            appendLine(
                "${getString(R.string.prop_type)}: ${
                    getString(if (entry.isDirectory) R.string.prop_type_folder else R.string.prop_type_file)
                }"
            )
            if (entry.isDirectory) {
                appendLine("Items: ${entry.childCount}")
            } else {
                appendLine("${getString(R.string.prop_compressed_size)}: ${ApkUtils.formatSizeDetailed(entry.compressedSize)}")
                appendLine("${getString(R.string.prop_uncompressed_size)}: ${ApkUtils.formatSizeDetailed(entry.size)}")
                appendLine("${getString(R.string.prop_ratio)}: $ratioText")
                appendLine("${getString(R.string.prop_method)}: ${ApkUtils.formatCompressionMethod(entry.method)}")
                appendLine("${getString(R.string.prop_crc32)}: ${ApkUtils.formatCrc32(entry.crc)}")
            }
            append("${getString(R.string.prop_modified)}: ${ApkUtils.formatDate(entry.lastModified)}")
        }
        pb.tvPropertiesBody.text = lines

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.properties_title)
            .setView(pb.root)
            .setPositiveButton(R.string.action_close, null)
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
        dismissProgressDialog()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_IS_BUNDLE = "extra_is_bundle"
    }
}
