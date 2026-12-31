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

data class MergedSplitParts(
    val partCount: Int,
    val partNames: List<String>,
    val usedFallbackMerge: Boolean
)

/**
 * Merges split APK archives (.apks / .xapk) containing base.apk + split_config.*.apk
 * into a single standalone installable signed .apk using ARSCLib ApkBundle + apksig.
 */
object SplitApkMerger {

    /**
     * Merges all .apk parts inside [bundleFile] into a single unsigned standalone APK at [outUnsignedApk].
     * Uses ARSCLib [ApkBundle.mergeModules] first (merging resources.arsc, res/, lib/, assets/, and DEX),
     * and falls back to copying native libs/assets/DEX/missing resources from splits onto base.apk if ARSCLib
     * throws on an unusual bundle schema.
     */
    suspend fun mergeBundleToUnsignedApk(
        context: Context,
        bundleFile: File,
        outUnsignedApk: File
    ): Result<MergedSplitParts> = withContext(Dispatchers.IO) {
        runCatching {
            val workDir = File(context.cacheDir, "split_extract_${System.nanoTime()}").apply { mkdirs() }
            val splitsDir = File(workDir, "parts").apply { mkdirs() }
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

                outUnsignedApk.parentFile?.mkdirs()

                // Single APK inside bundle — just copy it out cleanly
                if (partNames.size == 1) {
                    val onlyApk = File(splitsDir, partNames.first())
                    onlyApk.copyTo(outUnsignedApk, overwrite = true)
                    return@runCatching MergedSplitParts(
                        partCount = 1,
                        partNames = partNames.sorted(),
                        usedFallbackMerge = false
                    )
                }

                // 2. Primary merge using ARSCLib ApkBundle (handles resources.arsc, native libs, assets & DEX)
                var usedFallback = false
                val arscResult = runCatching {
                    val apkBundle = ApkBundle()
                    try {
                        apkBundle.loadApkDirectory(splitsDir, false)
                        val mergedModule: ApkModule = apkBundle.mergeModules()
                        stripSplitRequirementsFromManifest(mergedModule.androidManifestBlock)
                        mergedModule.writeApk(outUnsignedApk)
                    } finally {
                        try {
                            apkBundle.close()
                        } catch (_: Exception) {
                            // ignore close errors
                        }
                    }
                    if (!outUnsignedApk.exists() || outUnsignedApk.length() == 0L) {
                        error("Merged APK output was empty.")
                    }
                }

                // 3. Fallback merge if ARSCLib hits an unexpected resource table schema
                if (arscResult.isFailure) {
                    usedFallback = true
                    fallbackMergeSplits(splitsDir, partNames, outUnsignedApk)
                }

                MergedSplitParts(
                    partCount = partNames.size,
                    partNames = partNames.sorted(),
                    usedFallbackMerge = usedFallback
                )
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    private fun fallbackMergeSplits(
        splitsDir: File,
        partNames: List<String>,
        outUnsignedApk: File
    ) {
        val baseName = partNames.firstOrNull { it.equals("base.apk", ignoreCase = true) }
            ?: partNames.maxByOrNull { File(splitsDir, it).length() }
            ?: error("Could not locate base.apk inside split bundle.")
        val baseFile = File(splitsDir, baseName)
        val splitFiles = partNames
            .filterNot { it == baseName }
            .map { File(splitsDir, it) }
            .filter { it.exists() }

        val writtenNames = mutableSetOf<String>()
        val buffer = ByteArray(64 * 1024)
        BufferedOutputStream(FileOutputStream(outUnsignedApk), 64 * 1024).use { bos ->
            java.util.zip.ZipOutputStream(bos).use { zos ->
                // First copy base.apk entries
                ZipFile(baseFile).use { baseZip ->
                    val entries = baseZip.entries()
                    while (entries.hasMoreElements()) {
                        val ze = entries.nextElement()
                        if (ze.isDirectory) continue
                        val norm = ze.name.replace('\\', '/').trimStart('/')
                        if (ApkSignerUtils.isOldSignatureEntry(norm)) continue
                        if (!writtenNames.add(norm)) continue
                        val outEntry = java.util.zip.ZipEntry(norm).apply {
                            method = java.util.zip.ZipEntry.DEFLATED
                        }
                        zos.putNextEntry(outEntry)
                        baseZip.getInputStream(ze).use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                zos.write(buffer, 0, read)
                            }
                        }
                        zos.closeEntry()
                    }
                }

                // Then merge lib/**, assets/**, extra DEX, and non-conflicting res/** from every split APK
                for (splitFile in splitFiles) {
                    ZipFile(splitFile).use { splitZip ->
                        val entries = splitZip.entries()
                        while (entries.hasMoreElements()) {
                            val ze = entries.nextElement()
                            if (ze.isDirectory) continue
                            val norm = ze.name.replace('\\', '/').trimStart('/')
                            if (norm == "AndroidManifest.xml" || norm == "resources.arsc") continue
                            if (ApkSignerUtils.isOldSignatureEntry(norm)) continue
                            if (!writtenNames.add(norm)) continue
                            val outEntry = java.util.zip.ZipEntry(norm).apply {
                                method = java.util.zip.ZipEntry.DEFLATED
                            }
                            zos.putNextEntry(outEntry)
                            splitZip.getInputStream(ze).use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    zos.write(buffer, 0, read)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                }
            }
        }
    }

    suspend fun mergeBundleFileToSingleApk(
        context: Context,
        bundleFile: File,
        appName: String
    ): Result<SplitMergeResult> = withContext(Dispatchers.IO) {
        runCatching {
            val workDir = File(context.cacheDir, "split_merge_${System.nanoTime()}").apply { mkdirs() }
            val unsignedMerged = File(workDir, "merged_unsigned.apk")

            try {
                val mergedParts = mergeBundleToUnsignedApk(context, bundleFile, unsignedMerged).getOrThrow()

                // Re-align STORED entries (resources.arsc / .so) & strip stale META-INF signatures
                val alignedUnsigned = File(workDir, "merged_aligned.apk")
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = unsignedMerged,
                    outUnsignedApk = alignedUnsigned
                ).getOrThrow()

                // Sign with V1/V2/V3 using active custom or built-in keystore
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
                    mergedPartCount = mergedParts.partCount,
                    partNames = mergedParts.partNames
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
    internal fun stripSplitRequirementsFromManifest(manifest: AndroidManifestBlock?) {
        val root: ResXmlElement = manifest?.manifestElement ?: return
        try {
            root.removeAttributeIf { attr ->
                val name = attr.name.orEmpty()
                name == "isSplitRequired" ||
                    name == "requiredSplitTypes" ||
                    name == "splitTypes" ||
                    name == "isolatedSplits" ||
                    name == "split" ||
                    name == "configForSplit" ||
                    name == "isFeatureSplit"
            }
            val usesSplitToRemove = mutableListOf<ResXmlElement>()
            val topIt = root.getElements()
            while (topIt.hasNext()) {
                val el = topIt.next()
                if (el.name == "uses-split") {
                    usesSplitToRemove.add(el)
                }
            }
            usesSplitToRemove.forEach { root.remove(it) }

            val appElem = root.getElement("application")
            if (appElem != null) {
                appElem.removeAttributeIf { attr ->
                    val name = attr.name.orEmpty()
                    name == "isSplitRequired" ||
                        name == "requiredSplitTypes" ||
                        name == "splitTypes" ||
                        name == "isolatedSplits" ||
                        name == "testOnly"
                }
                val toRemove = mutableListOf<ResXmlElement>()
                val metaIt = appElem.getElements("meta-data")
                while (metaIt.hasNext()) {
                    val meta = metaIt.next()
                    val nameAttr = meta.searchAttributeByResourceId(AndroidManifestBlock.ID_name)?.valueAsString
                        ?: meta.searchAttributeByName("name")?.valueAsString
                        ?: ""
                    if (nameAttr == "com.android.vending.splits.required" ||
                        nameAttr == "com.android.vending.splits" ||
                        nameAttr == "com.android.vending.derived.apk.id" ||
                        nameAttr == "com.android.stamp.type" ||
                        nameAttr == "com.android.stamp.source" ||
                        nameAttr == "com.android.dynamic.apk.fused.modules"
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
