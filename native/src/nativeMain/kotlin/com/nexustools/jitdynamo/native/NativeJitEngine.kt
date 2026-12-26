package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlinx.cinterop.Arena
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.set
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Tiered Native JIT execution engine coordinating Tier 0 [DynamoInterpreter] warm-up,
 * default `O3` IR optimization, hotness-driven Tier 1 promotion via [NativeIrCompiler] +
 * module-scoped [NativeCodeSlab] / [NativeExecutableMemory], direct native-to-native `CALL_DIRECT`
 * dispatch, C-ABI runtime dispatch via [NativeRuntimeTrampoline], and deterministic module/file eviction.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
class NativeJitEngine(
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(),
    val targetArchitecture: NativeArchitecture = NativeArchitecture.currentHost(),
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val enableLoopFuelCheck: Boolean = false,
    val defaultLoopFuel: Long = Long.MAX_VALUE
) : AutoCloseable {

    private val abi: NativeCallingConvention = NativeArchitecture.defaultAbiFor(targetArchitecture)
    private val compiler = NativeIrCompiler(
        abi = abi,
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses,
        enableLoopFuelCheck = enableLoopFuelCheck
    )
    private val trampoline = NativeRuntimeTrampoline()
    private val engineLock = NativeConditionLock()
    private val ownedFunctions = ArrayList<NativeCompiledFunction>()
    private val ownedModules = ArrayList<NativeCompiledModule>()
    private val modulesByKey = LinkedHashMap<String, NativeCompiledModule>()
    private val generationCounter = AtomicLong(0L)
    private val closedFlag = AtomicInt(0)

    val activeModuleCount: Int
        get() = engineLock.withLock { ownedModules.size }

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String = module.name
    ): NativeCompiledModule {
        if (closedFlag.load() != 0) {
            throw DynamoException(null, "NativeJitEngine has been closed")
        }
        validatePolicy()

        // Deterministically evict & free any superseded module registered under the same key.
        if (engineLock.withLock { moduleKey in modulesByKey }) {
            evictModule(moduleKey)
        }

        val eagerNative = shouldCompileEagerly()
        val effectiveModule = if (eagerNative) compiler.optimizeModule(module) else module
        val moduleCompileContext = NativeModuleCompileContext(effectiveModule)
        val generation = generationCounter.fetchAndAdd(1) + 1L
        val functionLookup = LinkedHashMap<String, DynamoCompiledFunction>()
        val byId = LinkedHashMap<String, NativeCompiledFunction>()
        val byName = LinkedHashMap<String, NativeCompiledFunction>()
        val moduleOwned = ArrayList<NativeCompiledFunction>()

        val codeSlab = NativeCodeSlab()
        val directTableArena = Arena()
        val slotCount = moduleCompileContext.functionCount.coerceAtLeast(1)
        val directCallTable: CArrayPointer<LongVar> = directTableArena.allocArray(
            slotCount * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
        )
        for (i in 0 until slotCount * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS) {
            directCallTable[i] = 0L
        }

        var publishedModule: NativeCompiledModule? = null

        try {
            // Interpreter runs with O0 because effectiveModule is already optimized once by compiler.
            val interpreter = if (!eagerNative) {
                createInterpreter(hooks, functionLookup, byId)
            } else {
                null
            }
            val interpretedModule = interpreter?.compileModule(effectiveModule)

            fun getOrCompileClosure(decl: DynamoFunctionDecl): NativeCompiledFunction {
                val existing = engineLock.withLock { byId[decl.id] }
                if (existing != null) return existing
                val interpFn = interpreter?.compileFunction(decl)
                val slot = moduleCompileContext.slotOf(decl.id) ?: -1
                val created = NativeCompiledFunction(
                    declaration = decl,
                    hooks = hooks,
                    policy = policy,
                    stats = stats,
                    trampoline = trampoline,
                    compiler = compiler,
                    targetArchitecture = targetArchitecture,
                    functionLookup = functionLookup,
                    closureCompiler = ::getOrCompileClosure,
                    interpretedFn = interpFn,
                    moduleCompileContext = moduleCompileContext,
                    classHierarchy = moduleCompileContext.classHierarchy,
                    directCallTable = directCallTable,
                    moduleCalleeSlot = slot,
                    ownerSlab = codeSlab,
                    moduleAlreadyOptimized = eagerNative,
                    defaultLoopFuel = defaultLoopFuel
                )
                val winner = engineLock.withLock {
                    byId[decl.id]?.let { return@withLock it }
                    byId[decl.id] = created
                    if (decl.name !in byName) byName[decl.name] = created
                    functionLookup[decl.id] = created
                    if (decl.name !in functionLookup) functionLookup[decl.name] = created
                    moduleOwned.add(created)
                    ownedFunctions.add(created)
                    publishedModule?.let { mod ->
                        created.attachOwnerModule(mod)
                        mod.registerDynamicFunction(created)
                    }
                    created
                }
                if (winner === created && eagerNative) {
                    created.compileNativeNow(deferSlabSeal = false)
                }
                return winner
            }

            for (fnDecl in effectiveModule.allFunctions()) {
                val interpFn = interpretedModule?.compiledFunctionsById?.get(fnDecl.id)
                val slot = moduleCompileContext.slotOf(fnDecl.id) ?: -1
                val compiledFn = NativeCompiledFunction(
                    declaration = fnDecl,
                    hooks = hooks,
                    policy = policy,
                    stats = stats,
                    trampoline = trampoline,
                    compiler = compiler,
                    targetArchitecture = targetArchitecture,
                    functionLookup = functionLookup,
                    closureCompiler = ::getOrCompileClosure,
                    interpretedFn = interpFn,
                    moduleCompileContext = moduleCompileContext,
                    classHierarchy = moduleCompileContext.classHierarchy,
                    directCallTable = directCallTable,
                    moduleCalleeSlot = slot,
                    ownerSlab = codeSlab,
                    moduleAlreadyOptimized = eagerNative,
                    defaultLoopFuel = defaultLoopFuel
                )
                byId[fnDecl.id] = compiledFn
                byName[fnDecl.name] = compiledFn
                functionLookup[fnDecl.id] = compiledFn
                if (fnDecl.name !in functionLookup) {
                    functionLookup[fnDecl.name] = compiledFn
                }
                moduleOwned.add(compiledFn)
            }

            if (eagerNative) {
                for (compiledFn in moduleOwned) {
                    compiledFn.compileNativeNow(deferSlabSeal = true)
                }
                codeSlab.sealPendingChunks()
            }

            val topInit = effectiveModule.topLevelInit?.let { byId[it.id] }
            val defaultTier = if (eagerNative) DynamoExecutionTier.NATIVE_JIT else DynamoExecutionTier.INTERPRETER
            val compiledModule = NativeCompiledModule(
                declaration = effectiveModule,
                moduleKey = moduleKey,
                generation = generation,
                compiledFunctionsById = byId,
                compiledFunctionsByName = byName,
                topLevelInitFn = topInit,
                allOwnedFunctions = moduleOwned,
                defaultTier = defaultTier,
                directCallTable = directCallTable,
                directCallTableSlotCount = slotCount,
                directCallTableArena = directTableArena,
                codeSlab = codeSlab,
                classHierarchyTable = moduleCompileContext.classHierarchy,
                functionLookup = functionLookup,
                onCloseCallback = { closedMod, closedFns ->
                    if (closedFlag.load() == 0) {
                        engineLock.withLock {
                            if (closedFlag.load() == 0) {
                                ownedModules.remove(closedMod)
                                if (modulesByKey[closedMod.moduleKey] === closedMod) {
                                    modulesByKey.remove(closedMod.moduleKey)
                                }
                                if (closedFns.isNotEmpty()) {
                                    ownedFunctions.removeAll(closedFns.toSet())
                                }
                            }
                        }
                    }
                }
            )
            for (compiledFn in moduleOwned) {
                compiledFn.attachOwnerModule(compiledModule)
            }

            var displaced: NativeCompiledModule? = null
            engineLock.withLock {
                if (closedFlag.load() != 0) {
                    throw DynamoException(null, "NativeJitEngine has been closed")
                }
                publishedModule = compiledModule
                displaced = modulesByKey[moduleKey]
                if (displaced != null) {
                    ownedModules.remove(displaced)
                    ownedFunctions.removeAll(displaced!!.ownedFunctionsSnapshot().toSet())
                }
                ownedModules.add(compiledModule)
                modulesByKey[moduleKey] = compiledModule
                ownedFunctions.addAll(moduleOwned)
            }
            displaced?.close()
            return compiledModule
        } catch (t: Throwable) {
            if (publishedModule == null) {
                engineLock.withLock {
                    if (moduleOwned.isNotEmpty()) {
                        ownedFunctions.removeAll(moduleOwned.toSet())
                    }
                }
                for (fn in moduleOwned) {
                    fn.reclaimFromModule()
                }
                moduleCompileContext.classHierarchy.clear()
                codeSlab.close()
                directTableArena.clear()
            }
            throw t
        }
    }

    fun evictModule(key: String): Boolean {
        val target = engineLock.withLock {
            val found = modulesByKey.remove(key)
                ?: ownedModules.firstOrNull { it.moduleKey == key || it.declaration.name == key }
                ?: return false
            ownedModules.remove(found)
            if (found.moduleKey != key && modulesByKey[found.moduleKey] === found) {
                modulesByKey.remove(found.moduleKey)
            }
            val fnSnapshot = found.ownedFunctionsSnapshot()
            if (fnSnapshot.isNotEmpty()) {
                ownedFunctions.removeAll(fnSnapshot.toSet())
            }
            found
        }
        target.close()
        return true
    }

    fun invalidateFile(path: String): Int {
        val normalizedTarget = normalizePath(path)
        val matches = engineLock.withLock {
            val found = ownedModules.filter { mod ->
                normalizePath(mod.declaration.sourceFile) == normalizedTarget
            }
            if (found.isEmpty()) return 0
            for (mod in found) {
                if (modulesByKey[mod.moduleKey] === mod) {
                    modulesByKey.remove(mod.moduleKey)
                }
                ownedModules.remove(mod)
                val fnSnapshot = mod.ownedFunctionsSnapshot()
                if (fnSnapshot.isNotEmpty()) {
                    ownedFunctions.removeAll(fnSnapshot.toSet())
                }
            }
            found
        }
        for (mod in matches) {
            mod.close()
        }
        return matches.size
    }

    fun compileFunction(fn: DynamoFunctionDecl, hooks: DynamoRuntimeHooks): NativeCompiledFunction {
        if (closedFlag.load() != 0) {
            throw DynamoException(null, "NativeJitEngine has been closed")
        }
        validatePolicy()
        val effectiveFn = compiler.optimizeFunction(fn)

        val eagerNative = shouldCompileEagerly()
        val functionLookup = LinkedHashMap<String, DynamoCompiledFunction>()
        val byId = LinkedHashMap<String, NativeCompiledFunction>()
        val localOwned = ArrayList<NativeCompiledFunction>()

        try {
            val interpreter = if (!eagerNative) {
                createInterpreter(hooks, functionLookup, byId)
            } else {
                null
            }
            val interpFn = interpreter?.compileFunction(effectiveFn)

            fun getOrCompileClosure(decl: DynamoFunctionDecl): NativeCompiledFunction {
                engineLock.withLock { byId[decl.id] }?.let { return it }
                val nestedInterp = interpreter?.compileFunction(decl)
                val nestedCompiled = NativeCompiledFunction(
                    declaration = decl,
                    hooks = hooks,
                    policy = policy,
                    stats = stats,
                    trampoline = trampoline,
                    compiler = compiler,
                    targetArchitecture = targetArchitecture,
                    functionLookup = functionLookup,
                    closureCompiler = ::getOrCompileClosure,
                    interpretedFn = nestedInterp,
                    defaultLoopFuel = defaultLoopFuel
                )
                val winner = engineLock.withLock {
                    byId[decl.id]?.let { return@withLock it }
                    byId[decl.id] = nestedCompiled
                    functionLookup[decl.id] = nestedCompiled
                    if (decl.name !in functionLookup) functionLookup[decl.name] = nestedCompiled
                    localOwned.add(nestedCompiled)
                    ownedFunctions.add(nestedCompiled)
                    nestedCompiled
                }
                if (winner === nestedCompiled && eagerNative) {
                    nestedCompiled.compileNativeNow()
                }
                return winner
            }

            val compiled = NativeCompiledFunction(
                declaration = effectiveFn,
                hooks = hooks,
                policy = policy,
                stats = stats,
                trampoline = trampoline,
                compiler = compiler,
                targetArchitecture = targetArchitecture,
                functionLookup = functionLookup,
                closureCompiler = ::getOrCompileClosure,
                interpretedFn = interpFn,
                defaultLoopFuel = defaultLoopFuel
            )
            byId[effectiveFn.id] = compiled
            functionLookup[effectiveFn.id] = compiled
            functionLookup[effectiveFn.name] = compiled
            localOwned.add(compiled)
            registerNestedEntries(
                effectiveFn,
                hooks,
                functionLookup,
                byId,
                localOwned,
                interpreter,
                ::getOrCompileClosure
            )

            engineLock.withLock {
                if (closedFlag.load() != 0) {
                    throw DynamoException(null, "NativeJitEngine has been closed")
                }
                ownedFunctions.addAll(localOwned)
            }

            if (eagerNative) {
                for (ownedFn in localOwned) {
                    ownedFn.compileNativeNow()
                }
            }
            return compiled
        } catch (t: Throwable) {
            engineLock.withLock {
                if (localOwned.isNotEmpty()) {
                    ownedFunctions.removeAll(localOwned.toSet())
                }
            }
            for (ownedFn in localOwned) {
                ownedFn.close()
            }
            throw t
        }
    }

    private fun registerNestedEntries(
        parent: DynamoFunctionDecl,
        hooks: DynamoRuntimeHooks,
        functionLookup: MutableMap<String, DynamoCompiledFunction>,
        byId: MutableMap<String, NativeCompiledFunction>,
        localOwned: MutableList<NativeCompiledFunction>,
        interpreter: DynamoInterpreter?,
        closureCompiler: (DynamoFunctionDecl) -> NativeCompiledFunction
    ) {
        for (nested in parent.nestedFunctions) {
            val nestedInterp = interpreter?.findCompiledFunction(nested.id)
            val nestedCompiled = NativeCompiledFunction(
                declaration = nested,
                hooks = hooks,
                policy = policy,
                stats = stats,
                trampoline = trampoline,
                compiler = compiler,
                targetArchitecture = targetArchitecture,
                functionLookup = functionLookup,
                closureCompiler = closureCompiler,
                interpretedFn = nestedInterp,
                defaultLoopFuel = defaultLoopFuel
            )
            byId[nested.id] = nestedCompiled
            functionLookup[nested.id] = nestedCompiled
            if (nested.name !in functionLookup) {
                functionLookup[nested.name] = nestedCompiled
            }
            localOwned.add(nestedCompiled)
            registerNestedEntries(
                nested,
                hooks,
                functionLookup,
                byId,
                localOwned,
                interpreter,
                closureCompiler
            )
        }
    }

    private fun createInterpreter(
        hooks: DynamoRuntimeHooks,
        functionLookup: MutableMap<String, DynamoCompiledFunction>,
        byId: MutableMap<String, NativeCompiledFunction>
    ): DynamoInterpreter = DynamoInterpreter(
        hooks = hooks,
        tieringPolicy = policy,
        stats = stats,
        onTierPromotionRequested = { promotedDecl ->
            val target = engineLock.withLock {
                byId[promotedDecl.id] ?: (functionLookup[promotedDecl.id] as? NativeCompiledFunction)
            }
            target?.tryPromoteToNative()
        },
        optimizationLevel = DynamoOptimizationLevel.O0
    )

    private fun normalizePath(path: String): String = path.replace('\\', '/')

    private fun shouldCompileEagerly(): Boolean =
        policy.forceTier == DynamoExecutionTier.NATIVE_JIT || policy.invocationThreshold <= 0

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
                "JVM execution tier ${policy.forceTier} is unsupported by NativeJitEngine"
            )
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(0, 1)) return
        val (modsSnapshot, fnsSnapshot) = engineLock.withLock {
            val mods = ownedModules.toList()
            val fns = ownedFunctions.toList()
            ownedModules.clear()
            modulesByKey.clear()
            ownedFunctions.clear()
            mods to fns
        }
        for (mod in modsSnapshot) {
            mod.close()
        }
        for (fn in fnsSnapshot) {
            fn.close()
        }
        trampoline.close()
    }
}
