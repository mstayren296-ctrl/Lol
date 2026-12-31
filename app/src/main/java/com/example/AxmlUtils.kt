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

    private const val ATTR_ID_MANAGE_SPACE_ACTIVITY = 0x01010004
    private const val ATTR_ID_PERMISSION = 0x01010006
    private const val ATTR_ID_READ_PERMISSION = 0x01010007
    private const val ATTR_ID_WRITE_PERMISSION = 0x01010008
    private const val ATTR_ID_PROCESS = 0x01010011
    private const val ATTR_ID_TASK_AFFINITY = 0x01010012
    private const val ATTR_ID_TARGET_ACTIVITY = 0x01010202
    private const val ATTR_ID_BACKUP_AGENT = 0x0101027f
    private const val ATTR_ID_EXTRACT_NATIVE_LIBS = 0x010104ea
    private const val ATTR_ID_APP_COMPONENT_FACTORY = 0x0101057a
    private const val ATTR_ID_ZYGOTE_PRELOAD_NAME = 0x01010599

    private val SPLIT_MANIFEST_ATTRS = setOf(
        "isSplitRequired",
        "requiredSplitTypes",
        "splitTypes",
        "isolatedSplits",
        "split",
        "configForSplit",
        "isFeatureSplit",
        "sharedUserId",
        "sharedUserLabel"
    )

    private val SPLIT_META_DATA_NAMES = setOf(
        "com.android.vending.splits.required",
        "com.android.vending.splits",
        "com.android.vending.derived.apk.id",
        "com.android.stamp.type",
        "com.android.stamp.source",
        "com.android.dynamic.apk.fused.modules"
    )

    /**
     * Safely patches binary AndroidManifest.xml for App Cloning:
     * - Updates manifest @package (resolving real oldPkg from manifest first)
     * - Strips split-only attributes (including isolatedSplits), <uses-split>, Play split meta-data, and sharedUserId
     * - Strips android:testOnly so cloned APKs launch cleanly on all devices
     * - Enables android:extractNativeLibs="true" for broad Android 8-16 / 16KB page-size compatibility
     * - Updates application @android:label directly to [newAppName]
     * - Expands shorthand component/application/appComponentFactory/zygotePreloadName class names via resource IDs
     * - Rewrites android:taskAffinity and android:process prefixes from oldPkg to newPkg
     * - Rewrites provider @android:authorities (including @string references when [arscBytes] is provided)
     * - Renames custom <permission>, <permission-group>, <permission-tree>, <uses-permission>, and component permission refs
     */
    fun patchManifestForClone(
        binaryManifestBytes: ByteArray,
        oldPackageName: String,
        newPackageName: String,
        newAppName: String,
        arscBytes: ByteArray? = null
    ): Result<ByteArray> = runCatching {
        val manifest = AndroidManifestBlock()
        manifest.readBytes(ByteArrayInputStream(binaryManifestBytes))

        // Always trust the real package inside AndroidManifest.xml first
        val oldPkg = manifest.packageName.orEmpty().ifBlank { oldPackageName }.trim()
        val newPkg = newPackageName.trim()
        if (newPkg.isNotBlank()) {
            manifest.packageName = newPkg
        }

        // Load resources.arsc string resolver (best-effort) so @string provider authorities can be rewritten
        val stringTable = arscBytes?.let { bytes ->
            runCatching {
                com.reandroid.arsc.chunk.TableBlock.load(ByteArrayInputStream(bytes))
            }.getOrNull()
        }

        val manifestEl = manifest.manifestElement
        if (manifestEl != null) {
            // Strip split-requirement, isolatedSplits, and sharedUserId attributes from <manifest>
            manifestEl.removeAttributeIf { attr ->
                attr.name.orEmpty() in SPLIT_MANIFEST_ATTRS
            }

            // Remove <uses-split> child elements
            val usesSplitToRemove = mutableListOf<ResXmlElement>()
            val topIt = manifestEl.getElements()
            while (topIt.hasNext()) {
                val el = topIt.next()
                if (el.name == "uses-split") {
                    usesSplitToRemove.add(el)
                }
            }
            usesSplitToRemove.forEach { manifestEl.remove(it) }
        }

        // Rename custom <permission>, <permission-group>, <permission-tree> prefixed with oldPackageName
        val renamedPermissions = mutableSetOf<String>()
        if (manifestEl != null && oldPkg.isNotBlank() && newPkg.isNotBlank()) {
            val permPassIt = manifestEl.getElements()
            while (permPassIt.hasNext()) {
                val el = permPassIt.next()
                val tag = el.name.orEmpty()
                if (tag == "permission" || tag == "permission-group" || tag == "permission-tree") {
                    val nameAttr = el.searchAttributeByResourceId(AndroidManifestBlock.ID_name)
                        ?: el.searchAttributeByName("name")
                    if (nameAttr != null && nameAttr.valueType == ValueType.STRING) {
                        val rawPerm = nameAttr.valueAsString.orEmpty()
                        if (rawPerm.startsWith("$oldPkg.")) {
                            renamedPermissions.add(rawPerm)
                            nameAttr.valueAsString = newPkg + rawPerm.removePrefix(oldPkg)
                        }
                    }
                } else if (tag == "instrumentation") {
                    expandClassNameAttr(el, "name", AndroidManifestBlock.ID_name, oldPkg)
                }
            }

            if (renamedPermissions.isNotEmpty()) {
                val usesPassIt = manifestEl.getElements()
                while (usesPassIt.hasNext()) {
                    val el = usesPassIt.next()
                    val tag = el.name.orEmpty()
                    if (tag == "uses-permission" || tag == "uses-permission-sdk-23") {
                        val nameAttr = el.searchAttributeByResourceId(AndroidManifestBlock.ID_name)
                            ?: el.searchAttributeByName("name")
                        if (nameAttr != null && nameAttr.valueType == ValueType.STRING) {
                            val rawPerm = nameAttr.valueAsString.orEmpty()
                            if (rawPerm in renamedPermissions) {
                                nameAttr.valueAsString = newPkg + rawPerm.removePrefix(oldPkg)
                            }
                        }
                    }
                }
            }
        }

        val appElement = manifest.applicationElement
        if (appElement != null) {
            // Strip split-only attributes and testOnly from <application>
            appElement.removeAttributeIf { attr ->
                val n = attr.name.orEmpty()
                n in SPLIT_MANIFEST_ATTRS || n == "testOnly"
            }

            // Update app display label
            if (newAppName.isNotBlank()) {
                val labelAttr = appElement.getOrCreateAndroidAttribute("label", AndroidManifestBlock.ID_label)
                labelAttr.valueAsString = newAppName.trim()
            }

            // Ensure extractNativeLibs="true" so clones install & load .so cleanly on 4KB & 16KB devices
            val extractAttr = appElement.searchAttributeByResourceId(ATTR_ID_EXTRACT_NATIVE_LIBS)
                ?: appElement.searchAttributeByName("extractNativeLibs")
                ?: appElement.getOrCreateAndroidAttribute("extractNativeLibs", ATTR_ID_EXTRACT_NATIVE_LIBS)
            extractAttr.valueAsBoolean = true

            // Expand shorthand class references on <application> using real resource IDs
            if (oldPkg.isNotBlank()) {
                expandClassNameAttr(appElement, "name", AndroidManifestBlock.ID_name, oldPkg)
                expandClassNameAttr(appElement, "backupAgent", ATTR_ID_BACKUP_AGENT, oldPkg)
                expandClassNameAttr(appElement, "manageSpaceActivity", ATTR_ID_MANAGE_SPACE_ACTIVITY, oldPkg)
                expandClassNameAttr(appElement, "appComponentFactory", ATTR_ID_APP_COMPONENT_FACTORY, oldPkg)
                expandClassNameAttr(appElement, "zygotePreloadName", ATTR_ID_ZYGOTE_PRELOAD_NAME, oldPkg)
                rewritePackagePrefixedAttr(appElement, "taskAffinity", ATTR_ID_TASK_AFFINITY, oldPkg, newPkg)
                rewritePackagePrefixedAttr(appElement, "process", ATTR_ID_PROCESS, oldPkg, newPkg)
            }

            // Update application-level permission attribute if renamed
            if (renamedPermissions.isNotEmpty()) {
                rewritePermissionAttrIfRenamed(appElement, "permission", ATTR_ID_PERMISSION, oldPkg, newPkg, renamedPermissions)
            }

            // Rewrite conflicting ContentProvider authorities, taskAffinity, process, shorthand names, and strip split meta-data
            val metaToRemove = mutableListOf<ResXmlElement>()
            val childIt = appElement.getElements()
            while (childIt.hasNext()) {
                val child = childIt.next()
                val tag = child.name.orEmpty()

                if (tag == "meta-data") {
                    val metaName = child.searchAttributeByResourceId(AndroidManifestBlock.ID_name)?.valueAsString
                        ?: child.searchAttributeByName("name")?.valueAsString
                        ?: ""
                    if (metaName in SPLIT_META_DATA_NAMES) {
                        metaToRemove.add(child)
                        continue
                    }
                }

                // Expand shorthand component names & isolate process / taskAffinity from original app
                if (oldPkg.isNotBlank() && tag in setOf("activity", "activity-alias", "service", "receiver", "provider")) {
                    expandClassNameAttr(child, "name", AndroidManifestBlock.ID_name, oldPkg)
                    if (tag == "activity-alias") {
                        expandClassNameAttr(child, "targetActivity", ATTR_ID_TARGET_ACTIVITY, oldPkg)
                    }
                    if (tag == "activity" || tag == "activity-alias") {
                        rewritePackagePrefixedAttr(child, "taskAffinity", ATTR_ID_TASK_AFFINITY, oldPkg, newPkg)
                    }
                    rewritePackagePrefixedAttr(child, "process", ATTR_ID_PROCESS, oldPkg, newPkg)
                }

                // Update component permission references if renamed
                if (renamedPermissions.isNotEmpty() && tag in setOf("activity", "activity-alias", "service", "receiver", "provider")) {
                    rewritePermissionAttrIfRenamed(child, "permission", ATTR_ID_PERMISSION, oldPkg, newPkg, renamedPermissions)
                    rewritePermissionAttrIfRenamed(child, "readPermission", ATTR_ID_READ_PERMISSION, oldPkg, newPkg, renamedPermissions)
                    rewritePermissionAttrIfRenamed(child, "writePermission", ATTR_ID_WRITE_PERMISSION, oldPkg, newPkg, renamedPermissions)
                }

                // Rewrite provider authorities to prevent INSTALL_FAILED_CONFLICTING_PROVIDER
                if (tag == "provider" && oldPkg.isNotBlank() && newPkg.isNotBlank()) {
                    val authAttr = child.searchAttributeByResourceId(AndroidManifestBlock.ID_authorities)
                        ?: child.searchAttributeByName("authorities")
                    if (authAttr != null) {
                        val rawAuth: String? = when (authAttr.valueType) {
                            ValueType.STRING -> authAttr.valueAsString
                            ValueType.REFERENCE -> resolveStringReference(stringTable, authAttr.data)
                            else -> null
                        }
                        if (!rawAuth.isNullOrBlank()) {
                            val updatedAuth = rawAuth.split(";")
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .joinToString(";") { trimmed ->
                                    when {
                                        trimmed == oldPkg -> newPkg
                                        trimmed.startsWith("$oldPkg.") -> newPkg + trimmed.removePrefix(oldPkg)
                                        trimmed.startsWith(newPkg) -> trimmed
                                        else -> "$newPkg.$trimmed"
                                    }
                                }
                            if (updatedAuth.isNotEmpty()) {
                                authAttr.valueAsString = updatedAuth
                            }
                        }
                    }
                }
            }
            metaToRemove.forEach { appElement.remove(it) }
        }

        manifest.refresh()
        manifest.bytes
    }

    private fun expandClassNameAttr(
        element: ResXmlElement,
        attrName: String,
        resId: Int?,
        oldPkg: String
    ) {
        val attr = (if (resId != null) element.searchAttributeByResourceId(resId) else null)
            ?: element.searchAttributeByName(attrName)
            ?: return
        if (attr.valueType != ValueType.STRING) return
        val raw = attr.valueAsString.orEmpty().trim()
        if (raw.isEmpty()) return
        when {
            raw.startsWith(".") -> attr.valueAsString = oldPkg + raw
            !raw.contains(".") -> attr.valueAsString = "$oldPkg.$raw"
        }
    }

    private fun rewritePackagePrefixedAttr(
        element: ResXmlElement,
        attrName: String,
        resId: Int,
        oldPkg: String,
        newPkg: String
    ) {
        val attr = element.searchAttributeByResourceId(resId)
            ?: element.searchAttributeByName(attrName)
            ?: return
        if (attr.valueType != ValueType.STRING) return
        val raw = attr.valueAsString.orEmpty().trim()
        if (raw.isEmpty()) return
        when {
            raw == oldPkg -> attr.valueAsString = newPkg
            raw.startsWith("$oldPkg.") || raw.startsWith("$oldPkg:") -> {
                attr.valueAsString = newPkg + raw.removePrefix(oldPkg)
            }
        }
    }

    private fun rewritePermissionAttrIfRenamed(
        element: ResXmlElement,
        attrName: String,
        resId: Int,
        oldPkg: String,
        newPkg: String,
        renamedPermissions: Set<String>
    ) {
        val attr = element.searchAttributeByResourceId(resId)
            ?: element.searchAttributeByName(attrName)
            ?: return
        if (attr.valueType != ValueType.STRING) return
        val raw = attr.valueAsString.orEmpty()
        if (raw in renamedPermissions) {
            attr.valueAsString = newPkg + raw.removePrefix(oldPkg)
        }
    }

    private fun resolveStringReference(
        table: com.reandroid.arsc.chunk.TableBlock?,
        resId: Int
    ): String? {
        if (table == null || resId == 0) return null
        return runCatching {
            val pkgIt = table.packages
            while (pkgIt.hasNext()) {
                val pkg = pkgIt.next()
                val resIt = pkg.resources
                while (resIt.hasNext()) {
                    val res = resIt.next()
                    if (res.resourceId == resId) {
                        for (entry in res) {
                            if (entry.valueType == ValueType.STRING) {
                                val value = entry.valueAsString
                                if (!value.isNullOrBlank()) return@runCatching value
                            }
                        }
                        return@runCatching null
                    }
                }
            }
            null
        }.getOrNull()
    }
}
