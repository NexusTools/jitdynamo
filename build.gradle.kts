import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
}

allprojects {
    group = "com.nexustools.jitdynamo"
    version = "0.1.0-SNAPSHOT"
}

subprojects {
    plugins.withId("jacoco") {
        tasks.withType<JacocoReport>().configureEach {
            reports {
                xml.required.set(true)
                html.required.set(true)
            }
        }
        afterEvaluate {
            val jvmTestTask = tasks.findByName("jvmTest")
            if (jvmTestTask != null && tasks.findByName("jacocoJvmTestReport") == null) {
                tasks.register<JacocoReport>("jacocoJvmTestReport") {
                    group = "verification"
                    description = "Generates JaCoCo XML and HTML coverage reports for jvmTest."
                    dependsOn(jvmTestTask)
                    val execFile = layout.buildDirectory.file("jacoco/jvmTest.exec")
                    executionData.setFrom(files(execFile).filter { it.exists() })
                    val mainClasses = layout.buildDirectory.dir("classes/kotlin/jvm/main")
                    classDirectories.setFrom(
                        files(mainClasses).asFileTree.matching {
                            exclude("**/R.class", "**/R$*.class", "**/BuildConfig.*")
                        }
                    )
                    sourceDirectories.setFrom(
                        files("src/commonMain/kotlin", "src/jvmMain/kotlin", "src/jvmAndAndroidMain/kotlin")
                            .filter { it.exists() }
                    )
                    reports {
                        xml.required.set(true)
                        html.required.set(true)
                    }
                }
            }
        }
    }
}

val forbiddenPatterns = listOf(
    "GimpFilterPreset",
    "RasterBlendPreset",
    "AbstractAiTool",
    "hacanvas",
    "wp_head",
    "wp-config",
    "wordpress",
    "TODO(\"Not yet implemented\")"
)

tasks.register("checkNoFrameworkFastpaths") {
    group = "verification"
    description = "Audits all main source files in jitdynamo for forbidden app-specific fastpaths or TODO stubs."
    doLast {
        val violations = mutableListOf<String>()
        projectDir.walkTopDown()
            .onEnter { dir -> dir.name !in setOf("lib", "build", ".gradle", ".idea", ".kotlin", "node_modules") }
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                val norm = file.invariantSeparatorsPath
                norm.contains("/src/") && norm.contains("Main/") && !norm.contains("/build/")
            }
            .forEach { file ->
                val text = file.readText()
                for (pattern in forbiddenPatterns) {
                    if (text.contains(pattern, ignoreCase = true)) {
                        violations += "${file.relativeTo(projectDir)}: contains forbidden pattern '$pattern'"
                    }
                }
            }
        if (violations.isNotEmpty()) {
            throw GradleException("Forbidden fastpath or stub detected:\n" + violations.joinToString("\n"))
        }
    }
}
