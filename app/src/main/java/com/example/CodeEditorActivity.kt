package com.example

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.example.databinding.ActivityCodeEditorBinding
import com.example.databinding.DialogBuildSuccessBinding
import com.example.databinding.DialogProgressBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.widget.EditorSearcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class CodeEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCodeEditorBinding

    private var apkPath: String = ""
    private var appName: String = ""
    private var entryPath: String = ""
    private var mode: String = MODE_TEXT
    private var contentFilePath: String = ""
    private var originalBinaryPath: String = ""
    private var originalDexPath: String = ""
    private var classDescriptor: String = ""
    private var displayTitle: String = ""
    private var initialSearchQuery: String = ""

    private var isModified: Boolean = false
    private var isInitialLoadDone: Boolean = false
    private var wordWrapEnabled: Boolean = false
    private var isShowingJavaPreview: Boolean = false
    private var cachedSmaliText: String = ""
    private var cachedJavaText: String? = null
    private var progressDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityCodeEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "App" }
        entryPath = intent.getStringExtra(EXTRA_ENTRY_PATH).orEmpty()
        mode = intent.getStringExtra(EXTRA_MODE).orEmpty().ifBlank { MODE_TEXT }
        contentFilePath = intent.getStringExtra(EXTRA_CONTENT_FILE_PATH).orEmpty()
        originalBinaryPath = intent.getStringExtra(EXTRA_ORIGINAL_BINARY_PATH).orEmpty()
        originalDexPath = intent.getStringExtra(EXTRA_ORIGINAL_DEX_PATH).orEmpty()
        classDescriptor = intent.getStringExtra(EXTRA_CLASS_DESCRIPTOR).orEmpty()
        displayTitle = intent.getStringExtra(EXTRA_DISPLAY_TITLE).orEmpty()
            .ifBlank { entryPath.substringAfterLast('/') }
        initialSearchQuery = intent.getStringExtra(EXTRA_INITIAL_SEARCH_QUERY).orEmpty()

        applyWindowInsets()
        setupToolbar()
        setupEditor()
        setupSymbolBar()
        setupFindBar()
        setupBackHandler()
        loadContent()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootEditor) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarEditor.updatePadding(top = sysBars.top)
            binding.symbolBarScroll.updatePadding(bottom = sysBars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbarEditor.title = displayTitle
        binding.toolbarEditor.subtitle = when (mode) {
            MODE_SMALI -> "$entryPath · ${classDescriptor.removePrefix("L").removeSuffix(";").replace('/', '.')}"
            else -> entryPath
        }

        val (badgeRes, _) = resolveModeBadgeAndSyntax()
        binding.tvEditorModeBadge.setText(badgeRes)

        binding.toolbarEditor.setNavigationOnClickListener { confirmExitIfDirty() }
        binding.toolbarEditor.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_undo -> {
                    binding.codeEditor.undo()
                    true
                }
                R.id.action_redo -> {
                    binding.codeEditor.redo()
                    true
                }
                R.id.action_toggle_find -> {
                    toggleFindBar()
                    true
                }
                R.id.action_word_wrap -> {
                    wordWrapEnabled = !wordWrapEnabled
                    binding.codeEditor.isWordwrap = wordWrapEnabled
                    item.isChecked = wordWrapEnabled
                    true
                }
                else -> false
            }
        }

        binding.btnSaveBuildApk.setOnClickListener { saveAndBuildSignedApk() }

        if (mode == MODE_SMALI && originalDexPath.isNotBlank() && classDescriptor.isNotBlank()) {
            binding.btnToggleJava.visibility = View.VISIBLE
            binding.btnToggleJava.setText(R.string.toggle_java)
            binding.btnToggleJava.setOnClickListener { toggleSmaliJavaView() }
        } else {
            binding.btnToggleJava.visibility = View.GONE
        }
    }

    private fun setupEditor() {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val (_, syntax) = resolveModeBadgeAndSyntax()

        binding.codeEditor.apply {
            typefaceText = Typeface.MONOSPACE
            typefaceLineNumber = Typeface.MONOSPACE
            setTextSize(13f)
            isLineNumberEnabled = true
            isWordwrap = false
            setPinLineNumber(true)
            colorScheme = EditorSyntaxHighlighter.createColorScheme(isDark)
            setEditorLanguage(EditorSyntaxHighlighter.createLanguage(syntax))
            subscribeEvent(ContentChangeEvent::class.java) { _, _ ->
                if (isInitialLoadDone && !isShowingJavaPreview && !isModified) {
                    isModified = true
                    binding.tvDirtyIndicator.text = "● Modified"
                    binding.tvDirtyIndicator.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun setupSymbolBar() {
        val symbols = when (mode) {
            MODE_AXML -> listOf("Tab", "<", ">", "/", "=", "\"", ":", "android:", "@0x", "true", "false")
            MODE_SMALI -> listOf("Tab", ".", ":", ";", "->", "v0", "v1", "p0", "\"", "{", "}", "const-string", "return-void")
            else -> listOf("Tab", "{", "}", "[", "]", ":", "\"", ",", "=", ";", "/", "\\")
        }

        val container = binding.symbolBarContainer
        container.removeAllViews()
        val horizontalMargin = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 3f, resources.displayMetrics
        ).toInt()

        for (sym in symbols) {
            val themedCtx = ContextThemeWrapper(this, com.google.android.material.R.style.Widget_Material3_Button_TonalButton)
            val btn = MaterialButton(themedCtx).apply {
                text = sym
                isAllCaps = false
                typeface = Typeface.MONOSPACE
                textSize = 12f
                minWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 48f, resources.displayMetrics).toInt()
                minimumWidth = minWidth
                setPadding(18, 0, 18, 0)
                insetTop = 8
                insetBottom = 8
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 48f, resources.displayMetrics).toInt()
                ).apply {
                    marginStart = horizontalMargin
                    marginEnd = horizontalMargin
                }
                setOnClickListener {
                    val toInsert = if (sym == "Tab") "    " else sym
                    binding.codeEditor.commitText(toInsert)
                }
            }
            container.addView(btn)
        }
    }

    private fun setupFindBar() {
        binding.etFindQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                if (query.isNotEmpty()) {
                    binding.codeEditor.searcher.search(
                        query,
                        EditorSearcher.SearchOptions(true, false)
                    )
                } else {
                    binding.codeEditor.searcher.stopSearch()
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnFindNext.setOnClickListener {
            if (binding.codeEditor.searcher.hasQuery()) {
                binding.codeEditor.searcher.gotoNext()
            }
        }
        binding.btnFindPrev.setOnClickListener {
            if (binding.codeEditor.searcher.hasQuery()) {
                binding.codeEditor.searcher.gotoPrevious()
            }
        }
        binding.btnFindClose.setOnClickListener {
            binding.layoutFindBar.visibility = View.GONE
            binding.codeEditor.searcher.stopSearch()
        }
    }

    private fun toggleFindBar() {
        if (binding.layoutFindBar.visibility == View.VISIBLE) {
            binding.layoutFindBar.visibility = View.GONE
            binding.codeEditor.searcher.stopSearch()
        } else {
            binding.layoutFindBar.visibility = View.VISIBLE
            binding.etFindQuery.requestFocus()
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                confirmExitIfDirty()
            }
        })
    }

    private fun confirmExitIfDirty() {
        if (!isModified) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.editor_unsaved_title)
            .setMessage(R.string.editor_unsaved_message)
            .setPositiveButton(R.string.action_save_build) { _, _ -> saveAndBuildSignedApk() }
            .setNegativeButton(R.string.action_discard) { _, _ -> finish() }
            .setNeutralButton(R.string.action_cancel, null)
            .show()
    }

    private fun loadContent() {
        lifecycleScope.launch {
            val loadedText = withContext(Dispatchers.IO) {
                val f = File(contentFilePath)
                if (f.exists()) f.readText(Charsets.UTF_8) else ""
            }
            if (mode == MODE_SMALI) {
                cachedSmaliText = loadedText
            }
            binding.codeEditor.setText(loadedText)
            isInitialLoadDone = true
            isModified = false
            binding.tvDirtyIndicator.visibility = View.INVISIBLE

            if (initialSearchQuery.isNotBlank()) {
                binding.layoutFindBar.visibility = View.VISIBLE
                binding.etFindQuery.setText(initialSearchQuery)
                binding.codeEditor.searcher.search(
                    initialSearchQuery,
                    EditorSearcher.SearchOptions(true, false)
                )
                binding.codeEditor.searcher.gotoNext()
            }
        }
    }

    private fun toggleSmaliJavaView() {
        if (!isShowingJavaPreview) {
            // Switching SMALI -> JAVA (read-only CFR preview)
            cachedSmaliText = binding.codeEditor.text.toString()
            val existingJava = cachedJavaText
            if (existingJava != null) {
                applyJavaPreview(existingJava)
                return
            }

            showProgressDialog(getString(R.string.mode_java), getString(R.string.decompiling_java))
            lifecycleScope.launch {
                val result = DexUtils.decompileClassToJavaCfr(
                    dexFile = File(originalDexPath),
                    classDescriptor = classDescriptor,
                    cacheDir = cacheDir
                )
                dismissProgressDialog()
                result.onSuccess { javaCode ->
                    cachedJavaText = javaCode
                    applyJavaPreview(javaCode)
                }.onFailure { err ->
                    MaterialAlertDialogBuilder(this@CodeEditorActivity)
                        .setTitle("Java Decompile Failed")
                        .setMessage(err.localizedMessage ?: "CFR could not decompile this class to Java.")
                        .setPositiveButton(R.string.action_ok, null)
                        .show()
                }
            }
        } else {
            // Switching JAVA -> SMALI (restore editable Smali buffer)
            isShowingJavaPreview = false
            isInitialLoadDone = false
            binding.codeEditor.isEditable = true
            binding.codeEditor.setEditorLanguage(EditorSyntaxHighlighter.createLanguage(EditorSyntax.SMALI))
            binding.codeEditor.setText(cachedSmaliText)
            isInitialLoadDone = true
            binding.tvEditorModeBadge.setText(R.string.mode_smali)
            binding.btnToggleJava.setText(R.string.toggle_java)
            binding.btnSaveBuildApk.isEnabled = true
            binding.symbolBarScroll.visibility = View.VISIBLE
            binding.tvDirtyIndicator.visibility = if (isModified) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun applyJavaPreview(javaCode: String) {
        isShowingJavaPreview = true
        isInitialLoadDone = false
        binding.codeEditor.setEditorLanguage(EditorSyntaxHighlighter.createLanguage(EditorSyntax.JAVA))
        binding.codeEditor.setText(javaCode)
        binding.codeEditor.isEditable = false
        isInitialLoadDone = true
        binding.tvEditorModeBadge.setText(R.string.mode_java)
        binding.btnToggleJava.setText(R.string.toggle_smali)
        binding.btnSaveBuildApk.isEnabled = false
        binding.symbolBarScroll.visibility = View.GONE
    }

    private fun saveAndBuildSignedApk() {
        val editedText = if (isShowingJavaPreview) cachedSmaliText else binding.codeEditor.text.toString()
        val sourceApk = File(apkPath)
        if (!sourceApk.exists()) {
            Toast.makeText(
                this,
                getString(R.string.toast_extract_failed, "Source APK missing"),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val subtitleRes = when (mode) {
            MODE_AXML -> R.string.editor_building_axml
            MODE_SMALI -> R.string.editor_building_smali
            else -> R.string.editor_building_text
        }
        showProgressDialog(getString(R.string.editor_building_title), getString(subtitleRes))

        lifecycleScope.launch {
            val buildResult = runCatching {
                val newEntryBytes: ByteArray = when (mode) {
                    MODE_AXML -> withContext(Dispatchers.IO) {
                        val templateBytes = File(originalBinaryPath).takeIf { it.exists() }?.readBytes()
                        AxmlUtils.encodeXmlToBinary(editedText, templateBytes).getOrThrow()
                    }
                    MODE_SMALI -> {
                        val origDex = File(originalDexPath)
                        val outDex = File(cacheDir, "rebuilt_${System.nanoTime()}.dex")
                        try {
                            DexUtils.recompileClassIntoDex(
                                originalDexFile = origDex,
                                targetClassDescriptor = classDescriptor,
                                editedSmaliSource = editedText,
                                outputDexFile = outDex
                            ).getOrThrow()
                            withContext(Dispatchers.IO) { outDex.readBytes() }
                        } finally {
                            outDex.delete()
                        }
                    }
                    else -> editedText.toByteArray(Charsets.UTF_8)
                }

                ApkSignerUtils.replaceAndSignApk(
                    context = this@CodeEditorActivity,
                    sourceApk = sourceApk,
                    appName = appName,
                    entryPath = entryPath,
                    newBytes = newEntryBytes
                ).getOrThrow()
            }

            dismissProgressDialog()
            buildResult.onSuccess { signed ->
                isModified = false
                binding.tvDirtyIndicator.visibility = View.INVISIBLE
                showBuildSuccessDialog(signed)
            }.onFailure { err ->
                MaterialAlertDialogBuilder(this@CodeEditorActivity)
                    .setTitle("Build Failed")
                    .setMessage(err.localizedMessage ?: "Failed to rebuild and sign APK.")
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
            }
        }
    }

    private fun showBuildSuccessDialog(result: SignedApkResult) {
        val db = DialogBuildSuccessBinding.inflate(LayoutInflater.from(this))
        db.tvBuildDetails.text = buildString {
            appendLine("File: ${result.savedFile.name}")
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

    private fun resolveModeBadgeAndSyntax(): Pair<Int, EditorSyntax> {
        val ext = displayTitle.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (mode) {
            MODE_AXML -> R.string.mode_axml to EditorSyntax.XML
            MODE_SMALI -> R.string.mode_smali to EditorSyntax.SMALI
            else -> when (ext) {
                "xml", "html", "htm", "svg" -> R.string.mode_xml to EditorSyntax.XML
                "json" -> R.string.mode_json to EditorSyntax.JSON
                "smali" -> R.string.mode_smali to EditorSyntax.SMALI
                "properties", "ini", "cfg", "conf" -> R.string.mode_props to EditorSyntax.PROPERTIES
                else -> R.string.mode_text to EditorSyntax.PLAIN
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
        binding.codeEditor.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_ENTRY_PATH = "extra_entry_path"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_CONTENT_FILE_PATH = "extra_content_file_path"
        const val EXTRA_ORIGINAL_BINARY_PATH = "extra_original_binary_path"
        const val EXTRA_ORIGINAL_DEX_PATH = "extra_original_dex_path"
        const val EXTRA_CLASS_DESCRIPTOR = "extra_class_descriptor"
        const val EXTRA_DISPLAY_TITLE = "extra_display_title"
        const val EXTRA_INITIAL_SEARCH_QUERY = "extra_initial_search_query"

        const val MODE_TEXT = "text"
        const val MODE_AXML = "axml"
        const val MODE_SMALI = "smali"
    }
}
