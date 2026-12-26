package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoStackTraceLine
import com.nexustools.jitdynamo.spi.DynamoStackTraceSupport
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

/**
 * Tier 0 register-window interpreter executing verified [DynamoModule] and [DynamoFunctionDecl] IR.
 */
class DynamoInterpreter(
    val hooks: DynamoRuntimeHooks,
    val tieringPolicy: DynamoTieringPolicy = DynamoTieringPolicy(),
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    val onTierPromotionRequested: ((DynamoFunctionDecl) -> Unit)? = null,
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList()
) : AutoCloseable {
    private val globalFunctionRegistry = InterpreterConcurrentMap<String, DynamoInterpretedFunction>()
    private val compiledModules = InterpreterConcurrentMap<String, DynamoInterpretedModule>()
    private val compiledClassesByName = InterpreterConcurrentMap<String, CompiledClassEntry>()
    private val functionTables = InterpreterConcurrentMap<String, List<String>>()
    private val threadLocalStackTrace = InterpreterThreadLocal { DynamoStackTraceSupport() }
    private val threadLocalArenaStack = InterpreterThreadLocal { ArrayList<DynamoLinearArena>(2) }

    internal class CompiledClassEntry(
        val decl: DynamoClassDecl,
        val constructors: List<Pair<DynamoConstructorDecl, DynamoInterpretedFunction>>
    )

    val stackTrace: DynamoStackTraceSupport
        get() = threadLocalStackTrace.get()

    fun currentStackTrace(): List<String> =
        stackTrace.snapshot().map { it.format() }

    fun captureStackTrace(): List<DynamoStackTraceLine> =
        stackTrace.snapshot()

    fun compileModule(module: DynamoModule): DynamoInterpretedModule {
        val effectiveModule = if (optimizationLevel != DynamoOptimizationLevel.O0 || customPasses.isNotEmpty()) {
            DynamoOptimizationPipeline(
                level = optimizationLevel,
                intrinsicRegistry = intrinsicRegistry,
                customPasses = customPasses
            ).optimizeModule(module)
        } else {
            module
        }
        val lookup = LinkedHashMap<String, DynamoInterpretedFunction>()
        val byId = LinkedHashMap<String, DynamoInterpretedFunction>()
        val byName = LinkedHashMap<String, DynamoInterpretedFunction>()

        for (fnDecl in effectiveModule.allFunctions()) {
            val compiled = DynamoInterpretedFunction(fnDecl, this, lookup)
            byId[fnDecl.id] = compiled
            byName[fnDecl.name] = compiled
            lookup[fnDecl.id] = compiled
            if (fnDecl.name !in lookup) {
                lookup[fnDecl.name] = compiled
            }
            globalFunctionRegistry[fnDecl.id] = compiled
            if (globalFunctionRegistry[fnDecl.name] == null) {
                globalFunctionRegistry[fnDecl.name] = compiled
            }
        }

        fun registerClass(cls: DynamoClassDecl) {
            val ctors = cls.constructors.mapNotNull { ctor ->
                byId[ctor.function.id]?.let { compiledCtor -> ctor to compiledCtor }
            }
            val entry = CompiledClassEntry(cls, ctors)
            compiledClassesByName[cls.qualifiedName] = entry
            if (compiledClassesByName[cls.name] == null) {
                compiledClassesByName[cls.name] = entry
            }
            for (nested in cls.nestedClasses) {
                registerClass(nested)
            }
        }
        for (cls in effectiveModule.classes) {
            registerClass(cls)
        }
        for (table in effectiveModule.functionTables) {
            functionTables[table.name] = table.functionIds
        }

        val topInit = effectiveModule.topLevelInit?.let { byId[it.id] }
        val compiledModule = DynamoInterpretedModule(
            declaration = effectiveModule,
            interpreter = this,
            compiledFunctionsById = byId,
            compiledFunctionsByName = byName,
            topLevelInitFn = topInit
        )
        compiledModules[effectiveModule.name] = compiledModule
        return compiledModule
    }

    fun compileFunction(fn: DynamoFunctionDecl): DynamoInterpretedFunction {
        globalFunctionRegistry[fn.id]?.let { existing ->
            if (existing.sourceDeclaration === fn || existing.declaration === fn) return existing
        }
        val effectiveFn = if (optimizationLevel != DynamoOptimizationLevel.O0 || customPasses.isNotEmpty()) {
            DynamoOptimizationPipeline(
                level = optimizationLevel,
                intrinsicRegistry = intrinsicRegistry,
                customPasses = customPasses
            ).optimizeFunction(fn)
        } else {
            fn
        }
        val lookup = LinkedHashMap<String, DynamoInterpretedFunction>()
        val compiled = DynamoInterpretedFunction(
            declaration = effectiveFn,
            interpreter = this,
            functionLookup = lookup,
            sourceDeclaration = fn
        )
        lookup[effectiveFn.id] = compiled
        lookup[effectiveFn.name] = compiled
        registerNestedFunctions(effectiveFn, lookup)
        globalFunctionRegistry[effectiveFn.id] = compiled
        if (globalFunctionRegistry[effectiveFn.name] == null) {
            globalFunctionRegistry[effectiveFn.name] = compiled
        }
        return compiled
    }

    fun execute(
        fn: DynamoFunctionDecl,
        args: Array<Any?> = emptyArray(),
        receiver: Any? = null,
        captures: Array<Any?> = emptyArray()
    ): Any? {
        val compiled = compileFunction(fn)
        return if (captures.isEmpty()) {
            compiled.invoke(args, receiver)
        } else {
            stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
            executeCompiled(compiled, args, receiver, captures, emptyMap())
        }
    }

    internal fun resolveTableTarget(tableName: String, index: Int): String {
        val entries = functionTables[tableName]
            ?: throw com.nexustools.jitdynamo.spi.DynamoException(tableName, "Indirect-call table '$tableName' not found")
        if (index < 0 || index >= entries.size) {
            throw IndexOutOfBoundsException("Indirect-call table '$tableName' index out of bounds: $index (size=${entries.size})")
        }
        return entries[index]
    }

    internal fun findCompiledClass(className: String): CompiledClassEntry? =
        compiledClassesByName[className] ?: compiledClassesByName[className.substringAfterLast('.')]

    fun findCompiledFunction(idOrName: String): DynamoInterpretedFunction? =
        globalFunctionRegistry[idOrName]

    fun evictModule(key: String): Boolean {
        var evicted = false
        val module = compiledModules.remove(key)
        if (module != null) {
            evicted = true
            untrackModule(module)
            module.close()
        }
        if (globalFunctionRegistry.remove(key) != null) {
            evicted = true
        }
        return evicted
    }

    internal fun untrackModule(module: DynamoInterpretedModule) {
        compiledModules.removeIfSame(module.declaration.name, module)
        fun unregisterClass(cls: DynamoClassDecl) {
            compiledClassesByName.remove(cls.qualifiedName)
            compiledClassesByName.remove(cls.name)
            for (nested in cls.nestedClasses) unregisterClass(nested)
        }
        for (cls in module.declaration.classes) {
            unregisterClass(cls)
        }
        for ((id, fn) in module.compiledFunctionsById) {
            globalFunctionRegistry.removeIfSame(id, fn)
            globalFunctionRegistry.removeIfSame(fn.declaration.name, fn)
        }
    }

    override fun close() {
        compiledModules.clear()
        compiledClassesByName.clear()
        globalFunctionRegistry.clear()
        threadLocalStackTrace.removeCurrent()
        threadLocalArenaStack.removeCurrent()
    }

    internal fun currentArena(): DynamoLinearArena? =
        threadLocalArenaStack.get().lastOrNull()

    fun <R> withArena(arena: DynamoLinearArena, block: () -> R): R {
        val stack = threadLocalArenaStack.get()
        stack.add(arena)
        return try {
            block()
        } finally {
            stack.removeAt(stack.lastIndex)
        }
    }

    internal fun executeCompiled(
        compiled: DynamoInterpretedFunction,
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>,
        functionLookup: Map<String, DynamoInterpretedFunction>
    ): Any? {
        val decl = compiled.declaration
        val activeStack = stackTrace
        hooks.onCallEnter(activeStack.depth())
        if (decl.isGenerator) {
            val genFrame = DynamoExecutionFrame(
                fn = decl,
                args = args,
                receiver = receiver,
                captures = captures,
                hooks = hooks,
                stats = stats,
                icSlots = compiled.icSlots,
                interpreter = this,
                functionLookup = functionLookup,
                interpretedFunction = compiled,
                layout = compiled.layout
            )
            return DynamoGenerator(genFrame)
        }
        val frame = compiled.rentFrame(args, receiver, captures)
        val savedDepth = activeStack.depth()
        activeStack.pushFrame(decl.frameDescriptor, decl.name, decl.sourceSpan?.startLine ?: -1)
        return try {
            frame.runUntilYieldOrReturn(null)
            frame.returnValue
        } finally {
            activeStack.truncate(savedDepth)
            compiled.returnFrame(frame)
        }
    }

    internal fun executeFunction(
        fn: DynamoFunctionDecl,
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>,
        functionLookup: Map<String, DynamoInterpretedFunction>
    ): Any? {
        val compiled = functionLookup[fn.id] ?: globalFunctionRegistry[fn.id]
        if (compiled != null && (compiled.sourceDeclaration === fn || compiled.declaration === fn)) {
            return compiled.invokeWithCaptures(args, receiver, captures)
        }
        val activeStack = stackTrace
        hooks.onCallEnter(activeStack.depth())
        val icSlots = fn.icSlotNames.map { DynamoPolymorphicIC(it) }
        val frame = DynamoExecutionFrame(
            fn = fn,
            args = args,
            receiver = receiver,
            captures = captures,
            hooks = hooks,
            stats = stats,
            icSlots = icSlots,
            interpreter = this,
            functionLookup = functionLookup,
            interpretedFunction = null
        )
        if (fn.isGenerator) {
            return DynamoGenerator(frame)
        }
        val savedDepth = activeStack.depth()
        activeStack.pushFrame(fn.frameDescriptor, fn.name, fn.sourceSpan?.startLine ?: -1)
        return try {
            frame.runUntilYieldOrReturn(null)
            frame.returnValue
        } finally {
            activeStack.truncate(savedDepth)
        }
    }

    internal fun notifyPromotion(fn: DynamoFunctionDecl) {
        val callback = onTierPromotionRequested
        try {
            callback?.invoke(fn)
            stats.recordTierPromotion()
        } catch (t: Throwable) {
            if (isNonCatchableFatal(t)) throw t
            stats.recordPromotionFailure()
            tieringPolicy.onPromotionFailure?.invoke(fn.name, t)
        }
    }

    private fun registerNestedFunctions(
        parent: DynamoFunctionDecl,
        lookup: MutableMap<String, DynamoInterpretedFunction>
    ) {
        for (nested in parent.nestedFunctions) {
            val compiled = DynamoInterpretedFunction(nested, this, lookup)
            lookup[nested.id] = compiled
            if (nested.name !in lookup) {
                lookup[nested.name] = compiled
            }
            globalFunctionRegistry[nested.id] = compiled
            registerNestedFunctions(nested, lookup)
        }
    }
}
