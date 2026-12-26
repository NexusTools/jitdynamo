import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
    id("com.nexustools.knode.jest")
    jacoco
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

kotlin.target.compilations.maybeCreate("jest")

dependencies {
    compileOnly(gradleApi())
    implementation(libs.kotlin.gradle.plugin)
    implementation(project(":ir"))
    implementation(project(":bytecode"))
    implementation(project(":plugin"))
    implementation(project(":aot-java"))
    implementation(project(":aot-kotlin"))
    implementation(project(":classwrapper"))
    "jestImplementation"(gradleApi())
    "jestImplementation"(gradleTestKit())
    "jestImplementation"("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
}

kjest {
    autoDiscoverSuites.set(true)
    allowLegacyTestSourceSets.set(false)
    timeoutMs.set(60_000L)
}

gradlePlugin {
    testSourceSets(sourceSets.getByName("jest"))
    plugins {
        create("jitDynamoPlugin") {
            id = "com.nexustools.jitdynamo"
            implementationClass = "com.nexustools.jitdynamo.gradle.JitDynamoGradlePlugin"
            displayName = "JitDynamo Multi-Target Compiler & Native Shared Library Plugin"
            description = "Configures jitdynamo shared libraries on desktop native, single-JAR embedding on JVM, single-package embedding on Android/iOS, and AOT class-wrapper generation."
        }
    }
}
