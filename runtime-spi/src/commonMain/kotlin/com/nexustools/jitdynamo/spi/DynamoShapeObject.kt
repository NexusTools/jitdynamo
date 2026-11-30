package com.nexustools.jitdynamo.spi

/**
 * Shape-indexed object contract enabling O(1) monomorphic/polymorphic inline-cache slot access.
 */
interface DynamoShapeObject {
    val dynamoShapeId: Int

    fun readDynamoSlot(slot: Int): Any?

    fun writeDynamoSlot(slot: Int, value: Any?)

    fun resolveDynamoSlot(name: String): Int
}
