package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@JestSuite
val jitDynamoGradlePluginCoverageTestSuite = jestSuite("JitDynamoGradlePluginCoverageTest") {
    fun createZipKlib(targetFile: File, manifestText: String, entryPath: String = "default/manifest") {
        targetFile.parentFile?.mkdirs()
        ZipOutputStream(targetFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry(entryPath))
            zos.write(manifestText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("default/ir/ir.bin"))
            zos.write(byteArrayOf(1, 2, 3, 4))
            zos.closeEntry()
        }
    }

    fun computeExpectedFingerprint(klibLocation: File, target: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(target.toByteArray(Charsets.UTF_8))
        if (klibLocation.isFile) {
            java.util.zip.ZipFile(klibLocation).use { zip ->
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

    fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    it("klibManifestInfoParsesArchivesDirectoriesLinkerOptsAndFailures") {
        val tmpDir = Files.createTempDirectory("jitdynamo-klib-test").toFile()
        try {
            expect(JitDynamoKlibManifestInfo.readOrNull(File(tmpDir, "missing.klib"))).toBeNull()
            val nonKlib = File(tmpDir, "plain.txt").apply { writeText("hi", Charsets.UTF_8) }
            expect(JitDynamoKlibManifestInfo.readOrNull(nonKlib)).toBeNull()

            val corruptKlib = File(tmpDir, "bad.klib").apply { writeText("not-a-zip", Charsets.UTF_8) }
            expect(JitDynamoKlibManifestInfo.readOrNull(corruptKlib)).toBeNull()

            expect {
                JitDynamoKlibManifestInfo.readFrom(File(tmpDir, "absent.klib"))
            }.toThrow(GradleException::class)
            val emptyDir = File(tmpDir, "empty-dir").apply { mkdirs() }
            expect(JitDynamoKlibManifestInfo.readOrNull(emptyDir)).toBeNull()
            expect {
                JitDynamoKlibManifestInfo.readFrom(emptyDir)
            }.toThrow(GradleException::class)

            // Zip klib with default/manifest + quoted/escaped linkerOpts
            val zipKlib = File(tmpDir, "sample.klib")
            createZipKlib(
                zipKlib,
                """
                unique_name=com.nexustools.jitdynamo\:ir
                short_name=jitdynamo-ir
                depends=stdlib org.jetbrains.kotlin.native.platform.posix
                native_targets=mingw_x64 linux_x64
                interop=true
                linkerOpts=-lm -L"path with spaces" -DVAL\=1
                linkerOpts.mingw_x64=-lkernel32 'quoted arg'
                """.trimIndent()
            )
            val parsedZip = JitDynamoKlibManifestInfo.readFrom(zipKlib, "mingwX64")
            expect(parsedZip.uniqueName).toBe("com.nexustools.jitdynamo:ir")
            expect(parsedZip.libraryShortName).toBe("jitdynamo-ir")
            expect(parsedZip.depends).toEqual(listOf("stdlib", "org.jetbrains.kotlin.native.platform.posix"))
            expect(parsedZip.targets).toEqual(listOf("mingw_x64", "linux_x64"))
            expect(parsedZip.isInterop).toBe(true)
            expect(parsedZip.linkerOpts.contains("path with spaces") || parsedZip.linkerOpts.any { it.contains("path with spaces") }).toBe(true)
            expect(parsedZip.linkerOpts.contains("-lkernel32")).toBe(true)
            expect(parsedZip.linkerOpts.contains("quoted arg")).toBe(true)

            // Unpacked directory with root manifest and missing unique_name fallback
            val unpackedDir = File(tmpDir, "unpacked-fallback").apply { mkdirs() }
            File(unpackedDir, "manifest").writeText("targets=linux_x64\n", Charsets.UTF_8)
            val parsedDir = JitDynamoKlibManifestInfo.readFrom(unpackedDir, "linuxX64")
            expect(parsedDir.uniqueName).toBe("unpacked-fallback")
            expect(parsedDir.targets).toEqual(listOf("linux_x64"))
            expect(parsedDir.isInterop).toBe(false)

            expect(JitDynamoKlibManifestInfo.splitWhitespaceTokens("   ")).toEqual(emptyList<String>())
            expect(JitDynamoKlibManifestInfo.splitShellTokens(null)).toEqual(emptyList<String>())
            expect(JitDynamoKlibManifestInfo.splitShellTokens("\"a b\" c\\\\d")).toEqual(listOf("a b", "c\\d"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("catalogHandlesPlatformResolutionDeduplicationCyclesAndTargetVariants") {
        val tmpDir = Files.createTempDirectory("jitdynamo-cat-test").toFile()
        try {
            val catalog = JitDynamoNativeSharedLibraryCatalog()

            // Non-desktop target yields empty shared libs
            expect(catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("mingwX64"), "iosArm64").isEmpty()).toBe(true)
            expect(catalog.planSharedLibraries(emptyList(), "mingwX64").isEmpty()).toBe(true)

            // Unrelated klib returns null group
            val unrelated = JitDynamoKlibManifestInfo(File("other.klib"), "org.other:lib")
            expect(catalog.classifyKlibGroup(unrelated, "mingwX64")).toBeNull()
            expect(catalog.planSharedLibraries(listOf(unrelated), "mingwX64").isEmpty()).toBe(true)

            // Frontend variants + deduplication + platform root transitive discovery
            val platRoot = File(tmpDir, "platform/mingw_x64").apply { mkdirs() }
            val platBase = File(platRoot, "org.jetbrains.kotlin.native.platform.base").apply { mkdirs() }
            File(platBase, "default").mkdirs()
            File(platBase, "default/manifest").writeText("unique_name=org.jetbrains.kotlin.native.platform.base\n", Charsets.UTF_8)
            val platPosix = File(platRoot, "org.jetbrains.kotlin.native.platform.posix").apply { mkdirs() }
            File(platPosix, "default").mkdirs()
            File(platPosix, "default/manifest").writeText(
                "unique_name=org.jetbrains.kotlin.native.platform.posix\ndepends=org.jetbrains.kotlin.native.platform.base\n",
                Charsets.UTF_8
            )

            val manifests = listOf(
                JitDynamoKlibManifestInfo(File("a.klib"), "com.nexustools.jitdynamo:ir", depends = listOf("org.jetbrains.kotlin.native.platform.posix")),
                JitDynamoKlibManifestInfo(File("a-dup.klib"), "com.nexustools.jitdynamo:ir"),
                JitDynamoKlibManifestInfo(File("b.klib"), "com.nexustools.jitdynamo.frontend.php:core", depends = listOf("com.nexustools.jitdynamo:ir")),
                JitDynamoKlibManifestInfo(File("c.klib"), "com.acme:custom", libraryShortName = "jitdynamo-frontend-custom")
            )
            val plans = catalog.planSharedLibraries(manifests, "mingwX64", platformKlibsRootDir = platRoot)
            expect(plans.size).toBe(4)
            expect(plans[0].sharedLibraryFileName).toBe("klib.dll")
            expect("org.jetbrains.kotlin.native.platform.base" in plans[0].uniqueNames).toBe(true)
            expect("org.jetbrains.kotlin.native.platform.posix" in plans[0].uniqueNames).toBe(true)
            expect(plans[1].sharedLibraryFileName).toBe("jitdynamo.dll")
            expect(setOf(plans[2].sharedLibraryFileName, plans[3].sharedLibraryFileName)).toEqual(
                setOf("jitdynamo-frontend-php-core.dll", "jitdynamo-frontend-custom.dll")
            )

            // Circular dependency detection between groups
            val cycA = JitDynamoKlibManifestInfo(
                File("f1.klib"),
                "com.nexustools.jitdynamo.frontends:one",
                depends = listOf("com.nexustools.jitdynamo.frontends:two")
            )
            val cycB = JitDynamoKlibManifestInfo(
                File("f2.klib"),
                "com.nexustools.jitdynamo.frontends:two",
                depends = listOf("com.nexustools.jitdynamo.frontends:one")
            )
            expect {
                catalog.planSharedLibraries(listOf(cycA, cycB), "linuxX64")
            }.toThrow(GradleException::class)

            // Target packaging edge cases
            expect(catalog.planTargetPackaging("desktopJvm").kind).toBe(JitDynamoPackagingKind.SINGLE_JAR)
            expect(catalog.planTargetPackaging("iosSimulatorArm64").kind).toBe(JitDynamoPackagingKind.SINGLE_IOS_FRAMEWORK)
            expect(catalog.planTargetPackaging("js").kind).toBe(JitDynamoPackagingKind.SINGLE_WEB_BUNDLE)
            expect(catalog.planTargetPackaging("linuxX64").kind).toBe(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS)
            expect(catalog.planTargetPackaging("macosArm64").kind).toBe(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS)
            expect {
                catalog.planTargetPackaging("unknownTarget")
            }.toThrow(GradleException::class)

            expect(JitDynamoNativeSharedLibraryCatalog.cacheStem("a:b")).toBe("a_b")
            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("iosArm64")).toBe("ios_arm64")
            expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("iosSimulatorArm64")).toBe("ios_simulator_arm64")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("buildNativeSharedLibsTaskCoversPlanningValidationCacheHitAndStageAFailure") {
        val tmpDir = Files.createTempDirectory("jitdynamo-buildtask-test").toFile()
        try {
            val konanHome = File(tmpDir, "konan-home").apply { mkdirs() }
            val konanData = File(tmpDir, "konan-data").apply { mkdirs() }
            val gradleHome = File(tmpDir, "gradle-home").apply { mkdirs() }

            File(konanHome, "konan").mkdirs()
            File(konanHome, "konan/konan.properties").writeText("targetSysRoot.linux_x64=sysroot-linux\n", Charsets.UTF_8)
            File(konanData, "dependencies/sysroot-linux").mkdirs()

            val stdlibDir = File(konanHome, "klib/common/stdlib").apply { mkdirs() }
            File(stdlibDir, "default").mkdirs()
            File(stdlibDir, "default/manifest").writeText("unique_name=stdlib\n", Charsets.UTF_8)

            val irKlib = File(tmpDir, "jitdynamo-ir.klib")
            createZipKlib(irKlib, "unique_name=com.nexustools.jitdynamo\\:ir\ndepends=stdlib\n")

            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            val task = project.tasks.register("testBuildShared", JitDynamoBuildNativeSharedLibsTask::class.java).get()

            // Validation failures
            task.konanTarget.set("iosArm64")
            task.optimized.set(false)
            expect { task.buildSharedLibraries() }.toThrow(GradleException::class)

            task.konanTarget.set("mingwX64")
            expect { task.buildSharedLibraries() }.toThrow(GradleException::class)

            // Empty plans path
            task.konanHomePath.set(konanHome.absolutePath)
            task.konanDataDirPath.set(konanData.absolutePath)
            task.gradleUserHomePath.set(gradleHome.absolutePath)
            val emptyOut = File(tmpDir, "empty-out")
            val emptyManifest = File(tmpDir, "empty-manifest.txt")
            task.outputSharedLibsDir.set(emptyOut)
            task.cachedLibrariesManifestFile.set(emptyManifest)
            // Exclude stdlib temporarily by using an unrelated konanHome without stdlib
            val emptyKonanHome = File(tmpDir, "empty-konan").apply { mkdirs() }
            task.konanHomePath.set(emptyKonanHome.absolutePath)
            task.buildSharedLibraries()
            expect(emptyManifest.readText()).toBe("")

            // Full cache-hit execution for mingwX64, linuxX64, and macosArm64
            task.konanHomePath.set(konanHome.absolutePath)
            task.inputKlibs.from(irKlib)
            for ((rawTarget, normTarget) in listOf("mingwX64" to "mingw_x64", "linuxX64" to "linux_x64", "macosArm64" to "macos_arm64")) {
                task.konanTarget.set(rawTarget)
                val outDir = File(tmpDir, "out-$rawTarget")
                val facadeDir = File(tmpDir, "facade-$rawTarget")
                val manifestOut = File(tmpDir, "manifest-$rawTarget.txt")
                val stagingDir = File(tmpDir, "staging-$rawTarget")
                task.outputSharedLibsDir.set(outDir)
                task.facadeCacheRootDir.set(facadeDir)
                task.cachedLibrariesManifestFile.set(manifestOut)
                task.stagingDirectories.set(listOf(stagingDir.absolutePath))

                val plans = task.resolveBuildPlans()
                expect(plans.size).toBe(2)
                val directLibs = task.resolveConsumerDirectLinkLibraries(plans)
                expect(directLibs.size).toBe(2)

                val modeKey = "opt-false-dbg-true"
                val cacheRoot = File(gradleHome, "caches/jitdynamo-native-shared/${konanHome.name}/$normTarget/$modeKey")
                val klibHashes = mapOf(
                    "stdlib" to computeExpectedFingerprint(stdlibDir, normTarget),
                    "com.nexustools.jitdynamo:ir" to computeExpectedFingerprint(irKlib, normTarget)
                )
                for ((uName, hash) in klibHashes) {
                    val safeName = uName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val cKey = sha256Hex("$uName|$hash|$normTarget|$modeKey|v1").take(24)
                    val sDir = File(cacheRoot, "stageA/$safeName-$cKey").apply { mkdirs() }
                    File(sDir, "part.o").writeText("obj", Charsets.UTF_8)
                    File(sDir, ".jitdynamo-ready").writeText("ok\n", Charsets.UTF_8)
                }
                for (plan in plans) {
                    val planInputHashes = plan.uniqueNames.joinToString("|") { "$it:${klibHashes[it]}" }
                    val pKey = sha256Hex("$planInputHashes|$normTarget|$modeKey|stageB-v2").take(24)
                    val pDir = File(cacheRoot, "stageB/${plan.stem}-$pKey").apply { mkdirs() }
                    File(pDir, plan.sharedLibraryFileName).writeText("shared-lib-bytes-${plan.stem}", Charsets.UTF_8)
                    plan.importLibraryFileName?.let { File(pDir, it).writeText("implib-bytes-${plan.stem}", Charsets.UTF_8) }
                    File(pDir, ".jitdynamo-linked").writeText("ok\n", Charsets.UTF_8)
                }

                task.buildSharedLibraries()

                for (plan in plans) {
                    expect(File(outDir, plan.sharedLibraryFileName).isFile).toBe(true)
                    expect(File(stagingDir, plan.sharedLibraryFileName).isFile).toBe(true)
                    plan.importLibraryFileName?.let { imp ->
                        expect(File(outDir, imp).isFile).toBe(true)
                        expect(File(stagingDir, imp).exists()).toBe(false)
                    }
                }
                expect(manifestOut.readText()).toContain(irKlib.absolutePath)

                // Verify reusing an external Tier 0 klib (e.g. from KNode/GenericUI) omits duplicate klib builds
                val extLibsDir = File(tmpDir, "ext-klib-libs-$rawTarget").apply { mkdirs() }
                val extFacadesDir = File(tmpDir, "ext-klib-facades-$rawTarget").apply { mkdirs() }
                val stdlibFacade = File(extFacadesDir, "stdlib-cache").apply { mkdirs() }
                File(stdlibFacade, "part.o").writeText("obj", Charsets.UTF_8)
                val klibPlan = plans.first { it.stem == "klib" }
                File(extLibsDir, klibPlan.sharedLibraryFileName).writeText("ext-klib", Charsets.UTF_8)
                klibPlan.importLibraryFileName?.let { File(extLibsDir, it).writeText("ext-klib-imp", Charsets.UTF_8) }
                val extManifest = File(tmpDir, "ext-klib-manifest-$rawTarget.txt").apply {
                    writeText("${stdlibDir.absolutePath}=${stdlibFacade.absolutePath}\n", Charsets.UTF_8)
                }
                val extTask = project.tasks.register("testBuildSharedExt_$rawTarget", JitDynamoBuildNativeSharedLibsTask::class.java).get().apply {
                    konanTarget.set(rawTarget)
                    optimized.set(false)
                    konanHomePath.set(konanHome.absolutePath)
                    konanDataDirPath.set(konanData.absolutePath)
                    gradleUserHomePath.set(gradleHome.absolutePath)
                    inputKlibs.from(irKlib)
                    stagingDirectories.set(emptyList())
                    externalKlibSharedLibsDirPath.set(extLibsDir.absolutePath)
                    externalKlibFacadeCacheRootDirPath.set(extFacadesDir.absolutePath)
                    externalKlibCachedLibrariesManifestPath.set(extManifest.absolutePath)
                    outputSharedLibsDir.set(File(tmpDir, "out-ext-$rawTarget"))
                    facadeCacheRootDir.set(File(tmpDir, "facade-ext-$rawTarget"))
                    cachedLibrariesManifestFile.set(File(tmpDir, "manifest-ext-$rawTarget.txt"))
                }
                extTask.buildSharedLibraries()
                expect(File(tmpDir, "out-ext-$rawTarget/${klibPlan.sharedLibraryFileName}").exists()).toBe(false)
                val corePlan = plans.first { it.stem == "jitdynamo" }
                expect(File(tmpDir, "out-ext-$rawTarget/${corePlan.sharedLibraryFileName}").isFile).toBe(true)
                expect(File(tmpDir, "manifest-ext-$rawTarget.txt").readText().contains(stdlibDir.absolutePath)).toBe(false)
            }

            // Stage A miss when konanc binary is missing
            val freshGradleHome = File(tmpDir, "gradle-miss").apply { mkdirs() }
            task.gradleUserHomePath.set(freshGradleHome.absolutePath)
            task.konanTarget.set("linuxX64")
            expect {
                task.buildSharedLibraries()
            }.toThrow(GradleException::class)

            // Stage A script runs, produces no .o -> triggers Stage B "No compiled object/archive payloads"
            val isWin = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
            val binDir = File(konanHome, "bin").apply { mkdirs() }
            val konancFile = File(binDir, if (isWin) "konanc.bat" else "konanc")
            if (isWin) {
                konancFile.writeText("@echo off\r\nexit /b 0\r\n", Charsets.UTF_8)
            } else {
                konancFile.writeText("#!/bin/sh\nexit 0\n", Charsets.UTF_8)
                konancFile.setExecutable(true)
            }
            var exNoObjs: GradleException? = null
            try {
                task.buildSharedLibraries()
            } catch (e: GradleException) {
                exNoObjs = e
            }
            expect(exNoObjs).toBeNotNull()
            expect(exNoObjs!!.message!!).toContain("No compiled object/archive payloads")

            // Stage A script fails with exit=1 -> tests runProcess non-zero exit handling
            val failGradleHome = File(tmpDir, "gradle-stagea-fail").apply { mkdirs() }
            task.gradleUserHomePath.set(failGradleHome.absolutePath)
            if (isWin) {
                konancFile.writeText("@echo off\r\necho stageA boom\r\nexit /b 1\r\n", Charsets.UTF_8)
            } else {
                konancFile.writeText("#!/bin/sh\necho stageA boom\nexit 1\n", Charsets.UTF_8)
                konancFile.setExecutable(true)
            }
            var exStageA: GradleException? = null
            try {
                task.buildSharedLibraries()
            } catch (e: GradleException) {
                exStageA = e
            }
            expect(exStageA).toBeNotNull()
            expect(exStageA!!.message!!).toContain("failed (exit=1)")

            // Stage A script produces a dummy .o in -Xcache-directory -> Stage B runs linkPlanSharedLibrary
            // for linuxX64, mingwX64, and macosArm64 up to clang++ invocation
            val llvmBin = File(konanData, "dependencies/llvm-test/bin").apply { mkdirs() }
            val fakeClang = File(llvmBin, if (isWin) "clang++.exe" else "clang++")
            if (!isWin) {
                fakeClang.writeText("#!/bin/sh\necho clang fail\nexit 1\n", Charsets.UTF_8)
                fakeClang.setExecutable(true)
            }
            for (target in listOf("linuxX64", "mingwX64", "macosArm64")) {
                val stageBGradleHome = File(tmpDir, "gradle-stageb-$target").apply { mkdirs() }
                task.gradleUserHomePath.set(stageBGradleHome.absolutePath)
                task.konanTarget.set(target)
                if (isWin) {
                    konancFile.writeText(
                        "@echo off\r\nfor %%A in (%*) do (\r\n  echo %%A | findstr /B \"-Xcache-directory=\" >nul && (\r\n    for /f \"tokens=1,* delims==\" %%K in (\"%%~A\") do (\r\n      if not exist \"%%~L\" mkdir \"%%~L\"\r\n      echo obj>\"%%~L\\unit.o\"\r\n    )\r\n  )\r\n)\r\nexit /b 0\r\n",
                        Charsets.UTF_8
                    )
                } else {
                    konancFile.writeText(
                        "#!/bin/sh\nfor arg in \"\$@\"; do\n  case \"\$arg\" in\n    -Xcache-directory=*)\n      dir=\"\${arg#-Xcache-directory=}\"\n      mkdir -p \"\$dir\"\n      echo obj > \"\$dir/unit.o\"\n      ;;\n  esac\ndone\nexit 0\n",
                        Charsets.UTF_8
                    )
                    konancFile.setExecutable(true)
                }
                expect {
                    task.buildSharedLibraries()
                }.toThrow()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("nativeSharedLinkHookConfiguresDesktopTargetsAndSkipsIosOnEvaluate") {
        val tmpDir = Files.createTempDirectory("jitdynamo-hook-test").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            project.pluginManager.apply("com.nexustools.jitdynamo")

            val kmp = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kmp.mingwX64 { binaries.executable() }
            kmp.linuxX64 { binaries.executable() }
            kmp.macosArm64 { binaries.executable() }
            kmp.iosArm64 { binaries.framework() }

            (project as ProjectInternal).evaluate()

            expect(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugExecutableMingwX64")).toBeNotNull()
            expect(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugExecutableLinuxX64")).toBeNotNull()
            expect(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugExecutableMacosArm64")).toBeNotNull()
            expect(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugFrameworkIosArm64")).toBeNull()

            // Exercise linkTask doFirst & doLast callbacks with synthetic shared libs and manifest
            val sharedTask = project.tasks.getByName("buildJitDynamoSharedLibsForLinkDebugExecutableMingwX64")
                as JitDynamoBuildNativeSharedLibsTask
            val libsDir = sharedTask.outputSharedLibsDir.get().asFile.apply { mkdirs() }
            File(libsDir, "jitdynamo.dll").writeText("dll", Charsets.UTF_8)
            File(libsDir, "jitdynamo.dll.a").writeText("implib", Charsets.UTF_8)
            val manifest = sharedTask.cachedLibrariesManifestFile.get().asFile.apply {
                parentFile?.mkdirs()
                writeText("a.klib=a-cache\n", Charsets.UTF_8)
            }

            val linkTask = project.tasks.getByName("linkDebugExecutableMingwX64") as KotlinNativeLink
            val destDir = linkTask.destinationDirectory.get().asFile.apply { mkdirs() }
            linkTask.actions.last().execute(linkTask)

            val freeArgs = linkTask.toolOptions.freeCompilerArgs.get()
            expect(freeArgs.contains("-Xcached-library=a.klib=a-cache")).toBe(true)
            expect(freeArgs.any { it.endsWith("jitdynamo.dll.a") }).toBe(true)
            expect(File(destDir, "jitdynamo.dll").isFile).toBe(true)
            expect(File(destDir, "jitdynamo.dll.a").exists()).toBe(false)
            expect(manifest.isFile).toBe(true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("transpileTaskHandlesKotlinOnlyJavaOnlyAndEmptyProviders") {
        val tmpDir = Files.createTempDirectory("jitdynamo-transpile-test").toFile()
        try {
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            File(srcDir, "ModA.dsl").writeText("a", Charsets.UTF_8)
            File(srcDir, "Ignored.txt").writeText("b", Charsets.UTF_8)

            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            project.pluginManager.apply("com.nexustools.jitdynamo")
            val ext = project.extensions.getByType(JitDynamoExtension::class.java)
            val task = project.tasks.getByName(JitDynamoGradlePlugin.TASK_TRANSPILE) as JitDynamoTranspileTask

            // No providers -> early return
            task.transpile()

            val provider = object : JitDynamoFrontendProvider {
                override val id: String = "cov-dsl"
                override val fileExtensions: Set<String> = setOf(".dsl")
                override fun parseAndLower(file: File, basePackage: String): DynamoModule {
                    val fn = DynamoIrBuilder("fn", "fn", returnType = DynamoType.I32).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.I32)
                        constI32(r0, 1)
                        ret(r0)
                    }.build()
                    return DynamoModule(file.nameWithoutExtension, basePackage, functions = listOf(fn))
                }
            }
            ext.frontendProviders.add(provider)
            ext.sourceDirs.from(srcDir, File(tmpDir, "missing-dir"))
            ext.wrapperMode.set(DynamoWrapperMode.STANDALONE_AOT)

            ext.targetLanguage.set("kotlin")
            task.transpile()
            expect(File(task.outputDir.get().asFile, "kotlin/com/example/generated/ModAModule.kt").isFile).toBe(true)
            expect(File(task.outputDir.get().asFile, "java/com/example/generated/ModAModule.java").exists()).toBe(false)

            ext.targetLanguage.set("java")
            task.transpile()
            expect(File(task.outputDir.get().asFile, "java/com/example/generated/ModAModule.java").isFile).toBe(true)
            expect(File(task.outputDir.get().asFile, "kotlin/com/example/generated/ModAModule.kt").exists()).toBe(false)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("wave2LibraryFrontendSpiO3JarPackagingBridgeAndAutoWiringWork") {
        val tmpDir = Files.createTempDirectory("jitdynamo-w2-gradle").toFile()
        try {
            val pkgDir = File(tmpDir, "pkg-lib").apply { mkdirs() }
            File(pkgDir, "package.json").writeText("""{"name":"demo-pkg"}""", Charsets.UTF_8)
            File(pkgDir, "index.ts").writeText("export const X = 1;", Charsets.UTF_8)

            val libProvider = object : JitDynamoLibraryFrontendProvider {
                override val id: String = "mock-pkg"
                override val manifestFileNames: Set<String> = setOf("package.json")
                override val fileExtensions: Set<String> = setOf(".ts")
                override fun compileLibrary(rootDir: File, basePackage: String): List<DynamoModule> {
                    val addFn = DynamoIrBuilder(
                        id = "addOne",
                        name = "addOne",
                        params = listOf(DynamoParamDecl("x", DynamoType.I32)),
                        returnType = DynamoType.I32
                    ).apply {
                        createBlock("entry")
                        val rX = allocReg(DynamoType.I32)
                        val r1 = allocReg(DynamoType.I32)
                        val rOut = allocReg(DynamoType.I32)
                        loadParam(rX, 0)
                        constI32(r1, 1)
                        addI64(rOut, rX, r1)
                        ret(rOut)
                    }.build()
                    val unexported = DynamoIrBuilder("deadHelper", "deadHelper", returnType = DynamoType.Void, isExported = false).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                    return listOf(
                        DynamoModule(
                            name = "DemoPkg",
                            packageName = basePackage,
                            functions = listOf(addFn, unexported),
                            constants = mapOf("API_VER" to 2),
                            namespaces = listOf(DynamoNamespaceDecl("Sub"))
                        )
                    )
                }
            }
            expect(libProvider.canCompileDirectory(pkgDir)).toBe(true)
            expect(libProvider.canCompileDirectory(File(tmpDir, "missing"))).toBe(false)

            // Extension default optimization level is O3
            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            project.pluginManager.apply("com.nexustools.jitdynamo")
            val ext = project.extensions.getByType(JitDynamoExtension::class.java)
            expect(ext.optimizationLevel.get()).toBe(DynamoOptimizationLevel.O3)
            expect(ext.emitGenericUiBridge.get()).toBe(true)
            expect(ext.autoWireSourceSets.get()).toBe(true)

            ext.basePackage.set("com.example.w2lib")
            ext.sourceDirs.from(pkgDir)
            ext.libraryFrontendProviders.add(libProvider)
            ext.targetLanguage.set("all")
            ext.wrapperMode.set(DynamoWrapperMode.COMPILED_BACKED)
            val jarOut = File(tmpDir, "out/demo-lib.jar")
            ext.jarOutputFile.set(jarOut)

            (project as ProjectInternal).evaluate()

            val kmp = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            val commonMainSrcDirs = kmp.sourceSets.getByName("commonMain").kotlin.srcDirs
            expect(commonMainSrcDirs.any { it.invariantSeparatorsPath.endsWith("generated/sources/jitdynamo/kotlin") }).toBe(true)

            val task = project.tasks.getByName(JitDynamoGradlePlugin.TASK_TRANSPILE) as JitDynamoTranspileTask
            task.transpile()

            val outRoot = task.outputDir.get().asFile
            val ktBridge = File(outRoot, "kotlin/com/example/w2lib/DemoPkgBridge.kt")
            expect(ktBridge.isFile).toBe(true)
            val bridgeSrc = ktBridge.readText(Charsets.UTF_8)
            expect(bridgeSrc).toContain("Pair<String, Any>")
            expect(bridgeSrc).toContain("@kotlin.jvm.JvmStatic")
            expect(bridgeSrc).toContain("fun toPair(")
            expect(bridgeSrc).toContain("DemoPkgRuntime.shared")
            expect(bridgeSrc.contains("deadHelper")).toBe(false)

            val ktModule = File(outRoot, "kotlin/com/example/w2lib/DemoPkgModule.kt")
            expect(ktModule.isFile).toBe(true)
            expect(ktModule.readText(Charsets.UTF_8).contains("deadHelper")).toBe(false)

            // JAR output verification
            expect(jarOut.isFile).toBe(true)
            JarFile(jarOut).use { jf ->
                expect(jf.getEntry("com/example/w2lib/DemoPkgRuntime.class")).toBeNotNull()
                expect(jf.getEntry("com/example/w2lib/DemoPkgModule.class")).toBeNotNull()
                expect(jf.manifest).toBeNotNull()
            }

            // O0 keeps deadHelper in STANDALONE_AOT, whereas O3 DCE prunes it
            ext.targetLanguage.set("kotlin")
            ext.wrapperMode.set(DynamoWrapperMode.STANDALONE_AOT)
            ext.emitJar.set(false)
            ext.optimizationLevel.set(DynamoOptimizationLevel.O0)
            task.transpile()
            expect(ktModule.readText(Charsets.UTF_8)).toContain("fun deadHelper(")

            // Standalone AOT bridge verification
            expect(ktBridge.isFile).toBe(true)
            expect(ktBridge.readText(Charsets.UTF_8)).toContain("fun toPair(")

            // Java plugin auto-wiring check
            val javaProject = ProjectBuilder.builder().withProjectDir(File(tmpDir, "java-proj").apply { mkdirs() }).build()
            javaProject.pluginManager.apply("java")
            javaProject.pluginManager.apply("com.nexustools.jitdynamo")
            val javaExt = javaProject.extensions.getByType(JitDynamoExtension::class.java)
            javaExt.targetLanguage.set("java")
            (javaProject as ProjectInternal).evaluate()
            val javaSets = javaProject.extensions.getByType(SourceSetContainer::class.java)
            expect(javaSets.getByName("main").java.srcDirs.any { it.invariantSeparatorsPath.endsWith("generated/sources/jitdynamo/java") }).toBe(true)

            // Jar packager negative error paths
            expect {
                JitDynamoJarPackager().packageJavaDirectoryToJar(File(tmpDir, "no-such-dir"), jarOut)
            }.toThrow(GradleException::class)
            val emptyJavaDir = File(tmpDir, "empty-java").apply { mkdirs() }
            expect {
                JitDynamoJarPackager().packageJavaDirectoryToJar(emptyJavaDir, jarOut)
            }.toThrow(GradleException::class)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("nativeSharedLinkHookPreservesExistingActionsDeduplicatesAndOrdersSplitLibs") {
        val tmpDir = Files.createTempDirectory("jitdynamo-w2-hook").toFile()
        try {
            val extraStage = File(tmpDir, "extra-stage")
            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            project.pluginManager.apply("com.nexustools.jitdynamo")

            val ext = project.extensions.getByType(JitDynamoExtension::class.java)
            ext.nativeSharedLibStagingDirs.add(extraStage.absolutePath)

            val kmp = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kmp.mingwX64 { binaries.executable() }

            var customBeforeRan = false
            val customAction = Action<Task> { customBeforeRan = true }
            project.tasks.withType(KotlinNativeLink::class.java).configureEach {
                doFirst(customAction)
            }

            (project as ProjectInternal).evaluate()

            val linkTask = project.tasks.getByName("linkDebugExecutableMingwX64") as KotlinNativeLink
            val sharedTask = project.tasks.getByName("buildJitDynamoSharedLibsForLinkDebugExecutableMingwX64")
                as JitDynamoBuildNativeSharedLibsTask
            val libsDir = sharedTask.outputSharedLibsDir.get().asFile.apply { mkdirs() }
            File(libsDir, "klib.dll").writeText("klib", Charsets.UTF_8)
            File(libsDir, "klib.dll.a").writeText("klib-imp", Charsets.UTF_8)
            File(libsDir, "jitdynamo.dll").writeText("core", Charsets.UTF_8)
            File(libsDir, "jitdynamo.dll.a").writeText("core-imp", Charsets.UTF_8)
            File(libsDir, "jitdynamo-frontend-njs.dll").writeText("njs", Charsets.UTF_8)
            File(libsDir, "jitdynamo-frontend-njs.dll.a").writeText("njs-imp", Charsets.UTF_8)
            val aKlibPath = File(tmpDir, "a.klib").absolutePath
            val manifest = sharedTask.cachedLibrariesManifestFile.get().asFile.apply {
                parentFile?.mkdirs()
                writeText("$aKlibPath=a-cache-dup\nb.klib=b-cache\n", Charsets.UTF_8)
            }
            linkTask.toolOptions.freeCompilerArgs.add("-Xcached-library=$aKlibPath=a-cache-sibling")

            val destDir = linkTask.destinationDirectory.get().asFile.apply { mkdirs() }
            // Execute user's customBefore (actions[0]) and hook's doLast (actions.last()),
            // while CommandLineArgumentProvider supplies lazy freeCompilerArgs without doFirst mutation.
            linkTask.actions.first().execute(linkTask)
            linkTask.actions.last().execute(linkTask)
            expect(linkTask.actions.size >= 3).toBe(true)

            val freeArgs = linkTask.toolOptions.freeCompilerArgs.get()
            expect(freeArgs.contains("-Xcached-library=$aKlibPath=a-cache-sibling")).toBe(true)
            expect(freeArgs.contains("-Xcached-library=b.klib=b-cache")).toBe(true)
            val linkerTargets = freeArgs.windowed(2).filter { it[0] == "-linker-option" }.map { it[1] }
            expect(linkerTargets.size).toBe(3)
            expect(File(linkerTargets[0]).name).toBe("klib.dll.a")
            expect(File(linkerTargets[1]).name).toBe("jitdynamo.dll.a")
            expect(File(linkerTargets[2]).name).toBe("jitdynamo-frontend-njs.dll.a")

            val deduped = JitDynamoNativeSharedLinkHook().buildDeduplicatedCompilerArgs(
                existingArgs = listOf("-Xcached-library=$aKlibPath=a-cache-sibling"),
                cachedEntries = listOf("$aKlibPath=a-cache-dup", "b.klib=b-cache"),
                linkFiles = listOf(
                    File(libsDir, "klib.dll.a"),
                    File(libsDir, "jitdynamo.dll.a")
                )
            )
            expect(deduped.any { it.startsWith("-Xcached-library=$aKlibPath=") }).toBe(false)
            expect(deduped.contains("-Xcached-library=b.klib=b-cache")).toBe(true)

            // Staged in both executable destDir and configured extra staging dir
            expect(File(destDir, "klib.dll").isFile).toBe(true)
            expect(File(destDir, "jitdynamo.dll").isFile).toBe(true)
            expect(File(destDir, "jitdynamo-frontend-njs.dll").isFile).toBe(true)
            expect(File(destDir, "jitdynamo.dll.a").exists()).toBe(false)
            expect(File(extraStage, "klib.dll").isFile).toBe(true)
            expect(File(extraStage, "jitdynamo.dll").isFile).toBe(true)
            expect(File(extraStage, "jitdynamo-frontend-njs.dll").isFile).toBe(true)
            expect(manifest.isFile).toBe(true)
            expect(customBeforeRan).toBe(true)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("typedSharedKlibProviderSpiNumericalLlvmSortCacheLocksAndLazySourceDirsWork") {
        val tmpDir = Files.createTempDirectory("jitdynamo-spi-llvm-test").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            project.pluginManager.apply("com.nexustools.jitdynamo")

            // M7: sourceDirs must not be realized eagerly during evaluation
            var sourceDirProviderEvaluated = false
            val ext = project.extensions.getByType(JitDynamoExtension::class.java)
            ext.sourceDirs.from(project.files(project.provider {
                sourceDirProviderEvaluated = true
                emptyList<File>()
            }))

            val kmp = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kmp.mingwX64 { binaries.executable() }

            val lowTask = project.tasks.register("customLowProvider")
            val lowOut = project.layout.buildDirectory.dir("low/libs")
            val highTask = project.tasks.register("customHighProvider")
            val highOut = project.layout.buildDirectory.dir("high/libs")
            val highFacades = project.layout.buildDirectory.dir("high/facades")
            val highManifest = project.layout.buildDirectory.file("high/cached-libraries.txt")

            project.extensions.extraProperties.set(
                JitDynamoSharedKlibProvider.EXTRA_KEY,
                listOf(
                    mapOf(
                        "priority" to 1,
                        "task" to lowTask,
                        "outputSharedLibsDir" to lowOut
                    ),
                    JitDynamoSharedKlibProvider(
                        priority = 10,
                        task = highTask,
                        outputSharedLibsDir = highOut,
                        facadeCacheRootDir = highFacades,
                        cachedLibrariesManifestFile = highManifest,
                        linkTaskName = "linkDebugExecutableMingwX64"
                    )
                )
            )

            (project as ProjectInternal).evaluate()
            expect(sourceDirProviderEvaluated).toBe(false)

            val sharedTask = project.tasks.getByName("buildJitDynamoSharedLibsForLinkDebugExecutableMingwX64")
                as JitDynamoBuildNativeSharedLibsTask
            expect(sharedTask.externalKlibSharedLibsDirPath.get()).toBe(highOut.get().asFile.absolutePath)
            expect(sharedTask.externalKlibFacadeCacheRootDirPath.get()).toBe(highFacades.get().asFile.absolutePath)
            expect(sharedTask.externalKlibCachedLibrariesManifestPath.get()).toBe(highManifest.get().asFile.absolutePath)

            // Numerical LLVM directory sorting (19 > 9, build 102 > build 97)
            val sorted = sharedTask.sortLlvmDirectoriesNumerically(
                listOf(
                    File(tmpDir, "llvm-9-linux"),
                    File(tmpDir, "llvm-21-aarch64-macos-essentials-97"),
                    File(tmpDir, "llvm-19-linux"),
                    File(tmpDir, "llvm-21-aarch64-macos-essentials-102")
                )
            )
            expect(sorted.map { it.name }).toEqual(
                listOf(
                    "llvm-21-aarch64-macos-essentials-102",
                    "llvm-21-aarch64-macos-essentials-97",
                    "llvm-19-linux",
                    "llvm-9-linux"
                )
            )

            // konan.properties llvmHome.<hostTarget> with $var indirection takes precedence
            val isWin = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
            val osName = System.getProperty("os.name").lowercase(Locale.ROOT)
            val osArch = System.getProperty("os.arch").lowercase(Locale.ROOT)
            val isArm64 = osArch == "aarch64" || osArch == "arm64"
            val hostKey = when {
                osName.contains("win") -> if (isArm64) "mingw_arm64" else "mingw_x64"
                osName.contains("mac") || osName.contains("darwin") -> if (isArm64) "macos_arm64" else "macos_x64"
                else -> if (isArm64) "linux_arm64" else "linux_x64"
            }
            val exeName = if (isWin) "clang++.exe" else "clang++"
            val konanHome = File(tmpDir, "konan-home").apply { mkdirs() }
            val konanData = File(tmpDir, "konan-data").apply { mkdirs() }
            val propLlvm = File(konanData, "dependencies/llvm-21-custom/bin/$exeName").apply {
                parentFile.mkdirs()
                writeText("fake", Charsets.UTF_8)
            }
            File(konanData, "dependencies/llvm-999-fallback/bin/$exeName").apply {
                parentFile.mkdirs()
                writeText("fake", Charsets.UTF_8)
            }
            val props = java.util.Properties().apply {
                setProperty("llvmHome.$hostKey", "\$llvm.$hostKey.user")
                setProperty("llvm.$hostKey.user", "llvm-21-custom")
            }
            expect(sharedTask.resolveClangPlusPlus(konanData, konanHome, props).absolutePath)
                .toBe(propLlvm.absolutePath)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
