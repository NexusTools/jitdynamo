package com.nexustools.jitdynamo.jvm

import java.lang.invoke.MethodHandle

/**
 * Resumable JVM bytecode generator backed by an emitted state-machine step [MethodHandle].
 */
class JvmGenerator(
    private val state: Array<Any?>,
    private val stepHandle: MethodHandle
) : Iterator<Any?> {
    data class StepResult(val value: Any?, val done: Boolean)

    private val doneSlotIndex: Int = state.size - 1
    private var hasLookahead: Boolean = false
    private var lookaheadValue: Any? = null

    val isDone: Boolean
        get() = (state[doneSlotIndex] as? Boolean) == true

    var finalValue: Any? = null
        private set

    fun step(sentValue: Any? = null): StepResult {
        if (hasLookahead) {
            hasLookahead = false
            val v = lookaheadValue
            lookaheadValue = null
            return StepResult(v, done = false)
        }
        if (isDone) {
            return StepResult(finalValue, done = true)
        }
        val result = stepHandle.invoke(state, sentValue)
        return if (isDone) {
            finalValue = result
            StepResult(result, done = true)
        } else {
            StepResult(result, done = false)
        }
    }

    override fun hasNext(): Boolean {
        if (hasLookahead) return true
        if (isDone) return false
        val result = stepHandle.invoke(state, null)
        return if (isDone) {
            finalValue = result
            false
        } else {
            hasLookahead = true
            lookaheadValue = result
            true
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
}
