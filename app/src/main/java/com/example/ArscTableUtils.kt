package com.example

import android.content.Context
import android.graphics.Color
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.value.ValueType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

enum class ArscEntryCategory {
    COLOR,
    STRING,
    INT_BOOL,
    REF,
    OTHER
}

data class ArscTableEntry(
    val key: String, // "$resourceId|$configName"
    val resourceId: Int,
    val hexId: String,
    val packageName: String,
    val typeName: String,
    val entryName: String,
    val configName: String,
    val valueType: ValueType,
    val rawData: Int,
    val displayValue: String,
    val category: ArscEntryCategory
)

data class ArscEntryEdit(
    val newName: String? = null,
    val newValue: String? = null
)

/**
 * Full resources.arsc table reader & writer backed by ARSCLib 1.4.0.
 * Supports browsing and editing strings, hex colors (#AARRGGBB), integers, booleans,
 * references (0x7f...), and inspecting/renaming resource IDs across all configurations.
 */
object ArscTableUtils {

    suspend fun loadArscTableEntries(
        apkFile: File,
        maxEntries: Int = 5000
    ): Result<List<ArscTableEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val list = mutableListOf<ArscTableEntry>()
            ZipFile(apkFile).use { zip ->
                val arscEntry = zip.getEntry("resources.arsc")
                    ?: error("resources.arsc not found in APK.")
                val table = TableBlock.load(zip.getInputStream(arscEntry))
                val pkgIt = table.packages
                while (pkgIt.hasNext()) {
                    val pkg = pkgIt.next()
                    val pkgName = pkg.name.orEmpty()
                    val resIt = pkg.resources
                    while (resIt.hasNext()) {
                        val res = resIt.next()
                        val resId = res.resourceId
                        val hexId = String.format(Locale.ROOT, "0x%08x", resId)
                        val resName = res.name.orEmpty()
                        for (entry in res) {
                            val vt = entry.valueType ?: continue
                            val rv = entry.resValue ?: continue
                            val typeName = entry.typeName.orEmpty()
                            val configName = entry.resConfig?.qualifiers.orEmpty().ifBlank { "default" }
                            val rawData = rv.data

                            val (category, displayVal) = when (vt) {
                                ValueType.COLOR_ARGB8,
                                ValueType.COLOR_RGB8,
                                ValueType.COLOR_ARGB4,
                                ValueType.COLOR_RGB4 -> {
                                    ArscEntryCategory.COLOR to String.format(Locale.ROOT, "#%08X", rawData)
                                }
                                ValueType.STRING -> {
                                    ArscEntryCategory.STRING to entry.valueAsString.orEmpty()
                                }
                                ValueType.BOOLEAN -> {
                                    ArscEntryCategory.INT_BOOL to (rawData != 0).toString()
                                }
                                ValueType.DEC -> {
                                    ArscEntryCategory.INT_BOOL to rawData.toString()
                                }
                                ValueType.HEX -> {
                                    ArscEntryCategory.INT_BOOL to String.format(Locale.ROOT, "0x%X", rawData)
                                }
                                ValueType.REFERENCE,
                                ValueType.DYNAMIC_REFERENCE,
                                ValueType.ATTRIBUTE -> {
                                    ArscEntryCategory.REF to String.format(Locale.ROOT, "0x%08x", rawData)
                                }
                                ValueType.FLOAT -> {
                                    ArscEntryCategory.OTHER to java.lang.Float.intBitsToFloat(rawData).toString()
                                }
                                else -> {
                                    ArscEntryCategory.OTHER to String.format(Locale.ROOT, "0x%08x (%s)", rawData, vt.name)
                                }
                            }

                            list.add(
                                ArscTableEntry(
                                    key = "$resId|$configName",
                                    resourceId = resId,
                                    hexId = hexId,
                                    packageName = pkgName,
                                    typeName = typeName,
                                    entryName = resName,
                                    configName = configName,
                                    valueType = vt,
                                    rawData = rawData,
                                    displayValue = displayVal,
                                    category = category
                                )
                            )
                            if (list.size >= maxEntries) return@runCatching list
                        }
                    }
                }
            }
            list.sortedWith(
                compareBy<ArscTableEntry> {
                    when (it.category) {
                        ArscEntryCategory.COLOR -> 0
                        ArscEntryCategory.STRING -> 1
                        ArscEntryCategory.INT_BOOL -> 2
                        ArscEntryCategory.REF -> 3
                        ArscEntryCategory.OTHER -> 4
                    }
                }.thenBy { it.typeName }.thenBy { it.entryName }
            )
        }
    }

    fun parseHexColorOrNull(raw: String): Int? {
        val cleaned = raw.trim().removePrefix("#")
        return try {
            when (cleaned.length) {
                3 -> {
                    val r = cleaned[0].toString().repeat(2)
                    val g = cleaned[1].toString().repeat(2)
                    val b = cleaned[2].toString().repeat(2)
                    Color.parseColor("#FF$r$g$b")
                }
                4 -> {
                    val a = cleaned[0].toString().repeat(2)
                    val r = cleaned[1].toString().repeat(2)
                    val g = cleaned[2].toString().repeat(2)
                    val b = cleaned[3].toString().repeat(2)
                    Color.parseColor("#$a$r$g$b")
                }
                6 -> Color.parseColor("#FF$cleaned")
                8 -> Color.parseColor("#$cleaned")
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseIntOrHexOrNull(raw: String): Int? {
        val t = raw.trim()
        return if (t.startsWith("0x", ignoreCase = true)) {
            t.substring(2).toLongOrNull(16)?.toInt()
        } else {
            t.toIntOrNull()
        }
    }

    suspend fun applyEditsAndSignApk(
        context: Context,
        sourceApk: File,
        appName: String,
        edits: Map<String, ArscEntryEdit>
    ): Result<Pair<SignedApkResult, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            if (edits.isEmpty()) error("No resource edits to apply.")
            var updatedCount = 0

            val newArscBytes: ByteArray = ZipFile(sourceApk).use { zip ->
                val arscEntry = zip.getEntry("resources.arsc")
                    ?: error("resources.arsc not found in APK.")
                val table = TableBlock.load(zip.getInputStream(arscEntry))
                val pkgIt = table.packages
                while (pkgIt.hasNext()) {
                    val pkg = pkgIt.next()
                    val resIt = pkg.resources
                    while (resIt.hasNext()) {
                        val res = resIt.next()
                        val resId = res.resourceId
                        for (entry in res) {
                            val configName = entry.resConfig?.qualifiers.orEmpty().ifBlank { "default" }
                            val key = "$resId|$configName"
                            val edit = edits[key] ?: continue

                            var entryChanged = false
                            val newName = edit.newName?.trim()
                            if (!newName.isNullOrEmpty() && newName != entry.name) {
                                entry.setName(newName, true)
                                entryChanged = true
                            }

                            val newVal = edit.newValue
                            if (newVal != null) {
                                when (entry.valueType) {
                                    ValueType.COLOR_ARGB8,
                                    ValueType.COLOR_RGB8,
                                    ValueType.COLOR_ARGB4,
                                    ValueType.COLOR_RGB4 -> {
                                        val argb = parseHexColorOrNull(newVal)
                                            ?: error("Invalid color hex '$newVal' for ${entry.name}")
                                        entry.setValueAsRaw(ValueType.COLOR_ARGB8, argb)
                                        entryChanged = true
                                    }
                                    ValueType.STRING -> {
                                        entry.setValueAsString(newVal)
                                        entryChanged = true
                                    }
                                    ValueType.BOOLEAN -> {
                                        val b = newVal.trim().equals("true", ignoreCase = true) || newVal.trim() == "1"
                                        entry.setValueAsBoolean(b)
                                        entryChanged = true
                                    }
                                    ValueType.DEC -> {
                                        val n = parseIntOrHexOrNull(newVal)
                                            ?: error("Invalid integer '$newVal' for ${entry.name}")
                                        entry.setValueAsRaw(ValueType.DEC, n)
                                        entryChanged = true
                                    }
                                    ValueType.HEX -> {
                                        val n = parseIntOrHexOrNull(newVal)
                                            ?: error("Invalid hex integer '$newVal' for ${entry.name}")
                                        entry.setValueAsRaw(ValueType.HEX, n)
                                        entryChanged = true
                                    }
                                    ValueType.REFERENCE,
                                    ValueType.DYNAMIC_REFERENCE,
                                    ValueType.ATTRIBUTE -> {
                                        val refId = parseIntOrHexOrNull(newVal)
                                            ?: error("Invalid resource reference '$newVal' for ${entry.name}")
                                        entry.setValueAsReference(refId)
                                        entryChanged = true
                                    }
                                    else -> {
                                        val raw = parseIntOrHexOrNull(newVal)
                                        if (raw != null && entry.valueType != null) {
                                            entry.setValueAsRaw(entry.valueType, raw)
                                            entryChanged = true
                                        }
                                    }
                                }
                            }
                            if (entryChanged) updatedCount++
                        }
                    }
                }
                if (updatedCount == 0) error("No matching resource entries were modified.")
                table.refreshFull()
                table.bytes
            }

            val workDir = File(context.cacheDir, "arsc_table_edit").apply { mkdirs() }
            val unsignedFile = File(workDir, "arscedit_unsigned_${System.nanoTime()}.apk")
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
                    outputSuffix = "arsc_signed",
                    createBackup = true
                ).getOrThrow()

                signed to updatedCount
            } finally {
                unsignedFile.delete()
            }
        }
    }

    /**
     * Losslessly patches the package name (`char16_t name[128]`) inside the binary
     * `RES_TABLE_PACKAGE_TYPE` (`0x0200`) chunk header of `resources.arsc` in-place.
     *
     * Preserves 100% of resource IDs (`0x7fXXXXXX`), avoids heap-heavy TableBlock rebuilds,
     * never corrupts obfuscated/AndResGuard tables, and fixes launch crashes caused by
     * `Resources.getIdentifier(name, type, context.packageName)` returning 0 in cloned APKs.
     */
    fun renamePackageInArscBinary(
        arscBytes: ByteArray,
        oldPackageName: String,
        newPackageName: String
    ): Result<ByteArray> = runCatching {
        val newPkg = newPackageName.trim()
        val oldPkg = oldPackageName.trim()
        if (newPkg.isEmpty() || newPkg.length > 127 || arscBytes.size < 12) {
            return@runCatching arscBytes
        }

        val out = arscBytes.copyOf()
        val buf = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)

        val tableType = buf.getShort(0).toInt() and 0xFFFF
        val tableHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        val tableSize = buf.getInt(4).toLong() and 0xFFFFFFFFL
        if (tableType != 0x0002 || tableHeaderSize < 12) {
            return@runCatching arscBytes
        }

        val limit = minOf(out.size.toLong(), tableSize).toInt()
        var offset = tableHeaderSize
        var renamedCount = 0

        while (offset + 8 <= limit) {
            val chunkType = buf.getShort(offset).toInt() and 0xFFFF
            val chunkHeaderSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val chunkSizeLong = buf.getInt(offset + 4).toLong() and 0xFFFFFFFFL
            if (chunkSizeLong < 8L || offset + chunkSizeLong > limit) break

            if (chunkType == 0x0200 && chunkHeaderSize >= 268 && offset + 268 <= limit) {
                val pkgId = buf.getInt(offset + 8)
                val nameStart = offset + 12
                val currentName = buildString {
                    for (i in 0 until 128) {
                        val ch = buf.getShort(nameStart + i * 2).toInt() and 0xFFFF
                        if (ch == 0) break
                        append(ch.toChar())
                    }
                }
                val shouldRename = currentName != "android" &&
                    currentName != newPkg &&
                    ((oldPkg.isNotEmpty() && currentName == oldPkg) || pkgId == 0x7f)

                if (shouldRename) {
                    // Clear full 256-byte char16_t[128] field, then write UTF-16LE newPkg
                    for (i in 0 until 256) {
                        out[nameStart + i] = 0
                    }
                    for (i in newPkg.indices) {
                        buf.putShort(nameStart + i * 2, newPkg[i].code.toShort())
                    }
                    renamedCount++
                }
            }

            offset += chunkSizeLong.toInt()
        }

        if (renamedCount > 0) out else arscBytes
    }
}
