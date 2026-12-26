package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeOptions
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeReader
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeVerifier
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeWriter
import com.nexustools.jitdynamo.bytecode.DynamoIrProfile
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.plugin.DynamoPluginCodec
import com.nexustools.jitdynamo.plugin.DynamoPluginEntrypoint
import com.nexustools.jitdynamo.plugin.DynamoPluginManifest
import com.nexustools.jitdynamo.plugin.DynamoPluginPackage
import com.nexustools.jitdynamo.plugin.DynamoPluginResourceLimits
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.Locale
import java.util.ServiceLoader

/**
 * Packages compiled frontend sources and/or pre-built `.dynbc` bytecode modules into a
 * SHA-256-verified `.jdp` plugin package.
 */
abstract class JitDynamoPackagePluginTask : DefaultTask() {
    @get:Input
    abstract val pluginId: Property<String>

    @get:Input
    @get:Optional
    abstract val displayName: Property<String>

    @get:Input
    abstract val pluginVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val basePackage: Property<String>

    @get:Input
    abstract val entryModule: Property<String>

    @get:Input
    @get:Optional
    abstract val requiredCapabilities: SetProperty<String>

    @get:Input
    @get:Optional
    abstract val optionalCapabilities: SetProperty<String>

    @get:Input
    @get:Optional
    abstract val contributionJson: Property<String>

    @get:Input
    @get:Optional
    abstract val irProfile: Property<DynamoIrProfile>

    @get:Input
    @get:Optional
    abstract val stripDebugInfo: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val optimizationLevel: Property<DynamoOptimizationLevel>

    @get:Input
    @get:Optional
    abstract val sourceLanguage: Property<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:Optional
    abstract val sourceDirs: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:Optional
    abstract val bytecodeFiles: ConfigurableFileCollection

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    @get:Optional
    abstract val assetsDir: DirectoryProperty

    @get:Internal
    @get:Optional
    abstract val frontendProviders: ListProperty<JitDynamoFrontendProvider>

    @get:Internal
    @get:Optional
    abstract val libraryFrontendProviders: ListProperty<JitDynamoLibraryFrontendProvider>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun packagePlugin() {
        val profile = irProfile.getOrElse(DynamoIrProfile.SANDBOXED_PLUGIN)
        val stripDebug = stripDebugInfo.getOrElse(true)
        val optLevel = optimizationLevel.getOrElse(DynamoOptimizationLevel.O3)
        val reqCaps = requiredCapabilities.orNull.orEmpty().toSet()
        val optCaps = optionalCapabilities.orNull.orEmpty().toSet()
        val declaredCaps = LinkedHashSet<String>(reqCaps.size + optCaps.size).apply {
            addAll(reqCaps)
            addAll(optCaps)
        }
        val pkgName = basePackage.getOrElse("com.example.generated")
        val verifier = DynamoBytecodeVerifier()
        val optimizer = DynamoOptimizationPipeline(level = optLevel)
        val encodedOptions = DynamoBytecodeOptions(includeDebugInfo = !stripDebug)

        val packagedModules = LinkedHashMap<String, ByteArray>()
        val entrypoints = ArrayList<DynamoPluginEntrypoint>()

        val collectedIrModules = collectSourceModules(pkgName)
        for (rawModule in collectedIrModules) {
            val optimized = if (optLevel != DynamoOptimizationLevel.O0) {
                optimizer.optimizeModule(rawModule)
            } else {
                rawModule
            }
            verifier.verifyModule(
                module = optimized,
                profile = profile,
                declaredImports = declaredCaps
            )
            val encoded = DynamoBytecodeWriter.writeModule(optimized, encodedOptions)
            packagedModules[optimized.name] = encoded
            recordModuleEntrypoints(optimized, entrypoints)
        }

        for (bcFile in bytecodeFiles.files.sortedBy { it.absolutePath }) {
            if (!bcFile.isFile) continue
            val rawBytes = bcFile.readBytes()
            val module = DynamoBytecodeReader.readModule(rawBytes)
            val optimized = if (optLevel != DynamoOptimizationLevel.O0) {
                optimizer.optimizeModule(module)
            } else {
                module
            }
            verifier.verifyModule(
                module = optimized,
                profile = profile,
                declaredImports = declaredCaps
            )
            val encoded = if (stripDebug || optLevel != DynamoOptimizationLevel.O0) {
                DynamoBytecodeWriter.writeModule(optimized, encodedOptions)
            } else {
                rawBytes
            }
            packagedModules[optimized.name] = encoded
            recordModuleEntrypoints(optimized, entrypoints)
        }

        val resolvedEntryModule = entryModule.get()
        if (!packagedModules.containsKey(resolvedEntryModule)) {
            throw IllegalStateException(
                "Plugin entry module '$resolvedEntryModule' not found in packaged modules: ${packagedModules.keys}"
            )
        }

        val assets = LinkedHashMap<String, ByteArray>()
        val assetsRoot = assetsDir.orNull?.asFile
        if (assetsRoot != null && assetsRoot.isDirectory) {
            val files = assetsRoot.walkTopDown().filter { it.isFile }.sortedBy { it.absolutePath }.toList()
            for (assetFile in files) {
                val rel = assetFile.relativeTo(assetsRoot).invariantSeparatorsPath
                assets[rel] = assetFile.readBytes()
            }
        }

        val manifest = DynamoPluginManifest(
            pluginId = pluginId.get(),
            displayName = displayName.getOrElse(pluginId.get()),
            version = pluginVersion.get(),
            entryModule = resolvedEntryModule,
            entrypoints = entrypoints,
            requiredCapabilities = reqCaps,
            optionalCapabilities = optCaps,
            contributionJson = contributionJson.getOrElse(""),
            resourceLimits = DynamoPluginResourceLimits(),
            irProfile = profile,
            sourceLanguage = sourceLanguage.getOrElse("dynamo-ir")
        )
        val jdpBytes = DynamoPluginCodec.encode(
            DynamoPluginPackage(
                manifest = manifest,
                modules = packagedModules,
                assets = assets
            )
        )
        val outFile = outputFile.get().asFile
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(jdpBytes)
    }

    private fun collectSourceModules(basePkg: String): List<DynamoModule> {
        val fileProviders = discoverFileProviders()
        val libProviders = discoverLibraryProviders()
        if (fileProviders.isEmpty() && libProviders.isEmpty()) return emptyList()

        val collected = ArrayList<DynamoModule>()
        for (root in sourceDirs.files.sortedBy { it.absolutePath }) {
            if (!root.exists()) continue
            var handledAsLibrary = false
            if (root.isDirectory && libProviders.isNotEmpty()) {
                val matchingLibProvider = libProviders.firstOrNull { it.canCompileDirectory(root) }
                if (matchingLibProvider != null) {
                    collected.addAll(matchingLibProvider.compileLibrary(root, basePkg))
                    handledAsLibrary = true
                }
            }
            if (handledAsLibrary || fileProviders.isEmpty()) continue

            val files = if (root.isFile) listOf(root) else root.walkTopDown().filter { it.isFile }.toList()
            for (srcFile in files.sortedBy { it.absolutePath }) {
                val ext = srcFile.extension.lowercase(Locale.ROOT)
                val provider = fileProviders.firstOrNull { p ->
                    p.fileExtensions.any { it.trimStart('.').equals(ext, ignoreCase = true) }
                } ?: continue
                collected.add(provider.parseAndLower(srcFile, basePkg))
            }
        }
        return collected
    }

    private fun recordModuleEntrypoints(module: DynamoModule, out: MutableList<DynamoPluginEntrypoint>) {
        val exports = module.exports.toSet()
        for (fn in module.functions) {
            if (exports.isEmpty() || fn.id in exports || fn.name in exports) {
                out.add(
                    DynamoPluginEntrypoint(
                        name = fn.name,
                        moduleName = module.name,
                        functionId = fn.id,
                        paramTypes = fn.params.map { it.type },
                        returnType = fn.returnType
                    )
                )
            }
        }
    }

    private fun discoverFileProviders(): List<JitDynamoFrontendProvider> {
        val byId = LinkedHashMap<String, JitDynamoFrontendProvider>()
        frontendProviders.orNull.orEmpty().forEach { byId[it.id] = it }
        ServiceLoader.load(JitDynamoFrontendProvider::class.java, javaClass.classLoader).forEach {
            byId.putIfAbsent(it.id, it)
        }
        return byId.values.toList()
    }

    private fun discoverLibraryProviders(): List<JitDynamoLibraryFrontendProvider> {
        val byId = LinkedHashMap<String, JitDynamoLibraryFrontendProvider>()
        libraryFrontendProviders.orNull.orEmpty().forEach { byId[it.id] = it }
        ServiceLoader.load(JitDynamoLibraryFrontendProvider::class.java, javaClass.classLoader).forEach {
            byId.putIfAbsent(it.id, it)
        }
        return byId.values.toList()
    }
}
