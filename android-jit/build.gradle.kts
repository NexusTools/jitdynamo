import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    id("com.nexustools.knode.jest")
    jacoco
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.nexustools.jitdynamo.android"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        withHostTestBuilder {
            sourceSetTreeName = "jest"
        }.configure {
            isIncludeAndroidResources = false
            isReturnDefaultValues = true
        }
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate()

    sourceSets {
        androidMain.dependencies {
            api(project(":ir"))
            api(project(":runtime-spi"))
            api(project(":interpreter"))
            api(project(":native-codegen"))
        }
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
        maybeCreate("androidJest").apply {
            dependsOn(commonJest)
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    allowLegacyTestSourceSets.set(false)
    timeoutMs.set(60_000L)
}

abstract class CompileAndroidJniBridgesTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cppSourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val cmakeWorkDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputJniLibsDir: DirectoryProperty

    @get:Input
    abstract val minSdkVersion: Property<Int>

    @get:Input
    @get:Optional
    abstract val localSdkDirPath: Property<String>

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun compileBridges() {
        val outRoot = outputJniLibsDir.get().asFile
        outRoot.mkdirs()

        val sdkRoot = resolveSdkDir()
        val ndkDir = resolveNdkDir(sdkRoot)
        val toolchainFile = ndkDir?.let { File(it, "build/cmake/android.toolchain.cmake") }?.takeIf { it.isFile }
        val cmakeExe = resolveSdkTool(sdkRoot, "cmake", "cmake")
        val ninjaExe = resolveSdkTool(sdkRoot, "cmake", "ninja")

        if (toolchainFile == null || cmakeExe == null) {
            logger.lifecycle(
                "[android-jit] Android NDK or CMake not found on host; skipping native JNI .so build (expected toolchain={}).",
                toolchainFile?.absolutePath ?: "<missing>"
            )
            return
        }

        val srcDir = cppSourceDir.get().asFile
        val workRoot = cmakeWorkDir.get().asFile
        val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        val minSdk = minSdkVersion.get()

        for (abi in abis) {
            val abiWorkDir = File(workRoot, abi).apply { mkdirs() }
            val abiOutDir = File(outRoot, abi).apply { mkdirs() }

            val configureArgs = mutableListOf(
                cmakeExe,
                "-S", srcDir.absolutePath,
                "-B", abiWorkDir.absolutePath,
                "-DCMAKE_TOOLCHAIN_FILE=${toolchainFile.absolutePath}",
                "-DANDROID_ABI=$abi",
                "-DANDROID_PLATFORM=android-$minSdk",
                "-DCMAKE_BUILD_TYPE=Release",
                "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${abiOutDir.absolutePath}"
            )
            if (ninjaExe != null) {
                configureArgs += listOf("-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=$ninjaExe")
            }

            execOperations.exec {
                commandLine(configureArgs)
            }.assertNormalExitValue()

            execOperations.exec {
                commandLine(cmakeExe, "--build", abiWorkDir.absolutePath)
            }.assertNormalExitValue()
        }
    }

    private fun resolveSdkDir(): File? {
        val envCandidates = listOfNotNull(
            System.getenv("ANDROID_HOME"),
            System.getenv("ANDROID_SDK_ROOT"),
            localSdkDirPath.orNull
        )
        return envCandidates
            .map { File(it) }
            .firstOrNull { it.isDirectory }
    }

    private fun resolveNdkDir(sdkRoot: File?): File? {
        val envNdk = listOfNotNull(
            System.getenv("ANDROID_NDK_HOME"),
            System.getenv("ANDROID_NDK_ROOT")
        ).map { File(it) }
            .firstOrNull { File(it, "build/cmake/android.toolchain.cmake").isFile }
        if (envNdk != null) return envNdk

        if (sdkRoot == null) return null
        val ndkParent = File(sdkRoot, "ndk")
        if (ndkParent.isDirectory) {
            val highest = ndkParent.listFiles()
                ?.filter { it.isDirectory && File(it, "build/cmake/android.toolchain.cmake").isFile }
                ?.sortedByDescending { it.name }
                ?.firstOrNull()
            if (highest != null) return highest
        }
        val legacyBundle = File(sdkRoot, "ndk-bundle")
        return legacyBundle.takeIf { File(it, "build/cmake/android.toolchain.cmake").isFile }
    }

    private fun resolveSdkTool(sdkRoot: File?, subDir: String, toolName: String): String? {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("windows")
        val exeName = if (isWindows) "$toolName.exe" else toolName
        if (sdkRoot != null) {
            val parent = File(sdkRoot, subDir)
            if (parent.isDirectory) {
                val found = parent.listFiles()
                    ?.filter { it.isDirectory }
                    ?.sortedByDescending { it.name }
                    ?.map { File(it, "bin/$exeName") }
                    ?.firstOrNull { it.isFile }
                if (found != null) return found.absolutePath
            }
        }
        val pathEnv = System.getenv("PATH").orEmpty()
        return pathEnv.split(File.pathSeparatorChar)
            .asSequence()
            .filter { it.isNotBlank() }
            .map { File(it, exeName) }
            .firstOrNull { it.isFile }
            ?.absolutePath
    }
}

val localPropsSdkDir: String? = rootProject.file("local.properties")
    .takeIf { it.isFile }
    ?.let { propsFile ->
        Properties().apply {
            propsFile.inputStream().use { load(it) }
        }.getProperty("sdk.dir")
    }

val compileAndroidJniBridges = tasks.register<CompileAndroidJniBridgesTask>("compileAndroidJniBridges") {
    group = "build"
    description = "Compiles C11 per-ABI Android JNI bridges when an Android NDK is installed."
    cppSourceDir.set(layout.projectDirectory.dir("src/androidMain/cpp"))
    cmakeWorkDir.set(layout.buildDirectory.dir("intermediates/cmakeAndroidJni"))
    outputJniLibsDir.set(layout.buildDirectory.dir("generated/jniLibs"))
    minSdkVersion.set(libs.versions.android.minSdk.get().toInt())
    if (localPropsSdkDir != null) {
        localSdkDirPath.set(localPropsSdkDir)
    }
}

extensions.findByType(KotlinMultiplatformAndroidComponentsExtension::class.java)?.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(
        compileAndroidJniBridges,
        CompileAndroidJniBridgesTask::outputJniLibsDir
    )
}
