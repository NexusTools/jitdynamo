package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal actual class WkBootstrapHostHandle(val raw: dynamic)

internal actual object WkBootstrapTestHost {
    actual fun createHost(simulateLockdown: Boolean): WkBootstrapHostHandle {
        val source = WkWebViewBootstrapScript.bootstrapJsSource()
        val raw: dynamic = if (simulateLockdown) {
            js("(function(src){ var fn = new Function('WebAssembly', 'Worker', 'return ' + src); return fn(undefined, typeof Worker === 'function' ? Worker : undefined); })")(source)
        } else {
            js("(function(src){ var fn = new Function('return ' + src); return fn(); })")(source)
        }
        return WkBootstrapHostHandle(raw)
    }

    actual fun probeAvailability(host: WkBootstrapHostHandle): WkBootstrapProbeResult {
        val res = host.raw.probeWasmAvailability()
        return WkBootstrapProbeResult(
            status = res.status as String,
            supportsSimd = res.supportsSimd as Boolean,
            supportsWorker = res.supportsWorker as Boolean,
            detail = (res.detail as? String) ?: ""
        )
    }

    actual suspend fun instantiateModule(
        host: WkBootstrapHostHandle,
        moduleId: String,
        wasmBytes: ByteArray,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    ): Unit = suspendCoroutine { cont ->
        val u8 = WasmPlatformBridge.byteArrayToUint8View(wasmBytes)
        val promise: dynamic = host.raw.instantiateModule(moduleId, u8, initialMemoryPages, maxMemoryPages, null)
        promise.then(
            { _: dynamic -> cont.resume(Unit) },
            { err: dynamic ->
                val msg = (err?.message ?: err)?.toString() ?: "Bootstrap instantiateModule failed"
                cont.resumeWithException(DynamoException(err, msg))
            }
        )
    }

    actual fun uploadSlice(host: WkBootstrapHostHandle, moduleId: String, byteOffset: Int, bytes: ByteArray) {
        val u8 = WasmPlatformBridge.byteArrayToUint8View(bytes)
        host.raw.uploadSlice(moduleId, byteOffset, u8)
    }

    actual fun downloadSlice(host: WkBootstrapHostHandle, moduleId: String, byteOffset: Int, byteLength: Int): ByteArray {
        val u8 = host.raw.downloadSlice(moduleId, byteOffset, byteLength)
        return uint8ToByteArray(u8)
    }

    actual fun runBatch(
        host: WkBootstrapHostHandle,
        moduleId: String,
        exportName: String,
        steps: Int,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        inputSlices: List<WasmHostTransport.DirtySlice>,
        outOffset: Int,
        outLength: Int
    ): WkBootstrapBatchResult {
        val jsSlices = js("[]")
        for (slice in inputSlices) {
            val sObj = js("({})")
            sObj.byteOffset = slice.byteOffset
            sObj.bytes = WasmPlatformBridge.byteArrayToUint8View(slice.bytes)
            jsSlices.push(sObj)
        }
        val res = host.raw.runBatch(moduleId, exportName, steps, iArg0, iArg1, fArg0, jsSlices, outOffset, outLength)
        val rc = (res.returnCode as Number).toInt()
        val rawOutSlices = res.outputSlices
        val len = (rawOutSlices.length as Number).toInt()
        val outList = ArrayList<WasmHostTransport.DirtySlice>(len)
        for (i in 0 until len) {
            val s = rawOutSlices[i]
            val off = (s.byteOffset as Number).toInt()
            val bytes = uint8ToByteArray(s.bytes)
            outList.add(WasmHostTransport.DirtySlice(off, bytes))
        }
        return WkBootstrapBatchResult(rc, outList)
    }

    actual fun seedPools(host: WkBootstrapHostHandle, moduleId: String, poolsJson: String) {
        host.raw.seedPools(moduleId, poolsJson)
    }

    actual suspend fun invokeExportAsync(
        host: WkBootstrapHostHandle,
        moduleId: String,
        exportName: String,
        args: List<Any?>,
        fuelLimit: Long,
        syscallHandler: WasmHostSyscallHandler?
    ): Any? = suspendCoroutine { cont ->
        val jsArgs = js("[]")
        for (arg in args) {
            jsArgs.push(marshalArgToJs(arg))
        }
        val jsFuel = if (fuelLimit == Long.MAX_VALUE) 9007199254740991.0 else fuelLimit.toDouble()
        val jsHandler: dynamic = if (syscallHandler != null) {
            { req: dynamic ->
                val makePromise = js("(function(exec){ return new Promise(exec); })")
                makePromise { resolve: dynamic, reject: dynamic ->
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        try {
                            val reqArgs = ArrayList<Any?>()
                            val rawArgs = req.args
                            if (rawArgs != null && rawArgs != undefined) {
                                val count = (rawArgs.length as Number).toInt()
                                for (i in 0 until count) {
                                    reqArgs.add(rawArgs[i])
                                }
                            }
                            val kReq = WasmHostSyscallRequest(
                                moduleId = req.moduleId as String,
                                isArena = req.isArena as Boolean,
                                target = (req.target as? String) ?: "",
                                capId = (req.capId as? Number)?.toInt() ?: 0,
                                opId = (req.opId as? Number)?.toInt() ?: 0,
                                args = reqArgs,
                                reqOffset = (req.reqOffset as? Number)?.toInt() ?: 0,
                                reqLength = (req.reqLength as? Number)?.toInt() ?: 0,
                                respOffset = (req.respOffset as? Number)?.toInt() ?: 0,
                                respCapacity = (req.respCapacity as? Number)?.toInt() ?: 0
                            )
                            val kReply = syscallHandler.handle(kReq)
                            val jsReply = js("({})")
                            if (kReply.errorType != null) {
                                jsReply.errorType = kReply.errorType
                                jsReply.errorMessage = kReply.errorMessage ?: kReply.errorType
                            } else if (kReq.isArena) {
                                jsReply.replyLength = kReply.replyLength
                                jsReply.replyBytes = WasmPlatformBridge.byteArrayToUint8View(kReply.replyBytes)
                            } else {
                                jsReply.value = marshalArgToJs(kReply.value)
                            }
                            resolve(jsReply)
                        } catch (t: Throwable) {
                            reject(t.message ?: t.toString())
                        }
                    }
                }
            }
        } else {
            null
        }
        val promise: dynamic = host.raw.invokeExportAsync(moduleId, exportName, jsArgs, jsFuel, jsHandler)
        promise.then(
            { res: dynamic -> cont.resume(res) },
            { err: dynamic -> cont.resumeWithException(mapJsError(err)) }
        )
    }

    actual fun disposeModule(host: WkBootstrapHostHandle, moduleId: String): Boolean =
        host.raw.disposeModule(moduleId) as Boolean

    actual fun activeModuleCount(host: WkBootstrapHostHandle): Int =
        (host.raw.activeModuleCount() as Number).toInt()

    private fun marshalArgToJs(value: Any?): dynamic = when (value) {
        null -> null
        is ByteArray -> WasmPlatformBridge.byteArrayToUint8View(value)
        is Long -> value.toDouble()
        else -> value.asDynamic()
    }

    private fun mapJsError(err: dynamic): DynamoException {
        val msg = (err?.message ?: err)?.toString() ?: "Bootstrap JS error"
        val name = (err?.typeName ?: err?.name)?.toString() ?: ""
        val limitKind = err?.limitKind?.toString() ?: ""
        return when {
            limitKind == "loop_fuel" || name == "DynamoExecutionLimitException" || msg.contains("loop fuel", ignoreCase = true) ->
                DynamoExecutionLimitException("loop_fuel", msg)
            name == "DynamoCapabilityDeniedException" ->
                DynamoCapabilityDeniedException(msg)
            else ->
                DynamoException(err, msg)
        }
    }

    private fun uint8ToByteArray(u8: dynamic): ByteArray {
        val len = (u8.byteLength as Number).toInt()
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = ((u8[i] as Number).toInt() and 0xFF).toByte()
        }
        return out
    }
}
