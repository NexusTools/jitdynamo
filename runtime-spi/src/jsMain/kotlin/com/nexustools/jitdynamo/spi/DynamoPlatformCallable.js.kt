package com.nexustools.jitdynamo.spi

internal actual fun wrapKotlinFunctionOrNull(value: Any): DynamoCallable? {
    if (jsTypeOf(value) != "function") return null
    val dyn = value.asDynamic()
    val arity = dyn.length as Int
    if (arity != 0 && arity != 1) return null
    return object : DynamoCallable {
        override fun call(receiver: Any?, vararg args: Any?): Any? {
            val argArray = Array<Any?>(args.size) { i -> args[i] }
            return if (arity == 0) dyn() else dyn(argArray)
        }

        override fun callArray(receiver: Any?, args: Array<Any?>): Any? =
            if (arity == 0) dyn() else dyn(args)
    }
}

internal actual fun invokeKotlinFunctionDirect(callee: Any, args: Array<Any?>, notCallableSentinel: Any): Any? {
    if (jsTypeOf(callee) != "function") return notCallableSentinel
    val dyn = callee.asDynamic()
    return when (dyn.length as Int) {
        0 -> dyn()
        1 -> dyn(args)
        else -> notCallableSentinel
    }
}
