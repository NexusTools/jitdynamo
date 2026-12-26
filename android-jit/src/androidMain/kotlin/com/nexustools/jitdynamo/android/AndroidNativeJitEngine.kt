package com.nexustools.jitdynamo.android

import android.os.Build
import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.native.NativeArchitecture
import com.nexustools.jitdynamo.native.NativeFrameLayout
import com.nexustools.jitdynamo.native.NativeIrCompiler
import com.nexustools.jitdynamo.native.NativeModuleCompileContext
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Android Tier 1 Native JIT engine compiling [DynamoModule]s at `O3` for the active Android ABI
 * (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`) into strict W^X anonymous memory via JNI,
 * with zero-copy direct [ByteBuffer] [com.nexustools.jitdynamo.spi.DynamoLinearArena] execution
 * and policy-governed Tier 0 [DynamoInterpreter] fallback when W^X or ABI support is unavailable.
 */
class AndroidNativeJitEngine internal constructor(
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(),
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val enableLoopFuelCheck: Boolean = false,
    internal val bridgeOps: AndroidNativeBridgeOps,
    private val hostAbiOverride: String?
) : AutoCloseable {

    constructor(
        policy: DynamoTieringPolicy = DynamoTieringPolicy(),
        stats: DynamoExecutionStats = DynamoExecutionStats(),
        optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
        intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
        customPasses: List<DynamoIrOptimizationPass> = emptyList(),
        enableLoopFuelCheck: Boolean = false
    ) : this(
        policy = policy,
        stats = stats,
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses,
        enableLoopFuelCheck = enableLoopFuelCheck,
        bridgeOps = AndroidNativeJitBridge,
        hostAbiOverride = null
    )

    val capability: AndroidJitCapabilityStatus = probeCapability()

    private val engineLock = Any()
    private val ownedModules = ArrayList<AndroidNativeCompiledModule>()
    private val modulesByKey = LinkedHashMap<String, AndroidNativeCompiledModule>()
    private val generationCounter = AtomicLong(0L)
    private val closedFlag = AtomicBoolean(false)

    val activeModuleCount: Int
        get() = synchronized(engineLock) { ownedModules.size }

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String = module.name
    ): AndroidNativeCompiledModule {
        if (closedFlag.get()) {
            throw DynamoException(null, "AndroidNativeJitEngine has been closed")
        }
        validatePolicy()

        if (synchronized(engineLock) { moduleKey in modulesByKey }) {
            evictModule(moduleKey)
        }

        val generation = generationCounter.incrementAndGet()
        val compiledModule = if (policy.forceTier == DynamoExecutionTier.INTERPRETER) {
            compileInterpreterFallbackModule(
                module = module,
                hooks = hooks,
                moduleKey = moduleKey,
                generation = generation,
                reason = "policy.forceTier=INTERPRETER"
            )
        } else if (!capability.isJitAvailable) {
            if (!policy.allowInterpreterFallback) {
                throw DynamoException(
                    null,
                    "Android Native JIT unavailable (${capability.state}: ${capability.detail}) with allowInterpreterFallback=false"
                )
            }
            compileInterpreterFallbackModule(
                module = module,
                hooks = hooks,
                moduleKey = moduleKey,
                generation = generation,
                reason = "${capability.state}: ${capability.detail}"
            )
        } else {
            compileNativeOrFallback(
                module = module,
                hooks = hooks,
                moduleKey = moduleKey,
                generation = generation
            )
        }

        var displaced: AndroidNativeCompiledModule? = null
        synchronized(engineLock) {
            if (closedFlag.get()) {
                compiledModule.close()
                throw DynamoException(null, "AndroidNativeJitEngine has been closed")
            }
            displaced = modulesByKey[moduleKey]
            if (displaced != null) {
                ownedModules.remove(displaced)
            }
            ownedModules.add(compiledModule)
            modulesByKey[moduleKey] = compiledModule
        }
        displaced?.close()
        return compiledModule
    }

    fun evictModule(key: String): Boolean {
        val target = synchronized(engineLock) {
            val found = modulesByKey.remove(key)
                ?: ownedModules.firstOrNull { it.moduleKey == key || it.declaration.name == key }
                ?: return false
            ownedModules.remove(found)
            if (found.moduleKey != key && modulesByKey[found.moduleKey] === found) {
                modulesByKey.remove(found.moduleKey)
            }
            found
        }
        target.close()
        return true
    }

    fun invalidateFile(path: String): Int {
        val normalizedTarget = path.replace('\\', '/')
        val matches = synchronized(engineLock) {
            val found = ownedModules.filter { it.declaration.sourceFile.replace('\\', '/') == normalizedTarget }
            if (found.isEmpty()) return 0
            for (mod in found) {
                ownedModules.remove(mod)
                if (modulesByKey[mod.moduleKey] === mod) {
                    modulesByKey.remove(mod.moduleKey)
                }
            }
            found
        }
        for (mod in matches) {
            mod.close()
        }
        return matches.size
    }

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        val snapshot = synchronized(engineLock) {
            val list = ownedModules.toList()
            ownedModules.clear()
            modulesByKey.clear()
            list
        }
        for (mod in snapshot) {
            mod.close()
        }
    }

    private fun compileNativeOrFallback(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String,
        generation: Long
    ): AndroidNativeCompiledModule {
        val arch = capability.architecture
            ?: throw DynamoException(null, "Missing NativeArchitecture for ${capability.abiName}")
        val abi = NativeArchitecture.androidAbiFor(arch)
        val compiler = NativeIrCompiler(
            abi = abi,
            optimizationLevel = optimizationLevel,
            intrinsicRegistry = intrinsicRegistry,
            customPasses = customPasses,
            enableLoopFuelCheck = enableLoopFuelCheck
        )
        val effectiveModule = compiler.optimizeModule(module)
        val moduleCompileContext = NativeModuleCompileContext(effectiveModule)
        val slotCount = moduleCompileContext.functionCount.coerceAtLeast(1)
        val directCallTableBuffer = ByteBuffer
            .allocateDirect(slotCount * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        val directCallTablePtr = bridgeOps.directBufferAddress(directCallTableBuffer)

        val entries = ArrayList<AndroidNativeCompiledModule.AndroidNativeFunctionEntry>(moduleCompileContext.functionCount)
        try {
            for (fn in moduleCompileContext.functions) {
                val unit = compiler.compileOptimized(fn, moduleCompileContext)
                val codeHandle = bridgeOps.allocAndSealCode(unit.machineCode)
                val entry = AndroidNativeCompiledModule.AndroidNativeFunctionEntry(
                    unit = unit,
                    codeHandlePtr = codeHandle,
                    codeByteLength = unit.machineCode.size
                )
                entries.add(entry)
                if (unit.moduleCalleeSlot >= 0 && unit.moduleCalleeSlot < slotCount) {
                    val byteOff = unit.moduleCalleeSlot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_BYTES
                    directCallTableBuffer.putLong(byteOff, codeHandle)
                    directCallTableBuffer.putLong(byteOff + 8, 0L)
                }
            }
        } catch (e: Error) {
            freeEntries(entries)
            moduleCompileContext.classHierarchy.clear()
            throw e
        } catch (t: Throwable) {
            freeEntries(entries)
            moduleCompileContext.classHierarchy.clear()
            stats.recordPromotionFailure()
            policy.onPromotionFailure?.invoke(module.name, t)
            if (!policy.allowInterpreterFallback) {
                if (t is DynamoException) throw t
                throw DynamoException(t, "Android Native JIT compilation failed for '${module.name}': ${t.message}", t)
            }
            return compileInterpreterFallbackModule(
                module = effectiveModule,
                hooks = hooks,
                moduleKey = moduleKey,
                generation = generation,
                reason = "Native compilation failed (${t.message}); fell back to Tier 0 interpreter",
                alreadyOptimized = true
            )
        }

        return AndroidNativeCompiledModule(
            declaration = effectiveModule,
            moduleKey = moduleKey,
            generation = generation,
            capability = capability,
            activeTierReason = "NATIVE_JIT (${capability.abiName}, ${abi.name}, pageSize=${capability.pageSizeBytes})",
            stats = stats,
            bridgeOps = bridgeOps,
            nativeFunctions = entries,
            interpretedModule = null,
            directCallTableBuffer = directCallTableBuffer,
            directCallTablePtr = directCallTablePtr,
            classHierarchyTable = moduleCompileContext.classHierarchy,
            hooks = hooks,
            onCloseCallback = ::removeClosedModule
        )
    }

    private fun compileInterpreterFallbackModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String,
        generation: Long,
        reason: String,
        alreadyOptimized: Boolean = false
    ): AndroidNativeCompiledModule {
        val effectiveModule = if (alreadyOptimized ||
            (optimizationLevel == DynamoOptimizationLevel.O0 && customPasses.isEmpty())
        ) {
            module
        } else {
            DynamoOptimizationPipeline(
                level = optimizationLevel,
                intrinsicRegistry = intrinsicRegistry,
                customPasses = customPasses
            ).optimizeModule(module)
        }
        val interpreter = DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            stats = stats,
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val interpretedModule = interpreter.compileModule(effectiveModule)
        return AndroidNativeCompiledModule(
            declaration = effectiveModule,
            moduleKey = moduleKey,
            generation = generation,
            capability = capability,
            activeTierReason = reason,
            stats = stats,
            bridgeOps = bridgeOps,
            nativeFunctions = emptyList(),
            interpretedModule = interpretedModule,
            directCallTableBuffer = null,
            directCallTablePtr = 0L,
            classHierarchyTable = null,
            hooks = hooks,
            onCloseCallback = ::removeClosedModule
        )
    }

    private fun freeEntries(entries: List<AndroidNativeCompiledModule.AndroidNativeFunctionEntry>) {
        for (entry in entries) {
            if (entry.codeHandlePtr != 0L && entry.codeByteLength > 0) {
                bridgeOps.freeCode(entry.codeHandlePtr, entry.codeByteLength)
            }
        }
    }

    private fun removeClosedModule(mod: AndroidNativeCompiledModule) {
        if (closedFlag.get()) return
        synchronized(engineLock) {
            if (!closedFlag.get()) {
                ownedModules.remove(mod)
                if (modulesByKey[mod.moduleKey] === mod) {
                    modulesByKey.remove(mod.moduleKey)
                }
            }
        }
    }

    private fun probeCapability(): AndroidJitCapabilityStatus {
        val resolvedAbi = hostAbiOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (bridgeOps.isLoaded) {
                bridgeOps.abiName().trim().ifEmpty { detectJvmAbiHint() }
            } else {
                detectJvmAbiHint()
            }

        val arch = NativeArchitecture.fromAndroidAbi(resolvedAbi)
        if (arch == null) {
            return AndroidJitCapabilityStatus(
                state = AndroidJitCapabilityStatus.State.UNAVAILABLE_UNSUPPORTED_ABI,
                abiName = resolvedAbi,
                architecture = null,
                pageSizeBytes = 0,
                detail = "Unsupported Android ABI '$resolvedAbi' for Native JIT"
            )
        }
        if (!bridgeOps.isLoaded) {
            return AndroidJitCapabilityStatus(
                state = AndroidJitCapabilityStatus.State.UNAVAILABLE_JNI_NOT_LOADED,
                abiName = resolvedAbi,
                architecture = arch,
                pageSizeBytes = 0,
                detail = "Native JNI library 'jitdynamo_android' is not loaded"
            )
        }
        val probeRc = bridgeOps.probeWxCapability()
        val pageSize = bridgeOps.pageSizeBytes()
        if (probeRc != 0) {
            return AndroidJitCapabilityStatus(
                state = AndroidJitCapabilityStatus.State.UNAVAILABLE_WX_EXECMEM_DENIED,
                abiName = resolvedAbi,
                architecture = arch,
                pageSizeBytes = pageSize,
                detail = "W^X anonymous mmap/mprotect probe denied (err=$probeRc)"
            )
        }
        return AndroidJitCapabilityStatus(
            state = AndroidJitCapabilityStatus.State.AVAILABLE,
            abiName = resolvedAbi,
            architecture = arch,
            pageSizeBytes = pageSize,
            detail = "Native JIT available on $resolvedAbi ($arch, pageSize=$pageSize)"
        )
    }

    private fun detectJvmAbiHint(): String {
        val buildAbi = Build.SUPPORTED_ABIS?.firstOrNull()?.trim().orEmpty()
        if (buildAbi.isNotEmpty()) return buildAbi
        return when (System.getProperty("os.arch").orEmpty().lowercase()) {
            "aarch64", "arm64" -> "arm64-v8a"
            "amd64", "x86_64" -> "x86_64"
            "arm", "armv7l", "armeabi-v7a" -> "armeabi-v7a"
            "x86", "i386", "i686" -> "x86"
            "riscv64" -> "riscv64"
            else -> System.getProperty("os.arch").orEmpty()
        }
    }

    private fun validatePolicy() {
        if (policy.forceTier == DynamoExecutionTier.INTERPRETER && !policy.allowInterpreterFallback) {
            throw DynamoException(
                null,
                "DynamoExecutionTier.INTERPRETER forced while allowInterpreterFallback=false"
            )
        }
        if (policy.forceTier == DynamoExecutionTier.JVM_BYTECODE ||
            policy.forceTier == DynamoExecutionTier.JVM_JAVAC
        ) {
            throw DynamoException(
                null,
                "JVM execution tier ${policy.forceTier} is unsupported by AndroidNativeJitEngine"
            )
        }
    }
}
