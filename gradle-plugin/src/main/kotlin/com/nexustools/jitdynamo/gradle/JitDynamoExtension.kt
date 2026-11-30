package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.wrapper.DynamoWrapperMode
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/**
 * Gradle DSL extension (`jitdynamo { ... }`) configuring frontend transpilation,
 * 1:1 class wrapper generation, optimization level, GenericUI companion bridges,
 * JAR packaging, and desktop-native shared library staging.
 */
abstract class JitDynamoExtension @Inject constructor(objects: ObjectFactory) {
    val basePackage: Property<String> = objects.property(String::class.java).convention("com.example.generated")
    val targetLanguage: Property<String> = objects.property(String::class.java).convention("kotlin")
    val wrapperMode: Property<DynamoWrapperMode> = objects.property(DynamoWrapperMode::class.java)
        .convention(DynamoWrapperMode.COMPILED_BACKED)
    val optimizationLevel: Property<DynamoOptimizationLevel> = objects.property(DynamoOptimizationLevel::class.java)
        .convention(DynamoOptimizationLevel.O3)
    val enableNativeSharedLibraries: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val emitGenericUiBridge: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val autoWireSourceSets: Property<Boolean> = objects.property(Boolean::class.java).convention(true)
    val emitJar: Property<Boolean> = objects.property(Boolean::class.java).convention(false)
    val sourceDirs: ConfigurableFileCollection = objects.fileCollection()
    val outputDir: DirectoryProperty = objects.directoryProperty()
    val jarOutputFile: RegularFileProperty = objects.fileProperty()
    val frontendProviders: ListProperty<JitDynamoFrontendProvider> =
        objects.listProperty(JitDynamoFrontendProvider::class.java).convention(emptyList())
    val libraryFrontendProviders: ListProperty<JitDynamoLibraryFrontendProvider> =
        objects.listProperty(JitDynamoLibraryFrontendProvider::class.java).convention(emptyList())
    val nativeSharedLibStagingDirs: ListProperty<String> =
        objects.listProperty(String::class.java).convention(emptyList())

    companion object {
        const val EXTENSION_NAME = "jitdynamo"
    }
}
