package com.nexustools.jitdynamo.spi

internal expect fun wrapKotlinFunctionOrNull(value: Any): DynamoCallable?

internal expect fun invokeKotlinFunctionDirect(callee: Any, args: Array<Any?>, notCallableSentinel: Any): Any?
