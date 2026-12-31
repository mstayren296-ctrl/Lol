package com.example

import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class AppItem(
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val isSystemApp: Boolean,
    val sourceDir: String,
    val splitSourceDirs: List<String>,
    val totalSizeBytes: Long,
    val icon: Drawable
) {
    val isSplitApk: Boolean get() = splitSourceDirs.isNotEmpty()
    val partCount: Int get() = 1 + splitSourceDirs.size
}

data class ExtractedApkInfo(
    val app: AppItem,
    val savedFile: File,
    val displayPath: String,
    val fileSizeBytes: Long,
    val signatureScheme: String,
    val isBundle: Boolean
)

data class ZipItemEntry(
    val name: String,
    val fullPath: String,
    val isDirectory: Boolean,
    val isParentItem: Boolean = false,
    val size: Long = 0L,
    val compressedSize: Long = 0L,
    val crc: Long = -1L,
    val method: Int = -1,
    val lastModified: Long = 0L,
    val childCount: Int = 0
)

data class ZipDirectoryListing(
    val currentPath: String,
    val entries: List<ZipItemEntry>,
    val folderCount: Int,
    val fileCount: Int
)

object ApkUtils {

    private const val EXTRACT_FOLDER_NAME = "MT_Extractor"
    private const val EXTRACTED_FILES_SUBFOLDER = "Extracted_Files"
    private const val IO_BUFFER_SIZE = 64 * 1024

    // APK Signing Block constants
    private const val APK_SIG_BLOCK_MAGIC_LOW = 0x20676953204b5041L // "APK Sig "
    private const val APK_SIG_BLOCK_MAGIC_HIGH = 0x3234206b636f6c42L // "Block 42"
    private const val APK_SIGNATURE_SCHEME_V2_BLOCK_ID = 0x7109871a
    private const val APK_SIGNATURE_SCHEME_V3_BLOCK_ID = 0xf05368c0.toInt()
    private const val APK_SIGNATURE_SCHEME_V31_BLOCK_ID = 0x1b93ad61

    private val sizeDecimalFormat = DecimalFormat("0.00")
    private val exactBytesFormat = DecimalFormat("#,###")

    suspend fun loadInstalledApps(context: Context): List<AppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val pkgMap = LinkedHashMap<String, PackageInfo>()

        // 1. Primary query including disabled components so OEM/system/hidden apps are never missed
        val packages: List<PackageInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(
                    PackageManager.PackageInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(PackageManager.MATCH_DISABLED_COMPONENTS)
            }
        } catch (_: Exception) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledPackages(0)
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
        for (pkg in packages) {
            pkgMap[pkg.packageName] = pkg
        }

        // 2. Fallback merge from LAUNCHER activities (guarantees every home-screen app appears on strict ROMs)
        try {
            val launchIntent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    launchIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
            }
            for (ri in resolveInfos) {
                val pName = ri.activityInfo?.packageName ?: continue
                if (pName !in pkgMap) {
                    val info = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getPackageInfo(pName, PackageManager.PackageInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(pName, 0)
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (info != null) {
                        pkgMap[pName] = info
                    }
                }
            }
        } catch (_: Exception) {
            // Ignore launcher fallback failures
        }

        // 3. Fallback merge from getInstalledApplications in case any package lacks a PackageInfo entry
        try {
            val appInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(
                    PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
            }
            for (ai in appInfos) {
                if (ai.packageName !in pkgMap) {
                    val info = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getPackageInfo(ai.packageName, PackageManager.PackageInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(ai.packageName, 0)
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (info != null) {
                        pkgMap[ai.packageName] = info
                    }
                }
            }
        } catch (_: Exception) {
            // Ignore fallback failures
        }

        pkgMap.values.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val sourceDir = appInfo.sourceDir?.takeIf { File(it).exists() }
                ?: appInfo.publicSourceDir?.takeIf { File(it).exists() }
                ?: return@mapNotNull null
            val baseFile = File(sourceDir)

            val splits = appInfo.splitSourceDirs?.filter { File(it).exists() }
                ?: appInfo.splitPublicSourceDirs?.filter { File(it).exists() }
                ?: emptyList()
            var totalBytes = baseFile.length()
            for (split in splits) {
                totalBytes += File(split).length()
            }

            val label = try {
                pm.getApplicationLabel(appInfo).toString().ifBlank { pkgInfo.packageName }
            } catch (_: Exception) {
                pkgInfo.packageName
            }

            val icon = try {
                pm.getApplicationIcon(appInfo)
            } catch (_: Exception) {
                pm.defaultActivityIcon
            }

            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }

            AppItem(
                appName = label,
                packageName = pkgInfo.packageName,
                versionName = pkgInfo.versionName ?: "1.0",
                versionCode = versionCode,
                isSystemApp = isSystem,
                sourceDir = sourceDir,
                splitSourceDirs = splits,
                totalSizeBytes = totalBytes,
                icon = icon
            )
        }.sortedBy { it.appName.lowercase(Locale.getDefault()) }
    }

    suspend fun extractApp(context: Context, app: AppItem): Result<ExtractedApkInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val safeName = sanitizeFileName(app.appName)
                val safeVersion = sanitizeFileName(app.versionName)
                val isBundle = app.isSplitApk
                val extension = if (isBundle) "apks" else "apk"
                val fileName = "${safeName}_${safeVersion}.$extension"

                val destDir = getPublicExtractorDir(context)
                var targetFile = File(destDir, fileName)
                var displayPath = targetFile.absolutePath

                val writeDirectOk = try {
                    if (!destDir.exists()) destDir.mkdirs()
                    writeApkOrBundleToFile(app, targetFile, isBundle)
                    true
                } catch (_: Exception) {
                    false
                }

                if (!writeDirectOk) {
                    // Scoped Storage fallback: keep a readable working copy in app external/cache dir
                    // for ZipFile & FileProvider AND mirror into public MediaStore.Downloads.
                    val fallbackDir = File(
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.cacheDir,
                        EXTRACT_FOLDER_NAME
                    )
                    if (!fallbackDir.exists()) fallbackDir.mkdirs()
                    targetFile = File(fallbackDir, fileName)
                    writeApkOrBundleToFile(app, targetFile, isBundle)

                    val mime = if (isBundle) "application/zip" else "application/vnd.android.package-archive"
                    val mediaPath = saveToMediaStoreDownloads(context, targetFile, fileName, mime, EXTRACT_FOLDER_NAME)
                    displayPath = mediaPath ?: targetFile.absolutePath
                } else {
                    scanFile(context, targetFile)
                }

                val sigScheme = detectSignatureScheme(app.sourceDir)

                ExtractedApkInfo(
                    app = app,
                    savedFile = targetFile,
                    displayPath = displayPath,
                    fileSizeBytes = targetFile.length(),
                    signatureScheme = sigScheme,
                    isBundle = isBundle
                )
            }
        }

    private fun writeApkOrBundleToFile(app: AppItem, destFile: File, isBundle: Boolean) {
        if (destFile.exists()) {
            destFile.delete()
        }
        val tempFile = File(destFile.parentFile, ".${destFile.name}.tmp")
        try {
            if (!isBundle) {
                FileInputStream(File(app.sourceDir)).use { input ->
                    BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE).use { output ->
                        input.copyTo(output, IO_BUFFER_SIZE)
                    }
                }
            } else {
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE)).use { zos ->
                    // APKs are already zip-compressed; NO_COMPRESSION keeps bundling instant.
                    zos.setLevel(Deflater.NO_COMPRESSION)
                    val allParts = mutableListOf(File(app.sourceDir) to "base.apk")
                    app.splitSourceDirs.forEachIndexed { idx, path ->
                        val splitFile = File(path)
                        val entryName = splitFile.name.ifBlank { "split_$idx.apk" }
                        allParts.add(splitFile to entryName)
                    }
                    val usedNames = mutableSetOf<String>()
                    for ((file, rawName) in allParts) {
                        var name = rawName
                        var counter = 1
                        while (!usedNames.add(name)) {
                            val base = rawName.removeSuffix(".apk")
                            name = "${base}_$counter.apk"
                            counter++
                        }
                        zos.putNextEntry(ZipEntry(name))
                        BufferedInputStream(FileInputStream(file), IO_BUFFER_SIZE).use { bis ->
                            bis.copyTo(zos, IO_BUFFER_SIZE)
                        }
                        zos.closeEntry()
                    }
                }
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    /**
     * Detects APK signature schemes (V1, V2, V3, V3.1) directly from the APK binary
     * without requiring external reverse-engineering libraries.
     */
    fun detectSignatureScheme(apkPath: String): String {
        val file = File(apkPath)
        if (!file.exists()) return "Unknown"

        val schemes = mutableListOf<String>()

        // V1 (JAR signing): check for META-INF/*.SF alongside signature block file
        val hasV1 = try {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                var foundSf = false
                var foundCert = false
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name.uppercase(Locale.ROOT)
                    if (name.startsWith("META-INF/") && !name.substringAfter("META-INF/").contains('/')) {
                        if (name.endsWith(".SF")) foundSf = true
                        if (name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC")) {
                            foundCert = true
                        }
                        if (foundSf && foundCert) break
                    }
                }
                foundSf && foundCert
            }
        } catch (_: Exception) {
            false
        }
        if (hasV1) schemes.add("V1")

        // V2 / V3 / V3.1: parse APK Signing Block immediately preceding Central Directory
        val blockIds = readApkSigningBlockIds(file)
        if (APK_SIGNATURE_SCHEME_V2_BLOCK_ID in blockIds) schemes.add("V2")
        if (APK_SIGNATURE_SCHEME_V3_BLOCK_ID in blockIds) schemes.add("V3")
        if (APK_SIGNATURE_SCHEME_V31_BLOCK_ID in blockIds) schemes.add("V3.1")

        return if (schemes.isEmpty()) "Unsigned / Unknown" else schemes.joinToString(" + ")
    }

    private fun readApkSigningBlockIds(file: File): Set<Int> {
        val ids = mutableSetOf<Int>()
        try {
            RandomAccessFile(file, "r").use { raf ->
                val fileSize = raf.length()
                if (fileSize < 22) return emptySet()

                // Locate End of Central Directory (EOCD) record (last 64KB + 22B)
                val maxSearch = minOf(fileSize, 65557L).toInt()
                val tailBuf = ByteArray(maxSearch)
                raf.seek(fileSize - maxSearch)
                raf.readFully(tailBuf)

                var eocdOffset = -1
                for (i in maxSearch - 22 downTo 0) {
                    if (tailBuf[i] == 0x50.toByte() &&
                        tailBuf[i + 1] == 0x4b.toByte() &&
                        tailBuf[i + 2] == 0x05.toByte() &&
                        tailBuf[i + 3] == 0x06.toByte()
                    ) {
                        eocdOffset = i
                        break
                    }
                }
                if (eocdOffset < 0) return emptySet()

                val cdOffset = ByteBuffer.wrap(tailBuf, eocdOffset + 16, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int.toLong() and 0xFFFFFFFFL

                if (cdOffset < 32 || cdOffset > fileSize) return emptySet()

                // Check APK Sig Block 42 magic (16 bytes) + size of block (8 bytes) before CD
                val footerBuf = ByteArray(24)
                raf.seek(cdOffset - 24)
                raf.readFully(footerBuf)
                val footer = ByteBuffer.wrap(footerBuf).order(ByteOrder.LITTLE_ENDIAN)
                val blockSizeInFooter = footer.long
                val magicLow = footer.long
                val magicHigh = footer.long

                if (magicLow != APK_SIG_BLOCK_MAGIC_LOW || magicHigh != APK_SIG_BLOCK_MAGIC_HIGH) {
                    return emptySet()
                }

                val totalSize = blockSizeInFooter + 8L
                val blockStart = cdOffset - totalSize
                if (blockStart < 0 || totalSize > 16 * 1024 * 1024) return emptySet()

                val blockBytes = ByteArray(totalSize.toInt())
                raf.seek(blockStart)
                raf.readFully(blockBytes)

                val bb = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
                val blockSizeInHeader = bb.long
                if (blockSizeInHeader != blockSizeInFooter) return emptySet()

                val pairsEnd = blockBytes.size - 24
                while (bb.position() + 12 <= pairsEnd) {
                    val pairLen = bb.long
                    if (pairLen < 4 || bb.position() + pairLen > pairsEnd) break
                    val id = bb.int
                    ids.add(id)
                    bb.position(bb.position() + (pairLen - 4).toInt())
                }
            }
        } catch (_: Exception) {
            return emptySet()
        }
        return ids
    }

    /**
     * Parses a ZIP/APK/APKS archive into a flat map of directory path -> sorted children.
     * Keys use "" for root and "dir/subdir/" for subdirectories.
     */
    suspend fun buildZipTree(zipFilePath: String): Result<Map<String, List<ZipItemEntry>>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(zipFilePath)
                if (!file.exists()) throw IOException("Archive not found: $zipFilePath")

                val allDirs = mutableSetOf("")
                val dirMeta = mutableMapOf<String, Long>()
                val filesByParent = mutableMapOf<String, MutableList<ZipItemEntry>>()
                val subDirsByParent = mutableMapOf<String, MutableSet<String>>()

                ZipFile(file).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val rawName = entry.name.replace('\\', '/').trimStart('/')
                        if (rawName.isBlank()) continue

                        if (entry.isDirectory || rawName.endsWith("/")) {
                            val dirPath = rawName.trimEnd('/') + "/"
                            registerDirectoryAncestors(dirPath, allDirs, subDirsByParent)
                            dirMeta[dirPath] = entry.time.coerceAtLeast(0L)
                        } else {
                            val lastSlash = rawName.lastIndexOf('/')
                            val parent = if (lastSlash >= 0) rawName.substring(0, lastSlash + 1) else ""
                            val fileName = if (lastSlash >= 0) rawName.substring(lastSlash + 1) else rawName

                            if (parent.isNotEmpty()) {
                                registerDirectoryAncestors(parent, allDirs, subDirsByParent)
                            }

                            val zipItem = ZipItemEntry(
                                name = fileName,
                                fullPath = rawName,
                                isDirectory = false,
                                size = entry.size.coerceAtLeast(0L),
                                compressedSize = entry.compressedSize.coerceAtLeast(0L),
                                crc = entry.crc,
                                method = entry.method,
                                lastModified = entry.time.coerceAtLeast(0L)
                            )
                            filesByParent.getOrPut(parent) { mutableListOf() }.add(zipItem)
                        }
                    }
                }

                // Build final sorted listings per directory
                val result = mutableMapOf<String, List<ZipItemEntry>>()
                for (dir in allDirs) {
                    val folders = subDirsByParent[dir].orEmpty()
                        .sortedBy { it.lowercase(Locale.getDefault()) }
                        .map { folderPath ->
                            val trimmed = folderPath.trimEnd('/')
                            val name = trimmed.substringAfterLast('/')
                            val childCount = (subDirsByParent[folderPath]?.size ?: 0) +
                                (filesByParent[folderPath]?.size ?: 0)
                            ZipItemEntry(
                                name = name,
                                fullPath = folderPath,
                                isDirectory = true,
                                lastModified = dirMeta[folderPath] ?: 0L,
                                childCount = childCount
                            )
                        }

                    val files = filesByParent[dir].orEmpty()
                        .sortedBy { it.name.lowercase(Locale.getDefault()) }

                    result[dir] = folders + files
                }
                result
            }
        }

    private fun registerDirectoryAncestors(
        dirPath: String,
        allDirs: MutableSet<String>,
        subDirsByParent: MutableMap<String, MutableSet<String>>
    ) {
        val parts = dirPath.trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        for (part in parts) {
            val next = "$current$part/"
            allDirs.add(next)
            subDirsByParent.getOrPut(current) { mutableSetOf() }.add(next)
            current = next
        }
    }

    suspend fun extractEntry(
        context: Context,
        zipFilePath: String,
        appName: String,
        entry: ZipItemEntry
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safeAppFolder = sanitizeFileName(appName)
            val baseExtractDir = File(
                getPublicExtractorDir(context),
                "$EXTRACTED_FILES_SUBFOLDER/$safeAppFolder"
            )
            val useDirectPublic = try {
                baseExtractDir.mkdirs() || baseExtractDir.exists()
            } catch (_: Exception) {
                false
            }

            val destRoot = if (useDirectPublic) {
                baseExtractDir
            } else {
                File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                    "$EXTRACT_FOLDER_NAME/$EXTRACTED_FILES_SUBFOLDER/$safeAppFolder"
                ).apply { mkdirs() }
            }

            val savedTarget = ZipFile(File(zipFilePath)).use { zip ->
                if (entry.isDirectory) {
                    val prefix = entry.fullPath.trimEnd('/') + "/"
                    val entries = zip.entries()
                    var count = 0
                    while (entries.hasMoreElements()) {
                        val ze = entries.nextElement()
                        val normalized = ze.name.replace('\\', '/').trimStart('/')
                        if (normalized.startsWith(prefix)) {
                            val outFile = safeZipOutputFile(destRoot, normalized)
                            if (ze.isDirectory || normalized.endsWith("/")) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                zip.getInputStream(ze).use { input ->
                                    BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { out ->
                                        input.copyTo(out, IO_BUFFER_SIZE)
                                    }
                                }
                                scanFile(context, outFile)
                                count++
                            }
                        }
                    }
                    if (count == 0) {
                        val emptyDir = safeZipOutputFile(destRoot, prefix)
                        emptyDir.mkdirs()
                    }
                    safeZipOutputFile(destRoot, entry.fullPath.trimEnd('/'))
                } else {
                    val ze = zip.getEntry(entry.fullPath)
                        ?: throw IOException("Entry not found: ${entry.fullPath}")
                    val outFile = safeZipOutputFile(destRoot, entry.fullPath)
                    outFile.parentFile?.mkdirs()
                    zip.getInputStream(ze).use { input ->
                        BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { out ->
                            input.copyTo(out, IO_BUFFER_SIZE)
                        }
                    }
                    if (useDirectPublic) {
                        scanFile(context, outFile)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val relSub = "$EXTRACT_FOLDER_NAME/$EXTRACTED_FILES_SUBFOLDER/$safeAppFolder"
                        val subDir = entry.fullPath.substringBeforeLast('/', "")
                        val fullRel = if (subDir.isNotEmpty()) "$relSub/$subDir" else relSub
                        saveToMediaStoreDownloads(context, outFile, outFile.name, "application/octet-stream", fullRel)
                    }
                    outFile
                }
            }
            savedTarget.absolutePath
        }
    }

    suspend fun extractAll(
        context: Context,
        zipFilePath: String,
        appName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safeAppFolder = sanitizeFileName(appName)
            val baseExtractDir = File(
                getPublicExtractorDir(context),
                "$EXTRACTED_FILES_SUBFOLDER/$safeAppFolder"
            )
            val useDirectPublic = try {
                baseExtractDir.mkdirs() || baseExtractDir.exists()
            } catch (_: Exception) {
                false
            }
            val destRoot = if (useDirectPublic) {
                baseExtractDir
            } else {
                File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                    "$EXTRACT_FOLDER_NAME/$EXTRACTED_FILES_SUBFOLDER/$safeAppFolder"
                ).apply { mkdirs() }
            }

            ZipFile(File(zipFilePath)).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val ze = entries.nextElement()
                    val normalized = ze.name.replace('\\', '/').trimStart('/')
                    if (normalized.isBlank()) continue
                    val outFile = safeZipOutputFile(destRoot, normalized)
                    if (ze.isDirectory || normalized.endsWith("/")) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        zip.getInputStream(ze).use { input ->
                            BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { out ->
                                input.copyTo(out, IO_BUFFER_SIZE)
                            }
                        }
                    }
                }
            }
            destRoot.absolutePath
        }
    }

    suspend fun extractNestedApkToCache(
        context: Context,
        parentZipPath: String,
        entryPath: String
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheSubDir = File(context.cacheDir, "nested_apks").apply { mkdirs() }
            val safeName = sanitizeFileName(entryPath.substringAfterLast('/'))
            val outFile = File(cacheSubDir, safeName)
            ZipFile(File(parentZipPath)).use { zip ->
                val ze = zip.getEntry(entryPath)
                    ?: throw IOException("Nested APK not found: $entryPath")
                zip.getInputStream(ze).use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { out ->
                        input.copyTo(out, IO_BUFFER_SIZE)
                    }
                }
            }
            outFile
        }
    }

    private fun safeZipOutputFile(destDir: File, entryPath: String): File {
        val destCanonical = destDir.canonicalPath
        val outFile = File(destDir, entryPath)
        val outCanonical = outFile.canonicalPath
        if (!outCanonical.startsWith(destCanonical + File.separator) && outCanonical != destCanonical) {
            throw SecurityException("Blocked unsafe zip entry path: $entryPath")
        }
        return outFile
    }

    fun getPublicExtractorDir(context: Context): File {
        return try {
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(downloads, EXTRACT_FOLDER_NAME)
        } catch (_: Exception) {
            File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                EXTRACT_FOLDER_NAME
            )
        }
    }

    private fun saveToMediaStoreDownloads(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        relativeSubFolder: String
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relativeSubFolder")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, IO_BUFFER_SIZE)
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "/storage/emulated/0/Download/$relativeSubFolder/$displayName"
        } catch (_: Exception) {
            null
        }
    }

    private fun scanFile(context: Context, file: File) {
        try {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        } catch (_: Exception) {
            // Ignore scan failures on older devices
        }
    }

    fun getFileProviderUri(context: Context, file: File): Uri {
        val authority = "${context.packageName}.fileprovider"
        return FileProvider.getUriForFile(context, authority, file)
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return cleaned.ifBlank { "app" }.take(64)
    }

    fun formatSizeMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return "${sizeDecimalFormat.format(mb)} MB"
    }

    fun formatSizeDetailed(bytes: Long): String {
        val mb = formatSizeMb(bytes)
        return "$mb (${exactBytesFormat.format(bytes)} B)"
    }

    fun formatEntrySize(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "${sizeDecimalFormat.format(bytes / 1024.0)} KB"
            else -> formatSizeMb(bytes)
        }
    }

    fun formatDate(timestampMillis: Long): String {
        if (timestampMillis <= 0L) return "—"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestampMillis))
    }

    fun formatCrc32(crc: Long): String {
        if (crc < 0L) return "—"
        return String.format(Locale.ROOT, "0x%08X", crc)
    }

    fun formatCompressionMethod(method: Int): String = when (method) {
        ZipEntry.STORED -> "STORED (0)"
        ZipEntry.DEFLATED -> "DEFLATED (8)"
        else -> "UNKNOWN ($method)"
    }
}
