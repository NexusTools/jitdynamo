plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.nexustools.knode.jest")
}

kotlin {
    applyDefaultHierarchyTemplate()

    // Desktop Native Targets ONLY (never Android, iOS, JS, or Wasm)
    mingwX64()
    linuxX64()
    linuxArm64 {
        compilations.getByName("main") {
            cinterops {
                val dynamo_icache by creating
            }
        }
    }
    macosArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":native-codegen"))
            api(project(":runtime-spi"))
            api(project(":interpreter"))
        }
        val commonJest = maybeCreate("commonJest").apply {
            dependencies {
                implementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
            }
        }
        val mingwJest = maybeCreate("mingwJest").apply {
            dependsOn(commonJest)
        }
    }
}

kjest {
    autoDiscoverSuites.set(true)
    allowLegacyTestSourceSets.set(false)
}
