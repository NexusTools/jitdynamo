@file:OptIn(ExperimentalWasmJsInterop::class)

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
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.toDouble
import kotlin.js.toInt
import kotlin.js.toJsBoolean
import kotlin.js.toJsNumber
import kotlin.js.toJsString

private fun wbEvalBootstrapNormal(src: String): JsAny =
    js("(new Function('return ' + src))()")

private fun wbEvalBootstrapLockdown(src: String): JsAny =
    js("(new Function('WebAssembly', 'Worker', 'return ' + src))(undefined, typeof Worker === 'function' ? Worker : undefined)")

private fun wbProbe(host: JsAny): JsAny =
    js("host.probeWasmAvailability()")

private fun wbProbeStatus(res: JsAny): String =
    js("String(res.status)")

private fun wbProbeSimd(res: JsAny): Boolean =
    js("Boolean(res.supportsSimd)")

private fun wbProbeWorker(res: JsAny): Boolean =
    js("Boolean(res.supportsWorker)")

private fun wbProbeDetail(res: JsAny): String =
    js("String(res.detail || '')")

private fun wbInstantiate(host: JsAny, id: String, u8: JsAny, initPages: Int, maxPages: Int): JsAny =
    js("host.instantiateModule(id, u8, initPages, maxPages, null)")

private fun wbPromiseThen(promise: JsAny, onFulfilled: (JsAny?) -> Unit, onRejected: (JsAny?) -> Unit): Unit =
    js("void promise.then(onFulfilled, onRejected)")

private fun wbErrorMessage(err: JsAny?): String =
    js("err == null ? 'Bootstrap JS error' : (err.message ? String(err.message) : String(err))")

private fun wbErrorTypeName(err: JsAny?): String =
    js("err == null ? '' : String(err.typeName || err.name || '')")

private fun wbErrorLimitKind(err: JsAny?): String =
    js("err == null ? '' : String(err.limitKind || '')")

private fun wbSeedPools(host: JsAny, id: String, poolsJson: String): Unit =
    js("void host.seedPools(id, poolsJson)")

private fun wbPushAny(arr: JsAny, value: JsAny?): Unit =
    js("void arr.push(value)")

private fun wbInvokeExportAsync(
    host: JsAny,
    id: String,
    exportName: String,
    args: JsAny,
    fuelLimit: Double,
    handler: JsAny?
): JsAny =
    js("host.invokeExportAsync(id, exportName, args, fuelLimit, handler)")

private fun wbNewPromise(executor: (resolve: (JsAny?) -> Unit, reject: (JsAny?) -> Unit) -> Unit): JsAny =
    js("new Promise(executor)")

private fun wbWrapSyscallHandler(fn: (JsAny) -> JsAny): JsAny =
    js("function(req){ return fn(req); }")

private fun wbReqModuleId(req: JsAny): String = js("String(req.moduleId || '')")
private fun wbReqIsArena(req: JsAny): Boolean = js("Boolean(req.isArena)")
private fun wbReqTarget(req: JsAny): String = js("String(req.target || '')")
private fun wbReqCapId(req: JsAny): Int = js("req.capId | 0")
private fun wbReqOpId(req: JsAny): Int = js("req.opId | 0")
private fun wbReqArgsLen(req: JsAny): Int = js("Array.isArray(req.args) ? (req.args.length | 0) : 0")
private fun wbReqArgAt(req: JsAny, idx: Int): JsAny? = js("req.args[idx]")
private fun wbReqOffset(req: JsAny): Int = js("req.reqOffset | 0")
private fun wbReqLength(req: JsAny): Int = js("req.reqLength | 0")
private fun wbRespOffset(req: JsAny): Int = js("req.respOffset | 0")
private fun wbRespCapacity(req: JsAny): Int = js("req.respCapacity | 0")

private fun wbMakeValueReply(value: JsAny?): JsAny =
    js("({ value: value })")

private fun wbMakeArenaReply(replyLength: Int, replyBytes: JsAny): JsAny =
    js("({ replyLength: replyLength, replyBytes: replyBytes })")

private fun wbMakeErrorReply(errorType: String, errorMessage: String): JsAny =
    js("({ errorType: errorType, errorMessage: errorMessage })")

private fun wbJsType(v: JsAny?): String = js("v === null || v === undefined ? 'null' : typeof v")
private fun wbJsToBoolean(v: JsAny): Boolean = js("Boolean(v)")
private fun wbJsToNumber(v: JsAny): Double = js("Number(v)")
private fun wbJsToString(v: JsAny): String = js("String(v)")

private fun wbUploadSlice(host: JsAny, id: String, off: Int, u8: JsAny): Unit =
    js("void host.uploadSlice(id, off, u8)")

private fun wbDownloadSlice(host: JsAny, id: String, off: Int, len: Int): JsAny =
    js("host.downloadSlice(id, off, len)")

private fun wbNewArray(): JsAny =
    js("[]")

private fun wbPushSlice(arr: JsAny, byteOffset: Int, u8: JsAny): Unit =
    js("void arr.push({ byteOffset: byteOffset, bytes: u8 })")

private fun wbRunBatch(
    host: JsAny,
    id: String,
    exportName: String,
    steps: Int,
    iArg0: Int,
    iArg1: Int,
    fArg0: Double,
    slices: JsAny,
    outOff: Int,
    outLen: Int
): JsAny =
    js("host.runBatch(id, exportName, steps, iArg0, iArg1, fArg0, slices, outOff, outLen)")

private fun wbBatchReturnCode(res: JsAny): Int =
    js("res.returnCode | 0")

private fun wbBatchOutSliceCount(res: JsAny): Int =
    js("res.outputSlices.length | 0")

private fun wbBatchOutSliceOffset(res: JsAny, idx: Int): Int =
    js("res.outputSlices[idx].byteOffset | 0")

private fun wbBatchOutSliceBytes(res: JsAny, idx: Int): JsAny =
    js("res.outputSlices[idx].bytes")

private fun wbU8Len(u8: JsAny): Int =
    js("u8.byteLength | 0")

private fun wbU8Get(u8: JsAny, idx: Int): Int =
    js("u8[idx] & 0xFF")

private fun wbDisposeModule(host: JsAny, id: String): Boolean =
    js("Boolean(host.disposeModule(id))")

private fun wbActiveModuleCount(host: JsAny): Int =
    js("host.activeModuleCount() | 0")

internal actual class WkBootstrapHostHandle(val raw: JsAny)

internal actual object WkBootstrapTestHost {
    actual fun createHost(simulateLockdown: Boolean): WkBootstrapHostHandle {
        val src = WkWebViewBootstrapScript.bootstrapJsSource()
        val raw = if (simulateLockdown) wbEvalBootstrapLockdown(src) else wbEvalBootstrapNormal(src)
        return WkBootstrapHostHandle(raw)
    }

    actual fun probeAvailability(host: WkBootstrapHostHandle): WkBootstrapProbeResult {
        val res = wbProbe(host.raw)
        return WkBootstrapProbeResult(
            status = wbProbeStatus(res),
            supportsSimd = wbProbeSimd(res),
            supportsWorker = wbProbeWorker(res),
            detail = wbProbeDetail(res)
        )
    }

    actual suspend fun instantiateModule(
        host: WkBootstrapHostHandle,
        moduleId: String,
        wasmBytes: ByteArray,
        initialMemoryPages: Int,
        maxMemoryPages: Int
    ): Unit = suspendCoroutine { cont ->
        val u8 = WasmPlatformBridge.copyBytesToUint8Array(wasmBytes)
        val promise = wbInstantiate(host.raw, moduleId, u8, initialMemoryPages, maxMemoryPages)
        wbPromiseThen(
            promise,
            onFulfilled = { _ -> cont.resume(Unit) },
            onRejected = { err -> cont.resumeWithException(DynamoException(err, wbErrorMessage(err))) }
        )
    }

    actual fun uploadSlice(host: WkBootstrapHostHandle, moduleId: String, byteOffset: Int, bytes: ByteArray) {
        wbUploadSlice(host.raw, moduleId, byteOffset, WasmPlatformBridge.copyBytesToUint8Array(bytes))
    }

    actual fun downloadSlice(host: WkBootstrapHostHandle, moduleId: String, byteOffset: Int, byteLength: Int): ByteArray {
        return u8ToByteArray(wbDownloadSlice(host.raw, moduleId, byteOffset, byteLength))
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
        val jsSlices = wbNewArray()
        for (slice in inputSlices) {
            wbPushSlice(jsSlices, slice.byteOffset, WasmPlatformBridge.copyBytesToUint8Array(slice.bytes))
        }
        val res = wbRunBatch(host.raw, moduleId, exportName, steps, iArg0, iArg1, fArg0, jsSlices, outOffset, outLength)
        val rc = wbBatchReturnCode(res)
        val count = wbBatchOutSliceCount(res)
        val outSlices = ArrayList<WasmHostTransport.DirtySlice>(count)
        for (i in 0 until count) {
            val off = wbBatchOutSliceOffset(res, i)
            val bytes = u8ToByteArray(wbBatchOutSliceBytes(res, i))
            outSlices.add(WasmHostTransport.DirtySlice(off, bytes))
        }
        return WkBootstrapBatchResult(rc, outSlices)
    }

    actual fun seedPools(host: WkBootstrapHostHandle, moduleId: String, poolsJson: String) {
        wbSeedPools(host.raw, moduleId, poolsJson)
    }

    actual suspend fun invokeExportAsync(
        host: WkBootstrapHostHandle,
        moduleId: String,
        exportName: String,
        args: List<Any?>,
        fuelLimit: Long,
        syscallHandler: WasmHostSyscallHandler?
    ): Any? = suspendCoroutine { cont ->
        val jsArgs = wbNewArray()
        for (arg in args) {
            wbPushAny(jsArgs, marshalToJs(arg))
        }
        val jsFuel = if (fuelLimit == Long.MAX_VALUE) 9007199254740991.0 else fuelLimit.toDouble()
        val jsHandler: JsAny? = if (syscallHandler != null) {
            wbWrapSyscallHandler { req ->
                wbNewPromise { resolve, reject ->
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        try {
                            val argc = wbReqArgsLen(req)
                            val reqArgs = ArrayList<Any?>(argc)
                            for (i in 0 until argc) {
                                reqArgs.add(unmarshalFromJs(wbReqArgAt(req, i)))
                            }
                            val kReq = WasmHostSyscallRequest(
                                moduleId = wbReqModuleId(req),
                                isArena = wbReqIsArena(req),
                                target = wbReqTarget(req),
                                capId = wbReqCapId(req),
                                opId = wbReqOpId(req),
                                args = reqArgs,
                                reqOffset = wbReqOffset(req),
                                reqLength = wbReqLength(req),
                                respOffset = wbRespOffset(req),
                                respCapacity = wbRespCapacity(req)
                            )
                            val kReply = syscallHandler.handle(kReq)
                            val jsReply = when {
                                kReply.errorType != null ->
                                    wbMakeErrorReply(kReply.errorType, kReply.errorMessage ?: kReply.errorType)
                                kReq.isArena ->
                                    wbMakeArenaReply(
                                        kReply.replyLength,
                                        WasmPlatformBridge.copyBytesToUint8Array(kReply.replyBytes)
                                    )
                                else ->
                                    wbMakeValueReply(marshalToJs(kReply.value))
                            }
                            resolve(jsReply)
                        } catch (t: Throwable) {
                            reject((t.message ?: t.toString()).toJsString())
                        }
                    }
                }
            }
        } else {
            null
        }
        val promise = wbInvokeExportAsync(host.raw, moduleId, exportName, jsArgs, jsFuel, jsHandler)
        wbPromiseThen(
            promise,
            onFulfilled = { res -> cont.resume(unmarshalFromJs(res)) },
            onRejected = { err -> cont.resumeWithException(mapJsError(err)) }
        )
    }

    actual fun disposeModule(host: WkBootstrapHostHandle, moduleId: String): Boolean =
        wbDisposeModule(host.raw, moduleId)

    actual fun activeModuleCount(host: WkBootstrapHostHandle): Int =
        wbActiveModuleCount(host.raw)

    private fun marshalToJs(value: Any?): JsAny? = when (value) {
        null -> null
        is Boolean -> value.toJsBoolean()
        is Int -> value.toJsNumber()
        is Long -> value.toDouble().toJsNumber()
        is Float -> value.toDouble().toJsNumber()
        is Double -> value.toJsNumber()
        is String -> value.toJsString()
        is ByteArray -> WasmPlatformBridge.copyBytesToUint8Array(value)
        else -> value.toString().toJsString()
    }

    private fun unmarshalFromJs(value: JsAny?): Any? {
        if (value == null) return null
        return when (wbJsType(value)) {
            "null" -> null
            "boolean" -> wbJsToBoolean(value)
            "number" -> {
                val d = wbJsToNumber(value)
                val i = d.toInt()
                if (i.toDouble() == d && d >= Int.MIN_VALUE.toDouble() && d <= Int.MAX_VALUE.toDouble()) i else d
            }
            "string" -> wbJsToString(value)
            else -> value
        }
    }

    private fun mapJsError(err: JsAny?): DynamoException {
        val msg = wbErrorMessage(err)
        val name = wbErrorTypeName(err)
        val limitKind = wbErrorLimitKind(err)
        return when {
            limitKind == "loop_fuel" || name == "DynamoExecutionLimitException" || msg.contains("loop fuel", ignoreCase = true) ->
                DynamoExecutionLimitException("loop_fuel", msg)
            name == "DynamoCapabilityDeniedException" ->
                DynamoCapabilityDeniedException(msg)
            else ->
                DynamoException(err, msg)
        }
    }

    private fun u8ToByteArray(u8: JsAny): ByteArray {
        val len = wbU8Len(u8)
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = wbU8Get(u8, i).toByte()
        }
        return out
    }
}
