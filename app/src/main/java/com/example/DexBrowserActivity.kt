package com.example

import android.content.Intent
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.databinding.ActivityDexBrowserBinding
import com.example.databinding.DialogProgressBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class DexBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDexBrowserBinding
    private lateinit var dexAdapter: DexItemAdapter

    private var apkPath: String = ""
    private var appName: String = ""
    private var dexEntryPath: String = ""
    private var dexFilePath: String = ""
    private var isMultiDexMode: Boolean = false
    private var multiDexEntries: ArrayList<String> = arrayListOf()
    private var multiDexFiles: ArrayList<String> = arrayListOf()

    private var dexIndex: DexIndex? = null
    private var currentPackage: String = ""
    private var searchQuery: String = ""
    private var progressDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityDexBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "App" }
        dexEntryPath = intent.getStringExtra(EXTRA_DEX_ENTRY_PATH).orEmpty()
        dexFilePath = intent.getStringExtra(EXTRA_DEX_FILE_PATH).orEmpty()
        isMultiDexMode = intent.getBooleanExtra(EXTRA_MULTI_DEX_MODE, false)
        multiDexEntries = intent.getStringArrayListExtra(EXTRA_DEX_ENTRY_PATHS) ?: arrayListOf()
        multiDexFiles = intent.getStringArrayListExtra(EXTRA_DEX_FILE_PATHS) ?: arrayListOf()

        val validSources = if (isMultiDexMode && multiDexEntries.size == multiDexFiles.size && multiDexFiles.isNotEmpty()) {
            multiDexEntries.zip(multiDexFiles.map { File(it) }).filter { it.second.exists() }
        } else {
            val single = File(dexFilePath)
            if (single.exists()) listOf(dexEntryPath to single) else emptyList()
        }

        if (validSources.isEmpty()) {
            Toast.makeText(
                this,
                getString(R.string.toast_extract_failed, "DEX file not found"),
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        applyWindowInsets()
        setupToolbar()
        setupRecyclerView()
        setupSearch()
        setupBackNavigation()
        loadDexSources(validSources)
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.recyclerDex.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootDex) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarDex.updatePadding(top = sysBars.top)
            binding.recyclerDex.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbarDex.title = if (isMultiDexMode) {
            getString(R.string.dex_editor_plus_title)
        } else {
            dexEntryPath.substringAfterLast('/').ifBlank { "classes.dex" }
        }
        binding.toolbarDex.setNavigationOnClickListener { handleBack() }
    }

    private fun setupRecyclerView() {
        dexAdapter = DexItemAdapter { entry ->
            when {
                entry.isParentItem -> navigateToParent()
                entry.isPackage -> {
                    currentPackage = entry.fullPath
                    if (searchQuery.isNotEmpty()) {
                        binding.etSearchDex.text?.clear()
                    } else {
                        renderCurrentView()
                    }
                }
                else -> openClassInSmaliEditor(entry)
            }
        }
        val lm = LinearLayoutManager(this)
        binding.recyclerDex.apply {
            layoutManager = lm
            adapter = dexAdapter
            addItemDecoration(DividerItemDecoration(this@DexBrowserActivity, lm.orientation))
        }
    }

    private fun setupSearch() {
        binding.etSearchDex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty().trim()
                binding.btnClearDexSearch.visibility =
                    if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                renderCurrentView()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        binding.btnClearDexSearch.setOnClickListener {
            binding.etSearchDex.text?.clear()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBack()
            }
        })
    }

    private fun handleBack() {
        if (searchQuery.isNotEmpty()) {
            binding.etSearchDex.text?.clear()
        } else if (currentPackage.isNotEmpty()) {
            navigateToParent()
        } else {
            finish()
        }
    }

    private fun navigateToParent() {
        val trimmed = currentPackage.trimEnd('/')
        val lastSlash = trimmed.lastIndexOf('/')
        currentPackage = if (lastSlash >= 0) trimmed.substring(0, lastSlash + 1) else ""
        renderCurrentView()
    }

    private fun loadDexSources(sources: List<Pair<String, File>>) {
        binding.layoutDexLoading.visibility = View.VISIBLE
        binding.recyclerDex.visibility = View.GONE
        binding.layoutDexEmpty.visibility = View.GONE

        lifecycleScope.launch {
            val result = DexUtils.loadMultiDexIndex(sources)
            binding.layoutDexLoading.visibility = View.GONE
            result.onSuccess { index ->
                dexIndex = index
                binding.tvDexBadge.text = if (sources.size > 1) {
                    "${sources.size} DEX · API ${index.apiLevel}"
                } else {
                    "DEX · API ${index.apiLevel}"
                }
                currentPackage = ""
                renderCurrentView()
            }.onFailure { err ->
                Toast.makeText(
                    this@DexBrowserActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Failed to parse DEX"),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun renderCurrentView() {
        val index = dexIndex ?: return
        val query = searchQuery.lowercase(Locale.getDefault())

        val displayList = mutableListOf<DexTreeEntry>()
        val pkgCount: Int
        val clsCount: Int

        if (query.isNotEmpty()) {
            // Search across ALL classes in this DEX file
            val matches = index.allClasses.filter {
                it.fullPath.lowercase(Locale.getDefault()).contains(query) ||
                    it.displayName.lowercase(Locale.getDefault()).contains(query)
            }
            pkgCount = 0
            clsCount = matches.size
            binding.tvDexPath.text = "Search: \"$searchQuery\""
            displayList.addAll(matches.map {
                it.copy(
                    displayName = it.fullPath.removePrefix("L").removeSuffix(";").replace('/', '.')
                )
            })
        } else {
            val entries = index.packagesMap[currentPackage].orEmpty()
            pkgCount = entries.count { it.isPackage }
            clsCount = entries.count { !it.isPackage }
            binding.tvDexPath.text = if (currentPackage.isEmpty()) {
                "(root)"
            } else {
                currentPackage.trimEnd('/').replace('/', '.')
            }
            if (currentPackage.isNotEmpty()) {
                displayList.add(
                    DexTreeEntry(
                        displayName = getString(R.string.parent_directory),
                        fullPath = "..",
                        isPackage = true,
                        isParentItem = true
                    )
                )
            }
            displayList.addAll(entries)
        }

        binding.toolbarDex.subtitle = getString(R.string.dex_counts, pkgCount, clsCount)
        dexAdapter.submitList(displayList) {
            if (displayList.isNotEmpty()) binding.recyclerDex.scrollToPosition(0)
        }

        val isEmpty = pkgCount == 0 && clsCount == 0
        binding.layoutDexEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.recyclerDex.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    private fun openClassInSmaliEditor(entry: DexTreeEntry) {
        val ownerDexPath = entry.sourceDexFilePath.ifBlank { dexFilePath }
        val ownerDexEntry = entry.sourceDexEntryPath.ifBlank { dexEntryPath }
        val dexFile = File(ownerDexPath)
        showProgressDialog(
            getString(R.string.dex_disassembling),
            entry.fullPath.removePrefix("L").removeSuffix(";").replace('/', '.')
        )

        lifecycleScope.launch {
            val result = DexUtils.disassembleClassToSmali(dexFile, entry.fullPath)
            dismissProgressDialog()
            result.onSuccess { smaliCode ->
                val tempDir = File(cacheDir, "editor_buffers").apply { mkdirs() }
                val tempSmaliFile = File(tempDir, "class_${System.nanoTime()}.smali")
                tempSmaliFile.writeText(smaliCode, Charsets.UTF_8)

                val intent = Intent(this@DexBrowserActivity, CodeEditorActivity::class.java).apply {
                    putExtra(CodeEditorActivity.EXTRA_APK_PATH, apkPath)
                    putExtra(CodeEditorActivity.EXTRA_APP_NAME, appName)
                    putExtra(CodeEditorActivity.EXTRA_ENTRY_PATH, ownerDexEntry)
                    putExtra(CodeEditorActivity.EXTRA_MODE, CodeEditorActivity.MODE_SMALI)
                    putExtra(CodeEditorActivity.EXTRA_CONTENT_FILE_PATH, tempSmaliFile.absolutePath)
                    putExtra(CodeEditorActivity.EXTRA_ORIGINAL_DEX_PATH, ownerDexPath)
                    putExtra(CodeEditorActivity.EXTRA_CLASS_DESCRIPTOR, entry.fullPath)
                    putExtra(
                        CodeEditorActivity.EXTRA_DISPLAY_TITLE,
                        "${entry.fullPath.removePrefix("L").removeSuffix(";").substringAfterLast('/')}.smali"
                    )
                }
                startActivity(intent)
            }.onFailure { err ->
                Toast.makeText(
                    this@DexBrowserActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Disassembly failed"),
                    Toast.LENGTH_LONG
                ).show()
            }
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
        dismissProgressDialog()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_DEX_ENTRY_PATH = "extra_dex_entry_path"
        const val EXTRA_DEX_FILE_PATH = "extra_dex_file_path"
        const val EXTRA_MULTI_DEX_MODE = "extra_multi_dex_mode"
        const val EXTRA_DEX_ENTRY_PATHS = "extra_dex_entry_paths"
        const val EXTRA_DEX_FILE_PATHS = "extra_dex_file_paths"
    }
}
