package com.example

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ActivityDexTranslationBinding
import com.example.databinding.DialogBuildSuccessBinding
import com.example.databinding.DialogProgressBinding
import com.example.databinding.ItemTranslationRowBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class DexTranslationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDexTranslationBinding
    private lateinit var adapter: TranslationAdapter

    private var apkPath: String = ""
    private var appName: String = ""
    private var dexEntryPath: String = ""
    private var dexFilePath: String = ""

    private var allStrings: List<String> = emptyList()
    private var visibleStrings: List<String> = emptyList()
    private val translationsMap: MutableMap<String, String> = mutableMapOf()
    private var progressDialog: AlertDialog? = null
    private var selectedLang: TranslationLangOption = MlKitTranslatorHelper.SUPPORTED_LANGUAGES.first()
    private var batchTranslateJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityDexTranslationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "App" }
        dexEntryPath = intent.getStringExtra(EXTRA_DEX_ENTRY_PATH).orEmpty()
        dexFilePath = intent.getStringExtra(EXTRA_DEX_FILE_PATH).orEmpty()

        val dexFile = File(dexFilePath)
        if (!dexFile.exists()) {
            Toast.makeText(this, getString(R.string.toast_extract_failed, "DEX file missing"), Toast.LENGTH_LONG).show()
            finish()
            return
        }

        applyWindowInsets()
        setupUi()
        loadStrings(dexFile)
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootTranslation) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarTranslation.updatePadding(top = sysBars.top)
            binding.recyclerTranslations.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarTranslation.setNavigationOnClickListener { finish() }
        binding.toolbarTranslation.subtitle = dexEntryPath

        adapter = TranslationAdapter(
            translations = translationsMap,
            onModifiedChanged = { updateSubtitleCounts() }
        )
        val lm = LinearLayoutManager(this)
        binding.recyclerTranslations.apply {
            layoutManager = lm
            adapter = this@DexTranslationActivity.adapter
            addItemDecoration(DividerItemDecoration(this@DexTranslationActivity, lm.orientation))
        }

        binding.etFilterStrings.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter(s?.toString().orEmpty().trim())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnSaveTranslations.setOnClickListener { saveTranslationsAndSign() }
        binding.btnPickTargetLang.text = getString(R.string.ai_translate_target_prefix, selectedLang.label)
        binding.btnPickTargetLang.setOnClickListener { showLanguagePickerDialog() }
        binding.btnAiTranslateAll.setOnClickListener { startOfflineBatchTranslate() }
        binding.btnAiStop.setOnClickListener {
            batchTranslateJob?.cancel()
        }
    }

    private fun loadStrings(dexFile: File) {
        binding.layoutTranslationLoading.visibility = View.VISIBLE
        binding.recyclerTranslations.visibility = View.GONE

        lifecycleScope.launch {
            val result = DexRepairUtils.extractDistinctStrings(dexFile)
            binding.layoutTranslationLoading.visibility = View.GONE
            result.onSuccess { list ->
                allStrings = list
                visibleStrings = list
                adapter.submit(list)
                binding.recyclerTranslations.visibility = View.VISIBLE
                updateSubtitleCounts()
            }.onFailure { err ->
                Toast.makeText(
                    this@DexTranslationActivity,
                    getString(R.string.toast_extract_failed, err.localizedMessage ?: "Failed to read strings"),
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun applyFilter(query: String) {
        val q = query.lowercase(Locale.getDefault())
        val filtered = if (q.isEmpty()) {
            allStrings
        } else {
            allStrings.filter { orig ->
                orig.lowercase(Locale.getDefault()).contains(q) ||
                    translationsMap[orig]?.lowercase(Locale.getDefault())?.contains(q) == true
            }
        }
        visibleStrings = filtered
        adapter.submit(filtered)
    }

    private fun showLanguagePickerDialog() {
        val langs = MlKitTranslatorHelper.SUPPORTED_LANGUAGES
        val labels = langs.map { it.label }.toTypedArray()
        var chosenIdx = langs.indexOfFirst { it.code == selectedLang.code }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ai_translate_pick_lang)
            .setSingleChoiceItems(labels, chosenIdx) { _, which ->
                chosenIdx = which
            }
            .setPositiveButton(R.string.action_ok) { _, _ ->
                selectedLang = langs[chosenIdx]
                binding.btnPickTargetLang.text = getString(R.string.ai_translate_target_prefix, selectedLang.label)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun startOfflineBatchTranslate() {
        if (batchTranslateJob?.isActive == true) return
        val targets = visibleStrings.filter { str ->
            MlKitTranslatorHelper.isLikelyTranslatableDexString(str) &&
                translationsMap[str].isNullOrBlank()
        }
        if (targets.isEmpty()) {
            Toast.makeText(this, "No untranslated UI strings found in current DEX view.", Toast.LENGTH_SHORT).show()
            return
        }

        val lang = selectedLang
        binding.btnAiTranslateAll.isEnabled = false
        binding.layoutAiProgress.visibility = View.VISIBLE
        binding.progressAiTranslate.isIndeterminate = true
        binding.tvAiProgressStatus.text = getString(R.string.ai_translate_downloading, lang.label)

        batchTranslateJob = lifecycleScope.launch {
            val client = MlKitTranslatorHelper.createClient(lang.code)
            var translatedCount = 0
            try {
                MlKitTranslatorHelper.ensureModelDownloaded(client)
                binding.progressAiTranslate.isIndeterminate = false
                binding.progressAiTranslate.max = targets.size
                binding.progressAiTranslate.progress = 0

                targets.forEachIndexed { idx, orig ->
                    val translated = MlKitTranslatorHelper.translatePreservingPlaceholders(client, orig)
                    if (translated.isNotBlank() && translated != orig) {
                        translationsMap[orig] = translated
                        translatedCount++
                    }
                    binding.progressAiTranslate.progress = idx + 1
                    binding.tvAiProgressStatus.text = getString(
                        R.string.ai_translate_progress,
                        idx + 1,
                        targets.size
                    )
                    if ((idx + 1) % 8 == 0 || idx == targets.lastIndex) {
                        adapter.notifyDataSetChanged()
                        updateSubtitleCounts()
                    }
                }
                Toast.makeText(
                    this@DexTranslationActivity,
                    getString(R.string.ai_translate_done, translatedCount, lang.label),
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: CancellationException) {
                Toast.makeText(
                    this@DexTranslationActivity,
                    "Stopped ($translatedCount translated).",
                    Toast.LENGTH_SHORT
                ).show()
            } catch (err: Exception) {
                Toast.makeText(
                    this@DexTranslationActivity,
                    getString(R.string.ai_translate_failed, err.localizedMessage ?: "Model error"),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                client.close()
                adapter.notifyDataSetChanged()
                updateSubtitleCounts()
                binding.layoutAiProgress.visibility = View.GONE
                binding.btnAiTranslateAll.isEnabled = true
                batchTranslateJob = null
            }
        }
    }

    private fun updateSubtitleCounts() {
        val modified = translationsMap.count { (k, v) -> v.isNotEmpty() && v != k }
        binding.toolbarTranslation.subtitle = getString(R.string.translation_counts, allStrings.size, modified)
    }

    private fun saveTranslationsAndSign() {
        val effectiveMap = translationsMap.filter { (orig, trans) ->
            trans.isNotEmpty() && trans != orig
        }
        if (effectiveMap.isEmpty()) {
            Toast.makeText(this, R.string.translation_none_modified, Toast.LENGTH_SHORT).show()
            return
        }

        val srcApk = File(apkPath)
        val origDex = File(dexFilePath)
        if (!srcApk.exists() || !origDex.exists()) {
            Toast.makeText(this, getString(R.string.toast_extract_failed, "Source file missing"), Toast.LENGTH_LONG).show()
            return
        }

        showProgressDialog(getString(R.string.translation_title), getString(R.string.translation_saving))
        lifecycleScope.launch {
            val result = runCatching {
                val outDex = File(cacheDir, "translated_${System.nanoTime()}.dex")
                try {
                    val replacedCount = DexRepairUtils.applyStringTranslations(
                        originalDexFile = origDex,
                        translations = effectiveMap,
                        outputDexFile = outDex
                    ).getOrThrow()
                    val newDexBytes = withContext(Dispatchers.IO) { outDex.readBytes() }
                    val signed = ApkSignerUtils.replaceAndSignApk(
                        context = this@DexTranslationActivity,
                        sourceApk = srcApk,
                        appName = appName,
                        entryPath = dexEntryPath,
                        newBytes = newDexBytes
                    ).getOrThrow()
                    signed to replacedCount
                } finally {
                    outDex.delete()
                }
            }

            dismissProgressDialog()
            result.onSuccess { (signed, count) ->
                showBuildSuccessDialog(signed, count)
            }.onFailure { err ->
                MaterialAlertDialogBuilder(this@DexTranslationActivity)
                    .setTitle("Translation Save Failed")
                    .setMessage(err.localizedMessage ?: "Failed to rebuild translated DEX.")
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
            }
        }
    }

    private fun showBuildSuccessDialog(result: SignedApkResult, replacedCount: Int) {
        val db = DialogBuildSuccessBinding.inflate(LayoutInflater.from(this))
        db.tvBuildDetails.text = buildString {
            appendLine("File: ${result.savedFile.name}")
            appendLine("Strings Replaced: $replacedCount")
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

        db.btnBuildShare.setOnClickListener { shareSignedApk(result.savedFile) }
        db.btnBuildInstall.setOnClickListener { installSignedApk(result.savedFile) }
        db.btnBuildDone.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun shareSignedApk(file: File) {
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

    private fun installSignedApk(file: File) {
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
        batchTranslateJob?.cancel()
        dismissProgressDialog()
        super.onDestroy()
    }

    private class TranslationAdapter(
        private val translations: MutableMap<String, String>,
        private val onModifiedChanged: () -> Unit
    ) : RecyclerView.Adapter<TranslationAdapter.ViewHolder>() {

        private var items: List<String> = emptyList()

        fun submit(newItems: List<String>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemTranslationRowBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return ViewHolder(binding)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ViewHolder(
            private val binding: ItemTranslationRowBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            private var activeWatcher: TextWatcher? = null

            fun bind(original: String) {
                activeWatcher?.let { binding.etTranslatedString.removeTextChangedListener(it) }
                binding.tvOriginalString.text = original
                val currentTranslation = translations[original].orEmpty()
                binding.etTranslatedString.setText(currentTranslation)

                val watcher = object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        val value = s?.toString().orEmpty()
                        if (value.isEmpty()) {
                            translations.remove(original)
                        } else {
                            translations[original] = value
                        }
                        onModifiedChanged()
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                }
                activeWatcher = watcher
                binding.etTranslatedString.addTextChangedListener(watcher)
            }
        }
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_DEX_ENTRY_PATH = "extra_dex_entry_path"
        const val EXTRA_DEX_FILE_PATH = "extra_dex_file_path"
    }
}
