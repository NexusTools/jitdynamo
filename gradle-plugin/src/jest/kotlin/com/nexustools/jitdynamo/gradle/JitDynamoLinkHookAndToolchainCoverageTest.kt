package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.api.GradleException
import org.gradle.api.internal.TaskInternal
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.plugins.ExtraPropertiesExtension
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@JestSuite
val jitDynamoLinkHookAndToolchainCoverageTestSuite = jestSuite("JitDynamoLinkHookAndToolchainCoverageTest") {
    fun createZipKlib(targetFile: File, manifestText: String) {
        targetFile.parentFile?.mkdirs()
        ZipOutputStream(targetFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("default/manifest"))
            zos.write(manifestText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("default/ir/ir.bin"))
            zos.write(byteArrayOf(1, 2, 3, 4))
            zos.closeEntry()
        }
    }

    it("pluginCoversKotlinJvmJavaWiringOnlyIfAndCatalogFactory") {
        val tmpDir = Files.createTempDirectory("jitdynamo-plugin-wiring").toFile()
        try {
            val ktProjDir = File(tmpDir, "kt-jvm").apply { mkdirs() }
            val ktProj = ProjectBuilder.builder().withProjectDir(ktProjDir).build()
            ktProj.pluginManager.apply("org.jetbrains.kotlin.jvm")
            ktProj.pluginManager.apply("com.nexustools.jitdynamo")
            val ktExt = ktProj.extensions.getByType(JitDynamoExtension::class.java)
            ktExt.targetLanguage.set("all")
            (ktProj as ProjectInternal).evaluate()

            val kotlinProjectExt = ktProj.extensions.getByType(KotlinProjectExtension::class.java)
            val mainKtDirs = kotlinProjectExt.sourceSets.getByName("main").kotlin.srcDirs
            expect(mainKtDirs.any { it.invariantSeparatorsPath.endsWith("generated/sources/jitdynamo/kotlin") }).toBe(true)

            val transpileTask = ktProj.tasks.getByName(JitDynamoGradlePlugin.TASK_TRANSPILE) as TaskInternal
            expect(transpileTask.onlyIf.isSatisfiedBy(transpileTask)).toBe(false)
            val srcDir = File(ktProjDir, "src/dyn").apply { mkdirs() }
            ktExt.sourceDirs.from(srcDir)
            expect(transpileTask.onlyIf.isSatisfiedBy(transpileTask)).toBe(true)

            val kmpProjDir = File(tmpDir, "kmp-jvm").apply { mkdirs() }
            val kmpProj = ProjectBuilder.builder().withProjectDir(kmpProjDir).build()
            kmpProj.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            kmpProj.pluginManager.apply("com.nexustools.jitdynamo")
            val kmp = kmpProj.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kmp.jvm()
            val kmpExt = kmpProj.extensions.getByType(JitDynamoExtension::class.java)
            kmpExt.targetLanguage.set("all")
            (kmpProj as ProjectInternal).evaluate()
            expect(kmp.sourceSets.findByName("jvmMain")).toBeNotNull()

            val javaProjDir = File(tmpDir, "java-only").apply { mkdirs() }
            val javaProj = ProjectBuilder.builder().withProjectDir(javaProjDir).build()
            javaProj.pluginManager.apply("java")
            javaProj.pluginManager.apply("com.nexustools.jitdynamo")
            val javaExt = javaProj.extensions.getByType(JitDynamoExtension::class.java)
            javaExt.targetLanguage.set("java")
            (javaProj as ProjectInternal).evaluate()
            val javaTask = javaProj.tasks.getByName(JitDynamoGradlePlugin.TASK_TRANSPILE) as JitDynamoTranspileTask
            expect(javaTask.optimizationLevel.get()).toBe(DynamoOptimizationLevel.O3)

            val catalog = JitDynamoGradlePlugin().createCatalog()
            expect(catalog.planTargetPackaging("jvm").kind).toBe(JitDynamoPackagingKind.SINGLE_JAR)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("linkHookCoversLinuxMacProviderDeduplicationOrderingAndSiblingProviderVariants") {
        val tmpDir = Files.createTempDirectory("jitdynamo-hook-cov").toFile()
        try {
            val hook = JitDynamoNativeSharedLinkHook()

            // orderSplitLibrariesForLinking across Linux .so, macOS .dylib, Windows .dll.a including non-core/non-frontend ("other")
            val linFiles = listOf(
                File(tmpDir, "libjitdynamo-frontend-z.so"),
                File(tmpDir, "libother.so"),
                File(tmpDir, "libjitdynamo.so"),
                File(tmpDir, "libjitdynamo-frontend-a.so"),
                File(tmpDir, "libklib.so")
            )
            expect(hook.orderSplitLibrariesForLinking(linFiles, "linuxX64").map { it.name }).toEqual(
                listOf("libklib.so", "libjitdynamo.so", "libother.so", "libjitdynamo-frontend-a.so", "libjitdynamo-frontend-z.so")
            )
            val macFiles = listOf(
                File(tmpDir, "libjitdynamo-frontend-m.dylib"),
                File(tmpDir, "libjitdynamo.dylib"),
                File(tmpDir, "libklib.dylib")
            )
            expect(hook.orderSplitLibrariesForLinking(macFiles, "macosArm64").map { it.name }).toEqual(
                listOf("libklib.dylib", "libjitdynamo.dylib", "libjitdynamo-frontend-m.dylib")
            )

            // buildDeduplicatedCompilerArgs with existing -linker-option and malformed -Xcached-library
            val dupArgs = hook.buildDeduplicatedCompilerArgs(
                existingArgs = listOf(
                    "-unrelated",
                    "-Xcached-library=badNoEquals",
                    "-linker-option",
                    File(tmpDir, "libklib.so").absolutePath
                ),
                cachedEntries = listOf("noEquals", "a.klib=cacheA"),
                linkFiles = listOf(File("/other/libklib.so"), File("/other/libjitdynamo.so"))
            )
            expect(dupArgs).toEqual(
                listOf(
                    "-Xcached-library=noEquals",
                    "-Xcached-library=a.klib=cacheA",
                    "-linker-option",
                    File("/other/libjitdynamo.so").absolutePath
                )
            )

            // resolveSiblingKlibProvider across all EXTRA_KEY formats
            val p = ProjectBuilder.builder().withProjectDir(File(tmpDir, "sib").apply { mkdirs() }).build()
            val extras: ExtraPropertiesExtension = p.extensions.extraProperties
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")).toBeNull()
            extras.set(JitDynamoSharedKlibProvider.EXTRA_KEY, null)
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")).toBeNull()

            val tA = p.tasks.register("taskA")
            val tB = p.tasks.register("taskB")
            val dirOut = p.layout.buildDirectory.dir("sibOut")
            extras.set(
                JitDynamoSharedKlibProvider.EXTRA_KEY,
                JitDynamoSharedKlibProvider(
                    priority = 5,
                    task = tA,
                    outputSharedLibsDir = dirOut,
                    linkTaskName = "otherLinkTask"
                )
            )
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")).toBeNull()

            extras.set(
                JitDynamoSharedKlibProvider.EXTRA_KEY,
                JitDynamoSharedKlibProvider(priority = 5, task = tA, outputSharedLibsDir = dirOut)
            )
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")).toBeNotNull()

            extras.set(
                JitDynamoSharedKlibProvider.EXTRA_KEY,
                mapOf("task" to tA.get(), "outputSharedLibsDir" to dirOut, "priority" to 3)
            )
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")?.priority).toBe(3)

            extras.set(
                JitDynamoSharedKlibProvider.EXTRA_KEY,
                mapOf(
                    "first" to mapOf("task" to tA, "outputSharedLibsDir" to dirOut, "priority" to 2),
                    "second" to mapOf("task" to tB, "outputSharedLibsDir" to dirOut, "priority" to 9),
                    "broken" to mapOf("task" to tA)
                )
            )
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")?.priority).toBe(9)

            val sharedTaskDirect = p.tasks.create("directSharedTask", JitDynamoBuildNativeSharedLibsTask::class.java)
            extras.set(JitDynamoSharedKlibProvider.EXTRA_KEY, sharedTaskDirect)
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")?.task).toBe(sharedTaskDirect)

            extras.set(JitDynamoSharedKlibProvider.EXTRA_KEY, "invalid-entry")
            expect(hook.resolveSiblingKlibProvider(extras, "linkDebugExecutableLinuxX64", "ownTask")).toBeNull()

            // KMP project with non-executable sharedLib binary, linuxX64 + macosArm64 executables, idempotent configureProject, and empty/non-empty staging
            val kmpProjDir = File(tmpDir, "kmp-hook").apply { mkdirs() }
            val kmpProj = ProjectBuilder.builder().withProjectDir(kmpProjDir).build()
            kmpProj.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            kmpProj.pluginManager.apply("com.nexustools.jitdynamo")
            val ext = kmpProj.extensions.getByType(JitDynamoExtension::class.java)
            val extraStage = File(tmpDir, "extra-stage")
            ext.nativeSharedLibStagingDirs.set(listOf("", extraStage.absolutePath))

            val kmp = kmpProj.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kmp.linuxX64 {
                binaries.executable()
                binaries.sharedLib()
            }
            kmp.macosArm64 {
                binaries.executable()
            }
            (kmpProj as ProjectInternal).evaluate()
            // Re-invoking configureProject hits EXTRA_LINKING_REGISTERED guard
            hook.configureProject(kmpProj, ext)

            // Execute before manifest/libs exist -> empty provider branches
            val linLink = kmpProj.tasks.getByName("linkDebugExecutableLinuxX64") as KotlinNativeLink
            expect(linLink.toolOptions.freeCompilerArgs.get().none { it.contains("libklib.so") }).toBe(true)

            val linShared = kmpProj.tasks.getByName("buildJitDynamoSharedLibsForLinkDebugExecutableLinuxX64")
                as JitDynamoBuildNativeSharedLibsTask
            val linLibsDir = linShared.outputSharedLibsDir.get().asFile.apply { mkdirs() }
            File(linLibsDir, "libklib.so").writeText("so", Charsets.UTF_8)
            File(linLibsDir, "libjitdynamo.so").writeText("so", Charsets.UTF_8)
            File(linLibsDir, "readme.txt").writeText("ignore", Charsets.UTF_8)
            linShared.cachedLibrariesManifestFile.get().asFile.apply {
                parentFile?.mkdirs()
                writeText("blankLine\n\nmod.klib=mod-cache\n", Charsets.UTF_8)
            }
            val linDest = linLink.destinationDirectory.get().asFile.apply { mkdirs() }
            linLink.actions.last().execute(linLink)
            val linArgs = linLink.toolOptions.freeCompilerArgs.get()
            expect(linArgs.contains("-Xcached-library=mod.klib=mod-cache")).toBe(true)
            expect(linArgs.any { it.endsWith("libjitdynamo.so") }).toBe(true)
            expect(File(linDest, "libjitdynamo.so").isFile).toBe(true)
            expect(File(extraStage, "libklib.so").isFile).toBe(true)
            expect(File(linDest, "readme.txt").exists()).toBe(false)

            val macLink = kmpProj.tasks.getByName("linkDebugExecutableMacosArm64") as KotlinNativeLink
            val macShared = kmpProj.tasks.getByName("buildJitDynamoSharedLibsForLinkDebugExecutableMacosArm64")
                as JitDynamoBuildNativeSharedLibsTask
            val macLibsDir = macShared.outputSharedLibsDir.get().asFile.apply { mkdirs() }
            File(macLibsDir, "libklib.dylib").writeText("dylib", Charsets.UTF_8)
            File(macLibsDir, "libjitdynamo.dylib").writeText("dylib", Charsets.UTF_8)
            macShared.cachedLibrariesManifestFile.get().asFile.apply {
                parentFile?.mkdirs()
                writeText("mac.klib=mac-cache\n", Charsets.UTF_8)
            }
            val macDest = macLink.destinationDirectory.get().asFile.apply { mkdirs() }
            macLink.actions.last().execute(macLink)
            val macArgs = macLink.toolOptions.freeCompilerArgs.get()
            expect(macArgs.contains("-Xcached-library=mac.klib=mac-cache")).toBe(true)
            expect(macArgs.any { it.endsWith("libjitdynamo.dylib") }).toBe(true)
            expect(File(macDest, "libjitdynamo.dylib").isFile).toBe(true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("buildTaskCompletesFullStageAAndStageBWithFakeToolchainAndResolvesExternalAndClangFallbacks") {
        val tmpDir = Files.createTempDirectory("jitdynamo-full-stageab").toFile()
        val isWin = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        try {
            val konanHome = File(tmpDir, "konan-home").apply { mkdirs() }
            val konanData = File(tmpDir, "konan-data").apply { mkdirs() }
            val gradleHome = File(tmpDir, "gradle-home").apply { mkdirs() }
            File(konanHome, "bin").mkdirs()
            File(konanHome, "konan").mkdirs()
            File(konanData, "dependencies/lin-sys").mkdirs()

            // Fake clang++ placed under konanHome/dependencies/llvm/bin/ AND referenced via llvmHome.host
            val fallbackLlvmBin = File(konanHome, "dependencies/llvm/bin").apply { mkdirs() }
            val exeName = if (isWin) "clang++.bat" else "clang++"
            val fakeClang = File(fallbackLlvmBin, exeName)
            if (isWin) {
                fakeClang.writeText(
                    "@echo off\r\nsetlocal enabledelayedexpansion\r\nset PREV=\r\nfor %%A in (%*) do (\r\n  set \"ARG=%%~A\"\r\n  if \"!PREV!\"==\"-o\" (\r\n    for %%F in (\"!ARG!\") do if not exist \"%%~dpF\" mkdir \"%%~dpF\"\r\n    echo shared>\"!ARG!\"\r\n  )\r\n  if \"!PREV!\"==\"--out-implib\" (\r\n    for %%F in (\"!ARG!\") do if not exist \"%%~dpF\" mkdir \"%%~dpF\"\r\n    echo imp>\"!ARG!\"\r\n  )\r\n  set \"PREV=%%~A\"\r\n)\r\nexit /b 0\r\n",
                    Charsets.UTF_8
                )
            } else {
                fakeClang.writeText(
                    "#!/bin/sh\nprev=\"\"\nfor arg in \"\$@\"; do\n  if [ \"\$prev\" = \"-o\" ]; then\n    mkdir -p \"\$(dirname \"\$arg\")\"\n    echo shared > \"\$arg\"\n  fi\n  case \"\$arg\" in\n    -Wl,--out-implib,*)\n      imp=\"\${arg#-Wl,--out-implib,}\"\n      mkdir -p \"\$(dirname \"\$imp\")\"\n      echo imp > \"\$imp\"\n      ;;\n  esac\n  prev=\"\$arg\"\ndone\nexit 0\n",
                    Charsets.UTF_8
                )
                fakeClang.setExecutable(true)
            }

            File(konanHome, "konan/konan.properties").writeText(
                "targetSysRoot.linux_x64=lin-sys\ntargetSysRoot.macos_arm64=missing-sys\n",
                Charsets.UTF_8
            )

            val stdlib = File(konanHome, "klib/common/stdlib/default").apply { mkdirs() }
            File(stdlib, "manifest").writeText("unique_name=stdlib\n", Charsets.UTF_8)

            val coreKlib = File(tmpDir, "ir.klib")
            createZipKlib(coreKlib, "unique_name=com.nexustools.jitdynamo\\:ir\ndepends=stdlib\n")

            val konancBin = File(konanHome, if (isWin) "bin/konanc.bat" else "bin/konanc")
            if (isWin) {
                konancBin.writeText(
                    "@echo off\r\nsetlocal enabledelayedexpansion\r\nset PREV=\r\nfor %%A in (%*) do (\r\n  set \"ARG=%%~A\"\r\n  if \"!PREV!\"==\"-Xcache-directory\" (\r\n    if not exist \"!ARG!\" mkdir \"!ARG!\"\r\n    echo obj>\"!ARG!\\unit.o\"\r\n  )\r\n  if \"!ARG:~0,18!\"==\"-Xcache-directory=\" (\r\n    set \"DIR=!ARG:~18!\"\r\n    if not exist \"!DIR!\" mkdir \"!DIR!\"\r\n    echo obj>\"!DIR!\\unit.o\"\r\n  )\r\n  set \"PREV=%%~A\"\r\n)\r\nexit /b 0\r\n",
                    Charsets.UTF_8
                )
            } else {
                konancBin.writeText(
                    "#!/bin/sh\nfor arg in \"\$@\"; do\n  case \"\$arg\" in\n    -Xcache-directory=*) d=\"\${arg#-Xcache-directory=}\"; mkdir -p \"\$d\"; echo obj > \"\$d/unit.o\" ;;\n  esac\ndone\nexit 0\n",
                    Charsets.UTF_8
                )
                konancBin.setExecutable(true)
            }

            val proj = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            for (target in listOf("linuxX64", "macosArm64", "mingwX64")) {
                val task = proj.tasks.create("full_$target", JitDynamoBuildNativeSharedLibsTask::class.java)
                task.konanTarget.set(target)
                task.optimized.set(target == "linuxX64")
                task.debuggable.set(target != "linuxX64")
                task.konanHomePath.set(konanHome.absolutePath)
                task.konanDataDirPath.set(konanData.absolutePath)
                task.gradleUserHomePath.set(gradleHome.absolutePath)
                task.inputKlibs.from(coreKlib)
                val outDir = File(tmpDir, "out-$target")
                task.outputSharedLibsDir.set(outDir)
                task.buildSharedLibraries()

                val expectedCore = if (target == "mingwX64") "jitdynamo.dll" else if (target == "macosArm64") "libjitdynamo.dylib" else "libjitdynamo.so"
                expect(File(outDir, expectedCore).isFile).toBe(true)
            }

            // Test resolveClangPlusPlus fallbacks: default konanProps, llvmHome.host non-$ literal, Linux host target, konanHome dependencies/llvm, and equal-version tie-breaker
            val utilTask = proj.tasks.create("utilTask", JitDynamoBuildNativeSharedLibsTask::class.java)
            expect(utilTask.resolveClangPlusPlus(konanData, konanHome).absolutePath).toBe(fakeClang.absolutePath)
            val hostProps = Properties().apply {
                setProperty("llvmHome.host", fallbackLlvmBin.parentFile.absolutePath)
            }
            expect(utilTask.resolveClangPlusPlus(konanData, konanHome, hostProps).absolutePath).toBe(fakeClang.absolutePath)
            expect(utilTask.resolveClangPlusPlus(konanData, konanHome, Properties()).absolutePath).toBe(fakeClang.absolutePath)

            val linuxClang = if (isWin) {
                File(fallbackLlvmBin, "clang++").apply { writeText("stub\n", Charsets.UTF_8) }
            } else {
                fakeClang
            }
            val origOsName = System.getProperty("os.name")
            val origOsArch = System.getProperty("os.arch")
            try {
                System.setProperty("os.name", "Linux")
                System.setProperty("os.arch", "amd64")
                val linuxX64Props = Properties().apply {
                    setProperty("llvmHome.linux_x64", fallbackLlvmBin.parentFile.absolutePath)
                }
                expect(utilTask.resolveClangPlusPlus(konanData, konanHome, linuxX64Props).absolutePath)
                    .toBe(linuxClang.absolutePath)

                System.setProperty("os.arch", "aarch64")
                val linuxArm64Props = Properties().apply {
                    setProperty("llvmHome.linux_arm64", fallbackLlvmBin.parentFile.absolutePath)
                }
                expect(utilTask.resolveClangPlusPlus(konanData, konanHome, linuxArm64Props).absolutePath)
                    .toBe(linuxClang.absolutePath)
            } finally {
                if (origOsName != null) System.setProperty("os.name", origOsName)
                if (origOsArch != null) System.setProperty("os.arch", origOsArch)
            }

            val equalSorted = utilTask.sortLlvmDirectoriesNumerically(
                listOf(File(tmpDir, "llvm-21-a"), File(tmpDir, "llvm-21-b"), File(tmpDir, "llvm-21"))
            )
            expect(equalSorted.map { it.name }).toEqual(listOf("llvm-21-b", "llvm-21-a", "llvm-21"))

            // Stale/incomplete existing cache directories (missing ready/linked markers) exercise targetDir.deleteRecursively()
            val linuxModeRoot = File(gradleHome, "caches/jitdynamo-native-shared/${konanHome.name}/linux_x64/opt-true-dbg-false")
            val staleStageADir = File(linuxModeRoot, "stageA").listFiles()?.firstOrNull { it.isDirectory }
            expect(staleStageADir).toBeNotNull()
            File(staleStageADir!!, ".jitdynamo-ready").delete()
            val staleMarkerA = File(staleStageADir, "stale-a.tmp").apply { writeText("stale", Charsets.UTF_8) }
            val staleStageBDirs = File(linuxModeRoot, "stageB").listFiles()?.filter { it.isDirectory }.orEmpty()
            expect(staleStageBDirs.isNotEmpty()).toBe(true)
            for (bDir in staleStageBDirs) {
                File(bDir, ".jitdynamo-linked").delete()
                File(bDir, "stale-b.tmp").writeText("stale", Charsets.UTF_8)
            }
            val rebuildTask = proj.tasks.getByName("full_linuxX64") as JitDynamoBuildNativeSharedLibsTask
            rebuildTask.buildSharedLibraries()
            expect(staleMarkerA.exists()).toBe(false)
            expect(File(staleStageADir, ".jitdynamo-ready").isFile).toBe(true)
            for (bDir in staleStageBDirs) {
                expect(File(bDir, "stale-b.tmp").exists()).toBe(false)
                expect(File(bDir, ".jitdynamo-linked").isFile).toBe(true)
            }

            // External klib fallback edge cases: nonexistent shared dir, missing klib.dll, missing klib.dll.a, and stem-cache fallback
            val extTask = proj.tasks.create("extEdge", JitDynamoBuildNativeSharedLibsTask::class.java)
            extTask.konanTarget.set("mingwX64")
            extTask.optimized.set(false)
            extTask.konanHomePath.set(konanHome.absolutePath)
            extTask.konanDataDirPath.set(konanData.absolutePath)
            extTask.gradleUserHomePath.set(gradleHome.absolutePath)
            extTask.inputKlibs.from(coreKlib)
            extTask.outputSharedLibsDir.set(File(tmpDir, "ext-edge-out"))
            // 1. Non-existent external shared dir -> ignored cleanly
            extTask.externalKlibSharedLibsDirPath.set(File(tmpDir, "no-such-ext-dir").absolutePath)
            extTask.buildSharedLibraries()
            expect(File(tmpDir, "ext-edge-out/klib.dll").isFile).toBe(true)

            // 2. Existing shared dir missing klib.dll -> ignored cleanly
            val extShared = File(tmpDir, "ext-shared-partial").apply { mkdirs() }
            extTask.externalKlibSharedLibsDirPath.set(extShared.absolutePath)
            extTask.buildSharedLibraries()
            expect(File(tmpDir, "ext-edge-out/klib.dll").isFile).toBe(true)

            // 3. klib.dll present without klib.dll.a -> ignored cleanly
            File(extShared, "klib.dll").writeText("dll", Charsets.UTF_8)
            extTask.buildSharedLibraries()
            expect(File(tmpDir, "ext-edge-out/klib.dll").isFile).toBe(true)

            // 4. Both present + facadeRootDir with stdlib-cache (no manifest) -> stemDir fallback
            File(extShared, "klib.dll.a").writeText("imp", Charsets.UTF_8)
            val stemCacheRoot = File(tmpDir, "ext-stem-facades").apply { mkdirs() }
            File(stemCacheRoot, "stdlib-cache").mkdirs()
            extTask.externalKlibFacadeCacheRootDirPath.set(stemCacheRoot.absolutePath)
            extTask.outputSharedLibsDir.set(File(tmpDir, "ext-stem-out"))
            extTask.buildSharedLibraries()
            expect(File(tmpDir, "ext-stem-out/klib.dll").exists()).toBe(false)
            expect(File(tmpDir, "ext-stem-out/jitdynamo.dll").isFile).toBe(true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("catalogCoversIntraGroupCyclesPlatformTransitivesAtomicfuCoroutinesAndFrontendStemFallback") {
        val tmpDir = Files.createTempDirectory("jitdynamo-cat-cov").toFile()
        try {
            val customCatalog = object : JitDynamoNativeSharedLibraryCatalog() {
                override fun isFrontendPluginKlib(lowerUnique: String, lowerShort: String): Boolean =
                    super.isFrontendPluginKlib(lowerUnique, lowerShort) || lowerUnique == "org.custom:fe"
            }

            // Non-desktop target returns null from classifyKlibGroup
            expect(customCatalog.classifyKlibGroup(JitDynamoKlibManifestInfo(File("a.klib"), "com.nexustools.jitdynamo:ir"), "iosArm64")).toBeNull()

            // Intra-group cycle inside core group + atomicfu/coroutines ranks + custom frontend with empty shortName
            val manifests = listOf(
                JitDynamoKlibManifestInfo(File("c1.klib"), "com.nexustools.jitdynamo:mod-a", depends = listOf("com.nexustools.jitdynamo:mod-b")),
                JitDynamoKlibManifestInfo(File("c2.klib"), "com.nexustools.jitdynamo:mod-b", depends = listOf("com.nexustools.jitdynamo:mod-a")),
                JitDynamoKlibManifestInfo(File("at.klib"), "org.jetbrains.kotlinx:atomicfu"),
                JitDynamoKlibManifestInfo(File("co.klib"), "org.jetbrains.kotlinx:kotlinx-coroutines-core"),
                JitDynamoKlibManifestInfo(File("fe.klib"), "org.custom:fe", libraryShortName = "")
            )
            val plans = customCatalog.planSharedLibraries(manifests, "linuxX64")
            expect(plans.map { it.stem }).toEqual(listOf("klib", "jitdynamo", "jitdynamo-frontend"))
            expect(plans[0].uniqueNames).toEqual(listOf("org.jetbrains.kotlinx:atomicfu", "org.jetbrains.kotlinx:kotlinx-coroutines-core"))
            expect(plans[1].uniqueNames.toSet()).toEqual(setOf("com.nexustools.jitdynamo:mod-a", "com.nexustools.jitdynamo:mod-b"))

            // Platform root discovery when a platform manifest is already in manifests and depends on another platform klib on disk
            val platRoot = File(tmpDir, "plat/linux_x64").apply { mkdirs() }
            val platBase = File(platRoot, "org.jetbrains.kotlin.native.platform.base/default").apply { mkdirs() }
            File(platBase, "manifest").writeText("unique_name=org.jetbrains.kotlin.native.platform.base\n", Charsets.UTF_8)

            val platManifests = listOf(
                JitDynamoKlibManifestInfo(
                    File("posix.klib"),
                    "org.jetbrains.kotlin.native.platform.posix",
                    depends = listOf("org.jetbrains.kotlin.native.platform.base", "org.jetbrains.kotlin.native.platform.missing")
                ),
                JitDynamoKlibManifestInfo(File("ir.klib"), "com.nexustools.jitdynamo:ir")
            )
            val platPlans = customCatalog.planSharedLibraries(platManifests, "linuxX64", platformKlibsRootDir = platRoot)
            expect("org.jetbrains.kotlin.native.platform.base" in platPlans[0].uniqueNames).toBe(true)
            expect("org.jetbrains.kotlin.native.platform.posix" in platPlans[0].uniqueNames).toBe(true)

            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("mingwX64")).toBe("mingw_x64")
            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("linuxX64")).toBe("linux_x64")
            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("macosArm64")).toBe("macos_arm64")
            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("iosArm64")).toBe("ios_arm64")
            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("customTarget")).toBe("customTarget")
            expect(JitDynamoNativeSharedLibraryCatalog.PORTABLE_MODULES.contains("classwrapper")).toBe(true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("libraryFrontendProviderCoversDefaultsAndExtensionScanning") {
        val tmpDir = Files.createTempDirectory("jitdynamo-lib-provider").toFile()
        try {
            val defaultProvider = object : JitDynamoLibraryFrontendProvider {
                override val id: String = "default-provider"
                override fun compileLibrary(rootDir: File, basePackage: String): List<DynamoModule> = emptyList()
            }
            expect(defaultProvider.manifestFileNames.isEmpty()).toBe(true)
            expect(defaultProvider.fileExtensions.isEmpty()).toBe(true)

            val missingDir = File(tmpDir, "missing")
            val regularFile = File(tmpDir, "plain.ts").apply { writeText("export {}", Charsets.UTF_8) }
            val plainDir = File(tmpDir, "plain-dir").apply { mkdirs() }
            File(plainDir, "index.ts").writeText("export {}", Charsets.UTF_8)

            expect(defaultProvider.canCompileDirectory(missingDir)).toBe(false)
            expect(defaultProvider.canCompileDirectory(regularFile)).toBe(false)
            expect(defaultProvider.canCompileDirectory(plainDir)).toBe(false)

            val extProvider = object : JitDynamoLibraryFrontendProvider {
                override val id: String = "ext-provider"
                override val manifestFileNames: Set<String> = setOf("package.json")
                override val fileExtensions: Set<String> = setOf(".TS", "js")
                override fun compileLibrary(rootDir: File, basePackage: String): List<DynamoModule> = emptyList()
            }

            // Directory with matching subdir name (not a file) and non-matching file extension returns false
            val noMatchDir = File(tmpDir, "no-match").apply { mkdirs() }
            File(noMatchDir, "dir.ts").mkdirs()
            File(noMatchDir, "notes.txt").writeText("ignore", Charsets.UTF_8)
            expect(extProvider.canCompileDirectory(noMatchDir)).toBe(false)

            // Nested matching extension returns true
            val nestedSrc = File(noMatchDir, "src").apply { mkdirs() }
            File(nestedSrc, "entry.Ts").writeText("export {}", Charsets.UTF_8)
            expect(extProvider.canCompileDirectory(noMatchDir)).toBe(true)

            // Manifest file match short-circuits to true
            val manifestDir = File(tmpDir, "manifest-dir").apply { mkdirs() }
            File(manifestDir, "package.json").writeText("{}", Charsets.UTF_8)
            expect(extProvider.canCompileDirectory(manifestDir)).toBe(true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
