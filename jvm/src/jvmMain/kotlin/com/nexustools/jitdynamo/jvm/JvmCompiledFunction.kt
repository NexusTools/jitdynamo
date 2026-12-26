package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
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

    internal fun recordDirectInvocation() {
        invocations.incrementAndGet()
        moduleContext.stats.recordInvocation(tier)
    }

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? {
        if (moduleContext.classLoaderOrNull() == null) {
            throw DynamoException(this, "Compiled function '${declaration.name}' belongs to a closed JvmCompiledModule")
        }
        invocations.incrementAndGet()
        moduleContext.stats.recordInvocation(tier)
        val result = JvmDynamoRuntimeSupport.invokeBinding(
            binding = binding,
            context = moduleContext,
            args = args,
            receiver = receiver,
            captures = emptyArray()
        )
        return unwrapJavacFutureIfNeeded(result)
    }

    internal fun invokeWithCaptures(
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        if (moduleContext.classLoaderOrNull() == null) {
            throw DynamoException(this, "Compiled function '${declaration.name}' belongs to a closed JvmCompiledModule")
        }
        invocations.incrementAndGet()
        moduleContext.stats.recordInvocation(tier)
        val result = JvmDynamoRuntimeSupport.invokeBinding(
            binding = binding,
            context = moduleContext,
            args = args,
            receiver = receiver,
            captures = captures
        )
        return unwrapJavacFutureIfNeeded(result)
    }

    private fun unwrapJavacFutureIfNeeded(result: Any?): Any? {
        if (tier == DynamoExecutionTier.JVM_JAVAC && binding.declaration.isAsync && result is Future<*>) {
            return try {
                result.get()
            } catch (e: ExecutionException) {
                throw (e.cause ?: DynamoException(this, "Async execution failed in '${declaration.name}'", e))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw DynamoException(this, "Async execution interrupted in '${declaration.name}'", e)
            }
        }
        return result
    }
}
