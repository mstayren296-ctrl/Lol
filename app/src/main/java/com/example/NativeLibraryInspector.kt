package com.example

import java.io.File
import java.util.zip.ZipFile

data class NativeSymbolItem(
    val type: String, // "JNI Symbol" or "ASCII String"
    val name: String,
    val offset: Long
)

object NativeLibraryInspector {

    fun inspectSoFile(soFile: File): List<NativeSymbolItem> {
        val results = mutableListOf<NativeSymbolItem>()
        try {
            val bytes = soFile.readBytes()
            // 1. Extract printable ASCII strings (length >= 4)
            val currentString = StringBuilder()
            var startOffset = 0L
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                if (b in 32..126) {
                    if (currentString.isEmpty()) startOffset = i.toLong()
                    currentString.append(b.toChar())
                } else {
                    if (currentString.length >= 4) {
                        val s = currentString.toString()
                        val type = if (s.startsWith("Java_") || s.contains("JNI_")) "JNI Symbol" else "ASCII String"
                        results.add(NativeSymbolItem(type, s, startOffset))
                    }
                    currentString.setLength(0)
                }
            }
            if (currentString.length >= 4) {
                val s = currentString.toString()
                val type = if (s.startsWith("Java_") || s.contains("JNI_")) "JNI Symbol" else "ASCII String"
                results.add(NativeSymbolItem(type, s, startOffset))
            }
        } catch (_: Exception) {}
        return results.sortedByDescending { it.type == "JNI Symbol" }
    }
}
