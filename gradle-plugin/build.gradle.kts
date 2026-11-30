import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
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

dependencies {
    compileOnly(gradleApi())
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20")
    implementation(project(":ir"))
    implementation(project(":aot-java"))
    implementation(project(":aot-kotlin"))
    implementation(project(":classwrapper"))
    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}

gradlePlugin {
    plugins {
        create("jitDynamoPlugin") {
            id = "com.nexustools.jitdynamo"
            implementationClass = "com.nexustools.jitdynamo.gradle.JitDynamoGradlePlugin"
            displayName = "JitDynamo Multi-Target Compiler & Native Shared Library Plugin"
            description = "Configures jitdynamo shared libraries on desktop native, single-JAR embedding on JVM, single-package embedding on Android/iOS, and AOT class-wrapper generation."
        }
    }
}
