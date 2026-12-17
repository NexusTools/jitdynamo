package com.nexustools.jitdynamo.jvm

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.net.URISyntaxException
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.tools.Diagnostic
import javax.tools.DiagnosticCollector
import javax.tools.FileObject
import javax.tools.ForwardingJavaFileManager
import javax.tools.JavaCompiler
import javax.tools.JavaFileManager
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.StandardJavaFileManager
import javax.tools.ToolProvider

/**
 * Content-cached in-memory `javac` compiler backed by [ToolProvider.getSystemJavaCompiler].
 */
class JvmJavaSourceCompiler @JvmOverloads constructor(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, Map<String, ByteArray>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, ByteArray>>?): Boolean =
            size > maxEntries
    }
    private val invocationCounter = AtomicLong(0L)
    private val cacheHitCounter = AtomicLong(0L)

    init {
        require(maxEntries >= 0) { "maxEntries must be >= 0, got $maxEntries" }
    }

    val compilationCount: Long get() = invocationCounter.get()
    val cacheHitCount: Long get() = cacheHitCounter.get()
    val cacheSize: Int get() = synchronized(cacheLock) { cache.size }

    fun compile(
        sources: Map<String, String>,
        options: List<String> = emptyList()
    ): Map<String, ByteArray> {
        require(sources.isNotEmpty()) { "sources must not be empty" }
        val key = computeCacheKey(sources, options)
        synchronized(cacheLock) { cache[key] }?.let { cached ->
            cacheHitCounter.incrementAndGet()
            return cached.mapValues { (_, bytes) -> bytes.copyOf() }
        }

        val compiler: JavaCompiler = ToolProvider.getSystemJavaCompiler()
            ?: throw IllegalStateException("System JavaCompiler is unavailable (JDK required)")

        invocationCounter.incrementAndGet()
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        val standardFileManager: StandardJavaFileManager = compiler.getStandardFileManager(
            diagnostics,
            Locale.ROOT,
            StandardCharsets.UTF_8
        )
        val emittedClasses = LinkedHashMap<String, ByteArrayOutputStream>()
        val memoryManager = InMemoryClassFileManager(standardFileManager, emittedClasses)

        val effectiveOptions = buildCompilerOptions(options)
        val sourceObjects = sources.entries.map { (className, code) ->
            InMemoryJavaSource(className, code)
        }

        val succeeded: Boolean = try {
            val task = compiler.getTask(
                null,
                memoryManager,
                diagnostics,
                effectiveOptions,
                null,
                sourceObjects
            )
            task.call()
        } finally {
            try {
                memoryManager.close()
            } finally {
                standardFileManager.close()
            }
        }

        if (!succeeded) {
            val errors = diagnostics.diagnostics
                .filter { it.kind == Diagnostic.Kind.ERROR }
                .joinToString("\n") { diag ->
                    val src = diag.source?.name ?: "<unknown>"
                    "$src:${diag.lineNumber}:${diag.columnNumber}: ${diag.getMessage(Locale.ROOT)}"
                }
            throw IllegalStateException("javac compilation failed:\n$errors")
        }

        val compiled = emittedClasses.mapValues { (_, baos) -> baos.toByteArray() }
        if (maxEntries > 0) {
            synchronized(cacheLock) {
                cache[key] = compiled
            }
        }
        return compiled.mapValues { (_, bytes) -> bytes.copyOf() }
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
        cacheHitCounter.set(0L)
    }

    private fun buildCompilerOptions(options: List<String>): List<String> {
        if (options.any { it == "-classpath" || it == "-cp" || it == "--class-path" }) {
            return options
        }
        val cpEntries = LinkedHashSet<String>()
        System.getProperty("java.class.path")
            ?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }
            ?.forEach { cpEntries.add(it) }

        var cl: ClassLoader? = JvmJavaSourceCompiler::class.java.classLoader
        while (cl != null) {
            if (cl is URLClassLoader) {
                for (url in cl.urLs) {
                    if (url.protocol == "file") {
                        try {
                            cpEntries.add(File(url.toURI()).absolutePath)
                        } catch (_: URISyntaxException) {
                            cpEntries.add(url.path)
                        }
                    }
                }
            }
            cl = cl.parent
        }

        return if (cpEntries.isEmpty()) {
            options
        } else {
            options + listOf("-classpath", cpEntries.joinToString(File.pathSeparator))
        }
    }

    private fun computeCacheKey(sources: Map<String, String>, options: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (opt in options) {
            digest.update(opt.toByteArray(StandardCharsets.UTF_8))
            digest.update(0)
        }
        digest.update(1)
        for (name in sources.keys.sorted()) {
            digest.update(name.toByteArray(StandardCharsets.UTF_8))
            digest.update(0)
            digest.update(sources.getValue(name).toByteArray(StandardCharsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private class InMemoryJavaSource(
        className: String,
        private val code: String
    ) : SimpleJavaFileObject(
        URI.create("string:///${className.replace('.', '/')}${JavaFileObject.Kind.SOURCE.extension}"),
        JavaFileObject.Kind.SOURCE
    ) {
        override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = code
    }

    private class InMemoryClassFile(
        className: String,
        private val baos: ByteArrayOutputStream
    ) : SimpleJavaFileObject(
        URI.create("mem:///${className.replace('.', '/')}${JavaFileObject.Kind.CLASS.extension}"),
        JavaFileObject.Kind.CLASS
    ) {
        override fun openOutputStream(): OutputStream = baos
    }

    private class InMemoryClassFileManager(
        fileManager: StandardJavaFileManager,
        private val outputs: MutableMap<String, ByteArrayOutputStream>
    ) : ForwardingJavaFileManager<StandardJavaFileManager>(fileManager) {
        override fun getJavaFileForOutput(
            location: JavaFileManager.Location,
            className: String,
            kind: JavaFileObject.Kind,
            sibling: FileObject?
        ): JavaFileObject {
            val baos = ByteArrayOutputStream()
            outputs[className] = baos
            return InMemoryClassFile(className, baos)
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
    }
}
