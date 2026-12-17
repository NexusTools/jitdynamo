package com.nexustools.jitdynamo.spi

@Suppress("UNCHECKED_CAST")
internal actual fun wrapKotlinFunctionOrNull(value: Any): DynamoCallable? = when (value) {
    is Function0<*> -> object : DynamoCallable {
        override fun call(receiver: Any?, vararg args: Any?): Any? = value.invoke()

        override fun callArray(receiver: Any?, args: Array<Any?>): Any? = value.invoke()
    }
    is Function1<*, *> -> object : DynamoCallable {
        override fun call(receiver: Any?, vararg args: Any?): Any? {
            val argArray = Array<Any?>(args.size) { i -> args[i] }
            return (value as (Array<Any?>) -> Any?).invoke(argArray)
        }

        override fun callArray(receiver: Any?, args: Array<Any?>): Any? =
            (value as (Array<Any?>) -> Any?).invoke(args)
    }
    else -> null
}

@Suppress("UNCHECKED_CAST")
internal actual fun invokeKotlinFunctionDirect(callee: Any, args: Array<Any?>, notCallableSentinel: Any): Any? = when (callee) {
    is Function0<*> -> callee.invoke()
    is Function1<*, *> -> (callee as (Array<Any?>) -> Any?).invoke(args)
    else -> notCallableSentinel
}
