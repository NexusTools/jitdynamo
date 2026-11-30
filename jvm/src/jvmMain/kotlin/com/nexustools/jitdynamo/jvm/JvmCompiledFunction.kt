package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import java.util.concurrent.atomic.AtomicLong

/**
 * Compiled JVM bytecode handle for a single [DynamoFunctionDecl].
 */
class JvmCompiledFunction(
    internal val binding: JvmHooksContext.FunctionBinding,
    internal val moduleContext: JvmHooksContext.ModuleContext,
    override val tier: DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE
) : DynamoCompiledFunction {
    private val invocations = AtomicLong(0L)
    private val backEdges = AtomicLong(0L)

    override val declaration: DynamoFunctionDecl
        get() = binding.declaration

    override val invocationCount: Long
        get() = invocations.get()

    override val backEdgeCount: Long
        get() = backEdges.get()

    override val icSlots: List<DynamoPolymorphicIC>
        get() = binding.icSlots

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? {
        invocations.incrementAndGet()
        moduleContext.stats.recordInvocation(tier)
        return JvmDynamoRuntimeSupport.invokeBinding(
            binding = binding,
            context = moduleContext,
            args = args,
            receiver = receiver,
            captures = emptyArray()
        )
    }

    internal fun invokeWithCaptures(
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        invocations.incrementAndGet()
        moduleContext.stats.recordInvocation(tier)
        return JvmDynamoRuntimeSupport.invokeBinding(
            binding = binding,
            context = moduleContext,
            args = args,
            receiver = receiver,
            captures = captures
        )
    }
}
