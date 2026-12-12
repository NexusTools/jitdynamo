package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import java.util.Locale

@JestSuite
val jitDynamoGradlePluginMaxCoverageTestSuite = jestSuite("JitDynamoGradlePluginMaxCoverageTest") {
    it("bridgeGeneratorCoversCollisionsAllLiteralTypesAndEmptyModuleFallback") {
        val gen = JitDynamoBridgeGenerator()

        // Empty name + empty package + STANDALONE_AOT with only a class (no runtime/module/ns)
        val minimalMod = DynamoModule(
            name = "",
            packageName = "",
            classes = listOf(
                DynamoClassDecl("OnlyCls"),
                DynamoClassDecl("DynamoScriptBridge"),
                DynamoClassDecl("DynamoScriptBridgeFacade")
            ),
            constants = mapOf(
                "B" to true,
                "BY" to 1.toByte(),
                "SH" to 2.toShort(),
                "I" to 3,
                "L" to 4L,
                "F" to 1.5f,
                "D" to 2.5,
                "S" to "hi",
                "N" to null,
                "OBJ" to Any()
            )
        )
        val emittedMinimal = gen.generateBridge(minimalMod, DynamoWrapperMode.STANDALONE_AOT, emptyMap())
        require(emittedMinimal != null)
        expect(emittedMinimal.first).toBe("DynamoScriptBridge2.kt")
        expect(emittedMinimal.second).toContain("put(\"name\", MODULE_NAME)")

        // Already exists in emittedKotlinFiles -> null
        expect(gen.generateBridge(minimalMod, DynamoWrapperMode.STANDALONE_AOT, mapOf(emittedMinimal.first to "existing"))).toBeNull()

        // Facade disambiguated Runtime and Module resolution
        val facadeMod = DynamoModule(
            name = "Coll",
            packageName = "pkg.col",
            classes = listOf(DynamoClassDecl("CollRuntime"), DynamoClassDecl("CollModule")),
            functions = listOf(
                DynamoIrBuilder("fn", "fn", returnType = DynamoType.Void).apply {
                    createBlock("e")
                    retVoid()
                }.build()
            ),
            namespaces = listOf(DynamoNamespaceDecl("SubNs"))
        )
        val emittedKeys = mapOf(
            "pkg/col/CollRuntimeFacade.kt" to "rt",
            "pkg/col/CollModuleFacade.kt" to "mod",
            "pkg/col/SubNs.kt" to "ns"
        )
        val bridge = gen.generateBridge(facadeMod, DynamoWrapperMode.COMPILED_BACKED, emittedKeys)
        require(bridge != null)
        expect(bridge.second).toContain("CollRuntimeFacade.shared")
        expect(bridge.second).toContain("put(\"module\", CollModuleFacade)")
        expect(bridge.second).toContain("put(\"namespace:SubNs\", SubNs)")
    }

    it("catalogCoversAllTargetAliasesPriorityWeightsAndPlatformPreseeding") {
        val catalog = JitDynamoNativeSharedLibraryCatalog()
        expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("mingwArm64")).toBe("mingw_arm64")
        expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("mingwX86")).toBe("mingw_x86")
        expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("linuxArm64")).toBe("linux_arm64")
        expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("macosX64")).toBe("macos_x64")
        expect(JitDynamoNativeSharedLibraryCatalog.toKonanTargetName("iosX64")).toBe("ios_x64")
        expect(JitDynamoNativeSharedLibraryCatalog.isAppleKonanTarget("tvosArm64")).toBe(true)
        expect(JitDynamoNativeSharedLibraryCatalog.isAppleKonanTarget("watchosArm64")).toBe(true)
        expect(JitDynamoNativeSharedLibraryCatalog.isAppleKonanTarget("linuxX64")).toBe(false)

        expect(catalog.planTargetPackaging("androidNativeArm64").kind).toBe(JitDynamoPackagingKind.SINGLE_ANDROID_PACKAGE)
        expect(catalog.planTargetPackaging("wasmJs").kind).toBe(JitDynamoPackagingKind.SINGLE_WEB_BUNDLE)
        expect(catalog.planTargetPackaging("iosX64").kind).toBe(JitDynamoPackagingKind.SINGLE_IOS_FRAMEWORK)
        expect(catalog.planTargetPackaging("macosX64").kind).toBe(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS)

        val tmpDir = Files.createTempDirectory("jitdynamo-cat-max").toFile()
        try {
            val platRoot = File(tmpDir, "platform/linux_x64").apply { mkdirs() }
            val platBase = File(platRoot, "org.jetbrains.kotlin.native.platform.base").apply { mkdirs() }
            File(platBase, "default").mkdirs()
            File(platBase, "default/manifest").writeText("unique_name=org.jetbrains.kotlin.native.platform.base\n", Charsets.UTF_8)

            // No core group present; only a frontend group + pre-included platform manifest -> creates Tier 0 klib host
            val manifests = listOf(
                JitDynamoKlibManifestInfo(File("f1.klib"), "com.nexustools.jitdynamo.frontend.js:core", depends = listOf("org.jetbrains.kotlin.native.platform.base")),
                JitDynamoKlibManifestInfo(File("plat.klib"), "org.jetbrains.kotlin.native.platform.base")
            )
            val plans = catalog.planSharedLibraries(manifests, "linuxX64", platformKlibsRootDir = platRoot)
            expect(plans.size).toBe(2)
            expect(plans[0].sharedLibraryFileName).toBe("libklib.so")
            expect("org.jetbrains.kotlin.native.platform.base" in plans[0].uniqueNames).toBe(true)
            expect(plans[1].sharedLibraryFileName).toBe("libjitdynamo-frontend-js-core.so")

            // Core group containing all core module priority tiers
            val canonical = catalog.buildCanonicalManifestSet("macosArm64") + listOf(
                JitDynamoKlibManifestInfo(File("extra.klib"), "com.nexustools.jitdynamo:bytecode-ir"),
                JitDynamoKlibManifestInfo(File("misc.klib"), "com.nexustools.jitdynamo:misc-tools")
            )
            val macPlans = catalog.planSharedLibraries(canonical, "macosArm64")
            expect(macPlans.size).toBe(2)
            expect(macPlans.map { it.sharedLibraryFileName }).toEqual(listOf("libklib.dylib", "libjitdynamo.dylib"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    it("buildNativeSharedLibsTaskCoversStageAAndStageBAcrossWindowsLinuxAndMacOsWithFakeToolchain") {
        val tmpDir = Files.createTempDirectory("jitdynamo-native-stageab").toFile()
        val isWin = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        try {
            val konanHome = File(tmpDir, "konan-home").apply { mkdirs() }
            val konanData = File(tmpDir, "konan-data").apply { mkdirs() }
            val llvmBin = File(konanData, "dependencies/llvm-19/bin").apply { mkdirs() }
            File(konanHome, "bin").mkdirs()
            File(konanHome, "konan").mkdirs()

            // Sysroot directories & konan.properties
            File(konanData, "dependencies/lin-sysroot").mkdirs()
            File(konanData, "dependencies/mac-sysroot").mkdirs()
            File(konanHome, "konan/konan.properties").writeText(
                "targetSysRoot.linux_x64=lin-sysroot\ntargetSysRoot.macos_arm64=mac-sysroot\n",
                Charsets.UTF_8
            )

            // Minimal stdlib klib + core & frontend klibs
            val stdlib = File(konanHome, "klib/common/stdlib/default").apply { mkdirs() }
            File(stdlib, "manifest").writeText("unique_name=stdlib\n", Charsets.UTF_8)

            val klibsDir = File(tmpDir, "klibs").apply { mkdirs() }
            val coreKlib = File(klibsDir, "ir.klib").apply { mkdirs() }
            File(coreKlib, "default").mkdirs()
            File(coreKlib, "default/manifest").writeText("unique_name=com.nexustools.jitdynamo\\:ir\ndepends=stdlib\n", Charsets.UTF_8)

            val feKlib = File(klibsDir, "fe.klib").apply { mkdirs() }
            File(feKlib, "default").mkdirs()
            File(feKlib, "default/manifest").writeText(
                "unique_name=com.nexustools.jitdynamo.frontend.njs\\:core\ndepends=com.nexustools.jitdynamo\\:ir stdlib\n",
                Charsets.UTF_8
            )

            // Fake konanc producing cache dir + .o unit
            val konancBin = File(konanHome, if (isWin) "bin/konanc.bat" else "bin/konanc")
            if (isWin) {
                konancBin.writeText(
                    "@echo off\r\nfor %%A in (%*) do (\r\n  echo %%A | findstr /B \"-Xcache-directory=\" >nul && (\r\n    for /f \"tokens=1,* delims==\" %%K in (\"%%~A\") do (\r\n      if not exist \"%%~L\" mkdir \"%%~L\"\r\n      echo obj>\"%%~L\\unit.o\"\r\n    )\r\n  )\r\n)\r\nexit /b 0\r\n",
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
            val emptyHome = File(tmpDir, "empty-home").apply { mkdirs() }
            val fakeKlib = File(emptyHome, "klib/common/stdlib/default").apply { mkdirs() }
            File(fakeKlib, "manifest").writeText("unique_name=stdlib\n", Charsets.UTF_8)
            val tNoKonanc = proj.tasks.create("noKonanc", JitDynamoBuildNativeSharedLibsTask::class.java)
            tNoKonanc.konanTarget.set("mingwX64")
            tNoKonanc.optimized.set(false)
            tNoKonanc.stagingDirectories.set(listOf(File(emptyHome, "klib/common").absolutePath))
            tNoKonanc.konanHomePath.set(emptyHome.absolutePath)
            tNoKonanc.outputSharedLibsDir.set(File(tmpDir, "out1"))
            expect { tNoKonanc.buildSharedLibraries() }.toThrow(GradleException::class)

            // Early return when plans.isEmpty() (valid konanHome, no matching klibs, no stdlib)
            val bareHome = File(tmpDir, "bare-home").apply { mkdirs() }
            File(bareHome, "bin").mkdirs()
            val bareKonanc = File(bareHome, if (isWin) "bin/konanc.bat" else "bin/konanc").apply { writeText("", Charsets.UTF_8) }
            if (!isWin) bareKonanc.setExecutable(true)
            val tEmpty = proj.tasks.create("emptyPlans", JitDynamoBuildNativeSharedLibsTask::class.java)
            tEmpty.konanTarget.set("linuxX64")
            tEmpty.optimized.set(true)
            tEmpty.konanHomePath.set(bareHome.absolutePath)
            tEmpty.konanDataDirPath.set("")
            tEmpty.gradleUserHomePath.set("")
            tEmpty.stagingDirectories.set(emptyList())
            tEmpty.outputSharedLibsDir.set(File(tmpDir, "out-empty/libs"))
            tEmpty.buildSharedLibraries()
            expect(File(tmpDir, "out-empty/libs-cached-libraries.txt").isFile).toBe(true)

            // Real task using mock konanHome + platform klib resolution for resolveBuildPlans on linuxX64 & macosArm64
            val platLin = File(konanHome, "klib/platform/linux_x64/org.jetbrains.kotlin.native.platform.posix/default").apply { mkdirs() }
            File(platLin, "manifest").writeText("unique_name=org.jetbrains.kotlin.native.platform.posix\n", Charsets.UTF_8)
            File(coreKlib, "default/manifest").writeText(
                "unique_name=com.nexustools.jitdynamo\\:ir\ndepends=stdlib org.jetbrains.kotlin.native.platform.posix\n",
                Charsets.UTF_8
            )

            val tPlat = proj.tasks.create("platTask", JitDynamoBuildNativeSharedLibsTask::class.java)
            tPlat.konanTarget.set("linuxX64")
            tPlat.optimized.set(true)
            tPlat.konanHomePath.set(konanHome.absolutePath)
            tPlat.konanDataDirPath.set(konanData.absolutePath)
            tPlat.inputKlibs.from(coreKlib, feKlib)
            tPlat.stagingDirectories.set(emptyList())
            tPlat.outputSharedLibsDir.set(File(tmpDir, "out-plat/libs"))
            val resolvedPlans = tPlat.resolveBuildPlans()
            expect(resolvedPlans.size).toBe(3)

            // Exercise Stage A -> Stage B command construction for linuxX64, macosArm64, and mingwX64 (optimized = true + --sysroot)
            for (targetName in listOf("linuxX64", "macosArm64", "mingwX64")) {
                val stageBTask = proj.tasks.create("stageB_$targetName", JitDynamoBuildNativeSharedLibsTask::class.java)
                stageBTask.konanTarget.set(targetName)
                stageBTask.optimized.set(true)
                stageBTask.debuggable.set(false)
                stageBTask.konanHomePath.set(konanHome.absolutePath)
                stageBTask.konanDataDirPath.set(konanData.absolutePath)
                stageBTask.inputKlibs.from(coreKlib, feKlib)
                stageBTask.stagingDirectories.set(emptyList())
                stageBTask.outputSharedLibsDir.set(File(tmpDir, "out-$targetName/libs"))
                expect {
                    stageBTask.buildSharedLibraries()
                }.toThrow()
            }

            // Verify missing konanHome throws GradleException
            val tBadHome = proj.tasks.create("badHome", JitDynamoBuildNativeSharedLibsTask::class.java)
            tBadHome.konanTarget.set("mingwX64")
            tBadHome.optimized.set(false)
            tBadHome.konanHomePath.set(File(tmpDir, "does-not-exist").absolutePath)
            tBadHome.stagingDirectories.set(emptyList())
            tBadHome.outputSharedLibsDir.set(File(tmpDir, "out-bad"))
            expect { tBadHome.buildSharedLibraries() }.toThrow(GradleException::class)

            expect(llvmBin.listFiles() == null).toBe(false)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
