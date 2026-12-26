package com.nexustools.jitdynamo.android

import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * Internal JNI callback bridge invoked by `dynamo_android_bridge.c` for arena-backed
 * `HOST_SYSCALL` dispatches and loop-fuel exhaustion checks.
 */
internal class AndroidPluginHookBridge(
    private val hooks: DynamoRuntimeHooks,
    private val symbols: Array<String>,
    private val arena: DynamoLinearArena?
) {
    fun onHostSyscallArena(
        symbolIndex: Int,
        capId: Int,
        opId: Int,
        reqOff: Int,
        reqLen: Int,
        respOff: Int,
        respCap: Int
    ): Int {
        if (symbolIndex !in symbols.indices) {
            throw DynamoException(
                null,
                "HOST_SYSCALL symbolIndex $symbolIndex out of bounds (0 until ${symbols.size})"
            )
        }
        val target = symbols[symbolIndex]
        val activeArena = arena
            ?: throw DynamoException(
                null,
                "HOST_SYSCALL arena mode requires an active DynamoLinearArena for '$target'"
            )
        return hooks.hostSyscallArena(
            target = target,
            capId = capId,
            opId = opId,
            arena = activeArena,
            reqOffset = reqOff,
            reqLength = reqLen,
            respOffset = respOff,
            respCapacity = respCap
        )
    }

    fun onHostSyscall(
        symbolIndex: Int,
        args: LongArray
    ): Long {
        if (symbolIndex !in symbols.indices) {
            throw DynamoException(
                null,
                "HOST_SYSCALL symbolIndex $symbolIndex out of bounds (0 until ${symbols.size})"
            )
        }
        val target = symbols[symbolIndex]
        val boxedArgs = Array<Any?>(args.size) { i -> args[i] }
        val result = hooks.hostSyscall(target, boxedArgs)
        return when (result) {
            is Number -> result.toLong()
            is Boolean -> if (result) 1L else 0L
            null -> 0L
            else -> 0L
        }
    }

    fun onLoopFuelExhausted() {
        hooks.onLoopBackEdge()
        throw DynamoExecutionLimitException("loop_fuel")
    }
}
