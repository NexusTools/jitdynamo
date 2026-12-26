package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.aot.js.JsIdentifierSanitizer
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier

/**
 * Compiled JavaScript module backed by a strict-mode factory instance.
 */
class JsCompiledModule internal constructor(
    override val declaration: DynamoModule,
    val jsSource: String,
    private var exportsObj: Any?,
    private val stats: DynamoExecutionStats
) : DynamoCompiledModule, AutoCloseable {
    override val tier: DynamoExecutionTier = DynamoExecutionTier.JS_JIT

    val module: DynamoModule get() = declaration

    private val functionMap: Map<String, JsCompiledFunction> = buildMap {
        for (fn in declaration.functions) {
            val jsName = JsIdentifierSanitizer.sanitize(fn.name)
            put(
                fn.name,
                JsCompiledFunction(
                    declaration = fn,
                    jsName = jsName,
                    exportsProvider = {
                        checkNotDisposed()
                        exportsObj
                    },
                    stats = stats,
                    isAsync = fn.isAsync
                )
            )
        }
    }

    override val functions: Map<String, DynamoCompiledFunction> get() = functionMap

    private var closed: Boolean = false

    override fun getFunction(idOrName: String): DynamoCompiledFunction? {
        checkNotDisposed()
        return functionMap[idOrName] ?: functionMap.values.firstOrNull { it.declaration.id == idOrName }
    }

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        val fn = getFunction(idOrName)
            ?: throw IllegalArgumentException("Function '$idOrName' not found in module '${declaration.name}'")
        return fn.invoke(args, receiver)
    }

    override fun executeTopLevelInit(): Any? {
        val initFn = declaration.topLevelInit ?: return null
        return invokeFunction(initFn.name)
    }

    fun findFunction(name: String): DynamoCompiledFunction? = getFunction(name)

    fun findJsFunction(name: String): JsCompiledFunction? {
        checkNotDisposed()
        return functionMap[name]
    }

    override fun close() {
        if (!closed) {
            closed = true
            JsPlatformBridge.disposeExports(exportsObj)
            exportsObj = null
        }
    }

    private fun checkNotDisposed() {
        if (closed) {
            throw IllegalStateException("JsCompiledModule '${declaration.name}' has been closed")
        }
    }
}
