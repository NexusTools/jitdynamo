package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoFma
import com.nexustools.jitdynamo.ir.ErfApproximation
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.WasmRegKind
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal actual class WasmMemoryHandle(val raw: dynamic)
internal actual class WasmBufferHandle(val raw: dynamic)
internal actual class WasmMemoryViews(val u8: dynamic, val dv: dynamic)
internal actual class WasmInstanceHandle(var raw: dynamic, var exports: dynamic)

internal actual object WasmPlatformBridge {
    internal fun longToBigInt(value: Long): dynamic {
        val hi = (value ushr 32).toInt()
        val lo = value.toInt()
        return js("(function(h, l){ return BigInt.asIntN(64, (BigInt(h | 0) << BigInt(32)) | BigInt(l >>> 0)); })")(hi, lo)
    }

    internal fun bigIntToLong(value: dynamic): Long {
        val signed = js("(function(v){ return BigInt.asIntN(64, v); })")(value)
        val lo = js("(function(s){ return Number(BigInt.asIntN(32, s)) | 0; })")(signed) as Int
        val hi = js("(function(s){ return Number(BigInt.asIntN(32, s >> BigInt(32))) | 0; })")(signed) as Int
        return (hi.toLong() shl 32) or (lo.toLong() and 0xFFFFFFFFL)
    }

    internal fun byteArrayToUint8View(bytes: ByteArray): dynamic {
        val dyn: dynamic = bytes
        val isTyped = js("(function(b){ return ArrayBuffer.isView(b) && (b.buffer instanceof ArrayBuffer); })")(dyn) as Boolean
        if (isTyped) {
            return js("(function(b){ return new Uint8Array(b.buffer, b.byteOffset, b.byteLength); })")(dyn)
        }
        val len = bytes.size
        val copy = js("(function(n){ return new Uint8Array(n); })")(len)
        for (i in 0 until len) {
            copy[i] = bytes[i].toInt() and 0xFF
        }
        return copy
    }

    actual fun createMemory(initialPages: Int, maximumPages: Int?): WasmMemoryHandle {
        val mem = if (maximumPages == null) {
            js("(function(init){ return new WebAssembly.Memory({ initial: init }); })")(initialPages)
        } else {
            js("(function(init, max){ return new WebAssembly.Memory({ initial: init, maximum: max }); })")(
                initialPages,
                maximumPages
            )
        }
        return WasmMemoryHandle(mem)
    }

    actual fun memoryBuffer(memory: WasmMemoryHandle): WasmBufferHandle =
        WasmBufferHandle(memory.raw.buffer)

    actual fun isSameBuffer(a: WasmBufferHandle, b: WasmBufferHandle): Boolean =
        a.raw === b.raw

    actual fun growMemory(memory: WasmMemoryHandle, deltaPages: Int): Int =
        try {
            (memory.raw.grow(deltaPages) as Number).toInt()
        } catch (_: Throwable) {
            -1
        }

    actual fun createMemoryViews(buffer: WasmBufferHandle): WasmMemoryViews {
        val buf = buffer.raw
        val u8 = js("(function(b){ return new Uint8Array(b); })")(buf)
        val dv = js("(function(b){ return new DataView(b); })")(buf)
        return WasmMemoryViews(u8, dv)
    }

    actual fun viewsByteLength(views: WasmMemoryViews): Int =
        (views.u8.byteLength as Number).toInt()

    actual fun readU8(views: WasmMemoryViews, byteOffset: Int): Int =
        (views.u8[byteOffset] as Number).toInt() and 0xFF

    actual fun writeU8(views: WasmMemoryViews, byteOffset: Int, value: Int) {
        views.u8[byteOffset] = value and 0xFF
    }

    actual fun readI32(views: WasmMemoryViews, byteOffset: Int): Int =
        views.dv.getInt32(byteOffset, true) as Int

    actual fun writeI32(views: WasmMemoryViews, byteOffset: Int, value: Int) {
        views.dv.setInt32(byteOffset, value, true)
    }

    actual fun readI64(views: WasmMemoryViews, byteOffset: Int): Long =
        bigIntToLong(views.dv.getBigInt64(byteOffset, true))

    actual fun writeI64(views: WasmMemoryViews, byteOffset: Int, value: Long) {
        views.dv.setBigInt64(byteOffset, longToBigInt(value), true)
    }

    actual fun readF64(views: WasmMemoryViews, byteOffset: Int): Double =
        (views.dv.getFloat64(byteOffset, true) as Number).toDouble()

    actual fun writeF64(views: WasmMemoryViews, byteOffset: Int, value: Double) {
        views.dv.setFloat64(byteOffset, value, true)
    }

    private fun buildImportObject(
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): dynamic {
        val envObj = js("({})")
        if (memory != null) {
            envObj.memory = memory.raw
        }
        val mathObj = js("({})")
        val dynamoObj = js("({})")

        for (imp in artifact.requiredImports) {
            if (imp.module == "math") {
                when (imp.name) {
                    "rem" -> mathObj.rem = { a: Double, b: Double -> a % b }
                    "exp" -> mathObj.exp = js("Math.exp")
                    "expm1" -> mathObj.expm1 = js("Math.expm1")
                    "log" -> mathObj.log = js("Math.log")
                    "log1p" -> mathObj.log1p = js("Math.log1p")
                    "pow" -> mathObj.pow = js("Math.pow")
                    "sin" -> mathObj.sin = js("Math.sin")
                    "cos" -> mathObj.cos = js("Math.cos")
                    "tanh" -> mathObj.tanh = js("Math.tanh")
                    "sinh" -> mathObj.sinh = js("Math.sinh")
                    "cosh" -> mathObj.cosh = js("Math.cosh")
                    "atan2" -> mathObj.atan2 = js("Math.atan2")
                    "hypot" -> mathObj.hypot = js("Math.hypot")
                    "erf" -> mathObj.erf = { x: Double -> ErfApproximation.erf(x) }
                    "fma" -> mathObj.fma = { a: Double, b: Double, c: Double -> DynamoFma.fma(a, b, c) }
                }
            } else if (imp.module == "dynamo") {
                bindDynamoImport(dynamoObj, ctxId, imp.name)
            }
        }

        val root = js("({})")
        root.env = envObj
        root.math = mathObj
        root.dynamo = dynamoObj
        return root
    }

    private fun bindDynamoImport(dynamoObj: dynamic, ctxId: Int, name: String) {
        when (name) {
            "const_str" -> dynamoObj[name] = { idx: Int -> WasmContextRegistry.get(ctxId).constStr(idx) }
            "const_bytes" -> dynamoObj[name] = { idx: Int -> WasmContextRegistry.get(ctxId).constBytes(idx) }
            "load_regex" -> dynamoObj[name] = { fnIdx: Int, cIdx: Int -> WasmContextRegistry.get(ctxId).loadRegex(fnIdx, cIdx) }
            "load_template" -> dynamoObj[name] = { fnIdx: Int, cIdx: Int -> WasmContextRegistry.get(ctxId).loadTemplate(fnIdx, cIdx) }
            "load_precompiled" -> dynamoObj[name] = { fnIdx: Int, cIdx: Int -> WasmContextRegistry.get(ctxId).loadPrecompiled(fnIdx, cIdx) }
            "load_this" -> dynamoObj[name] = { -> WasmContextRegistry.get(ctxId).loadThis() }
            "load_capture" -> dynamoObj[name] = { idx: Int -> WasmContextRegistry.get(ctxId).loadCapture(idx) }
            "box_bool" -> dynamoObj[name] = { v: Int -> WasmContextRegistry.get(ctxId).boxBool(v) }
            "box_i32" -> dynamoObj[name] = { v: Int, tag: Int -> WasmContextRegistry.get(ctxId).boxI32(v, tag) }
            "box_i64" -> dynamoObj[name] = { v: dynamic -> WasmContextRegistry.get(ctxId).boxI64(bigIntToLong(v)) }
            "box_f32" -> dynamoObj[name] = { v: Float -> WasmContextRegistry.get(ctxId).boxF32(v) }
            "box_f64" -> dynamoObj[name] = { v: Double -> WasmContextRegistry.get(ctxId).boxF64(v) }
            "unbox_i32" -> dynamoObj[name] = { h: Int -> WasmContextRegistry.get(ctxId).unboxI32(h) }
            "unbox_i64" -> dynamoObj[name] = { h: Int -> longToBigInt(WasmContextRegistry.get(ctxId).unboxI64(h)) }
            "unbox_f64" -> dynamoObj[name] = { h: Int -> WasmContextRegistry.get(ctxId).unboxF64(h) }
            "to_bool" -> dynamoObj[name] = { h: Int -> WasmContextRegistry.get(ctxId).toBool(h) }
            "dyn_binary" -> dynamoObj[name] = { op: Int, l: Int, r: Int -> WasmContextRegistry.get(ctxId).dynBinary(op, l, r) }
            "dyn_compare" -> dynamoObj[name] = { op: Int, l: Int, r: Int -> WasmContextRegistry.get(ctxId).dynCompare(op, l, r) }
            "dyn_unary" -> dynamoObj[name] = { op: Int, v: Int -> WasmContextRegistry.get(ctxId).dynUnary(op, v) }
            "dyn_concat" -> dynamoObj[name] = { l: Int, r: Int -> WasmContextRegistry.get(ctxId).dynConcat(l, r) }
            "typeof" -> dynamoObj[name] = { v: Int -> WasmContextRegistry.get(ctxId).dynTypeOf(v) }
            "instanceof" -> dynamoObj[name] = { v: Int, t: Int, s: Int -> WasmContextRegistry.get(ctxId).dynInstanceOf(v, t, s) }
            "cast" -> dynamoObj[name] = { v: Int, t: Int -> WasmContextRegistry.get(ctxId).cast(v, t) }
            "guard_type" -> dynamoObj[name] = { v: Int, t: Int -> WasmContextRegistry.get(ctxId).guardType(v, t) }
            "new_object" -> dynamoObj[name] = { s: Int -> WasmContextRegistry.get(ctxId).newObject(s) }
            "get_field" -> dynamoObj[name] = { o: Int, s: Int -> WasmContextRegistry.get(ctxId).getField(o, s) }
            "set_field" -> dynamoObj[name] = { o: Int, s: Int, v: Int -> WasmContextRegistry.get(ctxId).setField(o, s, v) }
            "get_prop_ic" -> dynamoObj[name] = { o: Int, ic: Int -> WasmContextRegistry.get(ctxId).getPropIc(o, ic) }
            "set_prop_ic" -> dynamoObj[name] = { o: Int, ic: Int, v: Int -> WasmContextRegistry.get(ctxId).setPropIc(o, ic, v) }
            "get_index" -> dynamoObj[name] = { o: Int, i: Int -> WasmContextRegistry.get(ctxId).getIndex(o, i) }
            "set_index" -> dynamoObj[name] = { o: Int, i: Int, v: Int -> WasmContextRegistry.get(ctxId).setIndex(o, i, v) }
            "delete_prop" -> dynamoObj[name] = { o: Int, s: Int -> WasmContextRegistry.get(ctxId).deleteProp(o, s) }
            "delete_index" -> dynamoObj[name] = { o: Int, i: Int -> WasmContextRegistry.get(ctxId).deleteIndex(o, i) }
            "get_static" -> dynamoObj[name] = { s: Int -> WasmContextRegistry.get(ctxId).getStatic(s) }
            "set_static" -> dynamoObj[name] = { s: Int, v: Int -> WasmContextRegistry.get(ctxId).setStatic(s, v) }
            "alloc_cell" -> dynamoObj[name] = { v: Int -> WasmContextRegistry.get(ctxId).allocCell(v) }
            "load_cell" -> dynamoObj[name] = { c: Int -> WasmContextRegistry.get(ctxId).loadCell(c) }
            "store_cell" -> dynamoObj[name] = { c: Int, v: Int -> WasmContextRegistry.get(ctxId).storeCell(c, v) }
            "load_env" -> dynamoObj[name] = { f: Int, s: Int -> WasmContextRegistry.get(ctxId).loadEnv(f, s) }
            "store_env" -> dynamoObj[name] = { f: Int, s: Int, v: Int -> WasmContextRegistry.get(ctxId).storeEnv(f, s, v) }
            "define_env" -> dynamoObj[name] = { s: Int, v: Int -> WasmContextRegistry.get(ctxId).defineEnv(s, v) }
            "arg_reset" -> dynamoObj[name] = { -> WasmContextRegistry.get(ctxId).argReset() }
            "arg_push" -> dynamoObj[name] = { h: Int -> WasmContextRegistry.get(ctxId).argPush(h) }
            "str_concat_n" -> dynamoObj[name] = { -> WasmContextRegistry.get(ctxId).strConcatN() }
            "new_array" -> dynamoObj[name] = { -> WasmContextRegistry.get(ctxId).newArray() }
            "new_instance" -> dynamoObj[name] = { s: Int -> WasmContextRegistry.get(ctxId).newInstance(s) }
            "construct" -> dynamoObj[name] = { c: Int -> WasmContextRegistry.get(ctxId).construct(c) }
            "call_direct" -> dynamoObj[name] = { s: Int -> WasmContextRegistry.get(ctxId).callDirect(s) }
            "call_virtual" -> dynamoObj[name] = { r: Int, s: Int -> WasmContextRegistry.get(ctxId).callVirtual(r, s) }
            "call_method_ic" -> dynamoObj[name] = { r: Int, ic: Int -> WasmContextRegistry.get(ctxId).callMethodIc(r, ic) }
            "call_dynamic" -> dynamoObj[name] = { c: Int, r: Int -> WasmContextRegistry.get(ctxId).callDynamic(c, r) }
            "make_closure" -> dynamoObj[name] = { f: Int, s: Int -> WasmContextRegistry.get(ctxId).makeClosure(f, s) }
            "throw" -> dynamoObj[name] = { h: Int -> WasmContextRegistry.get(ctxId).throwPayload(h) }
            "throw_oob" -> dynamoObj[name] = { o: Int, w: Int, l: Int -> WasmContextRegistry.get(ctxId).throwOob(o, w, l) }
            "throw_div_zero" -> dynamoObj[name] = { -> WasmContextRegistry.get(ctxId).throwDivZero() }
            "matches_exception" -> dynamoObj[name] = { h: Int, s: Int -> WasmContextRegistry.get(ctxId).matchesException(h, s) }
            "await" -> dynamoObj[name] = { h: Int -> WasmContextRegistry.get(ctxId).awaitValue(h) }
            "mem_load_f64" -> dynamoObj[name] = { h: Int, idx: dynamic, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memLoadF64(h, bigIntToLong(idx), bigIntToLong(imm))
            }
            "mem_store_f64" -> dynamoObj[name] = { h: Int, idx: dynamic, v: Double, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memStoreF64(h, bigIntToLong(idx), v, bigIntToLong(imm))
            }
            "mem_load_i32" -> dynamoObj[name] = { h: Int, idx: dynamic, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memLoadI32(h, bigIntToLong(idx), bigIntToLong(imm))
            }
            "mem_store_i32" -> dynamoObj[name] = { h: Int, idx: dynamic, v: Int, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memStoreI32(h, bigIntToLong(idx), v, bigIntToLong(imm))
            }
            "mem_load_i64" -> dynamoObj[name] = { h: Int, idx: dynamic, imm: dynamic ->
                longToBigInt(WasmContextRegistry.get(ctxId).memLoadI64(h, bigIntToLong(idx), bigIntToLong(imm)))
            }
            "mem_store_i64" -> dynamoObj[name] = { h: Int, idx: dynamic, v: dynamic, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memStoreI64(h, bigIntToLong(idx), bigIntToLong(v), bigIntToLong(imm))
            }
            "mem_load_u8" -> dynamoObj[name] = { h: Int, idx: dynamic, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memLoadU8(h, bigIntToLong(idx), bigIntToLong(imm))
            }
            "mem_store_u8" -> dynamoObj[name] = { h: Int, idx: dynamic, v: Int, imm: dynamic ->
                WasmContextRegistry.get(ctxId).memStoreU8(h, bigIntToLong(idx), v, bigIntToLong(imm))
            }
            "mem_copy" -> dynamoObj[name] = { dh: Int, dOff: dynamic, sh: Int, sOff: dynamic, len: dynamic ->
                WasmContextRegistry.get(ctxId).memCopy(dh, bigIntToLong(dOff), sh, bigIntToLong(sOff), bigIntToLong(len))
            }
            "mem_fill" -> dynamoObj[name] = { h: Int, off: dynamic, len: dynamic, b: Int ->
                WasmContextRegistry.get(ctxId).memFill(h, bigIntToLong(off), bigIntToLong(len), b)
            }
            "mem_len" -> dynamoObj[name] = { h: Int, imm: dynamic ->
                longToBigInt(WasmContextRegistry.get(ctxId).memLen(h, bigIntToLong(imm)))
            }
            "host_syscall" -> dynamoObj[name] = { s: Int, c: Int, o: Int -> WasmContextRegistry.get(ctxId).hostSyscall(s, c, o) }
            "host_syscall_arena" -> dynamoObj[name] = { s: Int, c: Int, o: Int, ro: Int, rl: Int, po: Int, pc: Int ->
                WasmContextRegistry.get(ctxId).hostSyscallArena(s, c, o, ro, rl, po, pc)
            }
            "fuel_exhausted" -> dynamoObj[name] = { -> WasmContextRegistry.get(ctxId).fuelExhausted() }
            else -> throw DynamoException(name, "Unknown WASM dynamo import '$name'")
        }
    }

    actual fun instantiateSync(
        wasmBytes: ByteArray,
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): WasmInstanceHandle {
        val u8 = byteArrayToUint8View(wasmBytes)
        val importObj = buildImportObject(ctxId, memory, artifact)
        val wasmMod = js("(function(bytes){ return new WebAssembly.Module(bytes); })")(u8)
        val wasmInst = js("(function(mod, imp){ return new WebAssembly.Instance(mod, imp); })")(wasmMod, importObj)
        return WasmInstanceHandle(wasmInst, wasmInst.exports)
    }

    actual suspend fun instantiateAsync(
        wasmBytes: ByteArray,
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): WasmInstanceHandle = suspendCoroutine { cont ->
        val u8 = byteArrayToUint8View(wasmBytes)
        val importObj = buildImportObject(ctxId, memory, artifact)
        val promise: dynamic = js("(function(bytes, imp){ return WebAssembly.instantiate(bytes, imp); })")(u8, importObj)
        promise.then(
            { res: dynamic ->
                val inst = res.instance
                cont.resume(WasmInstanceHandle(inst, inst.exports))
            },
            { err: dynamic ->
                val msg = (err?.message ?: err)?.toString() ?: "WebAssembly.instantiate failed"
                cont.resumeWithException(DynamoException(err, msg))
            }
        )
    }

    actual fun callExport(
        instance: WasmInstanceHandle,
        exportName: String,
        paramKinds: List<WasmRegKind>,
        returnKind: WasmRegKind?,
        args: Array<Any?>
    ): Any? {
        val fn = instance.exports[exportName]
            ?: throw DynamoException(exportName, "WASM export '$exportName' not found")
        val jsArgs = js("[]")
        for (i in paramKinds.indices) {
            val raw = args[i]
            val converted: dynamic = when (paramKinds[i]) {
                WasmRegKind.I64 -> longToBigInt((raw as? Long) ?: (raw as? Number)?.toLong() ?: 0L)
                WasmRegKind.I32, WasmRegKind.REF -> (raw as? Number)?.toInt() ?: 0
                WasmRegKind.F32 -> (raw as? Number)?.toFloat() ?: 0.0f
                WasmRegKind.F64 -> (raw as? Number)?.toDouble() ?: 0.0
            }
            jsArgs.push(converted)
        }
        val rawResult: dynamic = fn.apply(null, jsArgs)
        return when (returnKind) {
            null -> Unit
            WasmRegKind.I32, WasmRegKind.REF -> (rawResult as Number).toInt()
            WasmRegKind.I64 -> bigIntToLong(rawResult)
            WasmRegKind.F32 -> (rawResult as Number).toFloat()
            WasmRegKind.F64 -> (rawResult as Number).toDouble()
        }
    }

    actual fun callExportArena(
        instance: WasmInstanceHandle,
        exportName: String,
        paramKinds: List<WasmRegKind>,
        passArenaParam: Boolean,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double
    ): Int {
        val fn = instance.exports[exportName]
            ?: throw DynamoException(exportName, "WASM export '$exportName' not found")
        val jsArgs = js("[]")
        for (i in paramKinds.indices) {
            val rawSlot = if (passArenaParam) {
                when (i) {
                    0 -> 0
                    1 -> iArg0
                    2 -> iArg1
                    else -> fArg0
                }
            } else {
                when (i) {
                    0 -> iArg0
                    1 -> iArg1
                    else -> fArg0
                }
            }
            val converted: dynamic = when (paramKinds[i]) {
                WasmRegKind.I64 -> longToBigInt(
                    when (rawSlot) {
                        is Double -> rawSlot.toLong()
                        is Int -> rawSlot.toLong()
                        else -> 0L
                    }
                )
                WasmRegKind.I32, WasmRegKind.REF -> when (rawSlot) {
                    is Int -> rawSlot
                    is Double -> rawSlot.toInt()
                    else -> 0
                }
                WasmRegKind.F32 -> when (rawSlot) {
                    is Double -> rawSlot.toFloat()
                    is Int -> rawSlot.toFloat()
                    else -> 0.0f
                }
                WasmRegKind.F64 -> when (rawSlot) {
                    is Double -> rawSlot
                    is Int -> rawSlot.toDouble()
                    else -> 0.0
                }
            }
            jsArgs.push(converted)
        }
        val rawResult: dynamic = fn.apply(null, jsArgs)
        return when {
            rawResult == null || rawResult === undefined -> 0
            js("(function(r){ return typeof r === 'bigint'; })")(rawResult) as Boolean -> bigIntToLong(rawResult).toInt()
            else -> (rawResult as Number).toInt()
        }
    }

    actual fun callExportI32Void0(instance: WasmInstanceHandle, exportName: String): Int {
        val fn = instance.exports[exportName] ?: return 0
        return (fn() as Number).toInt()
    }

    actual fun callExportVoidI32I32(instance: WasmInstanceHandle, exportName: String, a: Int, b: Int) {
        val fn = instance.exports[exportName] ?: return
        fn(a, b)
    }

    actual fun callExportVoidI64(instance: WasmInstanceHandle, exportName: String, value: Long) {
        val fn = instance.exports[exportName]
            ?: throw DynamoException(exportName, "WASM export '$exportName' not found")
        fn(longToBigInt(value))
    }

    actual fun disposeInstance(instance: WasmInstanceHandle) {
        instance.raw = null
        instance.exports = null
    }
}
