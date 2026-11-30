plugins {
    alias(libs.plugins.kotlinMultiplatform)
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
    macosX64()

    sourceSets {
        commonMain.dependencies {
            api(project(":ir"))
            api(project(":runtime-spi"))
            api(project(":interpreter"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
