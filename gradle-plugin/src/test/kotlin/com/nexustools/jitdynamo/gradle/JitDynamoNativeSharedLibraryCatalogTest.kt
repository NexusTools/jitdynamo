package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JitDynamoNativeSharedLibraryCatalogTest {
    @Test
    fun desktopNativePlansEmitPlatformSharedLibrariesInTopologicalOrder() {
        val catalog = JitDynamoNativeSharedLibraryCatalog()

        val winManifests = catalog.buildCanonicalManifestSet("mingwX64")
        val winPlans = catalog.planSharedLibraries(winManifests, "mingwX64")
        assertEquals(1, winPlans.size)
        val winPlan = winPlans.single()
        assertEquals("jitdynamo", winPlan.stem)
        assertEquals("jitdynamo.dll", winPlan.sharedLibraryFileName)
        assertEquals("jitdynamo.dll.a", winPlan.importLibraryFileName)
        assertFalse(winPlan.sharedLibraryFileName.startsWith("lib"))
        assertTrue(winPlan.stageBesideExecutable)
        assertTrue(winPlan.uniqueNames.contains("com.nexustools.jitdynamo:native"))
        assertTrue(winPlan.uniqueNames.indexOf("stdlib") < winPlan.uniqueNames.indexOf("com.nexustools.jitdynamo:ir"))
        assertTrue(
            winPlan.uniqueNames.indexOf("com.nexustools.jitdynamo:ir") <
                winPlan.uniqueNames.indexOf("com.nexustools.jitdynamo:classwrapper")
        )

        val linuxPlans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("linuxX64"), "linuxX64")
        assertEquals("libjitdynamo.so", linuxPlans.single().sharedLibraryFileName)
        assertNull(linuxPlans.single().importLibraryFileName)

        val linuxArmPlans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("linuxArm64"), "linuxArm64")
        assertEquals("libjitdynamo.so", linuxArmPlans.single().sharedLibraryFileName)

        val macArmPlans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("macosArm64"), "macosArm64")
        assertEquals("libjitdynamo.dylib", macArmPlans.single().sharedLibraryFileName)
        assertNull(macArmPlans.single().importLibraryFileName)

        val macX64Plans = catalog.planSharedLibraries(catalog.buildCanonicalManifestSet("macosX64"), "macosX64")
        assertEquals("libjitdynamo.dylib", macX64Plans.single().sharedLibraryFileName)
    }

    @Test
    fun frontendKlibFormsSecondaryPlanDependingOnCoreJitDynamo() {
        val catalog = JitDynamoNativeSharedLibraryCatalog()
        val manifests = catalog.buildCanonicalManifestSet("mingwX64") + JitDynamoKlibManifestInfo(
            klibFile = File("jitdynamo-frontend-njs.klib"),
            uniqueName = "com.nexustools.jitdynamo.frontends:njs",
            depends = listOf("com.nexustools.jitdynamo:ir")
        )
        val plans = catalog.planSharedLibraries(manifests, "mingwX64")
        assertEquals(2, plans.size)
        assertEquals("jitdynamo.dll", plans[0].sharedLibraryFileName)
        assertEquals("jitdynamo-frontend-njs.dll", plans[1].sharedLibraryFileName)
        assertEquals("jitdynamo-frontend-njs.dll.a", plans[1].importLibraryFileName)
        assertEquals(listOf("jitdynamo"), plans[1].dependencyStems)
    }

    @Test
    fun jvmAndroidIosAndWebPlanSingleArtifactEmbeddingWithoutNativeJit() {
        val catalog = JitDynamoNativeSharedLibraryCatalog()

        val jvmPlan = catalog.planTargetPackaging("jvm")
        assertEquals(JitDynamoPackagingKind.SINGLE_JAR, jvmPlan.kind)
        assertTrue(jvmPlan.singleArtifact)
        assertTrue(jvmPlan.sharedLibraries.isEmpty())
        assertFalse(jvmPlan.includesNativeJitModule)
        assertTrue("jvm" in jvmPlan.embeddedModules)
        assertFalse("native" in jvmPlan.embeddedModules)

        val androidPlan = catalog.planTargetPackaging("android")
        assertEquals(JitDynamoPackagingKind.SINGLE_ANDROID_PACKAGE, androidPlan.kind)
        assertTrue(androidPlan.singleArtifact)
        assertTrue(androidPlan.sharedLibraries.isEmpty())
        assertFalse(androidPlan.includesNativeJitModule)
        assertFalse("native" in androidPlan.embeddedModules)
        assertTrue("interpreter" in androidPlan.embeddedModules)

        val iosPlan = catalog.planTargetPackaging("iosArm64")
        assertEquals(JitDynamoPackagingKind.SINGLE_IOS_FRAMEWORK, iosPlan.kind)
        assertTrue(iosPlan.singleArtifact)
        assertTrue(iosPlan.sharedLibraries.isEmpty())
        assertFalse(iosPlan.includesNativeJitModule)
        assertFalse("native" in iosPlan.embeddedModules)

        val webPlan = catalog.planTargetPackaging("wasmJs")
        assertEquals(JitDynamoPackagingKind.SINGLE_WEB_BUNDLE, webPlan.kind)
        assertTrue(webPlan.singleArtifact)
        assertTrue(webPlan.sharedLibraries.isEmpty())
        assertFalse(webPlan.includesNativeJitModule)

        val desktopPlan = catalog.planTargetPackaging("mingwX64")
        assertEquals(JitDynamoPackagingKind.DESKTOP_NATIVE_SHARED_LIBS, desktopPlan.kind)
        assertFalse(desktopPlan.singleArtifact)
        assertTrue(desktopPlan.includesNativeJitModule)
        assertEquals("jitdynamo.dll", desktopPlan.sharedLibraries.single().sharedLibraryFileName)
    }

    @Test
    fun gradlePluginRegistersExtensionAndTranspileTaskWithFrontendSpi() {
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
            assertTrue(ktOut.isFile, "Expected Kotlin generated file at $ktOut")
            assertTrue(javaOut.isFile, "Expected Java generated file at $javaOut")
            assertTrue(ktOut.readText().contains("fun compute("))
            assertTrue(javaOut.readText().contains("public static long compute("))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
