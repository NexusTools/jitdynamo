package com.nexustools.jitdynamo.gradle

import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.plugins.ExtraPropertiesExtension
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.DisableCacheInKotlinVersion
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeCacheApi
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink
import org.jetbrains.kotlin.gradle.utils.NativeCompilerDownloader
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Hooks desktop Kotlin/Native `EXECUTABLE` and `TEST` [KotlinNativeLink] tasks to build
 * `klib.dll`+`jitdynamo.dll` (`libklib.so`+`libjitdynamo.so`, `libklib.dylib`+`libjitdynamo.dylib`)
 * splits via [JitDynamoBuildNativeSharedLibsTask], consume sibling Tier 0 `klib` providers
 * registered via the typed [JitDynamoSharedKlibProvider.EXTRA_KEY] SPI, inject deduplicated link
 * arguments via a configuration-cache-safe [CommandLineArgumentProvider], and stage runtime shared
 * libraries (never `.dll.a`) beside the linked executable.
 */
internal class JitDynamoNativeSharedLinkHook {
    internal class NativeSharedLinkArgumentProvider(
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val sharedLibsDir: Provider<Directory>,
        @get:InputFile
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val manifestFile: Provider<RegularFile>,
        @get:Input
        val targetName: String
    ) : CommandLineArgumentProvider {
        override fun asArguments(): Iterable<String> {
            val manifest = manifestFile.get().asFile
            val cachedEntries = if (manifest.isFile) {
                manifest.readLines(Charsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.isNotBlank() && it.contains('=') }
            } else {
                emptyList()
            }
            val libsDir = sharedLibsDir.get().asFile
            val isWin = JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName)
            val linkSuffix = when {
                isWin -> ".dll.a"
                JitDynamoNativeSharedLibraryCatalog.isMacOsKonanTarget(targetName) -> ".dylib"
                else -> ".so"
            }
            val rawLinkFiles = libsDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(linkSuffix) }
                .orEmpty()
            val orderedLinkFiles = orderSplitLibrariesForLinking(rawLinkFiles, targetName)
            return buildDeduplicatedCompilerArgs(
                existingArgs = emptyList(),
                cachedEntries = cachedEntries,
                linkFiles = orderedLinkFiles
            )
        }
    }

    @OptIn(KotlinNativeCacheApi::class)
    fun configureProject(project: Project, extension: JitDynamoExtension) {
        val projectExtras = project.extensions.extraProperties
        if (projectExtras.has(EXTRA_LINKING_REGISTERED)) return
        projectExtras.set(EXTRA_LINKING_REGISTERED, true)

        val kmp = project.extensions.findByType(KotlinMultiplatformExtension::class.java) ?: return
        val gradleUserHomePathValue = project.gradle.gradleUserHomeDir.absolutePath
        val buildDirProp = project.layout.buildDirectory
        val providers = project.providers
        val objects = project.objects

        val konanHomeDefault = project.provider { NativeCompilerDownloader(project).compilerDirectory.absolutePath }
        val konanDataDirDefault = System.getenv("KONAN_DATA_DIR")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".konan").absolutePath
        val resolvedKonanHomeProvider = providers.gradleProperty("kotlin.native.home")
            .orElse(konanHomeDefault)
        val resolvedKonanDataDirProvider = providers.gradleProperty("konan.data.dir")
            .orElse(konanDataDirDefault)

        kmp.targets.withType(KotlinNativeTarget::class.java).configureEach {
            val nativeTarget = this
            val targetName = nativeTarget.konanTarget.name
            if (!JitDynamoNativeSharedLibraryCatalog.isNativeDesktopKonanTarget(targetName)) {
                return@configureEach
            }

            nativeTarget.binaries.configureEach {
                val binary = this
                val kindName = binary.outputKind.name
                if (kindName != "EXECUTABLE" && kindName != "TEST") {
                    return@configureEach
                }

                binary.disableNativeCache(
                    DisableCacheInKotlinVersion.`2_5_0`,
                    "JitDynamo links desktop native targets against modular jitdynamo shared libraries",
                    null
                )

                val linkTaskName = binary.linkTaskName
                val linkTaskProvider = binary.linkTaskProvider
                val capLinkTaskName = linkTaskName.replaceFirstChar { it.uppercaseChar() }
                val sharedTaskName = "buildJitDynamoSharedLibsFor$capLinkTaskName"
                val shortLinkKey = sha256Hex(linkTaskName.toByteArray(Charsets.UTF_8)).take(8)

                val sharedLibsTask: TaskProvider<JitDynamoBuildNativeSharedLibsTask> =
                    if (project.tasks.findByName(sharedTaskName) != null) {
                        project.tasks.named(sharedTaskName, JitDynamoBuildNativeSharedLibsTask::class.java)
                    } else {
                        project.tasks.register(sharedTaskName, JitDynamoBuildNativeSharedLibsTask::class.java) {
                            group = JitDynamoGradlePlugin.TASK_GROUP
                            description = "Builds JitDynamo native shared libraries for $linkTaskName."
                            inputKlibs.from(binary.compilation.compileDependencyFiles)
                            konanTarget.set(targetName)
                            optimized.set(providers.provider { binary.optimized })
                            debuggable.set(providers.provider { binary.debuggable })
                            konanHomePath.set(resolvedKonanHomeProvider)
                            konanDataDirPath.set(resolvedKonanDataDirProvider)
                            gradleUserHomePath.set(gradleUserHomePathValue)
                            stagingDirectories.set(extension.nativeSharedLibStagingDirs)
                            outputSharedLibsDir.set(buildDirProp.dir("jitdynamo/native/$shortLinkKey/libs"))
                            facadeCacheRootDir.set(buildDirProp.dir("jitdynamo/native/$shortLinkKey/facades"))
                            cachedLibrariesManifestFile.set(buildDirProp.file("jitdynamo/native/$shortLinkKey/cached-libraries.txt"))
                        }
                    }

                val sharedLibsDirProvider = sharedLibsTask.flatMap { it.outputSharedLibsDir }
                val manifestFileProvider = sharedLibsTask.flatMap { it.cachedLibrariesManifestFile }
                val extraStagingDirsProvider = sharedLibsTask.flatMap { it.stagingDirectories }

                val siblingProvider = providers.provider {
                    resolveSiblingKlibProvider(projectExtras, linkTaskName, sharedTaskName)
                }
                val emptyFacadeDir = objects.directoryProperty()
                val emptyManifestFile = objects.fileProperty()
                sharedLibsTask.configure {
                    dependsOn(siblingProvider.map { listOf(it.task) }.orElse(emptyList()))
                    externalKlibSharedLibsDirPath.set(
                        siblingProvider.flatMap { it.outputSharedLibsDir }.map { it.asFile.absolutePath }
                    )
                    externalKlibFacadeCacheRootDirPath.set(
                        siblingProvider.flatMap { it.facadeCacheRootDir ?: emptyFacadeDir }.map { it.asFile.absolutePath }
                    )
                    externalKlibCachedLibrariesManifestPath.set(
                        siblingProvider.flatMap { it.cachedLibrariesManifestFile ?: emptyManifestFile }.map { it.asFile.absolutePath }
                    )
                }

                linkTaskProvider.configure {
                    val linkTask = this
                    val taskExtras = linkTask.extensions.extraProperties
                    if (taskExtras.has(EXTRA_TASK_CONFIGURED)) return@configure
                    taskExtras.set(EXTRA_TASK_CONFIGURED, true)

                    linkTask.dependsOn(sharedLibsTask)
                    linkTask.inputs.files(sharedLibsDirProvider)
                    linkTask.inputs.file(manifestFileProvider)

                    val argProvider = NativeSharedLinkArgumentProvider(
                        sharedLibsDir = sharedLibsDirProvider,
                        manifestFile = manifestFileProvider,
                        targetName = targetName
                    )
                    linkTask.toolOptions.freeCompilerArgs.addAll(
                        providers.provider { argProvider.asArguments().toList() }
                    )

                    val destDirProvider = linkTask.destinationDirectory
                    linkTask.doLast(
                        Action<Task> {
                            val libsDir = sharedLibsDirProvider.get().asFile
                            val runtimeFiles = libsDir.listFiles()
                                ?.filter { file -> isRuntimeSharedLibraryFile(file) }
                                .orEmpty()
                            val destDirs = buildList {
                                add(destDirProvider.get().asFile)
                                extraStagingDirsProvider.orNull.orEmpty()
                                    .filter { it.isNotBlank() }
                                    .forEach { add(File(it)) }
                            }
                            for (destDir in destDirs) {
                                destDir.mkdirs()
                                for (sharedLib in runtimeFiles) {
                                    Files.copy(
                                        sharedLib.toPath(),
                                        File(destDir, sharedLib.name).toPath(),
                                        StandardCopyOption.REPLACE_EXISTING
                                    )
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    internal fun resolveSiblingKlibProvider(
        extraProperties: ExtraPropertiesExtension,
        linkTaskName: String,
        ownSharedTaskName: String
    ): JitDynamoSharedKlibProvider? {
        if (!extraProperties.has(JitDynamoSharedKlibProvider.EXTRA_KEY)) return null
        val raw = extraProperties.get(JitDynamoSharedKlibProvider.EXTRA_KEY) ?: return null
        val entries: List<JitDynamoSharedKlibProvider> = when (raw) {
            is JitDynamoSharedKlibProvider -> listOf(raw)
            is Iterable<*> -> raw.mapNotNull { toProviderEntry(it) }
            is Map<*, *> -> {
                if (raw.containsKey("outputSharedLibsDir")) {
                    listOfNotNull(toProviderEntry(raw))
                } else {
                    raw.values.mapNotNull { toProviderEntry(it) }
                }
            }
            else -> listOfNotNull(toProviderEntry(raw))
        }
        return entries
            .filter { entry ->
                val taskName = when (val t = entry.task) {
                    is Task -> t.name
                    is TaskProvider<*> -> t.name
                    else -> null
                }
                taskName != ownSharedTaskName &&
                    (entry.linkTaskName == null || entry.linkTaskName == linkTaskName)
            }
            .maxByOrNull { it.priority }
    }

    @Suppress("UNCHECKED_CAST")
    private fun toProviderEntry(item: Any?): JitDynamoSharedKlibProvider? = when (item) {
        is JitDynamoSharedKlibProvider -> item
        is JitDynamoBuildNativeSharedLibsTask -> JitDynamoSharedKlibProvider(
            priority = 0,
            task = item,
            outputSharedLibsDir = item.outputSharedLibsDir,
            facadeCacheRootDir = item.facadeCacheRootDir,
            cachedLibrariesManifestFile = item.cachedLibrariesManifestFile
        )
        is Map<*, *> -> {
            val task = item["task"]
            val outDir = item["outputSharedLibsDir"] as? Provider<Directory>
            if (task != null && outDir != null) {
                JitDynamoSharedKlibProvider(
                    priority = (item["priority"] as? Number)?.toInt() ?: 0,
                    task = task,
                    outputSharedLibsDir = outDir,
                    facadeCacheRootDir = item["facadeCacheRootDir"] as? Provider<Directory>,
                    cachedLibrariesManifestFile = item["cachedLibrariesManifestFile"] as? Provider<RegularFile>,
                    linkTaskName = item["linkTaskName"] as? String
                )
            } else {
                null
            }
        }
        else -> null
    }

    internal fun orderSplitLibrariesForLinking(files: List<File>, targetName: String): List<File> =
        Companion.orderSplitLibrariesForLinking(files, targetName)

    internal fun buildDeduplicatedCompilerArgs(
        existingArgs: List<String>,
        cachedEntries: List<String>,
        linkFiles: List<File>
    ): List<String> = Companion.buildDeduplicatedCompilerArgs(existingArgs, cachedEntries, linkFiles)

    internal fun isRuntimeSharedLibraryFile(file: File): Boolean =
        file.isFile &&
            !file.name.endsWith(".dll.a") &&
            (file.name.endsWith(".dll") || file.name.endsWith(".so") || file.name.endsWith(".dylib"))

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val EXTRA_LINKING_REGISTERED = "jitdynamo.nativeSharedLinkingConfigured"
        private const val EXTRA_TASK_CONFIGURED = "jitdynamo.nativeSharedLinkTaskConfigured"

        internal fun orderSplitLibrariesForLinking(files: List<File>, targetName: String): List<File> {
            val klibFileName = expectedKlibLinkFileName(targetName)
            val coreFileName = expectedCoreLinkFileName(targetName)
            return files.sortedWith(
                compareBy<File>(
                    { file ->
                        when {
                            file.name.equals(klibFileName, ignoreCase = true) -> 0
                            file.name.equals(coreFileName, ignoreCase = true) -> 1
                            file.name.contains("frontend", ignoreCase = true) -> 3
                            else -> 2
                        }
                    },
                    { it.name.lowercase() }
                )
            )
        }

        internal fun buildDeduplicatedCompilerArgs(
            existingArgs: List<String>,
            cachedEntries: List<String>,
            linkFiles: List<File>
        ): List<String> {
            val seenCached = existingArgs.toHashSet()
            val seenCachedKlibKeys = existingArgs.mapNotNullTo(HashSet()) { extractCachedKlibKey(it) }
            val existingLinkerOptions = HashSet<String>()
            val existingLinkerFileNames = HashSet<String>()
            for (i in 0 until existingArgs.size - 1) {
                if (existingArgs[i] == "-linker-option") {
                    val opt = existingArgs[i + 1]
                    existingLinkerOptions.add(opt)
                    existingLinkerFileNames.add(File(opt).name.lowercase())
                }
            }
            val toAppend = ArrayList<String>()
            for (entry in cachedEntries) {
                val flag = "-Xcached-library=$entry"
                val key = extractCachedKlibKey(flag)
                if (seenCached.add(flag) && (key == null || seenCachedKlibKeys.add(key))) {
                    toAppend.add(flag)
                }
            }
            for (libFile in linkFiles) {
                val path = libFile.absolutePath
                val fileKey = libFile.name.lowercase()
                if (existingLinkerOptions.add(path) && existingLinkerFileNames.add(fileKey)) {
                    toAppend.add("-linker-option")
                    toAppend.add(path)
                }
            }
            return toAppend
        }

        private fun extractCachedKlibKey(arg: String): String? {
            if (!arg.startsWith("-Xcached-library=")) return null
            val payload = arg.removePrefix("-Xcached-library=")
            val eq = payload.indexOf('=')
            if (eq <= 0) return null
            return File(payload.substring(0, eq)).absoluteFile.normalize().path
        }

        private fun expectedKlibLinkFileName(targetName: String): String = when {
            JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName) -> "klib.dll.a"
            JitDynamoNativeSharedLibraryCatalog.isMacOsKonanTarget(targetName) -> "libklib.dylib"
            else -> "libklib.so"
        }

        private fun expectedCoreLinkFileName(targetName: String): String = when {
            JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName) -> "jitdynamo.dll.a"
            JitDynamoNativeSharedLibraryCatalog.isMacOsKonanTarget(targetName) -> "libjitdynamo.dylib"
            else -> "libjitdynamo.so"
        }
    }
}
