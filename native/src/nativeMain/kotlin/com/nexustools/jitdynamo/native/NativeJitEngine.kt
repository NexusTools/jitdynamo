package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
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
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Tiered Native JIT execution engine coordinating Tier 0 [DynamoInterpreter] warm-up,
 * default `O3` IR optimization, hotness-driven Tier 1 promotion via [NativeIrCompiler] +
 * [NativeExecutableMemory], direct native-to-native `CALL_DIRECT` dispatch, C-ABI runtime
 * dispatch via [NativeRuntimeTrampoline], and deterministic module/file eviction.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
class NativeJitEngine(
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(),
    val targetArchitecture: NativeArchitecture = NativeArchitecture.currentHost(),
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList()
) : AutoCloseable {

    private val abi: NativeCallingConvention = NativeArchitecture.defaultAbiFor(targetArchitecture)
    private val compiler = NativeIrCompiler(
        abi = abi,
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses
    )
    private val verifier = DynamoIrVerifier()
    private val trampoline = NativeRuntimeTrampoline()
    private val ownedFunctions = ArrayList<NativeCompiledFunction>()
    private val ownedModules = ArrayList<NativeCompiledModule>()
    private val modulesByKey = LinkedHashMap<String, NativeCompiledModule>()
    private val generationCounter = AtomicLong(0L)
    private var closed: Boolean = false

    val activeModuleCount: Int
        get() = ownedModules.size

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        moduleKey: String = module.name
    ): NativeCompiledModule {
        check(!closed) { "NativeJitEngine has been closed" }
        validatePolicy()

        // Deterministically evict & free any superseded module registered under the same key.
        if (moduleKey in modulesByKey) {
            evictModule(moduleKey)
        }

        val effectiveModule = compiler.optimizeModule(module)
        val moduleCompileContext = NativeModuleCompileContext(effectiveModule)
        val generation = generationCounter.fetchAndAdd(1) + 1L

        val eagerNative = shouldCompileEagerly()
        val functionLookup = LinkedHashMap<String, DynamoCompiledFunction>()
        val byId = LinkedHashMap<String, NativeCompiledFunction>()
        val byName = LinkedHashMap<String, NativeCompiledFunction>()
        val moduleOwned = ArrayList<NativeCompiledFunction>()

        val directTableArena = Arena()
        val slotCount = moduleCompileContext.functionCount.coerceAtLeast(1)
        val directCallTable: CArrayPointer<LongVar> = directTableArena.allocArray(
            slotCount * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
        )
        for (i in 0 until slotCount * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS) {
            directCallTable[i] = 0L
        }

        // Interpreter runs with O0 because effectiveModule is already optimized once by compiler.
        val interpreter = if (!eagerNative) {
            createInterpreter(hooks, functionLookup, byId)
        } else {
            null
        }
        val interpretedModule = interpreter?.compileModule(effectiveModule)

        fun getOrCompileClosure(decl: DynamoFunctionDecl): NativeCompiledFunction {
            byId[decl.id]?.let { return it }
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
                moduleCalleeSlot = slot
            )
            byId[decl.id] = created
            if (decl.name !in byName) byName[decl.name] = created
            functionLookup[decl.id] = created
            if (decl.name !in functionLookup) functionLookup[decl.name] = created
            moduleOwned.add(created)
            ownedFunctions.add(created)
            if (eagerNative) {
                created.compileNativeNow()
            }
            return created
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
                moduleCalleeSlot = slot
            )
            byId[fnDecl.id] = compiledFn
            byName[fnDecl.name] = compiledFn
            functionLookup[fnDecl.id] = compiledFn
            if (fnDecl.name !in functionLookup) {
                functionLookup[fnDecl.name] = compiledFn
            }
            moduleOwned.add(compiledFn)
            ownedFunctions.add(compiledFn)
        }

        if (eagerNative) {
            for (compiledFn in moduleOwned) {
                compiledFn.compileNativeNow()
            }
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
            directCallTableArena = directTableArena,
            classHierarchyTable = moduleCompileContext.classHierarchy,
            functionLookup = functionLookup,
            onCloseCallback = { closedMod ->
                ownedModules.remove(closedMod)
                if (modulesByKey[closedMod.moduleKey] === closedMod) {
                    modulesByKey.remove(closedMod.moduleKey)
                }
                val closedFns = closedMod.ownedFunctionsSnapshot()
                if (closedFns.isNotEmpty()) {
                    ownedFunctions.removeAll(closedFns.toSet())
                }
            }
        )
        ownedModules.add(compiledModule)
        modulesByKey[moduleKey] = compiledModule
        return compiledModule
    }

    fun evictModule(key: String): Boolean {
        val target = modulesByKey.remove(key)
            ?: ownedModules.firstOrNull { it.moduleKey == key || it.declaration.name == key }
            ?: return false
        val fnSnapshot = target.ownedFunctionsSnapshot().toSet()
        ownedModules.remove(target)
        target.close()
        ownedFunctions.removeAll(fnSnapshot)
        return true
    }

    fun invalidateFile(path: String): Int {
        val normalizedTarget = normalizePath(path)
        val matches = ownedModules.filter { mod ->
            normalizePath(mod.declaration.sourceFile) == normalizedTarget
        }
        if (matches.isEmpty()) return 0
        for (mod in matches) {
            val fnSnapshot = mod.ownedFunctionsSnapshot().toSet()
            modulesByKey.remove(mod.moduleKey)
            ownedModules.remove(mod)
            mod.close()
            ownedFunctions.removeAll(fnSnapshot)
        }
        return matches.size
    }

    fun compileFunction(fn: DynamoFunctionDecl, hooks: DynamoRuntimeHooks): NativeCompiledFunction {
        check(!closed) { "NativeJitEngine has been closed" }
        validatePolicy()
        val effectiveFn = compiler.optimizeFunction(fn)

        val eagerNative = shouldCompileEagerly()
        val functionLookup = LinkedHashMap<String, DynamoCompiledFunction>()
        val byId = LinkedHashMap<String, NativeCompiledFunction>()

        val interpreter = if (!eagerNative) {
            createInterpreter(hooks, functionLookup, byId)
        } else {
            null
        }
        val interpFn = interpreter?.compileFunction(effectiveFn)

        fun getOrCompileClosure(decl: DynamoFunctionDecl): NativeCompiledFunction {
            byId[decl.id]?.let { return it }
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
                interpretedFn = nestedInterp
            )
            byId[decl.id] = nestedCompiled
            functionLookup[decl.id] = nestedCompiled
            if (decl.name !in functionLookup) functionLookup[decl.name] = nestedCompiled
            ownedFunctions.add(nestedCompiled)
            if (eagerNative) {
                nestedCompiled.compileNativeNow()
            }
            return nestedCompiled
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
            interpretedFn = interpFn
        )
        byId[effectiveFn.id] = compiled
        functionLookup[effectiveFn.id] = compiled
        functionLookup[effectiveFn.name] = compiled
        registerNestedEntries(effectiveFn, hooks, functionLookup, byId, interpreter, ::getOrCompileClosure, eagerNative)
        ownedFunctions.add(compiled)

        if (eagerNative) {
            compiled.compileNativeNow()
        }
        return compiled
    }

    private fun registerNestedEntries(
        parent: DynamoFunctionDecl,
        hooks: DynamoRuntimeHooks,
        functionLookup: MutableMap<String, DynamoCompiledFunction>,
        byId: MutableMap<String, NativeCompiledFunction>,
        interpreter: DynamoInterpreter?,
        closureCompiler: (DynamoFunctionDecl) -> NativeCompiledFunction,
        eagerNative: Boolean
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
                interpretedFn = nestedInterp
            )
            byId[nested.id] = nestedCompiled
            functionLookup[nested.id] = nestedCompiled
            if (nested.name !in functionLookup) {
                functionLookup[nested.name] = nestedCompiled
            }
            ownedFunctions.add(nestedCompiled)
            if (eagerNative) {
                nestedCompiled.compileNativeNow()
            }
            registerNestedEntries(nested, hooks, functionLookup, byId, interpreter, closureCompiler, eagerNative)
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
            val target = byId[promotedDecl.id] ?: (functionLookup[promotedDecl.id] as? NativeCompiledFunction)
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
        if (closed) return
        closed = true
        val modsSnapshot = ownedModules.toList()
        ownedModules.clear()
        modulesByKey.clear()
        for (mod in modsSnapshot) {
            mod.close()
        }
        val fnsSnapshot = ownedFunctions.toList()
        ownedFunctions.clear()
        for (fn in fnsSnapshot) {
            fn.close()
        }
        trampoline.close()
    }
}
