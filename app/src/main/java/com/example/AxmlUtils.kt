package com.example

import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlAttribute
import com.reandroid.arsc.chunk.xml.ResXmlDocument
import com.reandroid.arsc.chunk.xml.ResXmlElement
import com.reandroid.arsc.value.ValueType
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Smart binary file detector + Android Binary XML (AXML) decoder/encoder
 * backed by ARSCLib (io.github.reandroid:ARSCLib).
 */
object AxmlUtils {

    private const val AXML_MAGIC_HEADER = 0x00080003
    private const val ARSC_MAGIC_HEADER = 0x000C0002

    private val PLAIN_TEXT_EXTENSIONS = setOf(
        "json", "txt", "html", "htm", "js", "mjs", "css", "scss",
        "properties", "smali", "md", "markdown", "yml", "yaml",
        "csv", "tsv", "ini", "cfg", "conf", "pro", "proguard",
        "version", "mf", "sf", "svg", "gradle", "kt", "java", "xml",
        "license", "notice", "txt"
    )

    private val IMAGE_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "webp", "gif", "bmp"
    )

    /**
     * Checks whether the byte array starts with Android Binary XML magic header (0x00080003).
     */
    fun isBinaryXml(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val magic = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return magic == AXML_MAGIC_HEADER
    }

    /**
     * Checks whether the file is a DEX bytecode file by header magic ("dex\n").
     */
    fun isDexFile(entryName: String, bytes: ByteArray? = null): Boolean {
        if (entryName.lowercase(Locale.ROOT).endsWith(".dex")) return true
        if (bytes != null && bytes.size >= 8) {
            return bytes[0] == 'd'.code.toByte() &&
                bytes[1] == 'e'.code.toByte() &&
                bytes[2] == 'x'.code.toByte() &&
                bytes[3] == '\n'.code.toByte()
        }
        return false
    }

    fun isImageFile(entryName: String): Boolean {
        val ext = entryName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in IMAGE_EXTENSIONS
    }

    fun hasKnownTextExtension(entryName: String): Boolean {
        val ext = entryName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val baseName = entryName.substringAfterLast('/').uppercase(Locale.ROOT)
        if (baseName in setOf("NOTICE", "LICENSE", "README", "CHANGELOG", "MANIFEST.MF")) return true
        return ext in PLAIN_TEXT_EXTENSIONS
    }

    /**
     * Detects non-editable binary files by checking for null bytes (0x00) in the first 512 bytes.
     */
    fun isLikelyBinary(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val checkLen = minOf(bytes.size, 512)
        // Skip UTF-16 BOM check only if clearly plain UTF-8 isn't used
        for (i in 0 until checkLen) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    /**
     * Detects common file format magic headers for the Binary/Hex Info dialog.
     */
    fun detectMagicFormat(bytes: ByteArray): String {
        if (bytes.size < 4) return "Raw / Small Binary (${bytes.size} bytes)"
        val leInt = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return when {
            leInt == AXML_MAGIC_HEADER -> "Android Binary XML (AXML, 0x00080003)"
            leInt == ARSC_MAGIC_HEADER -> "Android Compiled Resources (ARSC, 0x000C0002)"
            bytes[0] == 0x7F.toByte() && bytes[1] == 'E'.code.toByte() &&
                bytes[2] == 'L'.code.toByte() && bytes[3] == 'F'.code.toByte() ->
                "ELF Shared Native Library (.so)"
            bytes[0] == 'd'.code.toByte() && bytes[1] == 'e'.code.toByte() &&
                bytes[2] == 'x'.code.toByte() && bytes[3] == '\n'.code.toByte() ->
                "Dalvik Executable Bytecode (DEX)"
            bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
                bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte() ->
                "ZIP / JAR / APK Archive"
            bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
                bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() ->
                "PNG Image"
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() ->
                "JPEG Image"
            bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() ->
                "WebP Image"
            bytes[0] == 0x30.toByte() && bytes[1] == 0x82.toByte() ->
                "DER-encoded PKCS#7 / X.509 Certificate"
            else -> "Binary Data (non-UTF-8)"
        }
    }

    /**
     * Decodes compiled Android Binary XML bytes into formatted, human-readable XML text.
     */
    fun decodeBinaryXml(binaryXmlBytes: ByteArray): Result<String> = runCatching {
        val doc = ResXmlDocument()
        doc.readBytes(ByteArrayInputStream(binaryXmlBytes))
        val root = doc.documentElement
            ?: return@runCatching "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"

        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        writeElement(root, sb, 0)
        sb.toString()
    }

    private fun writeElement(element: ResXmlElement, sb: StringBuilder, indent: Int) {
        val pad = "    ".repeat(indent)
        val tagName = qualifiedName(element.prefix, element.name)
        sb.append(pad).append('<').append(tagName)

        // Emit namespace declarations attached to this element
        val namespaces = element.namespaces
        if (namespaces != null) {
            for (i in 0 until element.namespaceCount) {
                val ns = element.getNamespaceAt(i) ?: continue
                val prefix = ns.prefix
                val uri = ns.uri
                if (!uri.isNullOrEmpty()) {
                    sb.append("\n").append(pad).append("    xmlns")
                    if (!prefix.isNullOrEmpty()) {
                        sb.append(':').append(prefix)
                    }
                    sb.append("=\"").append(escapeXml(uri)).append('"')
                }
            }
        }

        // Emit attributes preserving original resource IDs via typed text formatting
        val attrCount = element.attributeCount
        for (i in 0 until attrCount) {
            val attr = element.getAttributeAt(i) ?: continue
            val attrName = qualifiedName(attr.prefix, attr.name)
            val attrValue = formatAttributeValue(attr)
            if (attrCount > 1 || element.namespaceCount > 0) {
                sb.append("\n").append(pad).append("    ")
            } else {
                sb.append(' ')
            }
            sb.append(attrName).append("=\"").append(escapeXml(attrValue)).append('"')
        }

        val childIterator = element.getElements()
        if (!childIterator.hasNext()) {
            sb.append(" />\n")
        } else {
            sb.append(">\n")
            while (childIterator.hasNext()) {
                val child = childIterator.next() as? ResXmlElement ?: continue
                writeElement(child, sb, indent + 1)
            }
            sb.append(pad).append("</").append(tagName).append(">\n")
        }
    }

    private fun formatAttributeValue(attr: ResXmlAttribute): String {
        val type = attr.valueType ?: return attr.valueAsString.orEmpty()
        return when (type) {
            ValueType.STRING -> attr.valueAsString.orEmpty()
            ValueType.BOOLEAN -> if (attr.data != 0) "true" else "false"
            ValueType.REFERENCE -> String.format(Locale.ROOT, "@0x%08x", attr.data)
            ValueType.ATTRIBUTE -> String.format(Locale.ROOT, "?0x%08x", attr.data)
            ValueType.DEC -> attr.data.toString()
            ValueType.HEX -> String.format(Locale.ROOT, "0x%x", attr.data)
            ValueType.COLOR_ARGB8,
            ValueType.COLOR_RGB8,
            ValueType.COLOR_ARGB4,
            ValueType.COLOR_RGB4 -> String.format(Locale.ROOT, "#%08x", attr.data)
            ValueType.FLOAT -> java.lang.Float.intBitsToFloat(attr.data).toString()
            ValueType.DIMENSION -> formatComplexValue(attr.data, isDimension = true)
            ValueType.FRACTION -> formatComplexValue(attr.data, isDimension = false)
            else -> attr.valueAsString ?: String.format(Locale.ROOT, "0x%x", attr.data)
        }
    }

    private fun formatComplexValue(data: Int, isDimension: Boolean): String {
        val radixShifts = floatArrayOf(1.0f, 1.0f / (1 shl 7), 1.0f / (1 shl 15), 1.0f / (1 shl 23))
        val mantissa = data shr 8
        val radix = (data shr 4) and 0x3
        val value = mantissa * radixShifts[radix]
        val unitCode = data and 0xF
        val unit = if (isDimension) {
            when (unitCode) {
                0 -> "px"
                1 -> "dp"
                2 -> "sp"
                3 -> "pt"
                4 -> "in"
                5 -> "mm"
                else -> ""
            }
        } else {
            when (unitCode) {
                0 -> "%"
                1 -> "%p"
                else -> "%"
            }
        }
        val num = if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()
        return "$num$unit"
    }

    /**
     * Re-encodes human-readable XML back into valid Android Binary XML (AXML, 0x00080003).
     * Reuses resource-ID mappings from [templateBinaryXmlBytes] so Android system attributes
     * (like android:name, android:versionCode, android:label, etc.) remain 100% valid!
     */
    fun encodeXmlToBinary(
        xmlText: String,
        templateBinaryXmlBytes: ByteArray? = null
    ): Result<ByteArray> = runCatching {
        // Build attribute name -> resourceId lookup from original binary XML if provided
        val attrResIdMap = mutableMapOf<String, Int>()
        val nsUriMap = mutableMapOf<String, String>()
        if (templateBinaryXmlBytes != null && isBinaryXml(templateBinaryXmlBytes)) {
            val templateDoc = ResXmlDocument()
            templateDoc.readBytes(ByteArrayInputStream(templateBinaryXmlBytes))
            val templateRoot = templateDoc.documentElement
            if (templateRoot != null) {
                collectTemplateMetadata(templateRoot, attrResIdMap, nsUriMap)
            }
        }

        val outDoc = ResXmlDocument()
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xmlText))

        val elementStack = ArrayDeque<ResXmlElement>()
        val pendingNamespaces = mutableListOf<Pair<String, String>>()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val nsStart = try {
                        parser.getNamespaceCount(parser.depth - 1)
                    } catch (_: Exception) {
                        0
                    }
                    val nsEnd = try {
                        parser.getNamespaceCount(parser.depth)
                    } catch (_: Exception) {
                        0
                    }
                    pendingNamespaces.clear()
                    for (i in nsStart until nsEnd) {
                        val prefix = parser.getNamespacePrefix(i).orEmpty()
                        val uri = parser.getNamespaceUri(i).orEmpty()
                        if (uri.isNotEmpty()) {
                            pendingNamespaces.add(prefix to uri)
                            nsUriMap[prefix] = uri
                        }
                    }

                    val tagName = parser.name
                    val element = if (elementStack.isEmpty()) {
                        outDoc.getOrCreateElement(tagName)
                    } else {
                        elementStack.last().newElement(tagName)
                    }

                    // Attach namespace declarations to this element
                    for ((prefix, uri) in pendingNamespaces) {
                        element.getOrCreateNamespace(uri, prefix)
                    }

                    // Add attributes preserving namespace, resource ID, and typed value
                    for (i in 0 until parser.attributeCount) {
                        val attrLocalName = parser.getAttributeName(i)
                        val attrPrefix = parser.getAttributePrefix(i).orEmpty()
                        val attrUri = parser.getAttributeNamespace(i).orEmpty()
                            .ifEmpty { if (attrPrefix.isNotEmpty()) nsUriMap[attrPrefix].orEmpty() else "" }
                        val attrRawValue = parser.getAttributeValue(i).orEmpty()

                        val resIdKey = if (attrUri.isNotEmpty()) "$attrUri:$attrLocalName" else attrLocalName
                        val resId = attrResIdMap[resIdKey] ?: attrResIdMap[attrLocalName] ?: 0

                        val xmlAttr = element.newAttribute(attrLocalName, resId)
                        if (attrUri.isNotEmpty()) {
                            val ns = element.getOrCreateNamespace(attrUri, attrPrefix.ifEmpty { null })
                            xmlAttr.setNamespace(ns)
                        }
                        applyTypedAttributeValue(xmlAttr, attrRawValue)
                    }

                    elementStack.addLast(element)
                }

                XmlPullParser.END_TAG -> {
                    if (elementStack.isNotEmpty()) {
                        elementStack.removeLast()
                    }
                }
            }
            eventType = parser.next()
        }

        outDoc.refresh()
        outDoc.bytes
    }

    private fun collectTemplateMetadata(
        element: ResXmlElement,
        attrResIdMap: MutableMap<String, Int>,
        nsUriMap: MutableMap<String, String>
    ) {
        for (i in 0 until element.namespaceCount) {
            val ns = element.getNamespaceAt(i) ?: continue
            val prefix = ns.prefix.orEmpty()
            val uri = ns.uri.orEmpty()
            if (prefix.isNotEmpty() && uri.isNotEmpty()) {
                nsUriMap[prefix] = uri
            }
        }
        for (i in 0 until element.attributeCount) {
            val attr = element.getAttributeAt(i) ?: continue
            val resId = attr.nameId
            if (resId != 0) {
                val uri = attr.uri.orEmpty()
                if (uri.isNotEmpty()) {
                    attrResIdMap["$uri:${attr.name}"] = resId
                }
                attrResIdMap.putIfAbsent(attr.name, resId)
            }
        }
        val childIterator = element.getElements()
        while (childIterator.hasNext()) {
            val child = childIterator.next() as? ResXmlElement ?: continue
            collectTemplateMetadata(child, attrResIdMap, nsUriMap)
        }
    }

    private fun applyTypedAttributeValue(attr: ResXmlAttribute, rawValue: String) {
        val trimmed = rawValue.trim()
        when {
            trimmed.equals("true", ignoreCase = true) -> {
                attr.valueAsBoolean = true
            }
            trimmed.equals("false", ignoreCase = true) -> {
                attr.valueAsBoolean = false
            }
            trimmed.matches(Regex("^@0x[0-9a-fA-F]{8}$")) -> {
                val id = java.lang.Long.parseUnsignedLong(trimmed.substring(3), 16).toInt()
                attr.setTypeAndData(ValueType.REFERENCE, id)
            }
            trimmed.matches(Regex("^\\?0x[0-9a-fA-F]{8}$")) -> {
                val id = java.lang.Long.parseUnsignedLong(trimmed.substring(3), 16).toInt()
                attr.setTypeAndData(ValueType.ATTRIBUTE, id)
            }
            trimmed.matches(Regex("^#[0-9a-fA-F]{8}$")) -> {
                val color = java.lang.Long.parseUnsignedLong(trimmed.substring(1), 16).toInt()
                attr.setTypeAndData(ValueType.COLOR_ARGB8, color)
            }
            trimmed.matches(Regex("^#[0-9a-fA-F]{6}$")) -> {
                val color = java.lang.Long.parseUnsignedLong("FF${trimmed.substring(1)}", 16).toInt()
                attr.setTypeAndData(ValueType.COLOR_RGB8, color)
            }
            trimmed.matches(Regex("^0x[0-9a-fA-F]+$")) -> {
                val num = java.lang.Long.parseUnsignedLong(trimmed.substring(2), 16).toInt()
                attr.setTypeAndData(ValueType.HEX, num)
            }
            trimmed.matches(Regex("^-?[0-9]+$")) && trimmed.length <= 10 -> {
                val num = trimmed.toIntOrNull()
                if (num != null) {
                    attr.setTypeAndData(ValueType.DEC, num)
                } else {
                    attr.valueAsString = rawValue
                }
            }
            trimmed.matches(Regex("^-?[0-9]+(\\.[0-9]+)?(px|dp|dip|sp|pt|in|mm)$")) -> {
                val unitEncoded = when {
                    trimmed.endsWith("dip") -> 1
                    trimmed.endsWith("dp") -> 1
                    trimmed.endsWith("sp") -> 2
                    trimmed.endsWith("pt") -> 3
                    trimmed.endsWith("in") -> 4
                    trimmed.endsWith("mm") -> 5
                    else -> 0
                }
                val numStr = trimmed.replace(Regex("(px|dp|dip|sp|pt|in|mm)$"), "")
                val fVal = numStr.toFloatOrNull()
                if (fVal != null) {
                    attr.setTypeAndData(ValueType.DIMENSION, encodeComplex(fVal, unitEncoded))
                } else {
                    attr.valueAsString = rawValue
                }
            }
            else -> {
                attr.valueAsString = rawValue
            }
        }
    }

    private fun encodeComplex(value: Float, unit: Int): Int {
        // Simple radix-0 encoding for integers or radix-1/2 for decimals
        return if (value == value.toInt().toFloat() && value in -8388608f..8388607f) {
            (value.toInt() shl 8) or (0 shl 4) or (unit and 0xF)
        } else {
            val scaled = (value * (1 shl 7)).toInt()
            (scaled shl 8) or (1 shl 4) or (unit and 0xF)
        }
    }

    private fun qualifiedName(prefix: String?, name: String?): String {
        val local = name.orEmpty()
        return if (prefix.isNullOrEmpty()) local else "$prefix:$local"
    }

    private fun escapeXml(raw: String): String {
        return raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    /**
     * Safely patches binary AndroidManifest.xml for App Cloning:
     * - Updates manifest @package
     * - Updates application @android:label directly to [newAppName]
     * - Rewrites provider @android:authorities prefixed with [oldPackageName] to avoid
     *   INSTALL_FAILED_CONFLICTING_PROVIDER when installed alongside the original app.
     */
    fun patchManifestForClone(
        binaryManifestBytes: ByteArray,
        oldPackageName: String,
        newPackageName: String,
        newAppName: String
    ): Result<ByteArray> = runCatching {
        val manifest = AndroidManifestBlock()
        manifest.readBytes(ByteArrayInputStream(binaryManifestBytes))

        val oldPkg = oldPackageName.ifBlank { manifest.packageName.orEmpty() }
        if (newPackageName.isNotBlank()) {
            manifest.packageName = newPackageName.trim()
        }

        val appElement = manifest.applicationElement
        if (appElement != null) {
            if (newAppName.isNotBlank()) {
                val labelAttr = appElement.getOrCreateAndroidAttribute("label", AndroidManifestBlock.ID_label)
                labelAttr.valueAsString = newAppName.trim()
            }

            // Rewrite conflicting ContentProvider authorities + relative class names
            val childIt = appElement.getElements()
            while (childIt.hasNext()) {
                val child = childIt.next()
                val tag = child.name.orEmpty()

                // Expand shorthand component names (e.g. ".MainActivity" -> "old.pkg.MainActivity")
                if (oldPkg.isNotBlank()) {
                    val nameAttr = child.searchAttributeByResourceId(AndroidManifestBlock.ID_name)
                    if (nameAttr != null && nameAttr.valueType == ValueType.STRING) {
                        val raw = nameAttr.valueAsString.orEmpty()
                        if (raw.startsWith(".")) {
                            nameAttr.valueAsString = oldPkg + raw
                        }
                    }
                }

                // Rewrite provider authorities to prevent INSTALL_FAILED_CONFLICTING_PROVIDER
                if (tag == "provider" && oldPkg.isNotBlank() && newPackageName.isNotBlank()) {
                    val authAttr = child.searchAttributeByResourceId(AndroidManifestBlock.ID_authorities)
                    if (authAttr != null && authAttr.valueType == ValueType.STRING) {
                        val rawAuth = authAttr.valueAsString.orEmpty()
                        val updatedAuth = rawAuth.split(";").joinToString(";") { part ->
                            val trimmed = part.trim()
                            when {
                                trimmed == oldPkg -> newPackageName
                                trimmed.startsWith("$oldPkg.") -> newPackageName + trimmed.removePrefix(oldPkg)
                                else -> "$newPackageName.$trimmed"
                            }
                        }
                        authAttr.valueAsString = updatedAuth
                    }
                }
            }

            // Also expand application android:name if shorthand (e.g. ".MyApp")
            if (oldPkg.isNotBlank()) {
                val appNameAttr = appElement.searchAttributeByResourceId(AndroidManifestBlock.ID_name)
                if (appNameAttr != null && appNameAttr.valueType == ValueType.STRING) {
                    val raw = appNameAttr.valueAsString.orEmpty()
                    if (raw.startsWith(".")) {
                        appNameAttr.valueAsString = oldPkg + raw
                    }
                }
            }
        }

        // Rewrite custom <permission> and matching <uses-permission> names prefixed with oldPackageName
        // to avoid INSTALL_FAILED_DUPLICATE_PERMISSION / conflict errors when installed alongside the original.
        if (oldPkg.isNotBlank() && newPackageName.isNotBlank()) {
            val manifestEl = manifest.manifestElement
            if (manifestEl != null) {
                val renamedPermissions = mutableSetOf<String>()
                val permPassIt = manifestEl.getElements()
                while (permPassIt.hasNext()) {
                    val el = permPassIt.next()
                    if (el.name == "permission") {
                        val nameAttr = el.searchAttributeByResourceId(AndroidManifestBlock.ID_name)
                        if (nameAttr != null && nameAttr.valueType == ValueType.STRING) {
                            val rawPerm = nameAttr.valueAsString.orEmpty()
                            if (rawPerm.startsWith("$oldPkg.")) {
                                renamedPermissions.add(rawPerm)
                                nameAttr.valueAsString = newPackageName + rawPerm.removePrefix(oldPkg)
                            }
                        }
                    }
                }
                if (renamedPermissions.isNotEmpty()) {
                    val usesPassIt = manifestEl.getElements()
                    while (usesPassIt.hasNext()) {
                        val el = usesPassIt.next()
                        if (el.name == "uses-permission" || el.name == "uses-permission-sdk-23") {
                            val nameAttr = el.searchAttributeByResourceId(AndroidManifestBlock.ID_name)
                            if (nameAttr != null && nameAttr.valueType == ValueType.STRING) {
                                val rawPerm = nameAttr.valueAsString.orEmpty()
                                if (rawPerm in renamedPermissions) {
                                    nameAttr.valueAsString = newPackageName + rawPerm.removePrefix(oldPkg)
                                }
                            }
                        }
                    }
                }
            }
        }

        manifest.refresh()
        manifest.bytes
    }
}
