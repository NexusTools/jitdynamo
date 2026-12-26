import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.nexustools.knode.jest")
    jacoco
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    sourceSets {
        jvmMain.dependencies {
            api(project(":ir"))
            api(project(":bytecode"))
            api(project(":runtime-spi"))
            api(project(":interpreter"))
            api(project(":aot-java"))
        }
        val jvmJest = maybeCreate("jvmJest").apply {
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

tasks.withType<com.nexustools.knode.jest.gradle.KJestExecTask>().configureEach {
    if (name == "jestJvm") {
        extraJvmArgs.add("-Xverify:all")
    }
}
