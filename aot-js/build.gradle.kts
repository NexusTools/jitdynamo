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
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    android {
        namespace = "com.nexustools.jitdynamo.aot.js"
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
    applyDefaultHierarchyTemplate {
        common {
            group("jsAndWasm") {
                withJs()
                withWasmJs()
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":ir"))
            api(project(":runtime-spi"))
            api(project(":interpreter"))
        }
        val jsAndWasmMain = getByName("jsAndWasmMain").apply {
            dependencies {
                api(project(":wasm"))
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
        val jsAndWasmJest = maybeCreate("jsAndWasmJest").apply {
            dependsOn(commonJest)
        }
        maybeCreate("jsJest").apply {
            dependsOn(jsAndWasmJest)
        }
        maybeCreate("wasmJsJest").apply {
            dependsOn(jsAndWasmJest)
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    allowLegacyTestSourceSets.set(false)
    timeoutMs.set(60_000L)
}
