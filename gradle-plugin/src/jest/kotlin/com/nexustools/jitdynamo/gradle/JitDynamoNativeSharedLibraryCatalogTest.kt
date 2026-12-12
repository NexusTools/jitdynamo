package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files

@JestSuite
val jitDynamoNativeSharedLibraryCatalogTestSuite = jestSuite("JitDynamoNativeSharedLibraryCatalogTest") {
    it("desktopNativePlansEmitPlatformSharedLibrariesInTopologicalOrder") {
        val catalog = JitDynamoNativeSharedLibraryCatalog()

        val winManifests = catalog.buildCanonicalManifestSet("mingwX64")
        val winPlans = catalog.planSharedLibraries(winManifests, "mingwX64")
        expect(winPlans.size).toBe(2)
        val klibPlan = winPlans[0]
        expect(klibPlan.stem).toBe("klib")
        expect(klibPlan.sharedLibraryFileName).toBe("klib.dll")
        expect(klibPlan.importLibraryFileName).toBe("klib.dll.a")
        expect(klibPlan.sharedLibraryFileName.startsWith("lib")).toBe(false)
        expect(klibPlan.stageBesideExecutable).toBe(true)
        expect("stdlib" in klibPlan.uniqueNames).toBe(true)

        val winPlan = winPlans[1]
        expect(winPlan.stem).toBe("jitdynamo")
        expect(winPlan.sharedLibraryFileName).toBe("jitdynamo.dll")
        expect(winPlan.importLibraryFileName).toBe("jitdynamo.dll.a")
        expect(winPlan.sharedLibraryFileName.startsWith("lib")).toBe(false)
        expect(winPlan.stageBesideExecutable).toBe(true)
        expect(winPlan.dependencyStems).toEqual(listOf("klib"))
        expect(winPlan.uniqueNames.contains("com.nexustools.jitdynamo:native")).toBe(true)
        expect(
            winPlan.uniqueNames.indexOf("com.nexustools.jitdynamo:ir") <
                winPlan.uniqueNames.indexOf("com.nexustools.jitdynamo:classwrapper")
        ).toBe(true)

        val linuxPlans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("linuxX64"), "linuxX64")
        expect(linuxPlans.map { it.sharedLibraryFileName }).toEqual(listOf("libklib.so", "libjitdynamo.so"))
        expect(linuxPlans[0].importLibraryFileName).toBeNull()
        expect(linuxPlans[1].importLibraryFileName).toBeNull()

        val linuxArmPlans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("linuxArm64"), "linuxArm64")
        expect(linuxArmPlans.map { it.sharedLibraryFileName }).toEqual(listOf("libklib.so", "libjitdynamo.so"))

        val macArmPlans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("macosArm64"), "macosArm64")
        expect(macArmPlans.map { it.sharedLibraryFileName }).toEqual(listOf("libklib.dylib", "libjitdynamo.dylib"))
        expect(macArmPlans[0].importLibraryFileName).toBeNull()
        expect(macArmPlans[1].importLibraryFileName).toBeNull()

        val macX64Plans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("macosX64"), "macosX64")
        expect(macX64Plans.map { it.sharedLibraryFileName }).toEqual(listOf("libklib.dylib", "libjitdynamo.dylib"))
    }

    it("frontendKlibFormsSecondaryPlanDependingOnCoreJitDynamo") {
        val catalog = JitDynamoNativeSharedLibraryCatalog()
        val manifests = catalog.buildCanonicalManifestSet("mingwX64") + JitDynamoKlibManifestInfo(
            klibFile = File("jitdynamo-frontend-njs.klib"),
            uniqueName = "com.nexustools.jitdynamo.frontends:njs",
            depends = listOf("com.nexustools.jitdynamo:ir")
        )
        val plans = catalog.planSharedLibraries(manifests, "mingwX64")
        expect(plans.size).toBe(3)
        expect(plans[0].sharedLibraryFileName).toBe("klib.dll")
        expect(plans[1].sharedLibraryFileName).toBe("jitdynamo.dll")
        expect(plans[2].sharedLibraryFileName).toBe("jitdynamo-frontend-njs.dll")
        expect(plans[2].importLibraryFileName).toBe("jitdynamo-frontend-njs.dll.a")
        expect(plans[2].dependencyStems).toEqual(listOf("klib", "jitdynamo"))
    }

    it("jvmAndroidIosAndWebPlanSingleArtifactEmbeddingWithoutNativeJit") {
        val catalog = JitDynamoNativeSharedLibraryCatalog()

        val jvmPlan = catalog.planTargetPackaging("jvm")
        expect(jvmPlan.kind).toBe(JitDynamoPackagingKind.SINGLE_JAR)
        expect(jvmPlan.singleArtifact).toBe(true)
        expect(jvmPlan.sharedLibraries.isEmpty()).toBe(true)
        expect(jvmPlan.includesNativeJitModule).toBe(false)
        expect("jvm" in jvmPlan.embeddedModules).toBe(true)
        expect("native" in jvmPlan.embeddedModules).toBe(false)

        val androidPlan = catalog.planTargetPackaging("android")
        expect(androidPlan.kind).toBe(JitDynamoPackagingKind.SINGLE_ANDROID_PACKAGE)
        expect(androidPlan.singleArtifact).toBe(true)
        expect(androidPlan.sharedLibraries.isEmpty()).toBe(true)
        expect(androidPlan.includesNativeJitModule).toBe(false)
        expect("native" in androidPlan.embeddedModules).toBe(false)
        expect("interpreter" in androidPlan.embeddedModules).toBe(true)

        val iosPlan = catalog.planTargetPackaging("iosArm64")
        expect(iosPlan.kind).toBe(JitDynamoPackagingKind.SINGLE_IOS_FRAMEWORK)
        expect(iosPlan.singleArtifact).toBe(true)
        expect(iosPlan.sharedLibraries.isEmpty()).toBe(true)
        expect(iosPlan.includesNativeJitModule).toBe(false)
        expect("native" in iosPlan.embeddedModules).toBe(false)

        val webPlan = catalog.planTargetPackaging("wasmJs")
        expect(webPlan.kind).toBe(JitDynamoPackagingKind.SINGLE_WEB_BUNDLE)
        expect(webPlan.singleArtifact).toBe(true)
        expect(webPlan.sharedLibraries.isEmpty()).toBe(true)
        expect(webPlan.includesNativeJitModule).toBe(false)

        val desktopPlan = catalog.planTargetPackaging("mingwX64")
        expect(desktopPlan.kind).toBe(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS)
        expect(desktopPlan.singleArtifact).toBe(false)
        expect(desktopPlan.includesNativeJitModule).toBe(true)
        expect(desktopPlan.sharedLibraries.map { it.sharedLibraryFileName }).toEqual(listOf("klib.dll", "jitdynamo.dll"))
    }

    it("gradlePluginRegistersExtensionAndTranspileTaskWithFrontendSpi") {
        val tempDir = Files.createTempDirectory("jitdynamo-gradle-test").toFile()
        try {
            val srcDir = File(tempDir, "src").apply { mkdirs() }
            File(srcDir, "Sample.dsl").writeText("calc", Charsets.UTF_8)

            val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
            project.pluginManager.apply("com.nexustools.jitdynamo")

            val ext = project.extensions.getByType(JitDynamoExtension::class.java)
            ext.basePackage.set("com.example.spi")
            ext.targetLanguage.set("both")
            ext.wrapperMode.set(DynamoWrapperMode.COMPILED_BACKED)
            ext.sourceDirs.from(srcDir)
            ext.frontendProviders.add(object : JitDynamoFrontendProvider {
                override val id: String = "test-dsl"
                override val fileExtensions: Set<String> = setOf("dsl")
                override fun parseAndLower(file: File, basePackage: String): DynamoModule {
                    val fn: DynamoFunctionDecl = DynamoIrBuilder(
                        id = "compute",
                        name = "compute",
                        returnType = DynamoType.I64
                    ).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.I64)
                        constI64(r0, 99L)
                        ret(r0)
                    }.build()
                    return DynamoModule(
                        name = file.nameWithoutExtension,
                        packageName = basePackage,
                        functions = listOf(fn)
                    )
                }
            })

            val task = project.tasks.getByName(JitDynamoGradlePlugin.TASK_TRANSPILE) as JitDynamoTranspileTask
            task.transpile()

            val ktOut = File(task.outputDir.get().asFile, "kotlin/com/example/spi/SampleModule.kt")
            val javaOut = File(task.outputDir.get().asFile, "java/com/example/spi/SampleModule.java")
            expect(ktOut.isFile).toBe(true)
            expect(javaOut.isFile).toBe(true)
            expect(ktOut.readText()).toContain("fun compute(")
            expect(javaOut.readText()).toContain("public static long compute(")
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
