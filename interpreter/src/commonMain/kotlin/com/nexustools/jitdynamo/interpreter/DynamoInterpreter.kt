package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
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
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3
) {
    private val globalFunctionRegistry = LinkedHashMap<String, DynamoInterpretedFunction>()
    val stackTrace: DynamoStackTraceSupport = DynamoStackTraceSupport()

    fun compileModule(module: DynamoModule): DynamoInterpretedModule {
        val effectiveModule = if (optimizationLevel != DynamoOptimizationLevel.O0) {
            DynamoOptimizationPipeline(optimizationLevel).optimizeModule(module)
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
            if (fnDecl.name !in globalFunctionRegistry) {
                globalFunctionRegistry[fnDecl.name] = compiled
            }
        }

        val topInit = effectiveModule.topLevelInit?.let { byId[it.id] }
        return DynamoInterpretedModule(
            declaration = effectiveModule,
            interpreter = this,
            compiledFunctionsById = byId,
            compiledFunctionsByName = byName,
            topLevelInitFn = topInit
        )
    }

    fun compileFunction(fn: DynamoFunctionDecl): DynamoInterpretedFunction {
        globalFunctionRegistry[fn.id]?.let { existing ->
            if (existing.sourceDeclaration === fn || existing.declaration === fn) return existing
        }
        val effectiveFn = if (optimizationLevel != DynamoOptimizationLevel.O0) {
            DynamoOptimizationPipeline(optimizationLevel).optimizeFunction(fn)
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
        if (effectiveFn.name !in globalFunctionRegistry) {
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

    fun findCompiledFunction(idOrName: String): DynamoInterpretedFunction? =
        globalFunctionRegistry[idOrName]

    internal fun executeCompiled(
        compiled: DynamoInterpretedFunction,
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>,
        functionLookup: Map<String, DynamoInterpretedFunction>
    ): Any? {
        val decl = compiled.declaration
        hooks.onCallEnter(stackTrace.depth())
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
                interpretedFunction = compiled
            )
            return DynamoGenerator(genFrame)
        }
        val frame = compiled.rentFrame(args, receiver, captures)
        val savedDepth = stackTrace.depth()
        stackTrace.pushFrame(decl.frameDescriptor, decl.name, decl.sourceSpan?.startLine ?: -1)
        return try {
            frame.runUntilYieldOrReturn(null)
            frame.returnValue
        } finally {
            stackTrace.truncate(savedDepth)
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
        hooks.onCallEnter(stackTrace.depth())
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
        val savedDepth = stackTrace.depth()
        stackTrace.pushFrame(fn.frameDescriptor, fn.name, fn.sourceSpan?.startLine ?: -1)
        return try {
            frame.runUntilYieldOrReturn(null)
            frame.returnValue
        } finally {
            stackTrace.truncate(savedDepth)
        }
    }

    internal fun notifyPromotion(fn: DynamoFunctionDecl) {
        stats.tierPromotions++
        onTierPromotionRequested?.invoke(fn)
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
