package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.aot.java.JavaSourceEmitter
import com.nexustools.jitdynamo.aot.kotlin.KotlinSourceEmitter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.jitdynamo.wrapper.JavaClassWrapperGenerator
import com.nexustools.jitdynamo.wrapper.KotlinClassWrapperGenerator
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.Locale
import java.util.ServiceLoader

/**
 * Transpiles frontend source files and whole-library packages discovered by registered
 * [JitDynamoFrontendProvider] and [JitDynamoLibraryFrontendProvider] implementations into
 * [DynamoModule] IR, emitting 1:1 Kotlin/Java class wrappers, GenericUI `Pair<String, Any>`
 * companion bridges, and optional compiled JARs.
 */
abstract class JitDynamoTranspileTask : DefaultTask() {
    @get:Input
    abstract val basePackage: Property<String>

    @get:Input
    abstract val targetLanguage: Property<String>

    @get:Input
    abstract val wrapperMode: Property<DynamoWrapperMode>

    @get:Input
    @get:Optional
    abstract val optimizationLevel: Property<DynamoOptimizationLevel>

    @get:Input
    @get:Optional
    abstract val emitGenericUiBridge: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val emitJar: Property<Boolean>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirs: ConfigurableFileCollection

    @get:InputFiles
    @get:Classpath
    @get:Optional
    abstract val compileClasspath: ConfigurableFileCollection

    @get:Internal
    @get:Optional
    abstract val frontendProviders: ListProperty<JitDynamoFrontendProvider>

    @get:Internal
    @get:Optional
    abstract val libraryFrontendProviders: ListProperty<JitDynamoLibraryFrontendProvider>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:OutputFile
    @get:Optional
    abstract val jarOutputFile: RegularFileProperty

    @TaskAction
    fun transpile() {
        val outRoot = outputDir.get().asFile
        if (outRoot.exists()) outRoot.deleteRecursively()
        outRoot.mkdirs()

        val fileProviders = discoverFileProviders()
        val libProviders = discoverLibraryProviders()
        if (fileProviders.isEmpty() && libProviders.isEmpty()) return

        val pkg = basePackage.getOrElse("com.example.generated")
        val mode = wrapperMode.getOrElse(DynamoWrapperMode.COMPILED_BACKED)
        val optLevel = optimizationLevel.getOrElse(DynamoOptimizationLevel.O3)
        val lang = targetLanguage.getOrElse("kotlin").lowercase(Locale.ROOT)

        val shouldBuildJar = emitJar.getOrElse(false) || lang == "jar" || lang == "java+jar" || lang == "all"
        val emitKt = lang == "kotlin" || lang == "both" || lang == "all"
        val emitJava = lang == "java" || lang == "both" || shouldBuildJar
        val writeBridge = emitGenericUiBridge.getOrElse(true)

        val ktGen = if (emitKt) {
            KotlinClassWrapperGenerator(
                aotEmitter = KotlinSourceEmitter(optimizationLevel = optLevel),
                optimizationLevel = optLevel
            )
        } else {
            null
        }
        val javaGen = if (emitJava) {
            JavaClassWrapperGenerator(
                aotEmitter = JavaSourceEmitter(optimizationLevel = optLevel),
                optimizationLevel = optLevel
            )
        } else {
            null
        }
        val bridgeGenerator = JitDynamoBridgeGenerator()

        val collectedModules = ArrayList<DynamoModule>()
        for (root in sourceDirs.files.sortedBy { it.absolutePath }) {
            if (!root.exists()) continue
            var handledAsLibrary = false
            if (root.isDirectory && libProviders.isNotEmpty()) {
                val matchingLibProvider = libProviders.firstOrNull { it.canCompileDirectory(root) }
                if (matchingLibProvider != null) {
                    collectedModules.addAll(matchingLibProvider.compileLibrary(root, pkg))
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
                collectedModules.add(provider.parseAndLower(srcFile, pkg))
            }
        }

        if (collectedModules.isEmpty()) return

        val allEmittedKotlin = LinkedHashMap<String, String>()
        for (module in collectedModules) {
            if (ktGen != null) {
                val ktFiles = ktGen.generate(module, mode)
                for ((relPath, content) in ktFiles) {
                    allEmittedKotlin[relPath] = content
                    writeOutFile(outRoot, "kotlin/$relPath", content)
                }
                if (writeBridge) {
                    bridgeGenerator.generateBridge(module, mode, allEmittedKotlin)?.let { (bridgeRel, bridgeSrc) ->
                        allEmittedKotlin[bridgeRel] = bridgeSrc
                        writeOutFile(outRoot, "kotlin/$bridgeRel", bridgeSrc)
                    }
                }
            }
            if (javaGen != null) {
                javaGen.generate(module, mode).forEach { (relPath, content) ->
                    writeOutFile(outRoot, "java/$relPath", content)
                }
            }
        }

        if (shouldBuildJar) {
            val javaDir = File(outRoot, "java")
            if (javaDir.isDirectory) {
                val targetJar = jarOutputFile.orNull?.asFile
                    ?: File(outRoot, "jar/${pkg.ifBlank { "jitdynamo" }.replace('.', '-')}.jar")
                JitDynamoJarPackager().packageJavaDirectoryToJar(
                    javaSourceRoot = javaDir,
                    outputJar = targetJar,
                    extraClasspath = compileClasspath.files.toList()
                )
            }
        }
    }

    private fun writeOutFile(root: File, relativePath: String, content: String) {
        val target = File(root, relativePath)
        target.parentFile?.mkdirs()
        target.writeText(content, Charsets.UTF_8)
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
