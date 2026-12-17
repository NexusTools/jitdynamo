package com.nexustools.jitdynamo.spi

/**
 * Language-agnostic callable contract enabling cross-runtime invocation of functions and closures.
 */
interface DynamoCallable {
    fun call(receiver: Any? = null, vararg args: Any?): Any?

    fun callArray(receiver: Any?, args: Array<Any?>): Any? = call(receiver, *args)
}
