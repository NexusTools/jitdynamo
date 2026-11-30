package com.nexustools.jitdynamo.gradle

/**
 * Target packaging mode selected by [JitDynamoNativeSharedLibraryCatalog] per platform.
 */
enum class JitDynamoPackagingKind {
    SINGLE_JAR,
    SINGLE_ANDROID_PACKAGE,
    SINGLE_IOS_FRAMEWORK,
    SINGLE_WEB_BUNDLE,
    DESKTOP_NATIVE_SHARED_LIBS
}
