package com.nexustools.jitdynamo.plugin

import com.nexustools.jitdynamo.spi.DynamoLinearArena

/**
 * Host capability handler serving operations under a specific [capabilityNamespace].
 */
interface DynamoCapabilityHandler {
    val capabilityNamespace: String

    fun invoke(operation: String, args: Array<Any?>): Any?

    fun invokeArena(
        operation: String,
        opId: Int,
        arena: DynamoLinearArena,
        reqOffset: Int,
        reqLength: Int,
        respOffset: Int,
        respCapacity: Int
    ): Int {
        val decoded = if (reqLength > 0) {
            DynamoBinaryFrameCodec.decodeFromArena(arena, reqOffset, reqLength)
        } else {
            null
        }
        val args: Array<Any?> = when (decoded) {
            null -> emptyArray()
            is List<*> -> Array(decoded.size) { i -> decoded[i] }
            else -> arrayOf(decoded)
        }
        val result = invoke(operation, args)
        return DynamoBinaryFrameCodec.encodeToArena(arena, respOffset, respCapacity, result)
    }
}
