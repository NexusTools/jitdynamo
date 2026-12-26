import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File

plugins {
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    id("com.nexustools.knode.jest") apply false
    jacoco
}

configure<JacocoPluginExtension> {
    toolVersion = "0.8.16"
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
    }
}

gradle.projectsEvaluated {
    val rootAggregateNames = listOf("jest", "jestJvm", "verifyKNodeJestOnlyTests")
    for (taskName in rootAggregateNames) {
        if (tasks.findByName(taskName) == null) {
            val subTasks = subprojects.mapNotNull { it.tasks.findByName(taskName) }
            if (subTasks.isNotEmpty()) {
                tasks.register(taskName) {
                    group = "verification"
                    description = "Runs $taskName across all JitDynamo subprojects."
                    dependsOn(subTasks)
                }
            }
        }
    }
    val delegatesKnodeToParent = gradle.parent != null && try {
        gradle.includedBuilds.none { it.name == "knode" }
    } catch (_: IllegalStateException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }
    if (delegatesKnodeToParent) {
        val kgpClassLoader = KotlinMultiplatformExtension::class.java.classLoader
        fun clearNestedNpmProjectResolvers() {
            val extContainer = rootProject.extensions
            val candidateClassNames = listOf(
                "org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootExtension",
                "org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootExtension",
                "org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec",
                "org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec",
                "org.jetbrains.kotlin.gradle.targets.web.nodejs.BaseNodeJsRootExtension"
            )
            val typedExts = candidateClassNames.mapNotNull { className ->
                try {
                    val cls = Class.forName(className, false, kgpClassLoader)
                    extContainer.findByType(cls)
                } catch (_: Throwable) {
                    null
                }
            }
            val rootExts = typedExts + extContainer.extensionsSchema.mapNotNull {
                try { extContainer.findByName(it.name) } catch (_: Throwable) { null }
            }
            for (ext in rootExts.distinct()) {
                val resolver = try {
                    ext.javaClass.methods.firstOrNull { it.name == "getResolver" && it.parameterCount == 0 }?.invoke(ext)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val map = try {
                    resolver.javaClass.methods.firstOrNull { it.name == "getProjectResolvers" && it.parameterCount == 0 }?.invoke(resolver)
                } catch (_: Throwable) {
                    null
                }
                if (map is MutableMap<*, *>) {
                    map.clear()
                }
            }
        }
        clearNestedNpmProjectResolvers()
        val rootPackageJsonTaskClass = listOf(
            "org.jetbrains.kotlin.gradle.targets.js.npm.tasks.RootPackageJsonTask",
            "org.jetbrains.kotlin.gradle.targets.web.npm.tasks.RootPackageJsonTask"
        ).firstNotNullOfOrNull { className ->
            try { Class.forName(className, false, kgpClassLoader) } catch (_: Throwable) { null }
        }
        if (rootPackageJsonTaskClass != null) {
            @Suppress("UNCHECKED_CAST")
            rootProject.tasks.withType(rootPackageJsonTaskClass as Class<org.gradle.api.Task>).configureEach {
                clearNestedNpmProjectResolvers()
                setDependsOn(emptyList<Any>())
                enabled = false
            }
        } else {
            rootProject.tasks.configureEach {
                if (this.javaClass.name.endsWith(".RootPackageJsonTask")) {
                    clearNestedNpmProjectResolvers()
                    setDependsOn(emptyList<Any>())
                    enabled = false
                }
            }
        }
    }
}

val jacocoMergedExcludes = listOf(
    "**/R.class",
    "**/R\$*.class",
    "**/BuildConfig.*",
    "**/Manifest*.*",
    "**/GeneratedKJestMainKt*",
    "**/*Test*.*"
)

tasks.register<JacocoReport>("jestCoverageReportMerged") {
    group = "verification"
    description = "Generates merged JaCoCo XML and CSV coverage reports across all JitDynamo subprojects."
    executionData.from(provider {
        subprojects.flatMap { sub ->
            val jacocoDir = File(sub.layout.buildDirectory.get().asFile, "jacoco")
            if (!jacocoDir.isDirectory) {
                emptyList()
            } else {
                jacocoDir.listFiles()
                    ?.filter { it.isFile && it.extension == "exec" && it.exists() }
                    .orEmpty()
            }
        }
    })
    classDirectories.from(provider {
        val seenClassRelPaths = HashSet<String>()
        val trees = mutableListOf<Any>()
        for (sub in subprojects) {
            val buildDir = sub.layout.buildDirectory.get().asFile
            val candidateDirs = listOf(
                File(buildDir, "classes/kotlin/jvm/main"),
                File(buildDir, "classes/kotlin/main"),
                File(buildDir, "classes/java/main"),
                File(buildDir, "classes/kotlin/android/main")
            ).filter { it.isDirectory }
            for (dir in candidateDirs) {
                val alreadySeenSnapshot = HashSet(seenClassRelPaths)
                trees.add(
                    sub.fileTree(dir) {
                        include("**/*.class")
                        exclude(jacocoMergedExcludes)
                        if (alreadySeenSnapshot.isNotEmpty()) {
                            exclude { details ->
                                !details.isDirectory &&
                                    details.relativePath.pathString in alreadySeenSnapshot
                            }
                        }
                    }
                )
                dir.walkTopDown()
                    .filter { it.isFile && it.extension == "class" }
                    .forEach { file ->
                        seenClassRelPaths.add(file.relativeTo(dir).invariantSeparatorsPath)
                    }
            }
        }
        trees
    })
    sourceDirectories.from(provider {
        subprojects.flatMap { sub ->
            val srcRoot = sub.file("src")
            if (!srcRoot.isDirectory) {
                emptyList()
            } else {
                srcRoot.listFiles()
                    ?.filter { it.isDirectory && (it.name == "main" || it.name.endsWith("Main")) }
                    ?.flatMap { ssDir ->
                        listOf(File(ssDir, "kotlin"), File(ssDir, "java")).filter { it.isDirectory }
                    }
                    .orEmpty()
            }
        }.distinct()
    })
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jestCoverageReportMerged/jestCoverageReportMerged.xml"))
        csv.required.set(true)
        csv.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jestCoverageReportMerged/jestCoverageReportMerged.csv"))
        html.required.set(false)
    }
    mustRunAfter(provider {
        subprojects.flatMap { sub ->
            val names = buildSet {
                addAll(sub.tasks.withType(JacocoReport::class.java).names)
                addAll(sub.tasks.withType(AbstractTestTask::class.java).names)
                addAll(sub.tasks.names.filter { it == "jest" || it.startsWith("jest") })
            }
            names.map { sub.tasks.named(it) }
        }
    })
    onlyIf {
        executionData.files.any { it.exists() && it.length() > 0L }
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
                norm.contains("/src/") && (norm.contains("Main/") || norm.contains("/src/main/")) && !norm.contains("/build/")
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
