package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC

/**
 * Compiled JavaScript function handle returned by [JsCompiledModule].
 */
class JsCompiledFunction internal constructor(
    override val declaration: DynamoFunctionDecl,
    private val jsName: String,
    private val exportsProvider: () -> Any?,
    private val stats: DynamoExecutionStats,
    private val isAsync: Boolean
) : DynamoCompiledFunction {
    override val tier: DynamoExecutionTier = DynamoExecutionTier.JS_JIT
    private var _invocationCount: Long = 0L
    override val invocationCount: Long get() = _invocationCount
    override val backEdgeCount: Long = 0L
    override val icSlots: List<DynamoPolymorphicIC> = emptyList()

    val name: String get() = declaration.name

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? {
        _invocationCount++
        stats.recordInvocation(DynamoExecutionTier.JS_JIT)
        return JsPlatformBridge.invokeFunction(exportsProvider(), jsName, args)
    }

    suspend fun invokeAsync(vararg args: Any?): Any? {
        _invocationCount++
        stats.recordInvocation(DynamoExecutionTier.JS_JIT)
        return if (isAsync) {
            JsPlatformBridge.invokeAsyncFunction(exportsProvider(), jsName, args)
        } else {
            JsPlatformBridge.invokeFunction(exportsProvider(), jsName, args)
        }
    }
}
