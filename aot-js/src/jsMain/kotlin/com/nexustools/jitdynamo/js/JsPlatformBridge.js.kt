package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import kotlinx.coroutines.await
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise

internal actual object JsPlatformBridge {
    actual fun probeWasmCapability(minimalModuleBytes: ByteArray): WebWasmCapabilityStatus {
        val hasWasm = js("typeof WebAssembly !== 'undefined' && typeof WebAssembly.Module === 'function' && typeof WebAssembly.Instance === 'function'") as Boolean
        if (!hasWasm) return WebWasmCapabilityStatus.UNAVAILABLE_NO_WEBASSEMBLY_API

        return try {
            val u8 = Uint8Array(minimalModuleBytes.size)
            for (i in minimalModuleBytes.indices) {
                u8.asDynamic()[i] = minimalModuleBytes[i]
            }
            val mod = js("new WebAssembly.Module(u8)")
            js("new WebAssembly.Instance(mod)")
            WebWasmCapabilityStatus.AVAILABLE
        } catch (t: Throwable) {
            val msg = t.message?.lowercase() ?: ""
            if ("csp" in msg || "content security policy" in msg || "unsafe-eval" in msg || "wasm-unsafe-eval" in msg) {
                WebWasmCapabilityStatus.UNAVAILABLE_CSP_BLOCKED
            } else {
                WebWasmCapabilityStatus.UNAVAILABLE_INSTANTIATION_FAILED
            }
        }
    }

    actual fun compileFactory(factoryBody: String, hooks: DynamoRuntimeHooks): Any? {
        val runtimeObj = js("({})")
        val hooksObj = js("({})")
        hooksObj.awaitValue = { value: Any? -> value }
        hooksObj.syscall = { target: String, args: Array<Any?> ->
            hooks.hostSyscall(target, args)
        }
        runtimeObj.hooks = hooksObj
        val factory = js("new Function('__dynamoRuntime', factoryBody)")
        return factory(runtimeObj)
    }

    actual fun invokeFunction(exportsObj: Any?, name: String, args: Array<out Any?>): Any? {
        if (exportsObj == null) {
            throw IllegalStateException("Compiled JS module has been disposed")
        }
        val fn = exportsObj.asDynamic()[name]
        if (fn == undefined || js("typeof fn !== 'function'") as Boolean) {
            throw IllegalArgumentException("Function '$name' not found in compiled JS module")
        }
        return fn.apply(exportsObj, args)
    }

    @Suppress("UNCHECKED_CAST")
    actual suspend fun invokeAsyncFunction(exportsObj: Any?, name: String, args: Array<out Any?>): Any? {
        val result = invokeFunction(exportsObj, name, args)
        return if (result != null && js("typeof result.then === 'function'") as Boolean) {
            (result as Promise<Any?>).await()
        } else {
            result
        }
    }

    actual fun disposeExports(exportsObj: Any?) {
        // References are cleared by the caller; no retained global handles.
    }
}
