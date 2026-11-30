package com.nexustools.jitdynamo.gradle

/**
 * Target-specific distribution plan ensuring desktop native uses shared libraries while JVM,
 * Android, iOS, and Web embed portable modules into a single artifact with zero native JIT.
 */
data class JitDynamoPackagingPlan(
    val targetId: String,
    val kind: JitDynamoPackagingKind,
    val singleArtifact: Boolean,
    val embeddedModules: List<String>,
    val sharedLibraries: List<JitDynamoSharedLibraryPlan>,
    val includesNativeJitModule: Boolean
)
