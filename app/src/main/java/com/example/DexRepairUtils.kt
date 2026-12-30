package com.example

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.android.tools.smali.baksmali.Baksmali
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction31c
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.value.EncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.rewriter.DexRewriter
import com.android.tools.smali.dexlib2.rewriter.Rewriter
import com.android.tools.smali.dexlib2.rewriter.RewriterModule
import com.android.tools.smali.dexlib2.rewriter.Rewriters
import com.googlecode.d2j.dex.Dex2jar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Adler32

data class DexRepairResult(
    val repairedBytes: ByteArray,
    val oldChecksumHex: String,
    val newChecksumHex: String,
    val oldSignatureHex: String,
    val newSignatureHex: String,
    val wasCorrupted: Boolean
)

data class DexProperties(
    val entryName: String,
    val version: String,
    val fileSizeBytes: Long,
    val classCount: Int,
    val methodCount: Int,
    val fieldCount: Int,
    val stringCount: Int,
    val typeCount: Int,
    val checksumHex: String,
    val signatureHex: String
)

/**
 * Pure-Kotlin DEX reverse-engineering utility suite:
 * - Header checksum (Adler32) & signature (SHA-1) repair
 * - Fast DEX header property inspection (with 65,536 method/field/string limit info)
 * - Dex2Jar export using de.femtopedia.dex2jar
 * - Full Dex2Smali export using com.android.tools.smali.baksmali.Baksmali
 * - DEX string literal extraction & rewriting for Translation Mode
 */
object DexRepairUtils {

    private const val DEX_MIN_HEADER_SIZE = 112
    const val DEX_REF_LIMIT = 65_536

    fun repairDexHeader(originalBytes: ByteArray): Result<DexRepairResult> = runCatching {
        if (originalBytes.size < DEX_MIN_HEADER_SIZE ||
            originalBytes[0] != 'd'.code.toByte() ||
            originalBytes[1] != 'e'.code.toByte() ||
            originalBytes[2] != 'x'.code.toByte() ||
            originalBytes[3] != '\n'.code.toByte()
        ) {
            error("Not a valid DEX file (invalid magic header or truncated file).")
        }

        val bytes = originalBytes.copyOf()
        val oldChecksum = ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val oldChecksumHex = String.format(Locale.ROOT, "%08X", oldChecksum)
        val oldSigHex = bytes.sliceArray(12 until 32).joinToString("") { "%02X".format(it) }

        // 1. Recompute SHA-1 signature over bytes [32 .. end)
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(bytes, 32, bytes.size - 32)
        val newSig = sha1.digest()
        System.arraycopy(newSig, 0, bytes, 12, 20)
        val newSigHex = newSig.joinToString("") { "%02X".format(it) }

        // 2. Recompute Adler32 checksum over bytes [12 .. end) and write little-endian at offset 8
        val adler = Adler32()
        adler.update(bytes, 12, bytes.size - 12)
        val newChecksum = adler.value.toInt()
        ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(newChecksum)
        val newChecksumHex = String.format(Locale.ROOT, "%08X", newChecksum)

        // Update file_size field at offset 32 if mismatched
        ByteBuffer.wrap(bytes, 32, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size)

        DexRepairResult(
            repairedBytes = bytes,
            oldChecksumHex = oldChecksumHex,
            newChecksumHex = newChecksumHex,
            oldSignatureHex = oldSigHex,
            newSignatureHex = newSigHex,
            wasCorrupted = (oldChecksumHex != newChecksumHex) || (oldSigHex != newSigHex)
        )
    }

    suspend fun inspectDexProperties(dexFile: File, entryName: String): Result<DexProperties> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bytes = dexFile.readBytes()
                if (bytes.size < DEX_MIN_HEADER_SIZE) {
                    error("File is too small to be a valid DEX header.")
                }
                val version = String(bytes, 4, 3, Charsets.US_ASCII)
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val checksum = buf.getInt(8)
                val sigHex = bytes.sliceArray(12 until 32).joinToString("") { "%02X".format(it) }
                val stringCount = buf.getInt(56)
                val typeCount = buf.getInt(64)
                val fieldCount = buf.getInt(80)
                val methodCount = buf.getInt(88)
                val classCount = buf.getInt(96)

                DexProperties(
                    entryName = entryName,
                    version = version,
                    fileSizeBytes = dexFile.length(),
                    classCount = classCount,
                    methodCount = methodCount,
                    fieldCount = fieldCount,
                    stringCount = stringCount,
                    typeCount = typeCount,
                    checksumHex = String.format(Locale.ROOT, "%08X", checksum),
                    signatureHex = sigHex
                )
            }
        }

    suspend fun convertDexToJar(
        context: Context,
        dexFile: File,
        appName: String,
        dexEntryName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safeApp = ApkUtils.sanitizeFileName(appName)
            val safeDex = ApkUtils.sanitizeFileName(dexEntryName.substringAfterLast('/').removeSuffix(".dex"))
            val outFileName = "${safeApp}_${safeDex}.jar"

            val workJar = File(context.cacheDir, "jar_work_${System.nanoTime()}.jar")
            try {
                Dex2jar.from(dexFile)
                    .skipDebug(false)
                    .to(workJar.toPath())

                val jarsDir = File(ApkUtils.getPublicExtractorDir(context), "Jars")
                val destFile = File(jarsDir, outFileName)
                val directOk = try {
                    if (!jarsDir.exists()) jarsDir.mkdirs()
                    workJar.copyTo(destFile, overwrite = true)
                    MediaScannerConnection.scanFile(context, arrayOf(destFile.absolutePath), null, null)
                    true
                } catch (_: Exception) {
                    false
                }

                if (directOk) {
                    destFile.absolutePath
                } else {
                    val mediaPath = saveJarToMediaStore(context, workJar, outFileName)
                    if (mediaPath != null) {
                        mediaPath
                    } else {
                        val fallbackDir = File(
                            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                            "MT_Extractor/Jars"
                        ).apply { mkdirs() }
                        val fallbackFile = File(fallbackDir, outFileName)
                        workJar.copyTo(fallbackFile, overwrite = true)
                        fallbackFile.absolutePath
                    }
                }
            } finally {
                workJar.delete()
            }
        }
    }

    private fun saveJarToMediaStore(context: Context, src: File, fileName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/java-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MT_Extractor/Jars")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(src).use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "/storage/emulated/0/Download/MT_Extractor/Jars/$fileName"
        } catch (_: Exception) {
            null
        }
    }

    suspend fun disassembleDexToSmaliFolder(
        context: Context,
        dexFile: File,
        appName: String,
        dexEntryName: String
    ): Result<Pair<String, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            val opcodes = Opcodes.getDefault()
            val dex = DexFileFactory.loadDexFile(dexFile, opcodes)
            val classCount = dex.classes.size

            val safeApp = ApkUtils.sanitizeFileName(appName)
            val safeDex = ApkUtils.sanitizeFileName(dexEntryName.substringAfterLast('/').removeSuffix(".dex"))
            val targetDirName = "Smali_$safeApp"

            val publicDir = File(File(ApkUtils.getPublicExtractorDir(context), targetDirName), safeDex)
            val outDir = try {
                if (!publicDir.exists()) publicDir.mkdirs()
                if (publicDir.exists() && publicDir.canWrite()) {
                    publicDir
                } else {
                    error("Public directory not writable")
                }
            } catch (_: Exception) {
                File(
                    File(
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                        "MT_Extractor/$targetDirName"
                    ),
                    safeDex
                ).apply { mkdirs() }
            }

            val options = BaksmaliOptions().apply {
                apiLevel = opcodes.api
                parameterRegisters = true
                localsDirective = true
                sequentialLabels = true
                debugInfo = true
                codeOffsets = false
                accessorComments = false
                allowOdex = false
                deodex = false
                implicitReferences = false
            }

            val jobs = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val ok = Baksmali.disassembleDexFile(dex, outDir, jobs, options)
            if (!ok) {
                error("Baksmali reported errors while disassembling DEX.")
            }

            MediaScannerConnection.scanFile(context, arrayOf(outDir.absolutePath), null, null)
            outDir.absolutePath to classCount
        }
    }

    suspend fun extractDistinctStrings(
        dexFile: File,
        maxStrings: Int = 2500
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val dex = DexFileFactory.loadDexFile(dexFile, Opcodes.getDefault())
            val seen = LinkedHashSet<String>()

            for (cls in dex.classes) {
                // Static string field values
                for (field in cls.fields) {
                    val initVal = field.initialValue
                    if (initVal is StringEncodedValue) {
                        val s = initVal.value
                        if (s.isNotBlank() && s.length <= 500) {
                            seen.add(s)
                            if (seen.size >= maxStrings) return@runCatching seen.toList()
                        }
                    }
                }
                // Instruction const-string literals
                for (method in cls.methods) {
                    val impl = method.implementation ?: continue
                    for (insn in impl.instructions) {
                        if (insn is ReferenceInstruction) {
                            val ref = insn.reference
                            if (ref is StringReference) {
                                val s = ref.string
                                if (s.isNotBlank() && s.length <= 500) {
                                    seen.add(s)
                                    if (seen.size >= maxStrings) return@runCatching seen.toList()
                                }
                            }
                        }
                    }
                }
            }
            seen.toList()
        }
    }

    /**
     * Rewrites all matching string literals inside [originalDexFile] using dexlib2's DexRewriter
     * and writes the modified DEX to [outputDexFile]. Returns the number of replacements applied.
     */
    suspend fun applyStringTranslations(
        originalDexFile: File,
        translations: Map<String, String>,
        outputDexFile: File
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (translations.isEmpty()) error("No translations entered.")
            val opcodes = Opcodes.getDefault()
            val originalDex = DexFileFactory.loadDexFile(originalDexFile, opcodes)
            var replacedCount = 0

            val rewriter = DexRewriter(object : RewriterModule() {
                override fun getInstructionRewriter(rewriters: Rewriters): Rewriter<Instruction> {
                    return Rewriter { insn ->
                        when {
                            insn is Instruction21c && insn.reference is StringReference -> {
                                val oldStr = (insn.reference as StringReference).string
                                val newStr = translations[oldStr]
                                if (newStr != null && newStr != oldStr) {
                                    replacedCount++
                                    ImmutableInstruction21c(
                                        Opcode.CONST_STRING,
                                        insn.registerA,
                                        ImmutableStringReference(newStr)
                                    )
                                } else insn
                            }
                            insn is Instruction31c && insn.reference is StringReference -> {
                                val oldStr = (insn.reference as StringReference).string
                                val newStr = translations[oldStr]
                                if (newStr != null && newStr != oldStr) {
                                    replacedCount++
                                    ImmutableInstruction31c(
                                        Opcode.CONST_STRING_JUMBO,
                                        insn.registerA,
                                        ImmutableStringReference(newStr)
                                    )
                                } else insn
                            }
                            else -> insn
                        }
                    }
                }

                override fun getEncodedValueRewriter(rewriters: Rewriters): Rewriter<EncodedValue> {
                    return Rewriter { value ->
                        if (value is StringEncodedValue) {
                            val oldStr = value.value
                            val newStr = translations[oldStr]
                            if (newStr != null && newStr != oldStr) {
                                replacedCount++
                                ImmutableStringEncodedValue(newStr)
                            } else value
                        } else value
                    }
                }
            })

            val rewrittenDex = rewriter.dexFileRewriter.rewrite(originalDex)
            DexFileFactory.writeDexFile(outputDexFile.absolutePath, rewrittenDex)
            replacedCount
        }
    }
}
