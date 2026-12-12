package com.nexustools.jitdynamo.interpreter

/**
 * Resumable generator coroutine state returned by [DynamoInterpreter] for functions with `isGenerator = true`.
 */
class DynamoGenerator internal constructor(
    private val frame: DynamoExecutionFrame
) : Iterator<Any?> {
    private var hasLookahead = false
    private var lookaheadValue: Any? = null

    val isDone: Boolean
        get() = frame.isDone

    val finalValue: Any?
        get() = if (frame.isDone) frame.returnValue else null

    fun step(sentValue: Any? = null): DynamoGeneratorStep {
        if (hasLookahead) {
            hasLookahead = false
            val v = lookaheadValue
            lookaheadValue = null
            return DynamoGeneratorStep(value = v, done = false)
        }
        if (frame.isDone) {
            return DynamoGeneratorStep(value = frame.returnValue, done = true)
        }
        val yielded = runFrame(sentValue)
        return if (yielded) {
            DynamoGeneratorStep(value = frame.yieldedValue, done = false)
        } else {
            DynamoGeneratorStep(value = frame.returnValue, done = true)
        }
    }

    fun throwException(thrownPayload: Any?, throwable: Throwable): DynamoGeneratorStep {
        hasLookahead = false
        lookaheadValue = null
        if (frame.isDone) {
            throw throwable
        }
        val yielded = runFrameThrow(thrownPayload, throwable)
        return if (yielded) {
            DynamoGeneratorStep(value = frame.yieldedValue, done = false)
        } else {
            DynamoGeneratorStep(value = frame.returnValue, done = true)
        }
    }

    override fun hasNext(): Boolean {
        if (hasLookahead) return true
        if (frame.isDone) return false
        val yielded = runFrame(null)
        return if (yielded) {
            hasLookahead = true
            lookaheadValue = frame.yieldedValue
            true
        } else {
            false
        }
    }

    override fun next(): Any? {
        if (!hasNext()) {
            throw NoSuchElementException("Generator has completed")
        }
        hasLookahead = false
        val v = lookaheadValue
        lookaheadValue = null
        return v
    }

    private fun runFrame(sentValue: Any?): Boolean {
        val stackTrace = frame.interpreter.stackTrace
        val savedDepth = stackTrace.depth()
        val fn = frame.fn
        stackTrace.pushFrame(fn.frameDescriptor, fn.name, fn.sourceSpan?.startLine ?: -1)
        return try {
            frame.runUntilYieldOrReturn(sentValue)
        } finally {
            stackTrace.truncate(savedDepth)
        }
    }

    private fun runFrameThrow(thrownPayload: Any?, throwable: Throwable): Boolean {
        val stackTrace = frame.interpreter.stackTrace
        val savedDepth = stackTrace.depth()
        val fn = frame.fn
        stackTrace.pushFrame(fn.frameDescriptor, fn.name, fn.sourceSpan?.startLine ?: -1)
        return try {
            frame.resumeWithThrow(thrownPayload, throwable)
        } finally {
            stackTrace.truncate(savedDepth)
        }
    }
}
