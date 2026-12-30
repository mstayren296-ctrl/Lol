package com.example

import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.smali.smaliFlexLexer
import com.android.tools.smali.smali.smaliParser
import com.android.tools.smali.smali.smaliTreeWalker
import com.googlecode.d2j.dex.Dex2jar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.antlr.runtime.CommonTokenStream
import org.antlr.runtime.tree.CommonTree
import org.antlr.runtime.tree.CommonTreeNodeStream
import org.benf.cfr.reader.api.CfrDriver
import org.benf.cfr.reader.api.OutputSinkFactory
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.util.Collections
import java.util.Locale

data class DexTreeEntry(
    val displayName: String,
    val fullPath: String, // "com/example/" for package, or "Lcom/example/Foo;" for class
    val isPackage: Boolean,
    val isParentItem: Boolean = false,
    val childCount: Int = 0,
    val methodCount: Int = 0,
    val fieldCount: Int = 0,
    val superClass: String = "",
    val sourceDexEntryPath: String = "",
    val sourceDexFilePath: String = ""
)

data class DexIndex(
    val packagesMap: Map<String, List<DexTreeEntry>>,
    val allClasses: List<DexTreeEntry>,
    val totalClassCount: Int,
    val apiLevel: Int
)

/**
 * Pure Kotlin bridge over Google's com.android.tools.smali (dexlib2, baksmali, smali)
 * for browsing DEX package/class trees, disassembling single classes to Smali,
 * and recompiling modified Smali back into a valid .dex file.
 */
object DexUtils {

    suspend fun loadDexIndex(dexFile: File): Result<DexIndex> =
        loadMultiDexIndex(listOf("" to dexFile))

    /**
     * Merges one or more DEX files simultaneously into a unified package/class tree
     * (used by both Dex Editor and Dex Editor Plus).
     */
    suspend fun loadMultiDexIndex(dexSources: List<Pair<String, File>>): Result<DexIndex> =
        withContext(Dispatchers.IO) {
            runCatching {
                val opcodes = Opcodes.getDefault()
                val allClasses = mutableListOf<DexTreeEntry>()
                val allPackages = mutableSetOf("")
                val subPackagesByParent = mutableMapOf<String, MutableSet<String>>()
                val classesByPackage = mutableMapOf<String, MutableList<DexTreeEntry>>()

                for ((entryName, dexFile) in dexSources) {
                    val dex = DexFileFactory.loadDexFile(dexFile, opcodes)
                    for (classDef in dex.classes) {
                        val descriptor = classDef.type // e.g. "Lcom/example/MainActivity;"
                        val internalPath = descriptor.removePrefix("L").removeSuffix(";")
                        val lastSlash = internalPath.lastIndexOf('/')
                        val pkgPath = if (lastSlash >= 0) internalPath.substring(0, lastSlash + 1) else ""
                        val simpleName = if (lastSlash >= 0) internalPath.substring(lastSlash + 1) else internalPath

                        if (pkgPath.isNotEmpty()) {
                            registerPackageAncestors(pkgPath, allPackages, subPackagesByParent)
                        }

                        val superShort = classDef.superclass
                            ?.removePrefix("L")
                            ?.removeSuffix(";")
                            ?.substringAfterLast('/')
                            .orEmpty()

                        val classEntry = DexTreeEntry(
                            displayName = simpleName,
                            fullPath = descriptor,
                            isPackage = false,
                            methodCount = classDef.methods.count(),
                            fieldCount = classDef.fields.count(),
                            superClass = if (dexSources.size > 1 && entryName.isNotEmpty()) {
                                "$entryName · $superShort".trimEnd(' ', '·')
                            } else superShort,
                            sourceDexEntryPath = entryName,
                            sourceDexFilePath = dexFile.absolutePath
                        )
                        allClasses.add(classEntry)
                        classesByPackage.getOrPut(pkgPath) { mutableListOf() }.add(classEntry)
                    }
                }

                val resultMap = mutableMapOf<String, List<DexTreeEntry>>()
                for (pkg in allPackages) {
                    val childPkgs = subPackagesByParent[pkg].orEmpty()
                        .sortedBy { it.lowercase(Locale.getDefault()) }
                        .map { fullPkg ->
                            val name = fullPkg.trimEnd('/').substringAfterLast('/')
                            val childCount = (subPackagesByParent[fullPkg]?.size ?: 0) +
                                (classesByPackage[fullPkg]?.size ?: 0)
                            DexTreeEntry(
                                displayName = name,
                                fullPath = fullPkg,
                                isPackage = true,
                                childCount = childCount
                            )
                        }

                    val childClasses = classesByPackage[pkg].orEmpty()
                        .sortedBy { it.displayName.lowercase(Locale.getDefault()) }

                    resultMap[pkg] = childPkgs + childClasses
                }

                DexIndex(
                    packagesMap = resultMap,
                    allClasses = allClasses.sortedBy { it.fullPath.lowercase(Locale.getDefault()) },
                    totalClassCount = allClasses.size,
                    apiLevel = opcodes.api
                )
            }
        }

    private fun registerPackageAncestors(
        pkgPath: String,
        allPackages: MutableSet<String>,
        subPackagesByParent: MutableMap<String, MutableSet<String>>
    ) {
        val parts = pkgPath.trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        for (part in parts) {
            val next = "$current$part/"
            allPackages.add(next)
            subPackagesByParent.getOrPut(current) { mutableSetOf() }.add(next)
            current = next
        }
    }

    suspend fun disassembleClassToSmali(
        dexFile: File,
        classDescriptor: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val opcodes = Opcodes.getDefault()
            val dex = DexFileFactory.loadDexFile(dexFile, opcodes)
            val targetClass = dex.classes.firstOrNull { it.type == classDescriptor }
                ?: error("Class not found in DEX: $classDescriptor")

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

            val stringWriter = StringWriter(4096)
            val writer = BaksmaliWriter(stringWriter)
            val definition = ClassDefinition(options, targetClass)
            definition.writeTo(writer)
            writer.flush()
            writer.close()
            stringWriter.toString()
        }
    }

    /**
     * Assembles edited Smali source code for [targetClassDescriptor], merges it with all
     * other unmodified classes from [originalDexFile], and writes the rebuilt DEX to [outputDexFile].
     */
    suspend fun recompileClassIntoDex(
        originalDexFile: File,
        targetClassDescriptor: String,
        editedSmaliSource: String,
        outputDexFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val opcodes = Opcodes.getDefault()
            val apiLevel = opcodes.api

            // Step 1: Assemble edited Smali source into a temporary single-class DexBuilder
            val singleBuilder = DexBuilder(opcodes)
            val lexer = smaliFlexLexer(StringReader(editedSmaliSource), apiLevel)
            val tokens = CommonTokenStream(lexer)
            val parser = smaliParser(tokens).apply {
                setApiLevel(apiLevel)
                setVerboseErrors(false)
            }
            val parseResult = parser.smali_file()
            if (parser.numberOfSyntaxErrors > 0 || lexer.numberOfSyntaxErrors > 0) {
                error("Smali syntax error (${parser.numberOfSyntaxErrors + lexer.numberOfSyntaxErrors} errors). Please check your code.")
            }

            val tree = parseResult.tree as CommonTree
            val treeStream = CommonTreeNodeStream(tree).apply {
                tokenStream = tokens
            }
            val treeWalker = smaliTreeWalker(treeStream).apply {
                setApiLevel(apiLevel)
                setVerboseErrors(false)
                setDexBuilder(singleBuilder)
            }
            treeWalker.smali_file()
            if (treeWalker.numberOfSyntaxErrors > 0) {
                error("Smali assembly error (${treeWalker.numberOfSyntaxErrors} errors).")
            }

            val tempSingleDex = File(outputDexFile.parentFile, ".single_compiled_${System.nanoTime()}.dex")
            try {
                singleBuilder.writeTo(FileDataStore(tempSingleDex))
                val compiledDex = DexFileFactory.loadDexFile(tempSingleDex, opcodes)
                val replacementClasses = compiledDex.classes.toList()
                if (replacementClasses.isEmpty()) {
                    error("No class definition produced from Smali source.")
                }

                // Step 2: Merge replacement class(es) with all unmodified classes from original DEX
                val originalDex = DexFileFactory.loadDexFile(originalDexFile, opcodes)
                val replacementTypes = replacementClasses.map { it.type }.toSet() + targetClassDescriptor
                val mergedClasses = mutableListOf<ClassDef>()
                for (cls in originalDex.classes) {
                    if (cls.type !in replacementTypes) {
                        mergedClasses.add(cls)
                    }
                }
                mergedClasses.addAll(replacementClasses)

                val mergedDex = ImmutableDexFile(opcodes, mergedClasses)
                DexFileFactory.writeDexFile(outputDexFile.absolutePath, mergedDex)
                outputDexFile
            } finally {
                tempSingleDex.delete()
            }
        }
    }

    /**
     * Converts a single DEX class to JVM bytecode via dex2jar and decompiles it
     * to readable Java source code using CFR (org.benf:cfr).
     */
    suspend fun decompileClassToJavaCfr(
        dexFile: File,
        classDescriptor: String,
        cacheDir: File
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val opcodes = Opcodes.getDefault()
            val dex = DexFileFactory.loadDexFile(dexFile, opcodes)
            val targetClass = dex.classes.firstOrNull { it.type == classDescriptor }
                ?: error("Class not found in DEX: $classDescriptor")

            val workDir = File(cacheDir, "cfr_work").apply { mkdirs() }
            val singleDexFile = File(workDir, "single_${System.nanoTime()}.dex")
            val jarFile = File(workDir, "single_${System.nanoTime()}.jar")
            try {
                val singleDex = ImmutableDexFile(opcodes, listOf(targetClass))
                DexFileFactory.writeDexFile(singleDexFile.absolutePath, singleDex)

                Dex2jar.from(singleDexFile)
                    .skipDebug(false)
                    .to(jarFile.toPath())

                val javaOutput = StringBuilder()
                val sinkFactory = object : OutputSinkFactory {
                    override fun getSupportedSinks(
                        sinkType: OutputSinkFactory.SinkType,
                        collection: Collection<OutputSinkFactory.SinkClass>
                    ): List<OutputSinkFactory.SinkClass> =
                        Collections.singletonList(OutputSinkFactory.SinkClass.STRING)

                    @Suppress("UNCHECKED_CAST")
                    override fun <T> getSink(
                        sinkType: OutputSinkFactory.SinkType,
                        sinkClass: OutputSinkFactory.SinkClass
                    ): OutputSinkFactory.Sink<T> {
                        return if (sinkType == OutputSinkFactory.SinkType.JAVA &&
                            sinkClass == OutputSinkFactory.SinkClass.STRING
                        ) {
                            OutputSinkFactory.Sink { result ->
                                javaOutput.append(result as String)
                            }
                        } else {
                            OutputSinkFactory.Sink { }
                        }
                    }
                }

                val driver = CfrDriver.Builder()
                    .withOutputSink(sinkFactory)
                    .build()
                driver.analyse(Collections.singletonList(jarFile.absolutePath))

                val code = javaOutput.toString().trim()
                if (code.isBlank()) {
                    error("CFR produced empty output for $classDescriptor")
                }
                code
            } finally {
                singleDexFile.delete()
                jarFile.delete()
            }
        }
    }

    data class DexSearchHit(
        val classDescriptor: String,
        val kind: String, // "STRING", "METHOD", "CLASS"
        val snippet: String
    )

    suspend fun searchDex(
        dexFile: File,
        query: String,
        maxHits: Int = 200
    ): List<DexSearchHit> = withContext(Dispatchers.IO) {
        val q = query.lowercase(Locale.getDefault())
        val hits = mutableListOf<DexSearchHit>()
        try {
            val dex = DexFileFactory.loadDexFile(dexFile, Opcodes.getDefault())
            for (cls in dex.classes) {
                if (hits.size >= maxHits) break
                val clsReadable = cls.type.removePrefix("L").removeSuffix(";").replace('/', '.')
                if (clsReadable.lowercase(Locale.getDefault()).contains(q)) {
                    hits.add(DexSearchHit(cls.type, "CLASS", clsReadable))
                    if (hits.size >= maxHits) break
                }

                for (method in cls.methods) {
                    if (hits.size >= maxHits) break
                    if (method.name.lowercase(Locale.getDefault()).contains(q)) {
                        hits.add(DexSearchHit(cls.type, "METHOD", "$clsReadable.${method.name}()"))
                        if (hits.size >= maxHits) break
                    }

                    val impl = method.implementation ?: continue
                    for (insn in impl.instructions) {
                        if (hits.size >= maxHits) break
                        if (insn is ReferenceInstruction) {
                            val ref = insn.reference
                            if (ref is StringReference) {
                                val strVal = ref.string
                                if (strVal.lowercase(Locale.getDefault()).contains(q)) {
                                    val cleanSnippet = strVal.replace('\n', ' ').take(140)
                                    hits.add(
                                        DexSearchHit(
                                            cls.type,
                                            "STRING",
                                            "\"$cleanSnippet\"  in ${method.name}()"
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Skip malformed DEX gracefully
        }
        hits
    }
}
