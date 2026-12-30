package com.example

import java.io.File
import java.util.zip.ZipFile

data class StaticScanItem(
    val category: String, // "Base URL", "API Path", "Firebase URL", "API Key / Secret"
    val value: String,
    val sourceFile: String
)

object StaticEndpointScanner {

    private val URL_REGEX = Regex("https?://[a-zA-Z0-9][-a-zA-Z0-9@:%._+~#=]{1,256}\\.[a-zA-Z0-9()]{1,6}\\b([-a-zA-Z0-9()@:%_+.~#?&/=]*)")
    private val FIREBASE_REGEX = Regex("https?://[a-zA-Z0-9-]+\\.(firebaseio\\.com|firebasedatabase\\.app|googleapis\\.com)")
    private val API_PATH_REGEX = Regex("\"(/[a-zA-Z0-9_\\-/]{3,60})\"")
    private val SECRET_KEY_REGEX = Regex("(?i)(api[_-]?key|secret|token|auth|password|bearer|client[_-]?id)[\"']?\\s*[:=]\\s*[\"']([a-zA-Z0-9_\\-.]{16,64})[\"']")

    fun scanApk(apkFile: File): List<StaticScanItem> {
        val results = mutableListOf<StaticScanItem>()
        val seenValues = mutableSetOf<String>()

        try {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (name.endsWith(".dex") || name == "AndroidManifest.xml" || name.endsWith(".arsc") || name.startsWith("res/")) {
                        try {
                            val bytes = zip.getInputStream(entry).readBytes()
                            val text = String(bytes, Charsets.ISO_8859_1)

                            // 1. Scan Firebase URLs
                            for (match in FIREBASE_REGEX.findAll(text)) {
                                val url = match.value
                                if (seenValues.add("fb:$url")) {
                                    results.add(StaticScanItem("Firebase URL", url, name))
                                }
                            }

                            // 2. Scan General Base URLs
                            for (match in URL_REGEX.findAll(text)) {
                                val url = match.value
                                if (!url.contains("schema.org") && !url.contains("android.com") && !url.contains("w3.org") && seenValues.add("url:$url")) {
                                    results.add(StaticScanItem("Base URL", url, name))
                                }
                            }

                            // 3. Scan API Keys & Secrets
                            for (match in SECRET_KEY_REGEX.findAll(text)) {
                                val keyName = match.groupValues[1]
                                val keyValue = match.groupValues[2]
                                val sig = "sec:$keyValue"
                                if (seenValues.add(sig) && keyValue.length >= 10) {
                                    results.add(StaticScanItem("API Key / Secret", "$keyName = $keyValue", name))
                                }
                            }

                            // 4. Scan REST API paths
                            if (name.endsWith(".dex") || name == "AndroidManifest.xml") {
                                for (match in API_PATH_REGEX.findAll(text)) {
                                    val path = match.groupValues[1]
                                    if (path.length > 4 && !path.startsWith("/res/") && !path.startsWith("/assets/") && seenValues.add("path:$path")) {
                                        results.add(StaticScanItem("API Path", path, name))
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}

        return results.sortedBy { it.category }
    }
}
