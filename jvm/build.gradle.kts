import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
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
            api(project(":runtime-spi"))
            api(project(":interpreter"))
            api(project(":aot-java"))
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(kotlin("test-junit5"))
        }
    }
}

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    jvmArgs("-Xverify:all")
}
