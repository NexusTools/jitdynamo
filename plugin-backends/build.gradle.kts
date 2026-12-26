import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    id("com.nexustools.knode.jest")
    jacoco
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    android {
        namespace = "com.nexustools.jitdynamo.plugin.backends"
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

    iosArm64()
    iosSimulatorArm64()

    mingwX64()
    linuxX64()
    linuxArm64()
    macosArm64()

    js {
        browser()
        nodejs()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        nodejs()
    }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
            api(project(":plugin"))
            api(project(":interpreter"))
            api(project(":ir"))
            api(project(":bytecode"))
            api(project(":runtime-spi"))
        }
        jvmMain.dependencies {
            api(project(":jvm"))
        }
        androidMain.dependencies {
            api(project(":android-jit"))
        }
        nativeMain.dependencies {
            api(project(":native"))
        }
        iosMain.dependencies {
            api(project(":wasm"))
        }
        jsMain.dependencies {
            api(project(":aot-js"))
            api(project(":wasm"))
        }
        wasmJsMain.dependencies {
            api(project(":aot-js"))
            api(project(":wasm"))
        }
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    allowLegacyTestSourceSets.set(false)
}
