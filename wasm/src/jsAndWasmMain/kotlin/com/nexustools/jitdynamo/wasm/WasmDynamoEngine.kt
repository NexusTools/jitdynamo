package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

/**
 * WebAssembly JIT compiler and runtime execution engine for JS and WasmJS targets.
 * Supports synchronous instantiation ([compileModule]) for NodeJS, Workers, and small
 * modules, and asynchronous instantiation ([compileModuleAsync]) via `WebAssembly.instantiate`
 * to avoid Chromium's 4 KB main-thread synchronous compilation limit.
 */
class WasmDynamoEngine(
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT),
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val mathStrategy: WasmMathIntrinsics.Strategy = WasmMathIntrinsics.Strategy.HYBRID_HOST_AND_PURE,
    val initialMemoryPages: Int = 1,
    val maxMemoryPages: Int = 1024,
    val loopFuelLimit: Long = Long.MAX_VALUE
) : AutoCloseable {
    private val compiler = WasmIrCompiler(
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses,
        mathStrategy = mathStrategy,
        enableFuelWatchdog = loopFuelLimit != Long.MAX_VALUE
    )
    private val modulesByKey = LinkedHashMap<String, WasmCompiledModule>()
    private val keysBySourceFile = LinkedHashMap<String, MutableSet<String>>()

    var isClosed: Boolean = false
        private set

    val activeModuleCount: Int
        get() = modulesByKey.size

    fun compileArtifact(module: DynamoModule): WasmModuleArtifact {
        checkOpen()
        return compiler.compileModule(module)
    }

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String = module.name
    ): WasmCompiledModule {
        checkOpen()
        validatePolicy()
        evictModule(moduleKey)

        val artifact = compiler.compileModule(module)
        val memory = WasmLinearMemory(initialMemoryPages, maxMemoryPages)
        val ctx = WasmExecutionContext(artifact, hooks, stats, memory, loopFuelLimit)
        val ctxId = WasmContextRegistry.allocate(ctx)
        ctx.ctxId = ctxId

        val instance = try {
            WasmPlatformBridge.instantiateSync(
                wasmBytes = artifact.wasmBytes,
                ctxId = ctxId,
                memory = if (artifact.usesLinearMemory) memory.handle else null,
                artifact = artifact
            )
        } catch (t: Throwable) {
            WasmContextRegistry.unregister(ctxId)
            ctx.clear()
            memory.close()
            throw t
        }
        return registerCompiledModule(moduleKey, artifact, memory, ctx, instance)
    }

    suspend fun compileModuleAsync(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String = module.name
    ): WasmCompiledModule {
        checkOpen()
        validatePolicy()
        evictModule(moduleKey)

        val artifact = compiler.compileModule(module)
        val memory = WasmLinearMemory(initialMemoryPages, maxMemoryPages)
        val ctx = WasmExecutionContext(artifact, hooks, stats, memory, loopFuelLimit)
        val ctxId = WasmContextRegistry.allocate(ctx)
        ctx.ctxId = ctxId

        val instance = try {
            WasmPlatformBridge.instantiateAsync(
                wasmBytes = artifact.wasmBytes,
                ctxId = ctxId,
                memory = if (artifact.usesLinearMemory) memory.handle else null,
                artifact = artifact
            )
        } catch (t: Throwable) {
            WasmContextRegistry.unregister(ctxId)
            ctx.clear()
            memory.close()
            throw t
        }
        return registerCompiledModule(moduleKey, artifact, memory, ctx, instance)
    }

    fun evictModule(key: String): Boolean {
        val mod = modulesByKey.remove(key) ?: return false
        val src = mod.declaration.sourceFile
        keysBySourceFile[src]?.let { set ->
            set.remove(key)
            if (set.isEmpty()) keysBySourceFile.remove(src)
        }
        mod.close()
        return true
    }

    fun invalidateFile(sourceFile: String): Int {
        val keys = keysBySourceFile.remove(sourceFile)?.toList() ?: return 0
        var count = 0
        for (k in keys) {
            if (evictModule(k)) count++
        }
        return count
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        val snapshot = modulesByKey.values.toList()
        modulesByKey.clear()
        keysBySourceFile.clear()
        for (mod in snapshot) {
            mod.close()
        }
    }

    private fun registerCompiledModule(
        moduleKey: String,
        artifact: WasmModuleArtifact,
        memory: WasmLinearMemory,
        ctx: WasmExecutionContext,
        instance: WasmInstanceHandle
    ): WasmCompiledModule {
        val compiled = WasmCompiledModule(
            declaration = artifact.module,
            moduleKey = moduleKey,
            artifact = artifact,
            linearMemory = memory,
            stats = stats,
            context = ctx,
            instanceHandle = instance,
            onCloseCallback = { closedMod ->
                if (modulesByKey[moduleKey] === closedMod) {
                    modulesByKey.remove(moduleKey)
                    val src = closedMod.declaration.sourceFile
                    keysBySourceFile[src]?.let { set ->
                        set.remove(moduleKey)
                        if (set.isEmpty()) keysBySourceFile.remove(src)
                    }
                }
            }
        )
        modulesByKey[moduleKey] = compiled
        keysBySourceFile.getOrPut(artifact.module.sourceFile) { LinkedHashSet() }.add(moduleKey)
        return compiled
    }

    private fun checkOpen() {
        if (isClosed) {
            throw DynamoException(this, "WasmDynamoEngine has been closed")
        }
    }

    private fun validatePolicy() {
        val forced = policy.forceTier
        if (forced != null && forced != DynamoExecutionTier.WASM_JIT) {
            throw DynamoException(forced, "WasmDynamoEngine only executes WASM_JIT tier (requested $forced)")
        }
    }
}
