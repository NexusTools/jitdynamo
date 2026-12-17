package com.nexustools.jitdynamo.gradle

import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider

/**
 * Typed SPI registration entry stored in `project.extensions.extraProperties` under
 * [EXTRA_KEY] (`"com.nexustools.native.sharedKlibProviders"`) so sibling plugins can advertise
 * prebuilt Tier 0 `klib` shared libraries and facade caches to [JitDynamoNativeSharedLinkHook]
 * without hardcoded task names or reflection.
 */
data class JitDynamoSharedKlibProvider(
    val priority: Int,
    val task: Any,
    val outputSharedLibsDir: Provider<Directory>,
    val facadeCacheRootDir: Provider<Directory>? = null,
    val cachedLibrariesManifestFile: Provider<RegularFile>? = null,
    val linkTaskName: String? = null
) {
    companion object {
        const val EXTRA_KEY = "com.nexustools.native.sharedKlibProviders"
    }
}
