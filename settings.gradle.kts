rootProject.name = "jitdynamo"

pluginManagement {
    fun realBuildDir(path: String): String =
        file(path).let { if (it.exists()) it.toPath().toRealPath().toString() else path }

    val selfDirCanonical = settingsDir.toPath().toRealPath().toFile()
    val parentHasKnodeBuild = run {
        var found = false
        var parentGradle = gradle.parent
        while (parentGradle != null && !found) {
            found = try {
                parentGradle.includedBuilds.any { it.name == "knode" }
            } catch (_: IllegalStateException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (!found) {
                found = try {
                    val baseDir = parentGradle.startParameter.projectDir ?: parentGradle.startParameter.currentDir
                    generateSequence(baseDir) { it.parentFile }.take(5).any {
                        it.toPath().toRealPath().toFile() != selfDirCanonical &&
                            java.io.File(it, "lib/knode/settings.gradle.kts").isFile
                    }
                } catch (_: java.io.IOException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            }
            parentGradle = parentGradle.parent
        }
        found
    }
    if (!parentHasKnodeBuild && file("lib/knode/settings.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode"))
    }
    if (file("lib/knode/jest/gradle-plugin/build.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode/jest/gradle-plugin")) {
            name = "jitdynamo-knode-jest-gradle-plugin"
        }
    }
    if (file("lib/knode/npm-gradle-plugin/build.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode/npm-gradle-plugin")) {
            name = "jitdynamo-knode-npm-gradle-plugin"
        }
    }
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

fun realBuildDir(path: String): String =
    file(path).let { if (it.exists()) it.toPath().toRealPath().toString() else path }

fun parentHasIncludedBuild(targetName: String): Boolean {
    val selfDirCanonical = settingsDir.toPath().toRealPath().toFile()
    var parentGradle = gradle.parent
    while (parentGradle != null) {
        val matchedByBuild = try {
            parentGradle.includedBuilds.any { it.name == targetName }
        } catch (_: IllegalStateException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
        if (matchedByBuild) return true
        val matchedByDir = try {
            val baseDir = parentGradle.startParameter.projectDir ?: parentGradle.startParameter.currentDir
            generateSequence(baseDir) { it.parentFile }
                .take(5)
                .any { dir ->
                    dir.toPath().toRealPath().toFile() != selfDirCanonical &&
                        java.io.File(dir, "lib/$targetName/settings.gradle.kts").isFile
                }
        } catch (_: java.io.IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (matchedByDir) return true
        parentGradle = parentGradle.parent
    }
    return false
}

if (!parentHasIncludedBuild("knode")) {
    if (file("lib/knode/jest/gradle-plugin/build.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode/jest/gradle-plugin")) {
            name = "jitdynamo-knode-jest-gradle-plugin"
        }
    }
    if (file("lib/knode/npm-gradle-plugin/build.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode/npm-gradle-plugin")) {
            name = "jitdynamo-knode-npm-gradle-plugin"
        }
    }
    if (file("lib/knode/settings.gradle.kts").isFile) {
        includeBuild(realBuildDir("lib/knode"))
    }
}

include(":ir")
include(":bytecode")
include(":plugin")
include(":plugin-backends")
include(":plugin-compiler")
include(":runtime-spi")
include(":interpreter")
include(":jvm")
include(":native-codegen")
include(":native")
include(":android-jit")
include(":wasm")
include(":aot-js")
include(":aot-java")
include(":aot-kotlin")
include(":classwrapper")
include(":gradle-plugin")
include(":npm")
