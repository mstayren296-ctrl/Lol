package com.example

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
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
import com.example.databinding.ActivityArscEditorBinding
import com.example.databinding.DialogBuildSuccessBinding
import com.example.databinding.DialogEditArscEntryBinding
import com.example.databinding.DialogProgressBinding
import com.example.databinding.ItemArscEntryBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Full resources.arsc Table Editor supporting browsing and editing hex colors,
 * strings, integers, booleans, references, and resource entry names/IDs.
 */
class ArscEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityArscEditorBinding
    private lateinit var adapter: ArscEntryAdapter

    private var apkPath: String = ""
    private var appName: String = ""

    private var allEntries: List<ArscTableEntry> = emptyList()
    private val editsMap: MutableMap<String, ArscEntryEdit> = mutableMapOf()
    private var selectedCategory: ArscEntryCategory? = null
    private var filterQuery: String = ""
    private var progressDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityArscEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "App" }

        val src = File(apkPath)
        if (!src.exists()) {
            Toast.makeText(this, getString(R.string.toast_extract_failed, "APK file missing"), Toast.LENGTH_LONG).show()
            finish()
            return
        }

        applyWindowInsets()
        setupUi()
        loadEntries(src)
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootArscEditor) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarArsc.updatePadding(top = sysBars.top)
            binding.recyclerArsc.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarArsc.subtitle = appName
        binding.toolbarArsc.setNavigationOnClickListener { finish() }

        adapter = ArscEntryAdapter(
            edits = editsMap,
            onEntryClick = { entry -> showEditDialog(entry) }
        )
        val lm = LinearLayoutManager(this)
        binding.recyclerArsc.apply {
            layoutManager = lm
            adapter = this@ArscEditorActivity.adapter
            addItemDecoration(DividerItemDecoration(this@ArscEditorActivity, lm.orientation))
        }

        binding.etFilterArsc.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString().orEmpty().trim()
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.chipGroupArscFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCategory = when {
                checkedIds.contains(R.id.chipArscColor) -> ArscEntryCategory.COLOR
                checkedIds.contains(R.id.chipArscString) -> ArscEntryCategory.STRING
                checkedIds.contains(R.id.chipArscIntBool) -> ArscEntryCategory.INT_BOOL
                checkedIds.contains(R.id.chipArscRef) -> ArscEntryCategory.REF
                else -> null
            }
            applyFilters()
        }

        binding.btnSaveArsc.setOnClickListener { saveAndRebuildApk() }
    }

    private fun loadEntries(apkFile: File) {
        binding.layoutArscLoading.visibility = View.VISIBLE
        binding.recyclerArsc.visibility = View.GONE

        lifecycleScope.launch {
            val result = ArscTableUtils.loadArscTableEntries(apkFile)
            binding.layoutArscLoading.visibility = View.GONE
            result.onSuccess { list ->
                allEntries = list
                binding.recyclerArsc.visibility = View.VISIBLE
                applyFilters()
            }.onFailure { err ->
                Toast.makeText(
                    this@ArscEditorActivity,
                    err.localizedMessage ?: "Failed to parse resources.arsc",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    private fun applyFilters() {
        val q = filterQuery.lowercase(Locale.ROOT)
        val filtered = allEntries.filter { entry ->
            val matchCat = selectedCategory == null || entry.category == selectedCategory
            if (!matchCat) return@filter false
            if (q.isEmpty()) return@filter true
            val edit = editsMap[entry.key]
            val nameToCheck = (edit?.newName ?: entry.entryName).lowercase(Locale.ROOT)
            val valToCheck = (edit?.newValue ?: entry.displayValue).lowercase(Locale.ROOT)
            nameToCheck.contains(q) ||
                entry.hexId.lowercase(Locale.ROOT).contains(q) ||
                entry.typeName.lowercase(Locale.ROOT).contains(q) ||
                valToCheck.contains(q)
        }
        adapter.submit(filtered)
        binding.toolbarArsc.subtitle = getString(R.string.arsc_counts, allEntries.size, editsMap.size)
    }

    private fun showEditDialog(entry: ArscTableEntry) {
        val eb = DialogEditArscEntryBinding.inflate(LayoutInflater.from(this))
        val existingEdit = editsMap[entry.key]
        val currentName = existingEdit?.newName ?: entry.entryName
        val currentVal = existingEdit?.newValue ?: entry.displayValue

        eb.tvEditArscMeta.text = "ID: ${entry.hexId} · Type: ${entry.typeName} (${entry.valueType.name}) · ${entry.configName}"
        eb.etEditArscName.setText(currentName)
        eb.etEditArscValue.setText(currentVal)

        if (entry.category == ArscEntryCategory.COLOR) {
            eb.layoutColorPreview.visibility = View.VISIBLE
            val initialColor = ArscTableUtils.parseHexColorOrNull(currentVal) ?: entry.rawData
            eb.viewEditColorSwatch.backgroundTintList = ColorStateList.valueOf(initialColor)
            eb.etEditArscValue.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val parsed = ArscTableUtils.parseHexColorOrNull(s?.toString().orEmpty())
                    if (parsed != null) {
                        eb.viewEditColorSwatch.backgroundTintList = ColorStateList.valueOf(parsed)
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        } else {
            eb.layoutColorPreview.visibility = View.GONE
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.arsc_edit_title)
            .setView(eb.root)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val newName = eb.etEditArscName.text?.toString()?.trim().orEmpty()
                val newVal = eb.etEditArscValue.text?.toString().orEmpty()

                when (entry.category) {
                    ArscEntryCategory.COLOR -> {
                        if (ArscTableUtils.parseHexColorOrNull(newVal) == null) {
                            Toast.makeText(this, R.string.arsc_invalid_color, Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                    }
                    ArscEntryCategory.INT_BOOL -> {
                        val isBool = entry.valueType == com.reandroid.arsc.value.ValueType.BOOLEAN
                        if (!isBool && ArscTableUtils.parseIntOrHexOrNull(newVal) == null) {
                            Toast.makeText(this, R.string.arsc_invalid_int, Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                    }
                    ArscEntryCategory.REF -> {
                        if (ArscTableUtils.parseIntOrHexOrNull(newVal) == null) {
                            Toast.makeText(this, R.string.arsc_invalid_int, Toast.LENGTH_LONG).show()
                            return@setPositiveButton
                        }
                    }
                    else -> Unit
                }

                val nameChanged = newName.isNotEmpty() && newName != entry.entryName
                val valChanged = newVal != entry.displayValue
                if (!nameChanged && !valChanged) {
                    editsMap.remove(entry.key)
                } else {
                    editsMap[entry.key] = ArscEntryEdit(
                        newName = if (nameChanged) newName else null,
                        newValue = if (valChanged) newVal else null
                    )
                }
                applyFilters()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun saveAndRebuildApk() {
        if (editsMap.isEmpty()) {
            Toast.makeText(this, R.string.arsc_none_edited, Toast.LENGTH_SHORT).show()
            return
        }
        val src = File(apkPath)
        if (!src.exists()) return

        showProgressDialog(getString(R.string.arsc_editor_title), getString(R.string.arsc_saving))
        lifecycleScope.launch {
            val result = ArscTableUtils.applyEditsAndSignApk(
                context = this@ArscEditorActivity,
                sourceApk = src,
                appName = appName,
                edits = editsMap.toMap()
            )
            dismissProgressDialog()
            result.onSuccess { (signed, count) ->
                showBuildSuccessDialog(signed, count)
            }.onFailure { err ->
                MaterialAlertDialogBuilder(this@ArscEditorActivity)
                    .setTitle("ARSC Rebuild Failed")
                    .setMessage(err.localizedMessage ?: "Failed to rebuild resources.arsc.")
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
            }
        }
    }

    private fun showBuildSuccessDialog(result: SignedApkResult, editedCount: Int) {
        val db = DialogBuildSuccessBinding.inflate(LayoutInflater.from(this))
        db.tvBuildDetails.text = buildString {
            appendLine("File: ${result.savedFile.name}")
            appendLine("ARSC Entries Updated: $editedCount")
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
        dismissProgressDialog()
        super.onDestroy()
    }

    private class ArscEntryAdapter(
        private val edits: Map<String, ArscEntryEdit>,
        private val onEntryClick: (ArscTableEntry) -> Unit
    ) : RecyclerView.Adapter<ArscEntryAdapter.ViewHolder>() {

        private var items: List<ArscTableEntry> = emptyList()

        fun submit(newItems: List<ArscTableEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemArscEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ViewHolder(private val b: ItemArscEntryBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: ArscTableEntry) {
                val edit = edits[item.key]
                b.tvArscEntryName.text = edit?.newName ?: item.entryName.ifBlank { "(unnamed)" }
                b.tvArscEntryMeta.text = "${item.hexId} · ${item.typeName} · ${item.configName}"
                val valueText = edit?.newValue ?: item.displayValue
                b.tvArscEntryValue.text = valueText
                b.tvArscEditedBadge.visibility = if (edit != null) View.VISIBLE else View.GONE

                if (item.category == ArscEntryCategory.COLOR) {
                    val colorInt = ArscTableUtils.parseHexColorOrNull(valueText) ?: item.rawData
                    b.viewColorSwatch.visibility = View.VISIBLE
                    b.viewColorSwatch.backgroundTintList = ColorStateList.valueOf(colorInt)
                } else {
                    b.viewColorSwatch.visibility = View.GONE
                }
                b.root.setOnClickListener { onEntryClick(item) }
            }
        }
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
    }
}
