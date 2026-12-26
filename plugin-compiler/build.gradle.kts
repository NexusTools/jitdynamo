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
        namespace = "com.nexustools.jitdynamo.plugin.compiler"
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
            api(project(":ir"))
            api(project(":bytecode"))
            api(project(":plugin"))
            api(project(":plugin-backends"))
            api(project(":runtime-spi"))
            api("com.nexustools.knode.extensions.ast:common:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions.ast:javascript:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions.ast:typescript:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions.ast:python:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions.ast:c:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions.ast:cpp:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions.ast:csharp:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions:codeanalysis:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions:schema:0.1.0-SNAPSHOT")
            api("com.nexustools.knode.extensions:opc:0.1.0-SNAPSHOT")
            implementation("com.nexustools.knode.extensions:nulllogger:0.1.0-SNAPSHOT")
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
