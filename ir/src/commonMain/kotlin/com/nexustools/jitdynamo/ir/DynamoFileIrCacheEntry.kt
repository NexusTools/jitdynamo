package com.nexustools.jitdynamo.ir

/**
 * Incremental Stage-1 IR cache entry keyed by canonical file path and source content hash.
 */
data class DynamoFileIrCacheEntry(
    val canonicalPath: String,
    val contentHash: String,
    val mtimeMs: Long = 0L,
    val byteLength: Long = 0L,
    val stage1IrModule: DynamoModule,
    val declaredSymbols: Set<String> = emptySet(),
    val dependencyPaths: Set<String> = emptySet()
)
