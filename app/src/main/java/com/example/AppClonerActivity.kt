package com.example

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.example.databinding.ActivityAppClonerBinding
import com.example.databinding.DialogBuildSuccessBinding
import com.example.databinding.DialogProgressBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

class AppClonerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppClonerBinding

    private var apkPath: String = ""
    private var originalAppName: String = ""
    private var originalPackageName: String = ""
    private var isSplitBundle: Boolean = false
    private var pickedIconBitmap: Bitmap? = null
    private var progressDialog: AlertDialog? = null

    private val pickIconLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            loadPickedIcon(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityAppClonerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        originalAppName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "App" }
        originalPackageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        isSplitBundle = intent.getBooleanExtra(EXTRA_IS_SPLIT_BUNDLE, false) ||
            apkPath.lowercase(Locale.ROOT).endsWith(".apks")

        applyWindowInsets()
        setupUi()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCloner) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.appBarCloner.updatePadding(top = sysBars.top)
            binding.rootCloner.updatePadding(bottom = sysBars.bottom)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarCloner.setNavigationOnClickListener { finish() }
        binding.tvBundleWarning.visibility = if (isSplitBundle) View.VISIBLE else View.GONE

        binding.tvOriginalMeta.text = buildString {
            appendLine("Original Name: $originalAppName")
            append("Original Package: $originalPackageName")
        }

        val initialNum = AppPrefs.getNextCloneNumber(this, originalPackageName, increment = false)
        applyCloneNumber(initialNum)

        // Show original installed app icon if available
        try {
            if (originalPackageName.isNotBlank()) {
                val icon = packageManager.getApplicationIcon(originalPackageName)
                binding.ivCloneIconPreview.setImageDrawable(icon)
            } else {
                binding.ivCloneIconPreview.setImageResource(R.mipmap.ic_launcher)
            }
        } catch (_: Exception) {
            binding.ivCloneIconPreview.setImageResource(R.mipmap.ic_launcher)
        }

        binding.btnPickCloneIcon.setOnClickListener {
            pickIconLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnAutoIncrement.setOnClickListener {
            val next = AppPrefs.getNextCloneNumber(this, originalPackageName, increment = true)
            applyCloneNumber(next)
        }

        binding.btnBuildClone.setOnClickListener { startCloneAndSign() }
    }

    private fun applyCloneNumber(num: Int) {
        val basePkg = originalPackageName.ifBlank { "com.example.app" }
        binding.etNewAppName.setText("$originalAppName Clone $num")
        binding.etNewPackage.setText("$basePkg.clone$num")
    }

    private fun loadPickedIcon(uri: Uri) {
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                } catch (_: Exception) {
                    null
                }
            }
            if (bitmap != null) {
                pickedIconBitmap = bitmap
                binding.ivCloneIconPreview.setImageBitmap(bitmap)
            } else {
                Toast.makeText(this@AppClonerActivity, "Could not load selected image.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startCloneAndSign() {
        val newName = binding.etNewAppName.text?.toString()?.trim().orEmpty()
        val newPkg = binding.etNewPackage.text?.toString()?.trim().orEmpty()

        binding.tilNewAppName.error = null
        binding.tilNewPackage.error = null

        if (newName.isBlank()) {
            binding.tilNewAppName.error = getString(R.string.cloner_invalid_name)
            return
        }
        val pkgRegex = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
        if (!pkgRegex.matches(newPkg)) {
            binding.tilNewPackage.error = getString(R.string.cloner_invalid_package)
            return
        }

        if (originalPackageName.isNotBlank() && newPkg == originalPackageName) {
            binding.tilNewPackage.error = getString(R.string.cloner_same_package_error)
            return
        }
        if (newPkg.length > 127) {
            binding.tilNewPackage.error = "Package name must be 127 characters or fewer."
            return
        }

        val srcFile = File(apkPath)
        if (!srcFile.exists()) {
            Toast.makeText(this, getString(R.string.toast_extract_failed, "Source APK missing"), Toast.LENGTH_LONG).show()
            return
        }

        showProgressDialog(
            getString(R.string.cloner_title),
            if (isSplitBundle) getString(R.string.cloner_merging_splits) else getString(R.string.cloner_building)
        )

        lifecycleScope.launch {
            val workDir = File(cacheDir, "clone_work_${System.nanoTime()}").apply { mkdirs() }
            var mergedPartCount = 1
            var usedFallback = false
            var arscPatched = false
            var detectedProtection: String? = null

            val result = runCatching {
                try {
                    val targetApk = withContext(Dispatchers.IO) {
                        if (isSplitBundle) {
                            val mergedFile = File(workDir, "merged_unsigned.apk")
                            val mergedInfo = SplitApkMerger.mergeBundleToUnsignedApk(
                                context = this@AppClonerActivity,
                                bundleFile = srcFile,
                                outUnsignedApk = mergedFile
                            ).getOrThrow()
                            mergedPartCount = mergedInfo.partCount
                            usedFallback = mergedInfo.usedFallbackMerge
                            mergedFile
                        } else {
                            srcFile
                        }
                    }

                    updateProgressSubtitle(getString(R.string.cloner_building))

                    val replacements = withContext(Dispatchers.IO) {
                        val map = mutableMapOf<String, ByteArray>()
                        ZipFile(targetApk).use { zip ->
                            val manifestEntry = zip.getEntry("AndroidManifest.xml")
                                ?: error("AndroidManifest.xml not found in APK.")
                            val origManifestBytes = zip.getInputStream(manifestEntry).use { it.readBytes() }
                            val arscBytes = zip.getEntry("resources.arsc")?.let { entry ->
                                runCatching {
                                    zip.getInputStream(entry).use { it.readBytes() }
                                }.getOrNull()
                            }
                            val patchedManifest = AxmlUtils.patchManifestForClone(
                                binaryManifestBytes = origManifestBytes,
                                oldPackageName = originalPackageName,
                                newPackageName = newPkg,
                                newAppName = newName,
                                arscBytes = arscBytes
                            ).getOrThrow()
                            map["AndroidManifest.xml"] = patchedManifest

                            // Patch resources.arsc package name losslessly so getIdentifier(..., packageName) never returns 0
                            if (arscBytes != null) {
                                val patchedArsc = ArscTableUtils.renamePackageInArscBinary(
                                    arscBytes = arscBytes,
                                    oldPackageName = originalPackageName,
                                    newPackageName = newPkg
                                ).getOrNull()
                                if (patchedArsc != null && patchedArsc !== arscBytes) {
                                    map["resources.arsc"] = patchedArsc
                                    arscPatched = true
                                }
                            }

                            // Scan for known anti-tamper / Play Integrity signature-check libraries
                            val scanEntries = zip.entries()
                            while (scanEntries.hasMoreElements()) {
                                val entry = scanEntries.nextElement()
                                val lower = entry.name.lowercase(Locale.ROOT)
                                if (detectedProtection == null) {
                                    detectedProtection = when {
                                        lower.contains("libpairipcore") -> "Google Pairip Integrity"
                                        lower.contains("libjiagu") -> "360 Jiagu Packer"
                                        lower.contains("libdexhelper") -> "Bangcle Packer"
                                        lower.contains("libshell") -> "Tencent Legu Packer"
                                        lower.contains("libsecexe") -> "SecNeo Packer"
                                        else -> null
                                    }
                                }
                            }

                            // Replace raster launcher icons if user picked a new image via Photo Picker
                            val iconBmp = pickedIconBitmap
                            if (iconBmp != null) {
                                val entries = zip.entries()
                                while (entries.hasMoreElements()) {
                                    val entry = entries.nextElement()
                                    if (entry.isDirectory) continue
                                    val entryName = entry.name
                                    val lower = entryName.lowercase(Locale.ROOT)
                                    if (isReplaceableLauncherIcon(lower)) {
                                        val sizePx = resolveIconSizeForDensity(lower)
                                        val scaled = Bitmap.createScaledBitmap(iconBmp, sizePx, sizePx, true)
                                        val baos = ByteArrayOutputStream()
                                        val format = if (lower.endsWith(".webp")) {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                                Bitmap.CompressFormat.WEBP_LOSSY
                                            } else {
                                                @Suppress("DEPRECATION")
                                                Bitmap.CompressFormat.WEBP
                                            }
                                        } else {
                                            Bitmap.CompressFormat.PNG
                                        }
                                        scaled.compress(format, 95, baos)
                                        map[entryName] = baos.toByteArray()
                                    }
                                }
                            }
                        }
                        map
                    }

                    val alignedUnsigned = File(workDir, "cloned_aligned.apk")
                    ApkSignerUtils.repackApkAdvanced(
                        sourceApk = targetApk,
                        replacements = replacements,
                        outUnsignedApk = alignedUnsigned
                    ).getOrThrow()

                    ApkSignerUtils.signAndSaveApk(
                        context = this@AppClonerActivity,
                        unsignedApk = alignedUnsigned,
                        sourceApkForBackup = srcFile,
                        appName = newName,
                        outputSuffix = "cloned_signed",
                        createBackup = !isSplitBundle
                    ).getOrThrow()
                } finally {
                    workDir.deleteRecursively()
                }
            }

            dismissProgressDialog()
            result.onSuccess { signed ->
                AppPrefs.getNextCloneNumber(this@AppClonerActivity, originalPackageName, increment = true)
                showBuildSuccessDialog(signed, newPkg, mergedPartCount, usedFallback, arscPatched, detectedProtection)
            }.onFailure { err ->
                MaterialAlertDialogBuilder(this@AppClonerActivity)
                    .setTitle("Clone Failed")
                    .setMessage(err.localizedMessage ?: "Failed to clone and sign APK.")
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
            }
        }
    }

    private fun isReplaceableLauncherIcon(lowerPath: String): Boolean {
        if (lowerPath.endsWith(".9.png")) return false
        val isRaster = lowerPath.endsWith(".png") || lowerPath.endsWith(".webp")
        if (!isRaster) return false
        val inMipmapOrDrawable = lowerPath.startsWith("res/mipmap") || lowerPath.startsWith("res/drawable")
        val fileName = lowerPath.substringAfterLast('/')
        return inMipmapOrDrawable && fileName.contains("ic_launcher") && !fileName.contains("foreground") && !fileName.contains("background")
    }

    private fun resolveIconSizeForDensity(lowerPath: String): Int = when {
        lowerPath.contains("xxxhdpi") -> 192
        lowerPath.contains("xxhdpi") -> 144
        lowerPath.contains("xhdpi") -> 96
        lowerPath.contains("hdpi") -> 72
        lowerPath.contains("mdpi") -> 48
        else -> 144
    }

    private fun updateProgressSubtitle(subtitle: String) {
        progressDialog?.findViewById<android.widget.TextView>(R.id.tvProgressSubtitle)?.text = subtitle
    }

    private fun showBuildSuccessDialog(
        result: SignedApkResult,
        newPkg: String,
        mergedPartCount: Int = 1,
        usedFallback: Boolean = false,
        arscPatched: Boolean = false,
        detectedProtection: String? = null
    ) {
        val db = DialogBuildSuccessBinding.inflate(LayoutInflater.from(this))
        db.tvBuildDetails.text = buildString {
            appendLine("File: ${result.savedFile.name}")
            appendLine("Package: $newPkg")
            appendLine(if (arscPatched) "ARSC Table: Patched ($newPkg)" else "ARSC Table: Preserved")
            if (isSplitBundle && mergedPartCount > 1) {
                appendLine(
                    if (usedFallback) "Merged Splits: $mergedPartCount parts (compat fallback — some resources may miss)"
                    else "Merged Splits: $mergedPartCount parts (full ARSC merge)"
                )
            }
            if (!detectedProtection.isNullOrBlank()) {
                appendLine("Note: Detected $detectedProtection — apps with strict signature checks may close on launch after re-signing.")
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

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_IS_SPLIT_BUNDLE = "extra_is_split_bundle"
    }
}
