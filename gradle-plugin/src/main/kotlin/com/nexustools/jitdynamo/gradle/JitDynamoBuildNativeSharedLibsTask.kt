package com.nexustools.jitdynamo.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Compiles and stages `jitdynamo` desktop-native shared libraries (`klib.dll` + `jitdynamo.dll`,
 * `libklib.so` + `libjitdynamo.so`, `libklib.dylib` + `libjitdynamo.dylib`, and optional
 * `jitdynamo-frontend-*` plugins) via Stage A Konan `dynamic_cache` compilation and Stage B
 * shared library linking, reusing an external Tier 0 `klib` when coordinated with KNode/KPHP/GenericUI.
 */
@DisableCachingByDefault(
    because = "Maintains a cross-project content-addressed shared library cache under Gradle user home"
)
abstract class JitDynamoBuildNativeSharedLibsTask : DefaultTask() {
    @get:Input
    abstract val konanTarget: Property<String>

    @get:Input
    abstract val optimized: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val debuggable: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val konanHomePath: Property<String>

    @get:Input
    @get:Optional
    abstract val konanDataDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val gradleUserHomePath: Property<String>

    @get:Input
    @get:Optional
    abstract val externalKlibSharedLibsDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val externalKlibFacadeCacheRootDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val externalKlibCachedLibrariesManifestPath: Property<String>

    @get:InputFiles
    @get:Classpath
    abstract val inputKlibs: ConfigurableFileCollection

    @get:Input
    abstract val stagingDirectories: ListProperty<String>

    @get:OutputDirectory
    abstract val outputSharedLibsDir: DirectoryProperty

    @get:OutputDirectory
    @get:Optional
    abstract val facadeCacheRootDir: DirectoryProperty

    @get:OutputFile
    @get:Optional
    abstract val cachedLibrariesManifestFile: RegularFileProperty

    open fun createCatalog(): JitDynamoNativeSharedLibraryCatalog = JitDynamoNativeSharedLibraryCatalog()

    open fun resolveBuildPlans(): List<JitDynamoSharedLibraryPlan> {
        val rawTarget = konanTarget.get()
        val normTarget = JitDynamoNativeSharedLibraryCatalog.toKonanTargetName(rawTarget)
        val konanHomeDir = resolveKonanHomeDirectoryOrNull()
        val klibCandidates = collectKlibCandidates(konanHomeDir)
        val manifests = klibCandidates.mapNotNull { JitDynamoKlibManifestInfo.readOrNull(it, normTarget) }
        val platformRoot = konanHomeDir?.let { File(it, "klib/platform/$normTarget").absoluteFile.normalize() }
            ?.takeIf { it.isDirectory }
        return createCatalog().planSharedLibraries(
            manifests = manifests,
            konanTarget = normTarget,
            platformKlibsRootDir = platformRoot
        )
    }

    open fun resolveConsumerDirectLinkLibraries(plans: List<JitDynamoSharedLibraryPlan>): List<File> {
        val outDir = outputSharedLibsDir.get().asFile
        val isWin = JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(konanTarget.get())
        return plans.filter { it.linkDirectlyIntoConsumer }.mapNotNull { plan ->
            val fileName = if (isWin) plan.importLibraryFileName else plan.sharedLibraryFileName
            fileName?.let { File(outDir, it) }
        }
    }

    @TaskAction
    open fun buildSharedLibraries() {
        val rawTarget = konanTarget.get()
        val target = JitDynamoNativeSharedLibraryCatalog.toKonanTargetName(rawTarget)
        if (!JitDynamoNativeSharedLibraryCatalog.isNativeDesktopKonanTarget(target)) {
            throw GradleException("JitDynamoBuildNativeSharedLibsTask invoked for non-desktop target '$rawTarget'")
        }

        val isOpt = optimized.getOrElse(false)
        val isDbg = debuggable.getOrElse(!isOpt)
        val konanHomeDir = resolveKonanHomeDirectory()
        val konanDataDir = resolveKonanDataDir()
        val gradleUserHome = gradleUserHomePath.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: System.getenv("GRADLE_USER_HOME")?.trim()?.takeIf { it.isNotEmpty() }
            ?: File(System.getProperty("user.home"), ".gradle").absolutePath

        val resolvedLibraryFiles = collectKlibCandidates(konanHomeDir)
        val manifests = resolvedLibraryFiles.mapNotNull { JitDynamoKlibManifestInfo.readOrNull(it, target) }
        val platformKlibsRoot = File(konanHomeDir, "klib/platform/$target").absoluteFile.normalize()
            .takeIf { it.isDirectory }

        val plans = createCatalog().planSharedLibraries(
            manifests = manifests,
            konanTarget = target,
            platformKlibsRootDir = platformKlibsRoot
        )

        val sharedOutDir = outputSharedLibsDir.get().asFile
        val facadeOutDir = facadeCacheRootDir.orNull?.asFile
            ?: File(sharedOutDir.parentFile ?: sharedOutDir.absoluteFile.parentFile, "${sharedOutDir.name}-facades")
        val manifestFile = cachedLibrariesManifestFile.orNull?.asFile
            ?: File(sharedOutDir.parentFile ?: sharedOutDir.absoluteFile.parentFile, "${sharedOutDir.name}-cached-libraries.txt")

        cleanDirectory(sharedOutDir)
        cleanDirectory(facadeOutDir)

        if (plans.isEmpty()) {
            manifestFile.parentFile?.mkdirs()
            manifestFile.writeText("", Charsets.UTF_8)
            return
        }

        val manifestByUniqueName = LinkedHashMap<String, JitDynamoKlibManifestInfo>()
        for (m in manifests) manifestByUniqueName[m.uniqueName] = m
        if (platformKlibsRoot != null) {
            for (plan in plans) {
                for (i in plan.klibFiles.indices) {
                    val uName = plan.uniqueNames[i]
                    if (uName !in manifestByUniqueName) {
                        JitDynamoKlibManifestInfo.readOrNull(plan.klibFiles[i], target)?.let {
                            manifestByUniqueName[uName] = it
                        }
                    }
                }
            }
        }

        val orderedKlibInfos = plans.flatMap { plan ->
            plan.uniqueNames.map { manifestByUniqueName.getValue(it) }
        }
        val klibByUniqueName = orderedKlibInfos.associateBy { it.uniqueName }

        val modeKey = "opt-$isOpt-dbg-$isDbg"
        val konanVersionKey = konanHomeDir.name
        val cacheRoot = File(gradleUserHome, "caches/jitdynamo-native-shared/$konanVersionKey/$target/$modeKey")
        cacheRoot.mkdirs()

        val klibHashes = orderedKlibInfos.associate { info ->
            info.uniqueName to computeKlibFingerprint(info.klibFile, target)
        }

        val externalKlibCtx = resolveExternalKlibContext(target)
        val klibPlanUniqueNames = plans.firstOrNull {
            it.stem == JitDynamoNativeSharedLibraryCatalog.KLIB_STEM
        }?.uniqueNames?.toSet().orEmpty()

        val konanProps = loadKonanProperties(konanHomeDir)
        val stageACacheDirByUnique = LinkedHashMap<String, File>()
        val manifestLines = mutableListOf<String>()

        // Stage A: Compile per-klib Konan caches cleanly in topological order (reusing external Tier 0 klib facades when present).
        for (info in orderedKlibInfos) {
            val externalFacade = if (externalKlibCtx != null && info.uniqueName in klibPlanUniqueNames) {
                externalKlibCtx.findFacadeDir(info)
            } else {
                null
            }
            if (externalFacade != null) {
                stageACacheDirByUnique[info.uniqueName] = externalFacade
                continue
            }

            val cacheKey = sha256Hex(
                ("${info.uniqueName}|${klibHashes[info.uniqueName]}|$target|$modeKey|v1").toByteArray(Charsets.UTF_8)
            ).take(24)
            val cacheDir = File(cacheRoot, "stageA/${sanitizeFileName(info.uniqueName)}-$cacheKey")
            val marker = File(cacheDir, ".jitdynamo-ready")
            if (!marker.isFile) {
                populateCacheAtomically(
                    targetDir = cacheDir,
                    isReady = { marker.isFile }
                ) { stagingDir ->
                    compileStageACacheForKlib(
                        info = info,
                        cacheDir = stagingDir,
                        target = target,
                        isOpt = isOpt,
                        isDbg = isDbg,
                        konanHomeDir = konanHomeDir,
                        konanDataDir = konanDataDir,
                        klibByUniqueName = klibByUniqueName,
                        upstreamCacheDirs = stageACacheDirByUnique
                    )
                    File(stagingDir, ".jitdynamo-ready").writeText("ok\n", Charsets.UTF_8)
                }
            }
            stageACacheDirByUnique[info.uniqueName] = cacheDir

            val facadeDir = File(facadeOutDir, "${JitDynamoNativeSharedLibraryCatalog.cacheStem(info.uniqueName)}-cache")
            copyDirectory(cacheDir, facadeDir)
            manifestLines.add("${info.klibFile.absolutePath}=${facadeDir.absolutePath}")
        }

        // Stage B: Link combined shared library per plan (`klib`, `jitdynamo`, `jitdynamo-frontend-*`).
        val builtSharedLibsByStem = LinkedHashMap<String, File>()
        val builtImportLibsByStem = LinkedHashMap<String, File>()
        val externallyProvidedStems = HashSet<String>()
        for (plan in plans) {
            if (plan.stem == JitDynamoNativeSharedLibraryCatalog.KLIB_STEM && externalKlibCtx != null) {
                builtSharedLibsByStem[plan.stem] = externalKlibCtx.sharedLibFile
                externalKlibCtx.importLibFile?.let { builtImportLibsByStem[plan.stem] = it }
                externallyProvidedStems.add(plan.stem)
                continue
            }

            val planInputHashes = plan.uniqueNames.joinToString("|") { "$it:${klibHashes[it]}" }
            val planKey = sha256Hex(("$planInputHashes|$target|$modeKey|stageB-v2").toByteArray(Charsets.UTF_8)).take(24)
            val planCacheDir = File(cacheRoot, "stageB/${plan.stem}-$planKey")
            val cachedShared = File(planCacheDir, plan.sharedLibraryFileName)
            val cachedImport = plan.importLibraryFileName?.let { File(planCacheDir, it) }
            val readyMarker = File(planCacheDir, ".jitdynamo-linked")

            val alreadyBuilt = readyMarker.isFile && cachedShared.isFile &&
                (cachedImport == null || cachedImport.isFile)
            if (!alreadyBuilt) {
                populateCacheAtomically(
                    targetDir = planCacheDir,
                    isReady = {
                        readyMarker.isFile && cachedShared.isFile &&
                            (cachedImport == null || cachedImport.isFile)
                    }
                ) { stagingDir ->
                    val stagedShared = File(stagingDir, plan.sharedLibraryFileName)
                    val stagedImport = plan.importLibraryFileName?.let { File(stagingDir, it) }
                    linkPlanSharedLibrary(
                        plan = plan,
                        planCacheDir = stagingDir,
                        outShared = stagedShared,
                        outImport = stagedImport,
                        stageACacheDirByUnique = stageACacheDirByUnique,
                        upstreamSharedLibs = plan.dependencyStems.mapNotNull { builtSharedLibsByStem[it] },
                        upstreamImportLibs = plan.dependencyStems.mapNotNull { builtImportLibsByStem[it] },
                        konanHomeDir = konanHomeDir,
                        konanDataDir = konanDataDir,
                        konanProps = konanProps,
                        isOpt = isOpt
                    )
                    File(stagingDir, ".jitdynamo-linked").writeText("ok\n", Charsets.UTF_8)
                }
            }

            val destShared = File(sharedOutDir, plan.sharedLibraryFileName)
            Files.copy(cachedShared.toPath(), destShared.toPath(), StandardCopyOption.REPLACE_EXISTING)
            builtSharedLibsByStem[plan.stem] = destShared

            if (cachedImport != null && plan.importLibraryFileName != null) {
                val destImport = File(sharedOutDir, plan.importLibraryFileName)
                Files.copy(cachedImport.toPath(), destImport.toPath(), StandardCopyOption.REPLACE_EXISTING)
                builtImportLibsByStem[plan.stem] = destImport
            }
        }

        manifestFile.parentFile?.mkdirs()
        manifestFile.writeText(manifestLines.joinToString("\n"), Charsets.UTF_8)

        // Stage runtime shared libraries (excluding `.dll.a` import libraries and externally provided Tier 0 klib)
        // into any configured staging dirs.
        val stagingDirs = stagingDirectories.orNull.orEmpty()
        for (rawDir in stagingDirs) {
            val dir = File(rawDir)
            dir.mkdirs()
            for (plan in plans) {
                if (plan.stageBesideExecutable && plan.stem !in externallyProvidedStems) {
                    val src = File(sharedOutDir, plan.sharedLibraryFileName)
                    if (src.isFile) {
                        Files.copy(src.toPath(), File(dir, plan.sharedLibraryFileName).toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
        }
    }

    private fun compileStageACacheForKlib(
        info: JitDynamoKlibManifestInfo,
        cacheDir: File,
        target: String,
        isOpt: Boolean,
        isDbg: Boolean,
        konanHomeDir: File,
        konanDataDir: File,
        klibByUniqueName: Map<String, JitDynamoKlibManifestInfo>,
        upstreamCacheDirs: Map<String, File>
    ) {
        val konancBin = resolveKonancBinary(konanHomeDir)
        val cmd = mutableListOf(
            konancBin.absolutePath,
            "-target", target,
            "-p", "dynamic_cache",
            "-Xmake-per-file-cache",
            "-Xadd-cache=${info.klibFile.absolutePath}",
            "-Xcache-directory=${cacheDir.absolutePath}"
        )
        if (isOpt) cmd.add("-opt")
        if (isDbg) cmd.add("-g")
        for (dep in info.depends) {
            val depInfo = klibByUniqueName[dep] ?: continue
            cmd.add("-l")
            cmd.add(depInfo.klibFile.absolutePath)
            val depCache = upstreamCacheDirs[dep]
            if (depCache != null && depCache.isDirectory) {
                cmd.add("-Xcached-library=${depInfo.klibFile.absolutePath}=${depCache.absolutePath}")
            }
        }
        val env = linkedMapOf(
            "KONAN_DATA_DIR" to konanDataDir.absolutePath
        )
        runProcess(cmd, env, "Konan Stage A dynamic_cache compilation for ${info.uniqueName}")
    }

    private fun linkPlanSharedLibrary(
        plan: JitDynamoSharedLibraryPlan,
        planCacheDir: File,
        outShared: File,
        outImport: File?,
        stageACacheDirByUnique: Map<String, File>,
        upstreamSharedLibs: List<File>,
        upstreamImportLibs: List<File>,
        konanHomeDir: File,
        konanDataDir: File,
        konanProps: Properties,
        isOpt: Boolean
    ) {
        val objectAndArchiveInputs = mutableListOf<File>()
        for (uName in plan.uniqueNames) {
            val cacheDir = stageACacheDirByUnique[uName] ?: continue
            cacheDir.walkTopDown()
                .filter { it.isFile && (it.extension == "o" || it.extension == "obj" || it.extension == "a") }
                .sortedBy { it.absolutePath }
                .forEach { objectAndArchiveInputs.add(it) }
        }
        if (objectAndArchiveInputs.isEmpty()) {
            throw GradleException("No compiled object/archive payloads produced during Stage A for ${plan.stem}")
        }

        val clangExe = resolveClangPlusPlus(konanDataDir, konanHomeDir, konanProps)
        val cmd = mutableListOf(clangExe.absolutePath, "-shared", "-o", outShared.absolutePath)

        when {
            JitDynamoNativeSharedLibraryCatalog.isWindowsKonanTarget(plan.konanTarget) -> {
                cmd.add("-Wl,--export-all-symbols")
                if (outImport != null) {
                    cmd.add("-Wl,--out-implib,${outImport.absolutePath}")
                }
                for (imp in upstreamImportLibs) {
                    cmd.add(imp.absolutePath)
                }
            }
            JitDynamoNativeSharedLibraryCatalog.isMacOsKonanTarget(plan.konanTarget) -> {
                val arch = if (plan.konanTarget == "macos_arm64") "arm64" else "x86_64"
                cmd.add("-arch")
                cmd.add(arch)
                cmd.add("-Wl,-install_name,@rpath/${plan.sharedLibraryFileName}")
                for (dylib in upstreamSharedLibs) {
                    cmd.add(dylib.absolutePath)
                }
            }
            else -> {
                cmd.add("-Wl,-soname,${plan.sharedLibraryFileName}")
                cmd.add("-Wl,-rpath,\$ORIGIN")
                if (plan.stem == JitDynamoNativeSharedLibraryCatalog.KLIB_STEM) {
                    cmd.add("-Wl,--defsym=__cxa_demangle=Konan_cxa_demangle")
                }
                for (so in upstreamSharedLibs) {
                    cmd.add(so.absolutePath)
                }
            }
        }

        if (isOpt) cmd.add("-O2")
        val argsFile = File(planCacheDir, "${plan.stem}-inputs.rsp")
        argsFile.parentFile?.mkdirs()
        argsFile.writeText(
            objectAndArchiveInputs.joinToString("\n") { "\"${it.absolutePath.replace("\\", "\\\\")}\"" },
            Charsets.UTF_8
        )
        cmd.add("@${argsFile.absolutePath}")

        val sysRootOpt = konanProps.getProperty("targetSysRoot.${plan.konanTarget}")
        if (!sysRootOpt.isNullOrBlank()) {
            val sysRootDir = File(konanDataDir, "dependencies/$sysRootOpt")
            if (sysRootDir.isDirectory) {
                cmd.add("--sysroot=${sysRootDir.absolutePath}")
            }
        }

        runProcess(cmd, emptyMap(), "Stage B shared library link for ${plan.sharedLibraryFileName}")
    }

    private fun collectKlibCandidates(konanHomeDir: File?): List<File> = buildList {
        inputKlibs.files
            .filter { it.exists() }
            .map { it.absoluteFile.normalize() }
            .sortedBy { it.absolutePath }
            .forEach { add(it) }
        if (konanHomeDir != null) {
            val stdlibDir = File(konanHomeDir, "klib/common/stdlib").absoluteFile.normalize()
            if (stdlibDir.isDirectory && none { it == stdlibDir }) {
                add(stdlibDir)
            }
        }
    }

    protected open fun resolveKonanHomeDirectoryOrNull(): File? {
        val raw = konanHomePath.orNull?.trim()
        if (!raw.isNullOrEmpty()) {
            val f = File(raw)
            if (f.isDirectory) return f
        }
        val env = System.getenv("KONAN_HOME")?.trim()
        if (!env.isNullOrEmpty()) {
            val f = File(env)
            if (f.isDirectory) return f
        }
        return null
    }

    protected open fun resolveKonanHomeDirectory(): File =
        resolveKonanHomeDirectoryOrNull()
            ?: throw GradleException("Unable to locate Kotlin/Native home directory (set konanHomePath or kotlin.native.home)")

    protected open fun resolveKonanDataDir(): File {
        val raw = konanDataDirPath.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: System.getenv("KONAN_DATA_DIR")?.trim()?.takeIf { it.isNotEmpty() }
        return if (raw != null) File(raw) else File(System.getProperty("user.home"), ".konan")
    }

    private fun resolveKonancBinary(konanHomeDir: File): File {
        val isWinHost = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        val binName = if (isWinHost) "konanc.bat" else "konanc"
        val candidate = File(konanHomeDir, "bin/$binName")
        if (!candidate.isFile) {
            throw GradleException("Konan compiler binary not found at: ${candidate.absolutePath}")
        }
        return candidate
    }

    internal fun resolveClangPlusPlus(
        konanDataDir: File,
        konanHomeDir: File,
        konanProps: Properties = loadKonanProperties(konanHomeDir)
    ): File {
        val isWinHost = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        val exeNames = if (isWinHost) listOf("clang++.exe", "clang++.bat") else listOf("clang++")

        val hostKey = currentHostKonanTarget()
        val llvmPropRaw = konanProps.getProperty("llvmHome.$hostKey")?.trim()
            ?: konanProps.getProperty("llvmHome.host")?.trim()
        if (!llvmPropRaw.isNullOrEmpty()) {
            val resolvedName = if (llvmPropRaw.startsWith("$")) {
                konanProps.getProperty(llvmPropRaw.substring(1))?.trim()
            } else {
                llvmPropRaw
            }
            if (!resolvedName.isNullOrEmpty()) {
                val propCandidates = exeNames.flatMap { exeName ->
                    listOf(
                        File(resolvedName, "bin/$exeName"),
                        File(konanDataDir, "dependencies/$resolvedName/bin/$exeName"),
                        File(konanHomeDir, "dependencies/$resolvedName/bin/$exeName")
                    )
                }
                propCandidates.firstOrNull { it.isFile }?.let { return it }
            }
        }

        val depsDir = File(konanDataDir, "dependencies")
        if (depsDir.isDirectory) {
            val llvmDirs = depsDir.listFiles()
                ?.filter { it.isDirectory && it.name.contains("llvm", ignoreCase = true) }
                .orEmpty()
            for (llvmDir in sortLlvmDirectoriesNumerically(llvmDirs)) {
                for (exeName in exeNames) {
                    val candidate = File(llvmDir, "bin/$exeName")
                    if (candidate.isFile) return candidate
                }
            }
        }
        for (exeName in exeNames) {
            val konanFallback = File(konanHomeDir, "dependencies/llvm/bin/$exeName")
            if (konanFallback.isFile) return konanFallback
        }
        return File(exeNames.first())
    }

    internal fun sortLlvmDirectoriesNumerically(dirs: List<File>): List<File> =
        dirs.sortedWith { a, b -> compareVersionNameDescending(a.name, b.name) }

    private fun compareVersionNameDescending(a: String, b: String): Int {
        val va = extractNumericVersionComponents(a)
        val vb = extractNumericVersionComponents(b)
        val count = maxOf(va.size, vb.size)
        for (i in 0 until count) {
            val cmp = vb.getOrElse(i) { -1 }.compareTo(va.getOrElse(i) { -1 })
            if (cmp != 0) return cmp
        }
        return b.compareTo(a)
    }

    private fun extractNumericVersionComponents(name: String): List<Int> =
        VERSION_NUMBER_REGEX.findAll(name).mapNotNull { it.value.toIntOrNull() }.toList()

    private fun currentHostKonanTarget(): String {
        val osName = System.getProperty("os.name").lowercase(Locale.ROOT)
        val osArch = System.getProperty("os.arch").lowercase(Locale.ROOT)
        val isArm64 = osArch == "aarch64" || osArch == "arm64"
        return when {
            osName.contains("win") -> if (isArm64) "mingw_arm64" else "mingw_x64"
            osName.contains("mac") || osName.contains("darwin") -> if (isArm64) "macos_arm64" else "macos_x64"
            else -> if (isArm64) "linux_arm64" else "linux_x64"
        }
    }

    private fun populateCacheAtomically(
        targetDir: File,
        isReady: () -> Boolean,
        buildIntoStaging: (File) -> Unit
    ) {
        val parentDir = targetDir.parentFile ?: targetDir.absoluteFile.parentFile
        parentDir.mkdirs()
        val lockFile = File(parentDir, "${targetDir.name}.lock")
        FileChannel.open(
            lockFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
        ).use { channel ->
            channel.lock().use {
                if (isReady()) return
                val stagingDir = Files.createTempDirectory(parentDir.toPath(), "${targetDir.name}.tmp-").toFile()
                try {
                    buildIntoStaging(stagingDir)
                    if (targetDir.exists()) {
                        targetDir.deleteRecursively()
                    }
                    try {
                        Files.move(
                            stagingDir.toPath(),
                            targetDir.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(
                            stagingDir.toPath(),
                            targetDir.toPath(),
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    }
                } finally {
                    if (stagingDir.exists()) {
                        stagingDir.deleteRecursively()
                    }
                }
            }
        }
    }

    private fun loadKonanProperties(konanHomeDir: File): Properties {
        val props = Properties()
        val propFile = File(konanHomeDir, "konan/konan.properties")
        if (propFile.isFile) {
            propFile.inputStream().use { props.load(it) }
        }
        return props
    }

    private fun runProcess(cmd: List<String>, extraEnv: Map<String, String>, label: String) {
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        pb.environment().putAll(extraEnv)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val exitCode = proc.waitFor()
        if (exitCode != 0) {
            throw GradleException("$label failed (exit=$exitCode):\n$output")
        }
    }

    private fun computeKlibFingerprint(klibLocation: File, target: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(target.toByteArray(Charsets.UTF_8))
        if (klibLocation.isFile) {
            ZipFile(klibLocation).use { zip ->
                zip.entries().asSequence()
                    .sortedBy { it.name }
                    .forEach { entry ->
                        digest.update(entry.name.toByteArray(Charsets.UTF_8))
                        if (!entry.isDirectory) {
                            digest.update(zip.getInputStream(entry).readBytes())
                        }
                    }
            }
        } else if (klibLocation.isDirectory) {
            klibLocation.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(klibLocation).invariantSeparatorsPath }
                .forEach { file ->
                    digest.update(file.relativeTo(klibLocation).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
                    digest.update(file.readBytes())
                }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun cleanDirectory(dir: File) {
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
    }

    private data class ExternalKlibContext(
        val sharedLibFile: File,
        val importLibFile: File?,
        val facadeByKlibPath: Map<String, File>,
        val facadeRootDir: File?
    ) {
        fun findFacadeDir(info: JitDynamoKlibManifestInfo): File? {
            val normPath = info.klibFile.absoluteFile.normalize().path
            facadeByKlibPath[normPath]?.takeIf { it.isDirectory }?.let { return it }
            val stemDir = facadeRootDir?.let {
                File(it, "${JitDynamoNativeSharedLibraryCatalog.cacheStem(info.uniqueName)}-cache")
            }
            return stemDir?.takeIf { it.isDirectory }
        }
    }

    private fun resolveExternalKlibContext(target: String): ExternalKlibContext? {
        val rawSharedDir = externalKlibSharedLibsDirPath.orNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sharedDir = File(rawSharedDir)
        if (!sharedDir.isDirectory) return null

        val catalog = createCatalog()
        val klibName = catalog.formatSharedLibraryFileName(JitDynamoNativeSharedLibraryCatalog.KLIB_STEM, target)
        val klibShared = File(sharedDir, klibName)
        if (!klibShared.isFile) return null

        val klibImpName = catalog.formatImportLibraryFileName(JitDynamoNativeSharedLibraryCatalog.KLIB_STEM, target)
        val klibImp = klibImpName?.let { File(sharedDir, it) }
        if (klibImp != null && !klibImp.isFile) return null

        val facadeByPath = LinkedHashMap<String, File>()
        val manifestPath = externalKlibCachedLibrariesManifestPath.orNull?.trim()?.takeIf { it.isNotEmpty() }
        val manifestFile = manifestPath?.let { File(it) }
        if (manifestFile != null && manifestFile.isFile) {
            for (line in manifestFile.readLines(Charsets.UTF_8)) {
                val trimmed = line.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0 && eq < trimmed.lastIndex) {
                    val klibPath = File(trimmed.substring(0, eq)).absoluteFile.normalize().path
                    val facadeDir = File(trimmed.substring(eq + 1))
                    if (facadeDir.isDirectory) {
                        facadeByPath[klibPath] = facadeDir
                    }
                }
            }
        }
        val facadeRoot = externalKlibFacadeCacheRootDirPath.orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { File(it) }?.takeIf { it.isDirectory }
        return ExternalKlibContext(
            sharedLibFile = klibShared,
            importLibFile = klibImp,
            facadeByKlibPath = facadeByPath,
            facadeRootDir = facadeRoot
        )
    }

    private fun copyDirectory(src: File, dst: File) {
        if (!src.isDirectory) return
        dst.mkdirs()
        src.walkTopDown().forEach { entry ->
            val rel = entry.relativeTo(src).path
            val target = if (rel.isEmpty()) dst else File(dst, rel)
            if (entry.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                Files.copy(entry.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private companion object {
        val VERSION_NUMBER_REGEX = Regex("\\d+")
    }
}
