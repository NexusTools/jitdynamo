package com.nexustools.jitdynamo.gradle

import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.tasks.TaskProvider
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
 * `jitdynamo.dll`/`libjitdynamo.so`/`libjitdynamo.dylib` splits via [JitDynamoBuildNativeSharedLibsTask],
 * pass deduplicated direct link inputs / `-Xcached-library` flags in core-before-frontend order
 * without clobbering existing task actions, and stage runtime shared libraries (never `.dll.a`)
 * beside the linked executable.
 */
internal class JitDynamoNativeSharedLinkHook {
    @OptIn(KotlinNativeCacheApi::class)
    fun configureProject(project: Project, extension: JitDynamoExtension) {
        val projectExtras = project.extensions.extraProperties
        if (projectExtras.has(EXTRA_LINKING_REGISTERED)) return
        projectExtras.set(EXTRA_LINKING_REGISTERED, true)

        val kmp = project.extensions.findByType(KotlinMultiplatformExtension::class.java) ?: return
        val gradleUserHomePathValue = project.gradle.gradleUserHomeDir.absolutePath
        val buildDirProp = project.layout.buildDirectory

        val konanHomeDefault = NativeCompilerDownloader(project).compilerDirectory.absolutePath
        val konanDataDirDefault = System.getenv("KONAN_DATA_DIR")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".konan").absolutePath
        val resolvedKonanHomeProvider = project.providers.gradleProperty("kotlin.native.home")
            .orElse(konanHomeDefault)
        val resolvedKonanDataDirProvider = project.providers.gradleProperty("konan.data.dir")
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
                    DisableCacheInKotlinVersion.`2_4_20`,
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
                            optimized.set(project.provider { binary.optimized })
                            debuggable.set(project.provider { binary.debuggable })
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

                linkTaskProvider.configure {
                    val linkTask = this
                    val taskExtras = linkTask.extensions.extraProperties
                    if (taskExtras.has(EXTRA_TASK_CONFIGURED)) return@configure
                    taskExtras.set(EXTRA_TASK_CONFIGURED, true)

                    linkTask.dependsOn(sharedLibsTask)
                    linkTask.inputs.files(sharedLibsDirProvider)
                    linkTask.inputs.file(manifestFileProvider)

                    val destDirProvider = linkTask.destinationDirectory
                    linkTask.doFirst(
                        Action<Task> {
                            val resolved = this as KotlinNativeLink
                            val currentArgs = resolved.toolOptions.freeCompilerArgs.get().toMutableList()
                            val manifest = manifestFileProvider.get().asFile
                            val cachedEntries = if (manifest.isFile) {
                                manifest.readLines(Charsets.UTF_8)
                                    .map { it.trim() }
                                    .filter { it.isNotBlank() && it.contains('=') }
                            } else {
                                emptyList()
                            }
                            val libsDir = sharedLibsDirProvider.get().asFile
                            val isWin = JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName)
                            val linkSuffix = if (isWin) ".dll.a" else if (JitDynamoNativeSharedLibraryCatalog.isMacOsKonanTarget(targetName)) ".dylib" else ".so"
                            val rawLinkFiles = libsDir.listFiles()
                                ?.filter { it.isFile && it.name.endsWith(linkSuffix) }
                                .orEmpty()
                            val orderedLinkFiles = orderSplitLibrariesForLinking(rawLinkFiles, targetName)
                            val additions = buildDeduplicatedCompilerArgs(currentArgs, cachedEntries, orderedLinkFiles)
                            if (additions.isNotEmpty()) {
                                resolved.toolOptions.freeCompilerArgs.addAll(additions)
                            }
                        }
                    )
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

    internal fun orderSplitLibrariesForLinking(files: List<File>, targetName: String): List<File> {
        val coreFileName = expectedCoreLinkFileName(targetName)
        return files.sortedWith(
            compareBy<File>(
                { file ->
                    when {
                        file.name.equals(coreFileName, ignoreCase = true) -> 0
                        file.name.contains("frontend", ignoreCase = true) -> 2
                        else -> 1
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
        val existingLinkerOptions = HashSet<String>()
        for (i in 0 until existingArgs.size - 1) {
            if (existingArgs[i] == "-linker-option") {
                existingLinkerOptions.add(existingArgs[i + 1])
            }
        }
        val toAppend = ArrayList<String>()
        for (entry in cachedEntries) {
            val flag = "-Xcached-library=$entry"
            if (seenCached.add(flag)) {
                toAppend.add(flag)
            }
        }
        for (libFile in linkFiles) {
            val path = libFile.absolutePath
            if (existingLinkerOptions.add(path)) {
                toAppend.add("-linker-option")
                toAppend.add(path)
            }
        }
        return toAppend
    }

    internal fun isRuntimeSharedLibraryFile(file: File): Boolean =
        file.isFile &&
            !file.name.endsWith(".dll.a") &&
            (file.name.endsWith(".dll") || file.name.endsWith(".so") || file.name.endsWith(".dylib"))

    private fun expectedCoreLinkFileName(targetName: String): String = when {
        JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(targetName) -> "jitdynamo.dll.a"
        JitDynamoNativeSharedLibraryCatalog.isMacOsKonanTarget(targetName) -> "libjitdynamo.dylib"
        else -> "libjitdynamo.so"
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val EXTRA_LINKING_REGISTERED = "jitdynamo.nativeSharedLinkingConfigured"
        private const val EXTRA_TASK_CONFIGURED = "jitdynamo.nativeSharedLinkTaskConfigured"
    }
}
