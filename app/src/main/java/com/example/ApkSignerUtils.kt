package com.example

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.android.apksig.ApkSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class SignedApkResult(
    val savedFile: File,
    val displayPath: String,
    val fileSizeBytes: Long,
    val signatureScheme: String,
    val backupPath: String? = null
)

/**
 * Handles alignment-preserving ZIP entry replacement, on-device self-signed test
 * keystore generation (no hardcoded private keys), and Google apksig V1/V2/V3 signing.
 */
object ApkSignerUtils {

    private const val KEYSTORE_FILE_NAME = "mt_extractor_debug_signer.p12"
    private const val KEY_ALIAS = "mt_debug_key"
    private const val KEYSTORE_PASSWORD_FILE = "mt_extractor_signer.pass"
    private const val IO_BUFFER_SIZE = 64 * 1024

    /**
     * Replaces [entryPath] inside [sourceApk] with [newBytes] and writes the unsigned APK to [outUnsignedApk].
     * - Strips stale META-INF signature entries so apksig can cleanly re-sign.
     * - Preserves STORED (uncompressed) entries such as resources.arsc (4-byte aligned) and .so (4096-byte aligned).
     */
    suspend fun replaceEntryInApk(
        sourceApk: File,
        entryPath: String,
        newBytes: ByteArray,
        outUnsignedApk: File
    ): Result<File> = replaceMultipleEntriesInApk(
        sourceApk = sourceApk,
        replacements = mapOf(entryPath to newBytes),
        outUnsignedApk = outUnsignedApk
    )

    private class CountingOutputStream(private val delegate: java.io.OutputStream) : java.io.OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }

    private fun mustBeStored(entryName: String, originalMethod: Int): Boolean {
        val lower = entryName.lowercase(Locale.ROOT)
        return originalMethod == ZipEntry.STORED ||
            lower == "resources.arsc" ||
            lower.endsWith(".so")
    }

    private fun alignmentForEntry(entryName: String): Int {
        // 16384-byte alignment for .so satisfies both legacy 4KB and Android 15+ 16KB page-size devices.
        return if (entryName.lowercase(Locale.ROOT).endsWith(".so")) 16384 else 4
    }

    private fun applyStoredAlignment(
        zos: ZipOutputStream,
        countingOut: CountingOutputStream,
        newEntry: ZipEntry,
        entryName: String
    ) {
        zos.flush()
        val alignment = alignmentForEntry(entryName)
        val nameBytesLen = entryName.toByteArray(Charsets.UTF_8).size
        val headerWithoutExtra = 30L + nameBytesLen
        val remainder = ((countingOut.bytesWritten + headerWithoutExtra) % alignment).toInt()
        val padBytes = if (remainder == 0) 0 else (alignment - remainder)
        if (padBytes > 0) {
            newEntry.extra = ByteArray(padBytes)
        }
    }

    private fun computeFileCrcAndSize(zip: ZipFile, entry: ZipEntry): Pair<Long, Long> {
        val crc = CRC32()
        var total = 0L
        val buffer = ByteArray(IO_BUFFER_SIZE)
        zip.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                crc.update(buffer, 0, read)
                total += read.toLong()
            }
        }
        return crc.value to total
    }

    suspend fun replaceMultipleEntriesInApk(
        sourceApk: File,
        replacements: Map<String, ByteArray>,
        outUnsignedApk: File
    ): Result<File> = repackApkAdvanced(
        sourceApk = sourceApk,
        replacements = replacements,
        outUnsignedApk = outUnsignedApk
    )

    /**
     * Builds the modified APK, signs it with V1 + V2 + V3 via Google apksig, and saves
     * it to Download/MT_Extractor/<AppName>_modified_signed.apk.
     */
    suspend fun replaceAndSignApk(
        context: Context,
        sourceApk: File,
        appName: String,
        entryPath: String,
        newBytes: ByteArray
    ): Result<SignedApkResult> = replaceMultipleAndSignApk(
        context = context,
        sourceApk = sourceApk,
        appName = appName,
        replacements = mapOf(entryPath to newBytes),
        outputSuffix = "modified_signed",
        createBackup = true
    )

    suspend fun replaceMultipleAndSignApk(
        context: Context,
        sourceApk: File,
        appName: String,
        replacements: Map<String, ByteArray>,
        outputSuffix: String = "modified_signed",
        createBackup: Boolean = true
    ): Result<SignedApkResult> = withContext(Dispatchers.IO) {
        runCatching {
            // Step 0: Auto .bak backup before modifying any APK
            val backupPath = if (createBackup) createBackupIfNeeded(sourceApk, appName) else null

            val workDir = File(context.cacheDir, "apk_build").apply { mkdirs() }
            val unsignedFile = File(workDir, "temp_unsigned_${System.nanoTime()}.apk")
            val signedTempFile = File(workDir, "temp_signed_${System.nanoTime()}.apk")
            try {
                // Step 1: Replace entry(s) in ZIP preserving alignment
                replaceMultipleEntriesInApk(sourceApk, replacements, unsignedFile).getOrThrow()

                // Step 2: Sign with apksig (V1 + V2 + V3) using custom keystore or built-in debug signer
                signWithApkSig(context, unsignedFile, signedTempFile)

                // Step 3: Save to Download/MT_Extractor/<AppName>_<outputSuffix>.apk
                val safeName = ApkUtils.sanitizeFileName(appName)
                val outFileName = "${safeName}_$outputSuffix.apk"
                val destDir = ApkUtils.getPublicExtractorDir(context)
                var finalFile = File(destDir, outFileName)
                var displayPath = finalFile.absolutePath

                val directOk = try {
                    if (!destDir.exists()) destDir.mkdirs()
                    BufferedInputStream(FileInputStream(signedTempFile), IO_BUFFER_SIZE).use { input ->
                        BufferedOutputStream(FileOutputStream(finalFile), IO_BUFFER_SIZE).use { output ->
                            input.copyTo(output, IO_BUFFER_SIZE)
                        }
                    }
                    MediaScannerConnection.scanFile(context, arrayOf(finalFile.absolutePath), null, null)
                    true
                } catch (_: Exception) {
                    false
                }

                if (!directOk) {
                    val fallbackDir = File(
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                        "MT_Extractor"
                    ).apply { mkdirs() }
                    finalFile = File(fallbackDir, outFileName)
                    signedTempFile.copyTo(finalFile, overwrite = true)
                    val mediaPath = saveSignedToMediaStore(context, finalFile, outFileName)
                    displayPath = mediaPath ?: finalFile.absolutePath
                }

                val scheme = ApkUtils.detectSignatureScheme(finalFile.absolutePath)
                SignedApkResult(
                    savedFile = finalFile,
                    displayPath = displayPath,
                    fileSizeBytes = finalFile.length(),
                    signatureScheme = scheme,
                    backupPath = backupPath
                )
            } finally {
                unsignedFile.delete()
                signedTempFile.delete()
            }
        }
    }

    suspend fun repackApkAdvanced(
        sourceApk: File,
        replacements: Map<String, ByteArray> = emptyMap(),
        renames: Map<String, String> = emptyMap(),
        removals: Set<String> = emptySet(),
        outUnsignedApk: File,
        compressionLevel: Int = java.util.zip.Deflater.DEFAULT_COMPRESSION
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val normReplacements = replacements.mapKeys { it.key.replace('\\', '/').trimStart('/') }
            val normRenames = renames.mapKeys { it.key.replace('\\', '/').trimStart('/') }
                .mapValues { it.value.replace('\\', '/').trimStart('/') }
            val normRemovals = removals.map { it.replace('\\', '/').trimStart('/') }.toSet()
            val writtenNames = mutableSetOf<String>()
            val tempOut = File(outUnsignedApk.parentFile, ".unsigned_${System.nanoTime()}.apk")

            try {
                ZipFile(sourceApk).use { zip ->
                    BufferedOutputStream(FileOutputStream(tempOut), IO_BUFFER_SIZE).use { bos ->
                        val countingOut = CountingOutputStream(bos)
                        ZipOutputStream(countingOut).use { zos ->
                            zos.setLevel(compressionLevel)
                            val buffer = ByteArray(IO_BUFFER_SIZE)
                            val entries = zip.entries()
                            while (entries.hasMoreElements()) {
                                val srcEntry = entries.nextElement()
                                val normName = srcEntry.name.replace('\\', '/').trimStart('/')

                                if (isOldSignatureEntry(normName)) continue
                                if (normName in normRemovals) continue
                                if (srcEntry.isDirectory || normName.endsWith("/")) continue

                                val targetName = normRenames[normName] ?: normName
                                if (!writtenNames.add(targetName)) continue

                                val replacementBytes: ByteArray? = when {
                                    normName in normReplacements -> normReplacements.getValue(normName)
                                    targetName in normReplacements -> normReplacements.getValue(targetName)
                                    else -> null
                                }

                                val useStored = mustBeStored(targetName, srcEntry.method)
                                val newEntry = ZipEntry(targetName)

                                if (useStored) {
                                    newEntry.method = ZipEntry.STORED
                                    if (replacementBytes != null) {
                                        newEntry.size = replacementBytes.size.toLong()
                                        newEntry.compressedSize = replacementBytes.size.toLong()
                                        newEntry.crc = CRC32().apply { update(replacementBytes) }.value
                                        applyStoredAlignment(zos, countingOut, newEntry, targetName)
                                        zos.putNextEntry(newEntry)
                                        zos.write(replacementBytes)
                                        zos.closeEntry()
                                    } else {
                                        val crcAndSize = if (srcEntry.method == ZipEntry.STORED &&
                                            srcEntry.crc >= 0L &&
                                            srcEntry.size >= 0L
                                        ) {
                                            srcEntry.crc to srcEntry.size
                                        } else {
                                            computeFileCrcAndSize(zip, srcEntry)
                                        }
                                        newEntry.crc = crcAndSize.first
                                        newEntry.size = crcAndSize.second
                                        newEntry.compressedSize = crcAndSize.second
                                        applyStoredAlignment(zos, countingOut, newEntry, targetName)
                                        zos.putNextEntry(newEntry)
                                        zip.getInputStream(srcEntry).use { input ->
                                            while (true) {
                                                val read = input.read(buffer)
                                                if (read <= 0) break
                                                zos.write(buffer, 0, read)
                                            }
                                        }
                                        zos.closeEntry()
                                    }
                                } else {
                                    newEntry.method = ZipEntry.DEFLATED
                                    zos.putNextEntry(newEntry)
                                    if (replacementBytes != null) {
                                        zos.write(replacementBytes)
                                    } else {
                                        zip.getInputStream(srcEntry).use { input ->
                                            while (true) {
                                                val read = input.read(buffer)
                                                if (read <= 0) break
                                                zos.write(buffer, 0, read)
                                            }
                                        }
                                    }
                                    zos.closeEntry()
                                }
                            }

                            for ((missingKey, missingBytes) in normReplacements) {
                                if (writtenNames.add(missingKey)) {
                                    val useStored = mustBeStored(missingKey, ZipEntry.DEFLATED)
                                    val newEntry = ZipEntry(missingKey)
                                    if (useStored) {
                                        newEntry.method = ZipEntry.STORED
                                        newEntry.size = missingBytes.size.toLong()
                                        newEntry.compressedSize = missingBytes.size.toLong()
                                        newEntry.crc = CRC32().apply { update(missingBytes) }.value
                                        applyStoredAlignment(zos, countingOut, newEntry, missingKey)
                                    } else {
                                        newEntry.method = ZipEntry.DEFLATED
                                    }
                                    zos.putNextEntry(newEntry)
                                    zos.write(missingBytes)
                                    zos.closeEntry()
                                }
                            }
                        }
                    }
                }
                if (outUnsignedApk.exists()) outUnsignedApk.delete()
                if (!tempOut.renameTo(outUnsignedApk)) {
                    tempOut.copyTo(outUnsignedApk, overwrite = true)
                    tempOut.delete()
                }
                outUnsignedApk
            } catch (e: Exception) {
                tempOut.delete()
                throw e
            }
        }
    }

    suspend fun signAndSaveApk(
        context: Context,
        unsignedApk: File,
        sourceApkForBackup: File,
        appName: String,
        outputSuffix: String,
        createBackup: Boolean = true
    ): Result<SignedApkResult> = withContext(Dispatchers.IO) {
        runCatching {
            val backupPath = if (createBackup) createBackupIfNeeded(sourceApkForBackup, appName) else null
            val workDir = File(context.cacheDir, "apk_build").apply { mkdirs() }
            val signedTempFile = File(workDir, "temp_signed_${System.nanoTime()}.apk")
            try {
                signWithApkSig(context, unsignedApk, signedTempFile)

                val safeName = ApkUtils.sanitizeFileName(appName)
                val outFileName = "${safeName}_$outputSuffix.apk"
                val destDir = ApkUtils.getPublicExtractorDir(context)
                var finalFile = File(destDir, outFileName)
                var displayPath = finalFile.absolutePath

                val directOk = try {
                    if (!destDir.exists()) destDir.mkdirs()
                    BufferedInputStream(FileInputStream(signedTempFile), IO_BUFFER_SIZE).use { input ->
                        BufferedOutputStream(FileOutputStream(finalFile), IO_BUFFER_SIZE).use { output ->
                            input.copyTo(output, IO_BUFFER_SIZE)
                        }
                    }
                    MediaScannerConnection.scanFile(context, arrayOf(finalFile.absolutePath), null, null)
                    true
                } catch (_: Exception) {
                    false
                }

                if (!directOk) {
                    val fallbackDir = File(
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                        "MT_Extractor"
                    ).apply { mkdirs() }
                    finalFile = File(fallbackDir, outFileName)
                    signedTempFile.copyTo(finalFile, overwrite = true)
                    val mediaPath = saveSignedToMediaStore(context, finalFile, outFileName)
                    displayPath = mediaPath ?: finalFile.absolutePath
                }

                val scheme = ApkUtils.detectSignatureScheme(finalFile.absolutePath)
                SignedApkResult(
                    savedFile = finalFile,
                    displayPath = displayPath,
                    fileSizeBytes = finalFile.length(),
                    signatureScheme = scheme,
                    backupPath = backupPath
                )
            } finally {
                signedTempFile.delete()
            }
        }
    }

    internal fun createBackupIfNeeded(sourceApk: File, appName: String): String? {
        return try {
            val parent = sourceApk.parentFile ?: return null
            val baseName = ApkUtils.sanitizeFileName(appName)
            val bakFile = File(parent, "${baseName}.apk.bak")
            if (!bakFile.exists() && sourceApk.exists()) {
                BufferedInputStream(FileInputStream(sourceApk), IO_BUFFER_SIZE).use { input ->
                    BufferedOutputStream(FileOutputStream(bakFile), IO_BUFFER_SIZE).use { output ->
                        input.copyTo(output, IO_BUFFER_SIZE)
                    }
                }
            }
            if (bakFile.exists()) bakFile.absolutePath else null
        } catch (_: Exception) {
            null
        }
    }

    private fun signWithApkSig(context: Context, inputUnsigned: File, outputSigned: File) {
        val (privateKey, cert) = AppPrefs.loadCustomSigningIdentity(context)
            ?: getOrCreateDebugSigningIdentity(context)
        val signerConfig = ApkSigner.SignerConfig.Builder(
            KEY_ALIAS,
            privateKey,
            listOf(cert)
        ).build()

        val signer = ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(inputUnsigned)
            .setOutputApk(outputSigned)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setMinSdkVersion(21)
            .setCreatedBy("APK Extractor")
            .build()

        signer.sign()
    }

    /**
     * Generates a local RSA-2048 self-signed X.509 certificate stored in app-private storage
     * (filesDir/signing/) with a randomly generated password so no private keys or passwords
     * are ever hardcoded in source code.
     */
    private fun getOrCreateDebugSigningIdentity(context: Context): Pair<PrivateKey, X509Certificate> {
        val signingDir = File(context.filesDir, "signing").apply { mkdirs() }
        val ksFile = File(signingDir, KEYSTORE_FILE_NAME)
        val passFile = File(signingDir, KEYSTORE_PASSWORD_FILE)

        val passwordChars = if (passFile.exists()) {
            passFile.readText().trim().toCharArray()
        } else {
            val rndBytes = ByteArray(24)
            SecureRandom().nextBytes(rndBytes)
            val generated = rndBytes.joinToString("") { "%02x".format(it) }
            passFile.writeText(generated)
            generated.toCharArray()
        }

        if (ksFile.exists()) {
            try {
                val ks = KeyStore.getInstance("PKCS12")
                FileInputStream(ksFile).use { ks.load(it, passwordChars) }
                val key = ks.getKey(KEY_ALIAS, passwordChars) as? PrivateKey
                val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate
                if (key != null && cert != null) {
                    return key to cert
                }
            } catch (_: Exception) {
                ksFile.delete()
            }
        }

        val bcProvider = BouncyCastleProvider()
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60L * 60L * 1000L)
        val notAfter = Date(now + 25L * 365L * 24L * 60L * 60L * 1000L)
        val serial = BigInteger(64, SecureRandom()).abs()
        val subject = X500Name("CN=APK Extractor Local Debug,O=LocalDev,C=US")

        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public
        )
        val contentSigner = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(keyPair.private)
        val certHolder = certBuilder.build(contentSigner)
        val certificate = JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(certHolder)

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, passwordChars)
        ks.setKeyEntry(KEY_ALIAS, keyPair.private, passwordChars, arrayOf(certificate))
        FileOutputStream(ksFile).use { ks.store(it, passwordChars) }

        return keyPair.private to certificate
    }

    internal fun isOldSignatureEntry(normalizedPath: String): Boolean {
        val upper = normalizedPath.uppercase(Locale.ROOT)
        if (upper == "STAMP-CERT-SHA256") return true
        if (!upper.startsWith("META-INF/")) return false
        val fileName = upper.substringAfter("META-INF/")
        if (fileName.contains('/')) return false
        return fileName == "MANIFEST.MF" ||
            fileName.endsWith(".SF") ||
            fileName.endsWith(".RSA") ||
            fileName.endsWith(".DSA") ||
            fileName.endsWith(".EC")
    }

    private fun saveSignedToMediaStore(context: Context, src: File, fileName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MT_Extractor")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(src).use { input ->
                    input.copyTo(out, IO_BUFFER_SIZE)
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "/storage/emulated/0/Download/MT_Extractor/$fileName"
        } catch (_: Exception) {
            null
        }
    }

    fun formatHexDump(bytes: ByteArray, maxBytes: Int = 512): String {
        val len = minOf(bytes.size, maxBytes)
        val sb = StringBuilder()
        var offset = 0
        while (offset < len) {
            sb.append(String.format(Locale.ROOT, "%04X  ", offset))
            val lineEnd = minOf(offset + 16, len)
            for (i in offset until offset + 16) {
                if (i < lineEnd) {
                    sb.append(String.format(Locale.ROOT, "%02X ", bytes[i].toInt() and 0xFF))
                } else {
                    sb.append("   ")
                }
                if (i == offset + 7) sb.append(' ')
            }
            sb.append(" |")
            for (i in offset until lineEnd) {
                val b = bytes[i].toInt() and 0xFF
                sb.append(if (b in 32..126) b.toChar() else '.')
            }
            sb.append("|\n")
            offset += 16
        }
        if (bytes.size > maxBytes) {
            sb.append("… (${bytes.size - maxBytes} more bytes)")
        }
        return sb.toString()
    }
}
