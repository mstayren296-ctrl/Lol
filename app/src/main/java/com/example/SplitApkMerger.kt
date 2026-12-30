package com.example

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.reandroid.apk.ApkBundle
import com.reandroid.apk.ApkModule
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile

data class SplitMergeResult(
    val signed: SignedApkResult,
    val mergedPartCount: Int,
    val partNames: List<String>
)

/**
 * Merges split APK archives (.apks / .xapk) containing base.apk + split_config.*.apk
 * into a single standalone installable signed .apk using ARSCLib ApkBundle + apksig.
 */
object SplitApkMerger {

    suspend fun mergeBundleFileToSingleApk(
        context: Context,
        bundleFile: File,
        appName: String
    ): Result<SplitMergeResult> = withContext(Dispatchers.IO) {
        runCatching {
            val workDir = File(context.cacheDir, "split_merge_${System.nanoTime()}").apply { mkdirs() }
            val splitsDir = File(workDir, "parts").apply { mkdirs() }
            val unsignedMerged = File(workDir, "merged_unsigned.apk")
            val partNames = mutableListOf<String>()

            try {
                // 1. Extract all .apk files inside .apks or .xapk (including nested directories)
                ZipFile(bundleFile).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val ze = entries.nextElement()
                        if (ze.isDirectory) continue
                        val lower = ze.name.lowercase(Locale.ROOT)
                        if (!lower.endsWith(".apk")) continue
                        val simpleName = ze.name.replace('\\', '/').substringAfterLast('/')
                        val outPart = File(splitsDir, simpleName)
                        zip.getInputStream(ze).use { input ->
                            BufferedOutputStream(FileOutputStream(outPart), 64 * 1024).use { out ->
                                input.copyTo(out)
                            }
                        }
                        partNames.add(simpleName)
                    }
                }

                if (partNames.isEmpty()) {
                    error("No .apk files found inside ${bundleFile.name}.")
                }

                // 2. Merge using ARSCLib ApkBundle (handles resources.arsc, native libs, assets & DEX)
                val apkBundle = ApkBundle()
                val mergedModule: ApkModule
                try {
                    apkBundle.loadApkDirectory(splitsDir, false)
                    mergedModule = apkBundle.mergeModules()
                    stripSplitRequirementsFromManifest(mergedModule.androidManifestBlock)
                    mergedModule.writeApk(unsignedMerged)
                } finally {
                    try {
                        apkBundle.close()
                    } catch (_: Exception) {
                        // ignore close errors
                    }
                }

                if (!unsignedMerged.exists() || unsignedMerged.length() == 0L) {
                    error("Merged APK output was empty.")
                }

                // 3. Re-align STORED entries (resources.arsc / .so) & strip stale META-INF signatures
                val alignedUnsigned = File(workDir, "merged_aligned.apk")
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = unsignedMerged,
                    outUnsignedApk = alignedUnsigned
                ).getOrThrow()

                // 4. Sign with V1/V2/V3 using active custom or built-in keystore
                val signed = ApkSignerUtils.signAndSaveApk(
                    context = context,
                    unsignedApk = alignedUnsigned,
                    sourceApkForBackup = bundleFile,
                    appName = appName,
                    outputSuffix = "merged_signed",
                    createBackup = false
                ).getOrThrow()

                SplitMergeResult(
                    signed = signed,
                    mergedPartCount = partNames.size,
                    partNames = partNames.sorted()
                )
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    suspend fun mergeBundleUriToSingleApk(
        context: Context,
        bundleUri: Uri
    ): Result<SplitMergeResult> = withContext(Dispatchers.IO) {
        val tempDir = File(context.cacheDir, "split_uri_${System.nanoTime()}").apply { mkdirs() }
        try {
            val displayName = queryDisplayName(context, bundleUri) ?: "bundle.apks"
            val appName = displayName.substringBeforeLast('.').ifBlank { "MergedApp" }
            val copied = File(tempDir, displayName)
            context.contentResolver.openInputStream(bundleUri)?.use { input ->
                BufferedOutputStream(FileOutputStream(copied), 64 * 1024).use { out ->
                    input.copyTo(out)
                }
            } ?: error("Cannot read selected archive.")
            mergeBundleFileToSingleApk(context, copied, appName)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * Removes split-only attributes & Google Play split requirement meta-data so the
     * merged APK installs cleanly as a standalone package.
     */
    private fun stripSplitRequirementsFromManifest(manifest: AndroidManifestBlock?) {
        val root: ResXmlElement = manifest?.manifestElement ?: return
        try {
            root.removeAttributeIf { attr ->
                val name = attr.name.orEmpty()
                name == "isSplitRequired" ||
                    name == "requiredSplitTypes" ||
                    name == "splitTypes"
            }
            val appElem = root.getElement("application")
            if (appElem != null) {
                appElem.removeAttributeIf { attr ->
                    attr.name.orEmpty() == "isSplitRequired"
                }
                val toRemove = mutableListOf<ResXmlElement>()
                val metaIt = appElem.getElements("meta-data")
                while (metaIt.hasNext()) {
                    val meta = metaIt.next()
                    val nameAttr = meta.searchAttributeByName("name")?.valueAsString.orEmpty()
                    if (nameAttr == "com.android.vending.splits.required" ||
                        nameAttr == "com.android.vending.splits" ||
                        nameAttr == "com.android.vending.derived.apk.id" ||
                        nameAttr == "com.android.stamp.type" ||
                        nameAttr == "com.android.stamp.source"
                    ) {
                        toRemove.add(meta)
                    }
                }
                toRemove.forEach { appElem.remove(it) }
            }
            manifest.refresh()
        } catch (_: Exception) {
            // Best-effort manifest cleanup; keep merged manifest intact on unexpected schema
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
