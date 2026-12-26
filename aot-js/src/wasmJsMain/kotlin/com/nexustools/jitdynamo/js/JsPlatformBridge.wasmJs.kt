@file:OptIn(ExperimentalWasmJsInterop::class)

package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import kotlinx.coroutines.await
import kotlin.js.Promise

private fun probeWasmJs(): Int = js(
    """(() => {
        if (typeof WebAssembly === 'undefined' || typeof WebAssembly.Module !== 'function' || typeof WebAssembly.Instance !== 'function') {
            return 1;
        }
        try {
            const bytes = new Uint8Array([0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00]);
            const mod = new WebAssembly.Module(bytes);
            new WebAssembly.Instance(mod);
            return 0;
        } catch (e) {
            const msg = String(e && e.message || e).toLowerCase();
            if (msg.includes('csp') || msg.includes('content security policy') || msg.includes('unsafe-eval') || msg.includes('wasm-unsafe-eval')) {
                return 2;
            }
            return 3;
        }
    })()"""
)

private fun compileFactoryJs(
    factoryBody: String,
    syscallCallback: (JsString, JsArray<JsAny?>) -> JsAny?,
    syscallArenaCallback: (JsString, JsNumber, JsArray<JsAny?>) -> JsAny?,
    onLoopBackEdgeCallback: () -> Unit,
    onCallEnterCallback: () -> Unit
): JsAny? = js(
    """new Function('__dynamoRuntime', factoryBody)({
        hooks: {
            awaitValue: (v) => v,
            syscall: (target, args) => syscallCallback(String(target), Array.isArray(args) ? args : []),
            syscallArena: (target, immLong, args) => syscallArenaCallback(String(target), Number(immLong), Array.isArray(args) ? args : []),
            onLoopBackEdge: () => onLoopBackEdgeCallback(),
            onCallEnter: () => onCallEnterCallback()
        }
    })"""
)

private fun invokeJs(exportsObj: JsAny, name: String, argsJson: JsAny?): JsAny? = js(
    """exportsObj[name](...(argsJson || []))"""
)

private fun isPromiseLike(value: JsAny?): Boolean = js(
    """value !== null && value !== undefined && typeof value.then === 'function'"""
)

internal actual object JsPlatformBridge {
    private fun kotlinToJs(value: Any?): JsAny? = when (value) {
        null -> null
        is Int -> value.toJsNumber()
        is Short -> value.toInt().toJsNumber()
        is Byte -> value.toInt().toJsNumber()
        is Double -> value.toJsNumber()
        is Float -> value.toDouble().toJsNumber()
        is Long -> value.toDouble().toJsNumber()
        is Boolean -> value.toJsBoolean()
        is String -> value.toJsString()
        else -> value.toString().toJsString()
    }

    private fun jsToKotlin(value: JsAny?): Any? = when (value) {
        null -> null
        is JsNumber -> {
            val d = value.toDouble()
            if (d % 1.0 == 0.0 && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else d
        }
        is JsBoolean -> value.toBoolean()
        is JsString -> value.toString()
        is JsBigInt -> value.toLong()
        else -> value
    }

    actual fun probeWasmCapability(minimalModuleBytes: ByteArray): WebWasmCapabilityStatus =
        when (probeWasmJs()) {
            0 -> WebWasmCapabilityStatus.AVAILABLE
            1 -> WebWasmCapabilityStatus.UNAVAILABLE_NO_WEBASSEMBLY_API
            2 -> WebWasmCapabilityStatus.UNAVAILABLE_CSP_BLOCKED
            else -> WebWasmCapabilityStatus.UNAVAILABLE_INSTANTIATION_FAILED
        }

    actual fun compileFactory(factoryBody: String, hooks: DynamoRuntimeHooks): Any? =
        compileFactoryJs(
            factoryBody = factoryBody,
            syscallCallback = { target, args ->
                val ktArgs = Array<Any?>(args.length) { i -> jsToKotlin(args[i]) }
                kotlinToJs(hooks.hostSyscall(target.toString(), ktArgs))
            },
            syscallArenaCallback = { target, _, _ ->
                throw IllegalStateException("No active DynamoLinearArena for arena host syscall '${target}'")
            },
            onLoopBackEdgeCallback = {
                hooks.onLoopBackEdge()
            },
            onCallEnterCallback = {
                hooks.onCallEnter(0)
            }
        )

    actual fun invokeFunction(exportsObj: Any?, name: String, args: Array<out Any?>): Any? {
        if (exportsObj == null) {
            throw IllegalStateException("Compiled JS module has been disposed")
        }
        @Suppress("UNCHECKED_CAST")
        val target = exportsObj as JsAny
        val jsArgs = args.map { kotlinToJs(it) }.toJsArray()
        return jsToKotlin(invokeJs(target, name, jsArgs))
    }

    @Suppress("UNCHECKED_CAST")
    actual suspend fun invokeAsyncFunction(exportsObj: Any?, name: String, args: Array<out Any?>): Any? {
        val result = invokeFunction(exportsObj, name, args)
        val jsResult = result as? JsAny
        return if (jsResult != null && isPromiseLike(jsResult)) {
            jsToKotlin((jsResult as Promise<JsAny?>).await())
        } else {
            result
        }
    }

    actual fun disposeExports(exportsObj: Any?) {
        // References are cleared by the caller; no retained global handles.
    }
}
