package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JitDynamoGradlePluginCoverageTest {
    private fun createZipKlib(targetFile: File, manifestText: String, entryPath: String = "default/manifest") {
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

    private fun computeExpectedFingerprint(klibLocation: File, target: String): String {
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

    private fun sha256Hex(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun klibManifestInfoParsesArchivesDirectoriesLinkerOptsAndFailures() {
        val tmpDir = Files.createTempDirectory("jitdynamo-klib-test").toFile()
        try {
            assertNull(JitDynamoKlibManifestInfo.readOrNull(File(tmpDir, "missing.klib")))
            val nonKlib = File(tmpDir, "plain.txt").apply { writeText("hi", Charsets.UTF_8) }
            assertNull(JitDynamoKlibManifestInfo.readOrNull(nonKlib))

            val corruptKlib = File(tmpDir, "bad.klib").apply { writeText("not-a-zip", Charsets.UTF_8) }
            assertNull(JitDynamoKlibManifestInfo.readOrNull(corruptKlib))

            assertFailsWith<GradleException> {
                JitDynamoKlibManifestInfo.readFrom(File(tmpDir, "absent.klib"))
            }
            val emptyDir = File(tmpDir, "empty-dir").apply { mkdirs() }
            assertNull(JitDynamoKlibManifestInfo.readOrNull(emptyDir))
            assertFailsWith<GradleException> {
                JitDynamoKlibManifestInfo.readFrom(emptyDir)
            }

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
            assertEquals("com.nexustools.jitdynamo:ir", parsedZip.uniqueName)
            assertEquals("jitdynamo-ir", parsedZip.libraryShortName)
            assertEquals(listOf("stdlib", "org.jetbrains.kotlin.native.platform.posix"), parsedZip.depends)
            assertEquals(listOf("mingw_x64", "linux_x64"), parsedZip.targets)
            assertTrue(parsedZip.isInterop)
            assertTrue(parsedZip.linkerOpts.contains("path with spaces") || parsedZip.linkerOpts.any { it.contains("path with spaces") })
            assertTrue(parsedZip.linkerOpts.contains("-lkernel32"))
            assertTrue(parsedZip.linkerOpts.contains("quoted arg"))

            // Unpacked directory with root manifest and missing unique_name fallback
            val unpackedDir = File(tmpDir, "unpacked-fallback").apply { mkdirs() }
            File(unpackedDir, "manifest").writeText("targets=linux_x64\n", Charsets.UTF_8)
            val parsedDir = JitDynamoKlibManifestInfo.readFrom(unpackedDir, "linuxX64")
            assertEquals("unpacked-fallback", parsedDir.uniqueName)
            assertEquals(listOf("linux_x64"), parsedDir.targets)
            assertFalse(parsedDir.isInterop)

            assertEquals(emptyList(), JitDynamoKlibManifestInfo.splitWhitespaceTokens("   "))
            assertEquals(emptyList(), JitDynamoKlibManifestInfo.splitShellTokens(null))
            assertEquals(listOf("a b", "c\\d"), JitDynamoKlibManifestInfo.splitShellTokens("\"a b\" c\\\\d"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun catalogHandlesPlatformResolutionDeduplicationCyclesAndTargetVariants() {
        val tmpDir = Files.createTempDirectory("jitdynamo-cat-test").toFile()
        try {
            val catalog = JitDynamoNativeSharedLibraryCatalog()

            // Non-desktop target yields empty shared libs
            assertTrue(catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("mingwX64"), "iosArm64").isEmpty())
            assertTrue(catalog.planSharedLibraries(emptyList(), "mingwX64").isEmpty())

            // Unrelated klib returns null group
            val unrelated = JitDynamoKlibManifestInfo(File("other.klib"), "org.other:lib")
            assertNull(catalog.classifyKlibGroup(unrelated, "mingwX64"))
            assertTrue(catalog.planSharedLibraries(listOf(unrelated), "mingwX64").isEmpty())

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
            assertEquals(3, plans.size)
            assertEquals("jitdynamo.dll", plans[0].sharedLibraryFileName)
            assertTrue("org.jetbrains.kotlin.native.platform.base" in plans[0].uniqueNames)
            assertTrue("org.jetbrains.kotlin.native.platform.posix" in plans[0].uniqueNames)
            assertEquals(
                setOf("jitdynamo-frontend-php-core.dll", "jitdynamo-frontend-custom.dll"),
                setOf(plans[1].sharedLibraryFileName, plans[2].sharedLibraryFileName)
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
            assertFailsWith<GradleException> {
                catalog.planSharedLibraries(listOf(cycA, cycB), "linuxX64")
            }

            // Target packaging edge cases
            assertEquals(JitDynamoPackagingKind.SINGLE_JAR, catalog.planTargetPackaging("desktopJvm").kind)
            assertEquals(JitDynamoPackagingKind.SINGLE_IOS_FRAMEWORK, catalog.planTargetPackaging("iosSimulatorArm64").kind)
            assertEquals(JitDynamoPackagingKind.SINGLE_WEB_BUNDLE, catalog.planTargetPackaging("js").kind)
            assertEquals(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS, catalog.planTargetPackaging("linuxX64").kind)
            assertEquals(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS, catalog.planTargetPackaging("macosArm64").kind)
            assertFailsWith<GradleException> {
                catalog.planTargetPackaging("unknownTarget")
            }

            assertEquals("a_b", JitDynamoNativeSharedLibraryCatalog.cacheStem("a:b"))
            assertEquals("ios_arm64", JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("iosArm64"))
            assertEquals("ios_simulator_arm64", JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("iosSimulatorArm64"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun buildNativeSharedLibsTaskCoversPlanningValidationCacheHitAndStageAFailure() {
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
            assertFailsWith<GradleException> { task.buildSharedLibraries() }

            task.konanTarget.set("mingwX64")
            assertFailsWith<GradleException> { task.buildSharedLibraries() }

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
            assertEquals("", emptyManifest.readText())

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
                assertEquals(1, plans.size)
                val directLibs = task.resolveConsumerDirectLinkLibraries(plans)
                assertEquals(1, directLibs.size)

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
                val plan = plans.single()
                val planInputHashes = plan.uniqueNames.joinToString("|") { "$it:${klibHashes[it]}" }
                val pKey = sha256Hex("$planInputHashes|$normTarget|$modeKey|stageB-v1").take(24)
                val pDir = File(cacheRoot, "stageB/${plan.stem}-$pKey").apply { mkdirs() }
                File(pDir, plan.sharedLibraryFileName).writeText("shared-lib-bytes", Charsets.UTF_8)
                plan.importLibraryFileName?.let { File(pDir, it).writeText("implib-bytes", Charsets.UTF_8) }
                File(pDir, ".jitdynamo-linked").writeText("ok\n", Charsets.UTF_8)

                task.buildSharedLibraries()

                assertTrue(File(outDir, plan.sharedLibraryFileName).isFile)
                assertTrue(File(stagingDir, plan.sharedLibraryFileName).isFile)
                plan.importLibraryFileName?.let { imp ->
                    assertTrue(File(outDir, imp).isFile)
                    assertFalse(File(stagingDir, imp).exists())
                }
                assertTrue(manifestOut.readText().contains(irKlib.absolutePath))
            }

            // Stage A miss when konanc binary is missing
            val freshGradleHome = File(tmpDir, "gradle-miss").apply { mkdirs() }
            task.gradleUserHomePath.set(freshGradleHome.absolutePath)
            task.konanTarget.set("linuxX64")
            assertFailsWith<GradleException> {
                task.buildSharedLibraries()
            }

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
            val exNoObjs = assertFailsWith<GradleException> {
                task.buildSharedLibraries()
            }
            assertTrue(exNoObjs.message!!.contains("No compiled object/archive payloads"))

            // Stage A script fails with exit=1 -> tests runProcess non-zero exit handling
            val failGradleHome = File(tmpDir, "gradle-stagea-fail").apply { mkdirs() }
            task.gradleUserHomePath.set(failGradleHome.absolutePath)
            if (isWin) {
                konancFile.writeText("@echo off\r\necho stageA boom\r\nexit /b 1\r\n", Charsets.UTF_8)
            } else {
                konancFile.writeText("#!/bin/sh\necho stageA boom\nexit 1\n", Charsets.UTF_8)
                konancFile.setExecutable(true)
            }
            val exStageA = assertFailsWith<GradleException> {
                task.buildSharedLibraries()
            }
            assertTrue(exStageA.message!!.contains("failed (exit=1)"))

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
                assertFailsWith<Throwable> {
                    task.buildSharedLibraries()
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun nativeSharedLinkHookConfiguresDesktopTargetsAndSkipsIosOnEvaluate() {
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

            assertNotNull(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugExecutableMingwX64"))
            assertNotNull(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugExecutableLinuxX64"))
            assertNotNull(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugExecutableMacosArm64"))
            assertNull(project.tasks.findByName("buildJitDynamoSharedLibsForLinkDebugFrameworkIosArm64"))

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
            linkTask.actions.first().execute(linkTask)
            linkTask.actions.last().execute(linkTask)

            val freeArgs = linkTask.toolOptions.freeCompilerArgs.get()
            assertTrue(freeArgs.contains("-Xcached-library=a.klib=a-cache"))
            assertTrue(freeArgs.any { it.endsWith("jitdynamo.dll.a") })
            assertTrue(File(destDir, "jitdynamo.dll").isFile)
            assertFalse(File(destDir, "jitdynamo.dll.a").exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun transpileTaskHandlesKotlinOnlyJavaOnlyAndEmptyProviders() {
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
            assertTrue(File(task.outputDir.get().asFile, "kotlin/com/example/generated/ModAModule.kt").isFile)
            assertFalse(File(task.outputDir.get().asFile, "java/com/example/generated/ModAModule.java").exists())

            ext.targetLanguage.set("java")
            task.transpile()
            assertTrue(File(task.outputDir.get().asFile, "java/com/example/generated/ModAModule.java").isFile)
            assertFalse(File(task.outputDir.get().asFile, "kotlin/com/example/generated/ModAModule.kt").exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun wave2LibraryFrontendSpiO3JarPackagingBridgeAndAutoWiringWork() {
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
            assertTrue(libProvider.canCompileDirectory(pkgDir))
            assertFalse(libProvider.canCompileDirectory(File(tmpDir, "missing")))

            // Extension default optimization level is O3
            val project = ProjectBuilder.builder().withProjectDir(tmpDir).build()
            project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
            project.pluginManager.apply("com.nexustools.jitdynamo")
            val ext = project.extensions.getByType(JitDynamoExtension::class.java)
            assertEquals(DynamoOptimizationLevel.O3, ext.optimizationLevel.get())
            assertTrue(ext.emitGenericUiBridge.get())
            assertTrue(ext.autoWireSourceSets.get())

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
            assertTrue(commonMainSrcDirs.any { it.invariantSeparatorsPath.endsWith("generated/sources/jitdynamo/kotlin") })

            val task = project.tasks.getByName(JitDynamoGradlePlugin.TASK_TRANSPILE) as JitDynamoTranspileTask
            task.transpile()

            val outRoot = task.outputDir.get().asFile
            val ktBridge = File(outRoot, "kotlin/com/example/w2lib/DemoPkgBridge.kt")
            assertTrue(ktBridge.isFile)
            val bridgeSrc = ktBridge.readText(Charsets.UTF_8)
            assertTrue(bridgeSrc.contains("Pair<String, Any>"))
            assertTrue(bridgeSrc.contains("@kotlin.jvm.JvmStatic"))
            assertTrue(bridgeSrc.contains("fun toPair("))
            assertTrue(bridgeSrc.contains("DemoPkgRuntime.shared"))
            assertFalse(bridgeSrc.contains("deadHelper"))

            val ktModule = File(outRoot, "kotlin/com/example/w2lib/DemoPkgModule.kt")
            assertTrue(ktModule.isFile)
            assertFalse(ktModule.readText(Charsets.UTF_8).contains("deadHelper"))

            // JAR output verification
            assertTrue(jarOut.isFile)
            JarFile(jarOut).use { jf ->
                assertNotNull(jf.getEntry("com/example/w2lib/DemoPkgRuntime.class"))
                assertNotNull(jf.getEntry("com/example/w2lib/DemoPkgModule.class"))
                assertNotNull(jf.manifest)
            }

            // O0 keeps deadHelper in STANDALONE_AOT, whereas O3 DCE prunes it
            ext.targetLanguage.set("kotlin")
            ext.wrapperMode.set(DynamoWrapperMode.STANDALONE_AOT)
            ext.emitJar.set(false)
            ext.optimizationLevel.set(DynamoOptimizationLevel.O0)
            task.transpile()
            assertTrue(ktModule.readText(Charsets.UTF_8).contains("fun deadHelper("))

            // Standalone AOT bridge verification
            assertTrue(ktBridge.isFile)
            assertTrue(ktBridge.readText(Charsets.UTF_8).contains("fun toPair("))

            // Java plugin auto-wiring check
            val javaProject = ProjectBuilder.builder().withProjectDir(File(tmpDir, "java-proj").apply { mkdirs() }).build()
            javaProject.pluginManager.apply("java")
            javaProject.pluginManager.apply("com.nexustools.jitdynamo")
            val javaExt = javaProject.extensions.getByType(JitDynamoExtension::class.java)
            javaExt.targetLanguage.set("java")
            (javaProject as ProjectInternal).evaluate()
            val javaSets = javaProject.extensions.getByType(SourceSetContainer::class.java)
            assertTrue(javaSets.getByName("main").java.srcDirs.any { it.invariantSeparatorsPath.endsWith("generated/sources/jitdynamo/java") })

            // Jar packager negative error paths
            assertFailsWith<GradleException> {
                JitDynamoJarPackager().packageJavaDirectoryToJar(File(tmpDir, "no-such-dir"), jarOut)
            }
            val emptyJavaDir = File(tmpDir, "empty-java").apply { mkdirs() }
            assertFailsWith<GradleException> {
                JitDynamoJarPackager().packageJavaDirectoryToJar(emptyJavaDir, jarOut)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun nativeSharedLinkHookPreservesExistingActionsDeduplicatesAndOrdersSplitLibs() {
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
            File(libsDir, "jitdynamo.dll").writeText("core", Charsets.UTF_8)
            File(libsDir, "jitdynamo.dll.a").writeText("core-imp", Charsets.UTF_8)
            File(libsDir, "jitdynamo-frontend-njs.dll").writeText("njs", Charsets.UTF_8)
            File(libsDir, "jitdynamo-frontend-njs.dll.a").writeText("njs-imp", Charsets.UTF_8)
            val manifest = sharedTask.cachedLibrariesManifestFile.get().asFile.apply {
                parentFile?.mkdirs()
                writeText("a.klib=a-cache\n", Charsets.UTF_8)
            }

            val destDir = linkTask.destinationDirectory.get().asFile.apply { mkdirs() }
            // Execute our doFirst hook twice to verify deduplication, and our doLast hook without clobbering existing actions
            linkTask.actions.first().execute(linkTask)
            linkTask.actions.first().execute(linkTask)
            linkTask.actions.last().execute(linkTask)
            assertTrue(linkTask.actions.size >= 3)
            linkTask.actions[1].execute(linkTask) // user's customBefore action preserved right after hook's doFirst!

            val freeArgs = linkTask.toolOptions.freeCompilerArgs.get()
            assertEquals(1, freeArgs.count { it == "-Xcached-library=a.klib=a-cache" })
            val linkerTargets = freeArgs.windowed(2).filter { it[0] == "-linker-option" }.map { it[1] }
            assertEquals(2, linkerTargets.size)
            assertTrue(File(linkerTargets[0]).name == "jitdynamo.dll.a", "Core must link before frontend: $linkerTargets")
            assertTrue(File(linkerTargets[1]).name == "jitdynamo-frontend-njs.dll.a")

            // Staged in both executable destDir and configured extra staging dir
            assertTrue(File(destDir, "jitdynamo.dll").isFile)
            assertTrue(File(destDir, "jitdynamo-frontend-njs.dll").isFile)
            assertFalse(File(destDir, "jitdynamo.dll.a").exists())
            assertTrue(File(extraStage, "jitdynamo.dll").isFile)
            assertTrue(File(extraStage, "jitdynamo-frontend-njs.dll").isFile)
            assertTrue(manifest.isFile)
            assertTrue(customBeforeRan)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
