package com.nexustools.jitdynamo.gradle

import com.nexustools.jitdynamo.ir.DynamoModule
import java.io.File

/**
 * Whole-library / package-graph frontend Service Provider Interface (SPI).
 *
 * Implementations (such as `NjsNpmFrontendProvider` or `KphpComposerFrontendProvider`) compile
 * an entire directory, workspace, or dependency graph into linked [DynamoModule] IR units.
 */
interface JitDynamoLibraryFrontendProvider {
    val id: String

    val manifestFileNames: Set<String>
        get() = emptySet()

    val fileExtensions: Set<String>
        get() = emptySet()

    fun canCompileDirectory(rootDir: File): Boolean {
        if (!rootDir.isDirectory) return false
        if (manifestFileNames.any { File(rootDir, it).isFile }) return true
        if (fileExtensions.isEmpty()) return false
        val normalizedExts = fileExtensions.map { it.trimStart('.').lowercase() }.toSet()
        return rootDir.walkTopDown().any { file ->
            file.isFile && file.extension.lowercase() in normalizedExts
        }
    }

    fun compileLibrary(rootDir: File, basePackage: String): List<DynamoModule>
}
