package com.example

import android.content.Context
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.value.ValueType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipFile

data class OptimizationResult(
    val signed: SignedApkResult,
    val originalSizeBytes: Long,
    val optimizedSizeBytes: Long
)

data class DexRedivisionResult(
    val signed: SignedApkResult,
    val originalDexCount: Int,
    val newDexCount: Int,
    val totalClassCount: Int
)

data class ResourceMinifyResult(
    val signed: SignedApkResult,
    val shortenedCount: Int,
    val originalSizeBytes: Long,
    val minifiedSizeBytes: Long
)

data class XmlBatchReplaceResult(
    val signed: SignedApkResult,
    val modifiedFilesCount: Int,
    val totalReplacements: Int
)

data class ArscStringEntry(
    val key: String, // "$resourceId|$configName"
    val resourceId: Int,
    val entryName: String,
    val configName: String,
    val originalValue: String
)

/**
 * APK power-tool suite backing the MT Manager-style FUNCTION menu:
 * - Optimize APK (Deflater.BEST_COMPRESSION + 4-byte/4096-byte alignment + strip comments + auto-sign)
 * - Dex Redivision (split/rebalance classes*.dex under the 65,536 method/field limit)
 * - Resources Minification (shorten res/ paths and update resources.arsc references)
 * - Xml Batch Replacement (decode all binary AXMLs, replace matches, re-encode & sign)
 * - Xml / ARSC Translation Mode (extract & rewrite resources.arsc string table entries)
 */
object ApkOptimizerUtils {

    private const val SAFE_METHOD_BUCKET_LIMIT = 55_000

    suspend fun optimizeApk(
        context: Context,
        sourceApk: File,
        appName: String
    ): Result<OptimizationResult> = withContext(Dispatchers.IO) {
        runCatching {
            val origSize = sourceApk.length()
            val workDir = File(context.cacheDir, "apk_opt").apply { mkdirs() }
            val unsignedFile = File(workDir, "opt_unsigned_${System.nanoTime()}.apk")
            try {
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = sourceApk,
                    outUnsignedApk = unsignedFile,
                    compressionLevel = Deflater.BEST_COMPRESSION
                ).getOrThrow()

                val signed = ApkSignerUtils.signAndSaveApk(
                    context = context,
                    unsignedApk = unsignedFile,
                    sourceApkForBackup = sourceApk,
                    appName = appName,
                    outputSuffix = "optimized_signed",
                    createBackup = true
                ).getOrThrow()

                OptimizationResult(
                    signed = signed,
                    originalSizeBytes = origSize,
                    optimizedSizeBytes = signed.fileSizeBytes
                )
            } finally {
                unsignedFile.delete()
            }
        }
    }

    suspend fun signApkDirectly(
        context: Context,
        sourceApk: File,
        appName: String
    ): Result<SignedApkResult> = withContext(Dispatchers.IO) {
        runCatching {
            val workDir = File(context.cacheDir, "apk_opt").apply { mkdirs() }
            val unsignedFile = File(workDir, "resign_unsigned_${System.nanoTime()}.apk")
            try {
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = sourceApk,
                    outUnsignedApk = unsignedFile
                ).getOrThrow()

                ApkSignerUtils.signAndSaveApk(
                    context = context,
                    unsignedApk = unsignedFile,
                    sourceApkForBackup = sourceApk,
                    appName = appName,
                    outputSuffix = "signed",
                    createBackup = true
                ).getOrThrow()
            } finally {
                unsignedFile.delete()
            }
        }
    }

    suspend fun redivideDexInApk(
        context: Context,
        sourceApk: File,
        appName: String
    ): Result<DexRedivisionResult> = withContext(Dispatchers.IO) {
        runCatching {
            val opcodes = Opcodes.getDefault()
            val workDir = File(context.cacheDir, "dex_rediv").apply { mkdirs() }
            val tempDexFiles = mutableListOf<File>()
            val oldDexNames = mutableSetOf<String>()
            val allClasses = mutableListOf<ClassDef>()

            try {
                ZipFile(sourceApk).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val ze = entries.nextElement()
                        if (!ze.isDirectory && ze.name.lowercase(Locale.ROOT).endsWith(".dex") && !ze.name.contains('/')) {
                            oldDexNames.add(ze.name)
                        }
                    }
                    if (oldDexNames.isEmpty()) error("No classes*.dex files found in APK.")

                    for (dexName in oldDexNames.sorted()) {
                        val ze = zip.getEntry(dexName) ?: continue
                        val tempDex = File(workDir, "in_${ApkUtils.sanitizeFileName(dexName)}_${System.nanoTime()}.dex")
                        zip.getInputStream(ze).use { input ->
                            tempDex.outputStream().use { output -> input.copyTo(output) }
                        }
                        tempDexFiles.add(tempDex)
                        val loaded = DexFileFactory.loadDexFile(tempDex, opcodes)
                        allClasses.addAll(loaded.classes)
                    }
                }

                // Partition classes into balanced DEX buckets safely below the 65,536 method/field ceiling
                val buckets = mutableListOf<MutableList<ClassDef>>()
                var currentBucket = mutableListOf<ClassDef>()
                var currentEstMethods = 0
                val targetChunkMethods = if (allClasses.sumOf { it.methods.count() } <= SAFE_METHOD_BUCKET_LIMIT && oldDexNames.size == 1) {
                    // Force a clean 2-way split when user invokes Dex Redivision on a single large DEX
                    (allClasses.sumOf { it.methods.count() } / 2).coerceAtLeast(100)
                } else {
                    SAFE_METHOD_BUCKET_LIMIT
                }

                for (cls in allClasses.sortedBy { it.type }) {
                    val mCount = cls.methods.count().coerceAtLeast(1)
                    if (currentBucket.isNotEmpty() && currentEstMethods + mCount > targetChunkMethods) {
                        buckets.add(currentBucket)
                        currentBucket = mutableListOf()
                        currentEstMethods = 0
                    }
                    currentBucket.add(cls)
                    currentEstMethods += mCount
                }
                if (currentBucket.isNotEmpty()) buckets.add(currentBucket)

                val newDexBytesMap = mutableMapOf<String, ByteArray>()
                buckets.forEachIndexed { idx, bucketClasses ->
                    val dexEntryName = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                    val outDex = File(workDir, "out_${idx}_${System.nanoTime()}.dex")
                    try {
                        val immutable = ImmutableDexFile(opcodes, bucketClasses)
                        DexFileFactory.writeDexFile(outDex.absolutePath, immutable)
                        newDexBytesMap[dexEntryName] = outDex.readBytes()
                    } finally {
                        outDex.delete()
                    }
                }

                val unsignedFile = File(workDir, "rediv_unsigned_${System.nanoTime()}.apk")
                try {
                    ApkSignerUtils.repackApkAdvanced(
                        sourceApk = sourceApk,
                        replacements = newDexBytesMap,
                        removals = oldDexNames,
                        outUnsignedApk = unsignedFile
                    ).getOrThrow()

                    val signed = ApkSignerUtils.signAndSaveApk(
                        context = context,
                        unsignedApk = unsignedFile,
                        sourceApkForBackup = sourceApk,
                        appName = appName,
                        outputSuffix = "redivided_signed",
                        createBackup = true
                    ).getOrThrow()

                    DexRedivisionResult(
                        signed = signed,
                        originalDexCount = oldDexNames.size,
                        newDexCount = buckets.size,
                        totalClassCount = allClasses.size
                    )
                } finally {
                    unsignedFile.delete()
                }
            } finally {
                tempDexFiles.forEach { it.delete() }
            }
        }
    }

    suspend fun minifyResourcesInApk(
        context: Context,
        sourceApk: File,
        appName: String
    ): Result<ResourceMinifyResult> = withContext(Dispatchers.IO) {
        runCatching {
            val origSize = sourceApk.length()
            val workDir = File(context.cacheDir, "res_minify").apply { mkdirs() }
            val renames = mutableMapOf<String, String>()
            val replacements = mutableMapOf<String, ByteArray>()
            var shortenedCount = 0

            ZipFile(sourceApk).use { zip ->
                val arscEntry = zip.getEntry("resources.arsc")
                    ?: error("resources.arsc not found in APK.")
                val arscBytes = zip.getInputStream(arscEntry).use { it.readBytes() }
                val table = TableBlock.load(ByteArrayInputStream(arscBytes))

                val existingZipNames = mutableSetOf<String>()
                val allEntries = zip.entries()
                while (allEntries.hasMoreElements()) {
                    existingZipNames.add(allEntries.nextElement().name.replace('\\', '/').trimStart('/'))
                }

                val usedShortPaths = mutableSetOf<String>()
                var counter = 0

                val pkgIt = table.packages
                while (pkgIt.hasNext()) {
                    val pkg = pkgIt.next()
                    val resIt = pkg.resources
                    while (resIt.hasNext()) {
                        val res = resIt.next()
                        for (entry in res) {
                            if (entry.valueType != ValueType.STRING) continue
                            val oldPath = entry.valueAsString?.replace('\\', '/')?.trimStart('/') ?: continue
                            if (!oldPath.startsWith("res/") || oldPath !in existingZipNames) continue
                            // Only shorten paths longer than 16 chars so savings are meaningful
                            if (oldPath.length <= 16 && oldPath !in renames) continue

                            val shortPath = renames.getOrPut(oldPath) {
                                val ext = oldPath.substringAfterLast('.', "")
                                var candidate: String
                                do {
                                    val code = counter.toString(36)
                                    counter++
                                    candidate = if (ext.isNotEmpty()) "res/$code.$ext" else "res/$code"
                                } while (candidate in usedShortPaths || candidate in existingZipNames)
                                usedShortPaths.add(candidate)
                                shortenedCount++
                                candidate
                            }
                            entry.setValueAsString(shortPath)
                        }
                    }
                }

                table.refreshFull()
                replacements["resources.arsc"] = table.bytes
            }

            val unsignedFile = File(workDir, "min_unsigned_${System.nanoTime()}.apk")
            try {
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = sourceApk,
                    replacements = replacements,
                    renames = renames,
                    outUnsignedApk = unsignedFile,
                    compressionLevel = Deflater.BEST_COMPRESSION
                ).getOrThrow()

                val signed = ApkSignerUtils.signAndSaveApk(
                    context = context,
                    unsignedApk = unsignedFile,
                    sourceApkForBackup = sourceApk,
                    appName = appName,
                    outputSuffix = "minified_signed",
                    createBackup = true
                ).getOrThrow()

                ResourceMinifyResult(
                    signed = signed,
                    shortenedCount = shortenedCount,
                    originalSizeBytes = origSize,
                    minifiedSizeBytes = signed.fileSizeBytes
                )
            } finally {
                unsignedFile.delete()
            }
        }
    }

    suspend fun xmlBatchReplaceInApk(
        context: Context,
        sourceApk: File,
        appName: String,
        findText: String,
        replaceText: String,
        ignoreCase: Boolean
    ): Result<XmlBatchReplaceResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (findText.isEmpty()) error("Search text cannot be empty.")
            val replacements = mutableMapOf<String, ByteArray>()
            var modifiedFiles = 0
            var totalHits = 0
            val regex = Regex(
                Regex.escape(findText),
                if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
            )

            ZipFile(sourceApk).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val ze = entries.nextElement()
                    if (ze.isDirectory) continue
                    val name = ze.name
                    val lower = name.lowercase(Locale.ROOT)
                    if (!lower.endsWith(".xml")) continue

                    val rawBytes = try {
                        zip.getInputStream(ze).use { it.readBytes() }
                    } catch (_: Exception) {
                        continue
                    }

                    if (AxmlUtils.isBinaryXml(rawBytes)) {
                        val decoded = AxmlUtils.decodeBinaryXml(rawBytes).getOrNull() ?: continue
                        val hitCount = regex.findAll(decoded).count()
                        if (hitCount > 0) {
                            val updatedXml = regex.replace(decoded, Regex.escapeReplacement(replaceText))
                            val reencoded = AxmlUtils.encodeXmlToBinary(updatedXml, rawBytes).getOrNull() ?: continue
                            replacements[name] = reencoded
                            modifiedFiles++
                            totalHits += hitCount
                        }
                    } else if (!AxmlUtils.isLikelyBinary(rawBytes)) {
                        val text = rawBytes.toString(Charsets.UTF_8)
                        val hitCount = regex.findAll(text).count()
                        if (hitCount > 0) {
                            val updatedText = regex.replace(text, Regex.escapeReplacement(replaceText))
                            replacements[name] = updatedText.toByteArray(Charsets.UTF_8)
                            modifiedFiles++
                            totalHits += hitCount
                        }
                    }
                }
            }

            if (modifiedFiles == 0) {
                error("No matches for \"$findText\" were found in any XML file.")
            }

            val workDir = File(context.cacheDir, "xml_batch").apply { mkdirs() }
            val unsignedFile = File(workDir, "xmlbatch_unsigned_${System.nanoTime()}.apk")
            try {
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = sourceApk,
                    replacements = replacements,
                    outUnsignedApk = unsignedFile
                ).getOrThrow()

                val signed = ApkSignerUtils.signAndSaveApk(
                    context = context,
                    unsignedApk = unsignedFile,
                    sourceApkForBackup = sourceApk,
                    appName = appName,
                    outputSuffix = "xml_replaced_signed",
                    createBackup = true
                ).getOrThrow()

                XmlBatchReplaceResult(
                    signed = signed,
                    modifiedFilesCount = modifiedFiles,
                    totalReplacements = totalHits
                )
            } finally {
                unsignedFile.delete()
            }
        }
    }

    suspend fun extractArscStrings(
        apkFile: File,
        maxEntries: Int = 2000
    ): Result<List<ArscStringEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val list = mutableListOf<ArscStringEntry>()
            ZipFile(apkFile).use { zip ->
                val arscEntry = zip.getEntry("resources.arsc")
                    ?: error("resources.arsc not found in APK.")
                val table = TableBlock.load(zip.getInputStream(arscEntry))
                val pkgIt = table.packages
                while (pkgIt.hasNext()) {
                    val pkg = pkgIt.next()
                    val resIt = pkg.getResources("string")
                    while (resIt.hasNext()) {
                        val res = resIt.next()
                        for (entry in res) {
                            if (entry.valueType != ValueType.STRING) continue
                            val text = entry.valueAsString ?: continue
                            if (text.isBlank()) continue
                            val configName = entry.resConfig?.qualifiers.orEmpty().ifBlank { "default" }
                            val key = "${res.resourceId}|$configName"
                            list.add(
                                ArscStringEntry(
                                    key = key,
                                    resourceId = res.resourceId,
                                    entryName = res.name.orEmpty(),
                                    configName = configName,
                                    originalValue = text
                                )
                            )
                            if (list.size >= maxEntries) return@runCatching list
                        }
                    }
                }
            }
            list
        }
    }

    suspend fun applyArscStringTranslations(
        context: Context,
        sourceApk: File,
        appName: String,
        translationsByKey: Map<String, String>
    ): Result<Pair<SignedApkResult, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            if (translationsByKey.isEmpty()) error("No translations entered.")
            var replacedCount = 0
            val newArscBytes: ByteArray = ZipFile(sourceApk).use { zip ->
                val arscEntry = zip.getEntry("resources.arsc")
                    ?: error("resources.arsc not found in APK.")
                val table = TableBlock.load(zip.getInputStream(arscEntry))
                val pkgIt = table.packages
                while (pkgIt.hasNext()) {
                    val pkg = pkgIt.next()
                    val resIt = pkg.getResources("string")
                    while (resIt.hasNext()) {
                        val res = resIt.next()
                        for (entry in res) {
                            if (entry.valueType != ValueType.STRING) continue
                            val configName = entry.resConfig?.qualifiers.orEmpty().ifBlank { "default" }
                            val key = "${res.resourceId}|$configName"
                            val replacement = translationsByKey[key]
                            if (replacement != null && replacement != entry.valueAsString) {
                                entry.setValueAsString(replacement)
                                replacedCount++
                            }
                        }
                    }
                }
                if (replacedCount == 0) error("No matching string entries were modified.")
                table.refreshFull()
                table.bytes
            }

            val workDir = File(context.cacheDir, "arsc_trans").apply { mkdirs() }
            val unsignedFile = File(workDir, "arsctrans_unsigned_${System.nanoTime()}.apk")
            try {
                ApkSignerUtils.repackApkAdvanced(
                    sourceApk = sourceApk,
                    replacements = mapOf("resources.arsc" to newArscBytes),
                    outUnsignedApk = unsignedFile
                ).getOrThrow()

                val signed = ApkSignerUtils.signAndSaveApk(
                    context = context,
                    unsignedApk = unsignedFile,
                    sourceApkForBackup = sourceApk,
                    appName = appName,
                    outputSuffix = "xml_translated_signed",
                    createBackup = true
                ).getOrThrow()

                signed to replacedCount
            } finally {
                unsignedFile.delete()
            }
        }
    }
}
