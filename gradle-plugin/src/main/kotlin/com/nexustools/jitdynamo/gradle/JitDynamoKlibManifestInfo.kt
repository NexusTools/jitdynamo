package com.nexustools.jitdynamo.gradle

import org.gradle.api.GradleException
import java.io.File
import java.io.StringReader
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Parsed metadata extracted from a Kotlin/Native `.klib` archive or unpacked klib directory.
 */
open class JitDynamoKlibManifestInfo(
    val klibFile: File,
    val uniqueName: String,
    val libraryShortName: String = "",
    val depends: List<String> = emptyList(),
    val targets: List<String> = emptyList(),
    val isInterop: Boolean = false,
    val linkerOpts: List<String> = emptyList()
) {
    companion object {
        fun readOrNull(klibLocation: File, konanTargetName: String? = null): JitDynamoKlibManifestInfo? {
            if (!klibLocation.exists()) return null
            val manifestText: String? = if (klibLocation.isDirectory) {
                val found = listOf(
                    File(klibLocation, "default/manifest"),
                    File(klibLocation, "manifest")
                ).firstOrNull { it.isFile }
                found?.readText(Charsets.UTF_8)
            } else if (klibLocation.isFile && klibLocation.extension.equals("klib", ignoreCase = true)) {
                try {
                    ZipFile(klibLocation).use { zip ->
                        val entry = zip.getEntry("default/manifest") ?: zip.getEntry("manifest")
                        entry?.let { zip.getInputStream(it).bufferedReader(Charsets.UTF_8).readText() }
                    }
                } catch (_: java.util.zip.ZipException) {
                    null
                } catch (_: java.io.IOException) {
                    null
                }
            } else {
                null
            }
            if (manifestText == null) return null
            return parseManifestText(klibLocation, manifestText, konanTargetName)
        }

        fun readFrom(klibLocation: File, konanTargetName: String? = null): JitDynamoKlibManifestInfo {
            if (!klibLocation.exists()) {
                throw GradleException("Klib path does not exist: ${klibLocation.absolutePath}")
            }
            return readOrNull(klibLocation, konanTargetName)
                ?: throw GradleException("No klib manifest found under: ${klibLocation.absolutePath}")
        }

        fun parseManifestText(
            klibLocation: File,
            manifestText: String,
            konanTargetName: String? = null
        ): JitDynamoKlibManifestInfo {
            val props = Properties()
            props.load(StringReader(manifestText))
            val uniqueName = props.getProperty("unique_name")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: klibLocation.nameWithoutExtension
            val shortName = props.getProperty("short_name")?.trim().orEmpty()
            val depends = splitWhitespaceTokens(props.getProperty("depends"))
            val directTargets = splitWhitespaceTokens(props.getProperty("targets"))
            val targets = directTargets.ifEmpty {
                splitWhitespaceTokens(props.getProperty("native_targets"))
            }
            val isInterop = props.getProperty("interop")?.trim()?.equals("true", ignoreCase = true) == true

            val resolvedLinkerOpts = buildList {
                addAll(splitShellTokens(props.getProperty("linkerOpts")))
                if (!konanTargetName.isNullOrBlank()) {
                    val normTarget = JitDynamoNativeSharedLibraryCatalog.toKonanTargetName(konanTargetName)
                    addAll(splitShellTokens(props.getProperty("linkerOpts.$normTarget")))
                }
            }

            return JitDynamoKlibManifestInfo(
                klibFile = klibLocation,
                uniqueName = uniqueName,
                libraryShortName = shortName,
                depends = depends,
                targets = targets,
                isInterop = isInterop,
                linkerOpts = resolvedLinkerOpts
            )
        }

        internal fun splitWhitespaceTokens(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        }

        internal fun splitShellTokens(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var quoteChar = '\u0000'
            var escaping = false
            for (ch in raw.trim()) {
                when {
                    escaping -> {
                        if (ch == '\\' || ch == '"' || ch == '\'' || ch.isWhitespace()) {
                            current.append(ch)
                        } else {
                            current.append('\\').append(ch)
                        }
                        escaping = false
                    }
                    ch == '\\' && quoteChar != '\'' -> escaping = true
                    quoteChar != '\u0000' -> {
                        if (ch == quoteChar) quoteChar = '\u0000' else current.append(ch)
                    }
                    ch == '"' || ch == '\'' -> quoteChar = ch
                    ch.isWhitespace() -> {
                        if (current.isNotEmpty()) {
                            result.add(current.toString())
                            current.clear()
                        }
                    }
                    else -> current.append(ch)
                }
            }
            if (current.isNotEmpty()) {
                result.add(current.toString())
            }
            return result
        }
    }
}
