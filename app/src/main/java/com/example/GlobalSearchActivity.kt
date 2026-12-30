package com.example

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.databinding.ActivityGlobalSearchBinding
import com.example.databinding.DialogProgressBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

class GlobalSearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGlobalSearchBinding
    private lateinit var adapter: SearchResultAdapter

    private var apkPath: String = ""
    private var appName: String = ""
    private var lastQuery: String = ""
    private var allResults: List<GlobalSearchResult> = emptyList()
    private var searchJob: Job? = null
    private var progressDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityGlobalSearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "App" }

        applyWindowInsets()
        setupToolbar()
        setupRecyclerView()
        setupSearchControls()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootGlobalSearch) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarGlobalSearch.updatePadding(top = sysBars.top)
            binding.recyclerSearchResults.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbarGlobalSearch.subtitle = appName
        binding.toolbarGlobalSearch.setNavigationOnClickListener { finish() }
    }

    private fun setupRecyclerView() {
        adapter = SearchResultAdapter { result -> openSearchResult(result) }
        binding.recyclerSearchResults.layoutManager = LinearLayoutManager(this)
        binding.recyclerSearchResults.adapter = adapter
    }

    private fun setupSearchControls() {
        binding.btnRunGlobalSearch.setOnClickListener { executeGlobalSearch() }
        binding.etGlobalQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                executeGlobalSearch()
                true
            } else {
                false
            }
        }
        binding.chipGroupSearchFilter.setOnCheckedStateChangeListener { _, _ ->
            applyCategoryFilter()
        }
    }

    private fun executeGlobalSearch() {
        val query = binding.etGlobalQuery.text?.toString()?.trim().orEmpty()
        if (query.length < 2) {
            Toast.makeText(this, R.string.global_search_prompt, Toast.LENGTH_SHORT).show()
            return
        }

        val srcFile = File(apkPath)
        if (!srcFile.exists()) {
            Toast.makeText(this, getString(R.string.toast_extract_failed, "APK not found"), Toast.LENGTH_SHORT).show()
            return
        }

        lastQuery = query
        searchJob?.cancel()
        binding.layoutSearchLoading.visibility = View.VISIBLE
        binding.tvSearchStatus.visibility = View.GONE
        adapter.submitList(emptyList())

        searchJob = lifecycleScope.launch {
            val found = runScan(srcFile, query)
            allResults = found
            binding.layoutSearchLoading.visibility = View.GONE
            applyCategoryFilter()
        }
    }

    private suspend fun runScan(sourceFile: File, query: String): List<GlobalSearchResult> =
        withContext(Dispatchers.IO) {
            val results = mutableListOf<GlobalSearchResult>()
            val qLower = query.lowercase(Locale.getDefault())
            val workDir = File(cacheDir, "search_work").apply { mkdirs() }

            // Handle .apks bundles by extracting base.apk into cache first
            val targetApk = if (sourceFile.name.lowercase(Locale.ROOT).endsWith(".apks")) {
                extractBaseApkFromBundle(sourceFile, workDir) ?: return@withContext emptyList()
            } else {
                sourceFile
            }

            try {
                ZipFile(targetApk).use { zip ->
                    val entries = zip.entries()
                    val dexEntries = mutableListOf<String>()

                    while (entries.hasMoreElements() && results.size < MAX_TOTAL_RESULTS) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val name = entry.name
                        val lower = name.lowercase(Locale.ROOT)

                        if (lower.endsWith(".dex") && !lower.contains('/')) {
                            dexEntries.add(name)
                            continue
                        }

                        // Skip large files (> 2 MB) or non-text/non-xml binary entries
                        if (entry.size > 2L * 1024L * 1024L) continue
                        if (!lower.endsWith(".xml") && !AxmlUtils.hasKnownTextExtension(name)) continue

                        val bytes = try {
                            zip.getInputStream(entry).use { it.readBytes() }
                        } catch (_: Exception) {
                            continue
                        }

                        val isAxml = AxmlUtils.isBinaryXml(bytes)
                        val textContent: String = if (isAxml) {
                            AxmlUtils.decodeBinaryXml(bytes).getOrNull() ?: continue
                        } else {
                            if (AxmlUtils.isLikelyBinary(bytes)) continue
                            bytes.toString(Charsets.UTF_8)
                        }

                        val lines = textContent.lineSequence()
                        var lineNum = 0
                        var hitsInFile = 0
                        for (line in lines) {
                            lineNum++
                            if (line.lowercase(Locale.getDefault()).contains(qLower)) {
                                hitsInFile++
                                results.add(
                                    GlobalSearchResult(
                                        id = "file:$name:$lineNum",
                                        type = if (isAxml || lower.endsWith(".xml")) SearchResultType.XML else SearchResultType.FILE,
                                        title = name,
                                        snippet = "Line $lineNum: ${line.trim().take(140)}",
                                        entryPath = name
                                    )
                                )
                                if (hitsInFile >= 5 || results.size >= MAX_TOTAL_RESULTS) break
                            }
                        }
                    }

                    // Scan all classes*.dex files using dexlib2
                    for (dexName in dexEntries.sorted()) {
                        if (results.size >= MAX_TOTAL_RESULTS) break
                        val dexEntry = zip.getEntry(dexName) ?: continue
                        val tempDex = File(workDir, "scan_${dexName.replace('/', '_')}")
                        try {
                            zip.getInputStream(dexEntry).use { input ->
                                tempDex.outputStream().use { output -> input.copyTo(output) }
                            }
                            val remaining = (MAX_TOTAL_RESULTS - results.size).coerceAtLeast(1)
                            val dexHits = DexUtils.searchDex(tempDex, query, maxHits = remaining)
                            for ((idx, hit) in dexHits.withIndex()) {
                                val readableClass = hit.classDescriptor
                                    .removePrefix("L")
                                    .removeSuffix(";")
                                    .replace('/', '.')
                                val resultType = when (hit.kind) {
                                    "STRING" -> SearchResultType.STRING
                                    "METHOD" -> SearchResultType.METHOD
                                    else -> SearchResultType.CLASS
                                }
                                results.add(
                                    GlobalSearchResult(
                                        id = "dex:$dexName:${hit.classDescriptor}:${hit.kind}:$idx",
                                        type = resultType,
                                        title = "$dexName → $readableClass",
                                        snippet = hit.snippet,
                                        entryPath = dexName,
                                        classDescriptor = hit.classDescriptor
                                    )
                                )
                            }
                        } finally {
                            tempDex.delete()
                        }
                    }
                }
            } catch (_: Exception) {
                // Return partial results collected before error
            }
            results
        }

    private fun applyCategoryFilter() {
        val checkedId = binding.chipGroupSearchFilter.checkedChipId
        val filtered = when (checkedId) {
            R.id.chipSearchFiles -> allResults.filter {
                it.type == SearchResultType.FILE || it.type == SearchResultType.XML
            }
            R.id.chipSearchStrings -> allResults.filter { it.type == SearchResultType.STRING }
            R.id.chipSearchMethods -> allResults.filter {
                it.type == SearchResultType.METHOD || it.type == SearchResultType.CLASS
            }
            else -> allResults
        }

        adapter.submitList(filtered)
        binding.toolbarGlobalSearch.subtitle = if (lastQuery.isBlank()) {
            appName
        } else {
            "$appName · ${filtered.size} matches"
        }

        if (filtered.isEmpty()) {
            binding.tvSearchStatus.text = if (lastQuery.isBlank()) {
                getString(R.string.global_search_prompt)
            } else {
                getString(R.string.global_search_no_results, lastQuery)
            }
            binding.tvSearchStatus.visibility = View.VISIBLE
        } else {
            binding.tvSearchStatus.visibility = View.GONE
        }
    }

    private fun openSearchResult(result: GlobalSearchResult) {
        val srcFile = File(apkPath)
        if (!srcFile.exists()) return

        showProgressDialog(
            title = if (result.classDescriptor != null) getString(R.string.dex_disassembling)
            else getString(R.string.axml_decoding),
            subtitle = result.entryPath
        )

        lifecycleScope.launch {
            val launchResult = withContext(Dispatchers.IO) {
                runCatching {
                    val bufDir = File(cacheDir, "editor_buffers").apply { mkdirs() }
                    val targetApk = if (srcFile.name.lowercase(Locale.ROOT).endsWith(".apks")) {
                        extractBaseApkFromBundle(srcFile, File(cacheDir, "search_work").apply { mkdirs() })
                            ?: error("base.apk not found in bundle.")
                    } else {
                        srcFile
                    }

                    ZipFile(targetApk).use { zip ->
                        val entry = zip.getEntry(result.entryPath)
                            ?: error("Entry not found: ${result.entryPath}")
                        val rawBytes = zip.getInputStream(entry).use { it.readBytes() }

                        if (result.classDescriptor != null) {
                            val dexFile = File(bufDir, "search_${System.nanoTime()}.dex")
                            dexFile.writeBytes(rawBytes)
                            val smaliText = DexUtils.disassembleClassToSmali(
                                dexFile,
                                result.classDescriptor
                            ).getOrThrow()
                            val contentFile = File(bufDir, "smali_${System.nanoTime()}.smali")
                            contentFile.writeText(smaliText, Charsets.UTF_8)

                            val simpleName = result.classDescriptor
                                .removePrefix("L").removeSuffix(";").substringAfterLast('/')

                            Intent(this@GlobalSearchActivity, CodeEditorActivity::class.java).apply {
                                putExtra(CodeEditorActivity.EXTRA_APK_PATH, targetApk.absolutePath)
                                putExtra(CodeEditorActivity.EXTRA_APP_NAME, appName)
                                putExtra(CodeEditorActivity.EXTRA_ENTRY_PATH, result.entryPath)
                                putExtra(CodeEditorActivity.EXTRA_MODE, CodeEditorActivity.MODE_SMALI)
                                putExtra(CodeEditorActivity.EXTRA_CONTENT_FILE_PATH, contentFile.absolutePath)
                                putExtra(CodeEditorActivity.EXTRA_ORIGINAL_DEX_PATH, dexFile.absolutePath)
                                putExtra(CodeEditorActivity.EXTRA_CLASS_DESCRIPTOR, result.classDescriptor)
                                putExtra(CodeEditorActivity.EXTRA_DISPLAY_TITLE, "$simpleName.smali")
                                putExtra(CodeEditorActivity.EXTRA_INITIAL_SEARCH_QUERY, lastQuery)
                            }
                        } else {
                            val isAxml = AxmlUtils.isBinaryXml(rawBytes)
                            val decodedText = if (isAxml) {
                                AxmlUtils.decodeBinaryXml(rawBytes).getOrThrow()
                            } else {
                                rawBytes.toString(Charsets.UTF_8)
                            }
                            val contentFile = File(bufDir, "text_${System.nanoTime()}.txt")
                            contentFile.writeText(decodedText, Charsets.UTF_8)
                            val origBinFile = if (isAxml) {
                                File(bufDir, "orig_${System.nanoTime()}.bin").apply { writeBytes(rawBytes) }
                            } else null

                            Intent(this@GlobalSearchActivity, CodeEditorActivity::class.java).apply {
                                putExtra(CodeEditorActivity.EXTRA_APK_PATH, targetApk.absolutePath)
                                putExtra(CodeEditorActivity.EXTRA_APP_NAME, appName)
                                putExtra(CodeEditorActivity.EXTRA_ENTRY_PATH, result.entryPath)
                                putExtra(
                                    CodeEditorActivity.EXTRA_MODE,
                                    if (isAxml) CodeEditorActivity.MODE_AXML else CodeEditorActivity.MODE_TEXT
                                )
                                putExtra(CodeEditorActivity.EXTRA_CONTENT_FILE_PATH, contentFile.absolutePath)
                                if (origBinFile != null) {
                                    putExtra(CodeEditorActivity.EXTRA_ORIGINAL_BINARY_PATH, origBinFile.absolutePath)
                                }
                                putExtra(CodeEditorActivity.EXTRA_DISPLAY_TITLE, result.entryPath.substringAfterLast('/'))
                                putExtra(CodeEditorActivity.EXTRA_INITIAL_SEARCH_QUERY, lastQuery)
                            }
                        }
                    }
                }
            }

            dismissProgressDialog()
            launchResult.onSuccess { intent ->
                startActivity(intent)
            }.onFailure { err ->
                Toast.makeText(
                    this@GlobalSearchActivity,
                    err.localizedMessage ?: "Failed to open match.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun extractBaseApkFromBundle(bundleFile: File, workDir: File): File? {
        return try {
            ZipFile(bundleFile).use { zip ->
                val baseEntry = zip.getEntry("base.apk") ?: run {
                    val entries = zip.entries()
                    var firstApk: java.util.zip.ZipEntry? = null
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (!e.isDirectory && e.name.lowercase(Locale.ROOT).endsWith(".apk")) {
                            firstApk = e
                            break
                        }
                    }
                    firstApk
                } ?: return null

                val outFile = File(workDir, "${bundleFile.nameWithoutExtension}_base.apk")
                if (!outFile.exists() || outFile.length() != baseEntry.size) {
                    zip.getInputStream(baseEntry).use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                outFile
            }
        } catch (_: Exception) {
            null
        }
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
        searchJob?.cancel()
        dismissProgressDialog()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        private const val MAX_TOTAL_RESULTS = 250
    }
}
