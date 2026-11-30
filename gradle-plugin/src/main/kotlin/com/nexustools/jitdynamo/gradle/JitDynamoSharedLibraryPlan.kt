package com.nexustools.jitdynamo.gradle

import java.io.File

/**
 * Resolved topological build plan for a single desktop-native JitDynamo shared library
 * (`jitdynamo.dll`, `libjitdynamo.so`, `libjitdynamo.dylib`, or optional frontend plugin libs).
 */
open class JitDynamoSharedLibraryPlan(
    val stem: String,
    val tierOrder: Int,
    val sharedLibraryFileName: String,
    val importLibraryFileName: String?,
    val konanTarget: String,
    val klibFiles: List<File>,
    val uniqueNames: List<String>,
    val dependencyStems: List<String>,
    val isCoreRuntime: Boolean,
    val isFrontendPlugin: Boolean,
    val linkDirectlyIntoConsumer: Boolean,
    val stageBesideExecutable: Boolean
)
