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
        namespace = "com.nexustools.jitdynamo.wrapper"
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
            group("native") {
                group("desktopNative") {
                    withMingw()
                    withLinux()
                    withMacos()
                }
            }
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
            api(project(":aot-java"))
            api(project(":aot-kotlin"))
        }
        jvmMain.dependencies {
            api(project(":jvm"))
        }
        named("desktopNativeMain").dependencies {
            api(project(":native"))
        }
        named("jsAndWasmMain").dependencies {
            api(project(":wasm"))
        }
        val portableInterpreterMain = maybeCreate("portableInterpreterMain").apply {
            dependsOn(commonMain.get())
        }
        androidMain.get().dependsOn(portableInterpreterMain)
        iosMain.get().dependsOn(portableInterpreterMain)
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
        val jvmJest = maybeCreate("jvmJest").apply {
            dependsOn(commonJest)
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    allowLegacyTestSourceSets.set(false)
    timeoutMs.set(60_000L)
}

tasks.withType<com.nexustools.knode.jest.gradle.KJestExecTask>().configureEach {
    if (name == "jestJvm") {
        extraJvmArgs.add("-Xverify:all")
    }
}
