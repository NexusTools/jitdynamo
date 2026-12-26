package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.bytecode.DynamoBytecodeOptions
import com.nexustools.jitdynamo.bytecode.DynamoBytecodeWriter
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe bounded SHA-256 content-addressed cache of emitted JVM `.class` byte maps,
 * keyed by JVM compilation options and canonical `.dynbc` IR bytecode.
 */
class JvmBytecodeCache @JvmOverloads constructor(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    data class CacheEntry(
        val classBytes: Map<String, ByteArray>,
        val bindingsSnapshot: List<JvmHooksContext.FunctionBinding>,
        val topLevelInitFunctionId: String?,
        val optimizedModule: DynamoModule? = null
    )

    private val cacheLock = Any()
    private val entries = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > maxEntries
    }
    private val hitCounter = AtomicLong(0L)
    private val missCounter = AtomicLong(0L)

    init {
        require(maxEntries >= 0) { "maxEntries must be >= 0, got $maxEntries" }
    }

    val size: Int get() = synchronized(cacheLock) { entries.size }
    val hitCount: Long get() = hitCounter.get()
    val missCount: Long get() = missCounter.get()

    fun get(sha256Key: String): CacheEntry? {
        val hit = synchronized(cacheLock) { entries[sha256Key] }
        if (hit != null) {
            hitCounter.incrementAndGet()
        } else {
            missCounter.incrementAndGet()
        }
        return hit
    }

    fun getClassBytes(sha256Key: String): Map<String, ByteArray>? = get(sha256Key)?.classBytes

    fun put(sha256Key: String, entry: CacheEntry) {
        if (maxEntries <= 0) return
        synchronized(cacheLock) {
            entries[sha256Key] = entry
        }
    }

    fun putClassBytes(sha256Key: String, classBytes: Map<String, ByteArray>) {
        put(sha256Key, CacheEntry(classBytes, emptyList(), null))
    }

    fun evict(sha256Key: String): Boolean = synchronized(cacheLock) { entries.remove(sha256Key) != null }

    fun clear() {
        synchronized(cacheLock) {
            entries.clear()
        }
        hitCounter.set(0L)
        missCounter.set(0L)
    }

    @JvmOverloads
    fun computeModuleKey(
        module: DynamoModule,
        optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
        customPassIds: List<String> = emptyList(),
        dexCompatible: Boolean = false,
        intrinsicRegistryFingerprint: String = "",
        tier: DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE,
        requiresLoopHooks: Boolean = true
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest))
        out.writeInt(FORMAT_VERSION)
        out.writeInt(tier.ordinal)
        out.writeInt(optimizationLevel.ordinal)
        writeStringList(out, customPassIds)
        out.writeBoolean(dexCompatible)
        out.writeBoolean(requiresLoopHooks)
        writeString(out, intrinsicRegistryFingerprint)
        val canonicalModuleBytes = DynamoBytecodeWriter.writeModule(
            module,
            DynamoBytecodeOptions(includeDebugInfo = true)
        )
        out.writeInt(canonicalModuleBytes.size)
        out.write(canonicalModuleBytes)
        out.flush()
        return digestBytesToHex(digest.digest())
    }

    fun computeFunctionKey(fn: DynamoFunctionDecl): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest))
        out.writeInt(FORMAT_VERSION)
        val canonicalFnBytes = DynamoBytecodeWriter.writeFunction(
            fn,
            DynamoBytecodeOptions(includeDebugInfo = true)
        )
        out.writeInt(canonicalFnBytes.size)
        out.write(canonicalFnBytes)
        out.flush()
        return digestBytesToHex(digest.digest())
    }

    private fun writeStringList(out: DataOutputStream, list: List<String>) {
        out.writeInt(list.size)
        for (s in list) writeString(out, s)
    }

    private fun writeString(out: DataOutputStream, str: String) {
        val bytes = str.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 1024
        private const val FORMAT_VERSION = 4

        fun sha256Hex(bytes: ByteArray): String =
            digestBytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun digestBytesToHex(digest: ByteArray): String {
            val chars = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val b = digest[i].toInt() and 0xFF
                chars[i * 2] = hex[b ushr 4]
                chars[i * 2 + 1] = hex[b and 0x0F]
            }
            return String(chars)
        }
    }
}
