package com.example

import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.smali.smaliFlexLexer
import com.android.tools.smali.smali.smaliParser
import com.android.tools.smali.smali.smaliTreeWalker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.antlr.runtime.CommonTokenStream
import org.antlr.runtime.tree.CommonTree
import org.antlr.runtime.tree.CommonTreeNodeStream
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.util.Locale

data class DexTreeEntry(
    val displayName: String,
    val fullPath: String, // "com/example/" for package, or "Lcom/example/Foo;" for class
    val isPackage: Boolean,
    val isParentItem: Boolean = false,
    val childCount: Int = 0,
    val methodCount: Int = 0,
    val fieldCount: Int = 0,
    val superClass: String = ""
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

    suspend fun loadDexIndex(dexFile: File): Result<DexIndex> = withContext(Dispatchers.IO) {
        runCatching {
            val opcodes = Opcodes.getDefault()
            val dex = DexFileFactory.loadDexFile(dexFile, opcodes)
            val allClasses = mutableListOf<DexTreeEntry>()
            val allPackages = mutableSetOf("")
            val subPackagesByParent = mutableMapOf<String, MutableSet<String>>()
            val classesByPackage = mutableMapOf<String, MutableList<DexTreeEntry>>()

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
                    superClass = superShort
                )
                allClasses.add(classEntry)
                classesByPackage.getOrPut(pkgPath) { mutableListOf() }.add(classEntry)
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
}
