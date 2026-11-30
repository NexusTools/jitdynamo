package com.nexustools.jitdynamo.jvm

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Unloadable hierarchical [ClassLoader] defining JVM `.class` byte maps in memory with automatic
 * parent delegation, dependency-ordered resolution, and clean reference release via [close].
 */
class DynamoClassLoader @JvmOverloads constructor(
    val parentLoader: ClassLoader? = DynamoClassLoader::class.java.classLoader
) : ClassLoader(parentLoader), AutoCloseable {
    private val pendingBytes = ConcurrentHashMap<String, ByteArray>()
    private val definedClasses = ConcurrentHashMap<String, Class<*>>()
    private val storedBytes = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    var isClosed: Boolean = false
        private set

    fun defineAll(classes: Map<String, ByteArray>): Map<String, Class<*>> {
        check(!isClosed) { "Cannot define classes on a closed DynamoClassLoader" }
        val binaryNames = ArrayList<String>(classes.size)
        for ((rawName, bytes) in classes) {
            val binaryName = rawName.removeSuffix(".class").replace('/', '.')
            val copy = bytes.copyOf()
            storedBytes[binaryName] = copy
            if (!definedClasses.containsKey(binaryName)) {
                pendingBytes[binaryName] = copy
            }
            binaryNames.add(binaryName)
        }

        val result = LinkedHashMap<String, Class<*>>(binaryNames.size)
        for (binaryName in binaryNames) {
            val loaded = loadClass(binaryName, true)
            result[binaryName] = loaded
        }
        return result
    }

    fun getDefinedClass(name: String): Class<*>? =
        definedClasses[name.replace('/', '.')]

    fun getClassBytes(name: String): ByteArray? =
        storedBytes[name.replace('/', '.')]?.copyOf()

    override fun findClass(name: String): Class<*> {
        if (isClosed) {
            throw ClassNotFoundException("DynamoClassLoader is closed: $name")
        }
        definedClasses[name]?.let { return it }
        val bytes = pendingBytes.remove(name) ?: throw ClassNotFoundException(name)
        val defined = defineClass(name, bytes, 0, bytes.size)
        definedClasses[name] = defined
        return defined
    }

    override fun getResourceAsStream(name: String): InputStream? {
        if (!isClosed && name.endsWith(".class")) {
            val binaryName = name.removeSuffix(".class").replace('/', '.')
            val bytes = storedBytes[binaryName]
            if (bytes != null) {
                return ByteArrayInputStream(bytes)
            }
        }
        return super.getResourceAsStream(name)
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        pendingBytes.clear()
        definedClasses.clear()
        storedBytes.clear()
        JvmHooksContext.unregisterClassLoader(this)
    }
}
