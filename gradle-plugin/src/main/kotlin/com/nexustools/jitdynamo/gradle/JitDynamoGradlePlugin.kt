package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import java.util.Locale

/**
 * Gradle plugin (`id("com.nexustools.jitdynamo")`) configuring frontend IR transpilation,
 * `O3` default optimization, auto-wired `commonMain`/`main` source sets, GenericUI companion bridges,
 * desktop-native `jitdynamo.dll`/`libjitdynamo.so`/`libjitdynamo.dylib` shared library
 * compilation/staging, and single-artifact portable packaging for JVM, Android, iOS, and Web.
 */
open class JitDynamoGradlePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create(
            JitDynamoExtension.EXTENSION_NAME,
            JitDynamoExtension::class.java
        )
        extension.outputDir.convention(project.layout.buildDirectory.dir("generated/sources/jitdynamo"))
        extension.jarOutputFile.convention(project.layout.buildDirectory.file("libs/jitdynamo-generated.jar"))
        extension.optimizationLevel.convention(DynamoOptimizationLevel.O3)

        val transpileTask: TaskProvider<JitDynamoTranspileTask> = project.tasks.register(
            TASK_TRANSPILE,
            JitDynamoTranspileTask::class.java
        ) {
            group = TASK_GROUP
            description = "Transpiles registered frontend sources/libraries into Dynamo IR and emits 1:1 Kotlin/Java class wrappers."
            basePackage.set(extension.basePackage)
            targetLanguage.set(extension.targetLanguage)
            wrapperMode.set(extension.wrapperMode)
            optimizationLevel.set(extension.optimizationLevel)
            emitGenericUiBridge.set(extension.emitGenericUiBridge)
            emitJar.set(extension.emitJar)
            sourceDirs.from(extension.sourceDirs)
            frontendProviders.set(extension.frontendProviders)
            libraryFrontendProviders.set(extension.libraryFrontendProviders)
            outputDir.set(extension.outputDir)
            jarOutputFile.set(extension.jarOutputFile)
        }

        val packagePluginTask: TaskProvider<JitDynamoPackagePluginTask> = project.tasks.register(
            TASK_PACKAGE_PLUGIN,
            JitDynamoPackagePluginTask::class.java
        ) {
            group = TASK_GROUP
            description = "Verifies, optimizes, and packages Dynamo IR/bytecode modules and assets into a `.jdp` plugin archive."
            pluginId.convention(project.name)
            displayName.convention(project.name)
            pluginVersion.convention(project.version.toString().ifBlank { "1.0.0" })
            basePackage.convention(extension.basePackage)
            entryModule.convention("main")
            optimizationLevel.convention(extension.optimizationLevel)
            frontendProviders.set(extension.frontendProviders)
            libraryFrontendProviders.set(extension.libraryFrontendProviders)
            outputFile.convention(project.layout.buildDirectory.file("libs/${project.name}.jdp"))
            onlyIf { !sourceDirs.isEmpty || !bytecodeFiles.isEmpty }
        }

        project.afterEvaluate {
            if (extension.enableNativeSharedLibraries.getOrElse(true)) {
                JitDynamoNativeSharedLinkHook().configureProject(project, extension)
            }
            if (extension.autoWireSourceSets.getOrElse(true)) {
                autoWireGeneratedSources(project, extension, transpileTask)
            }
            transpileTask.configure {
                onlyIf { !sourceDirs.isEmpty }
            }
            packagePluginTask.configure {
                onlyIf { !sourceDirs.isEmpty || !bytecodeFiles.isEmpty }
            }
            project.tasks.configureEach {
                if (name.startsWith("compileKotlin") || name.startsWith("compileJava")) {
                    dependsOn(transpileTask)
                }
            }
        }
    }

    private fun autoWireGeneratedSources(
        project: Project,
        extension: JitDynamoExtension,
        transpileTask: TaskProvider<JitDynamoTranspileTask>
    ) {
        val lang = extension.targetLanguage.getOrElse("kotlin").lowercase(Locale.ROOT)
        val emitsKt = lang == "kotlin" || lang == "both" || lang == "all"
        val emitsJava = lang == "java" || lang == "both" || lang == "all" ||
            lang == "jar" || lang == "java+jar" || extension.emitJar.getOrElse(false)

        val kotlinOut = extension.outputDir.map { it.dir("kotlin") }
        val javaOut = extension.outputDir.map { it.dir("java") }

        val kmp = project.extensions.findByType(KotlinMultiplatformExtension::class.java)
        if (kmp != null) {
            if (emitsKt) {
                kmp.sourceSets.findByName("commonMain")?.kotlin?.srcDir(kotlinOut)
            }
            if (emitsJava) {
                val jvmJavaSrcDir = kmp.sourceSets.findByName("jvmMain")
                if (jvmJavaSrcDir != null) {
                    (project.extensions.findByName("sourceSets") as? SourceSetContainer)
                        ?.findByName("jvmMain")
                        ?.java
                        ?.srcDir(javaOut)
                }
            }
        } else {
            val kotlinExt = project.extensions.findByType(KotlinProjectExtension::class.java)
            if (emitsKt && kotlinExt != null) {
                kotlinExt.sourceSets.findByName("main")?.kotlin?.srcDir(kotlinOut)
            }
            val javaSourceSets = project.extensions.findByName("sourceSets") as? SourceSetContainer
            val mainJavaSet = javaSourceSets?.findByName("main")
            if (mainJavaSet != null) {
                if (emitsJava) {
                    mainJavaSet.java.srcDir(javaOut)
                }
                transpileTask.configure {
                    compileClasspath.from(mainJavaSet.compileClasspath)
                }
            }
        }
    }

    open fun createCatalog(): JitDynamoNativeSharedLibraryCatalog =
        JitDynamoNativeSharedLibraryCatalog()

    companion object {
        const val TASK_GROUP = "jitdynamo"
        const val TASK_TRANSPILE = "jitdynamoTranspile"
        const val TASK_PACKAGE_PLUGIN = "packagePlugin"
    }
}
