@file:OptIn(ExperimentalWasmJsInterop::class)

package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoFma
import com.nexustools.jitdynamo.ir.ErfApproximation
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.wasm.WasmModuleArtifact.WasmRegKind
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

private fun wCreateMemory(initial: Int, maximum: Int): JsAny =
    js("maximum >= 0 ? new WebAssembly.Memory({ initial: initial, maximum: maximum }) : new WebAssembly.Memory({ initial: initial })")

private fun wMemoryBuffer(memory: JsAny): JsAny =
    js("memory.buffer")

private fun wSameJsRef(a: JsAny, b: JsAny): Boolean =
    js("a === b")

private fun wGrowMemory(memory: JsAny, delta: Int): Int =
    js("(() => { try { return memory.grow(delta) | 0; } catch (e) { return -1; } })()")

private fun wNewUint8ArrayFromBuffer(buffer: JsAny): JsAny =
    js("new Uint8Array(buffer)")

private fun wNewDataViewFromBuffer(buffer: JsAny): JsAny =
    js("new DataView(buffer)")

private fun wNewUint8Array(length: Int): JsAny =
    js("new Uint8Array(length)")

private fun wUint8ByteLength(u8: JsAny): Int =
    js("u8.byteLength | 0")

private fun wReadU8(u8: JsAny, off: Int): Int =
    js("u8[off] & 0xFF")

private fun wWriteU8(u8: JsAny, off: Int, value: Int): Unit =
    js("void (u8[off] = value & 0xFF)")

private fun wReadI32(dv: JsAny, off: Int): Int =
    js("dv.getInt32(off, true) | 0")

private fun wWriteI32(dv: JsAny, off: Int, value: Int): Unit =
    js("void dv.setInt32(off, value, true)")

private fun wReadI64(dv: JsAny, off: Int): Long =
    js("BigInt.asIntN(64, dv.getBigInt64(off, true))")

private fun wWriteI64(dv: JsAny, off: Int, value: Long): Unit =
    js("void dv.setBigInt64(off, BigInt.asIntN(64, value), true)")

private fun wReadF64(dv: JsAny, off: Int): Double =
    js("Number(dv.getFloat64(off, true))")

private fun wWriteF64(dv: JsAny, off: Int, value: Double): Unit =
    js("void dv.setFloat64(off, value, true)")

private fun wNewImportObject(memory: JsAny?): JsAny =
    js("({ env: memory != null ? { memory: memory } : {}, math: {}, dynamo: {} })")

private fun wBindStandardMath(importObj: JsAny, name: String): Unit =
    js("void (importObj.math[name] = name === 'rem' ? ((a, b) => a % b) : Math[name])")

private fun wBindMath1(importObj: JsAny, name: String, fn: (Double) -> Double): Unit =
    js("void (importObj.math[name] = (a) => fn(a))")

private fun wBindMath3(importObj: JsAny, name: String, fn: (Double, Double, Double) -> Double): Unit =
    js("void (importObj.math[name] = (a, b, c) => fn(a, b, c))")

private fun wBindDynamoV_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int) -> Unit): Unit =
    js("void (importObj.dynamo[name] = () => fn(ctxId))")

private fun wBindDynamoV_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int) -> Int): Unit =
    js("void (importObj.dynamo[name] = () => fn(ctxId) | 0)")

private fun wBindDynamoI_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a) => fn(ctxId, a | 0))")

private fun wBindDynamoI_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a) => fn(ctxId, a | 0) | 0)")

private fun wBindDynamoII_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Int) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b) => fn(ctxId, a | 0, b | 0))")

private fun wBindDynamoII_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Int) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a, b) => fn(ctxId, a | 0, b | 0) | 0)")

private fun wBindDynamoIII_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Int, Int) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b, c) => fn(ctxId, a | 0, b | 0, c | 0))")

private fun wBindDynamoIII_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Int, Int) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a, b, c) => fn(ctxId, a | 0, b | 0, c | 0) | 0)")

private fun wBindDynamoI7_I(
    importObj: JsAny,
    name: String,
    ctxId: Int,
    fn: (Int, Int, Int, Int, Int, Int, Int, Int) -> Int
): Unit =
    js("void (importObj.dynamo[name] = (a, b, c, d, e, f, g) => fn(ctxId, a | 0, b | 0, c | 0, d | 0, e | 0, f | 0, g | 0) | 0)")

private fun wCallVoidI64(fn: JsAny, value: Long): Unit =
    js("void fn(value)")

private fun wBindDynamoL_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Long) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a) => fn(ctxId, BigInt.asIntN(64, a)) | 0)")

private fun wBindDynamoF_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Float) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a) => fn(ctxId, Math.fround(a)) | 0)")

private fun wBindDynamoD_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Double) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a) => fn(ctxId, Number(a)) | 0)")

private fun wBindDynamoI_L(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int) -> Long): Unit =
    js("void (importObj.dynamo[name] = (a) => BigInt.asIntN(64, fn(ctxId, a | 0)))")

private fun wBindDynamoI_D(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int) -> Double): Unit =
    js("void (importObj.dynamo[name] = (a) => fn(ctxId, a | 0))")

private fun wBindDynamoILL_D(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Long) -> Double): Unit =
    js("void (importObj.dynamo[name] = (a, b, c) => fn(ctxId, a | 0, BigInt.asIntN(64, b), BigInt.asIntN(64, c)))")

private fun wBindDynamoILDL_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Double, Long) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b, c, d) => fn(ctxId, a | 0, BigInt.asIntN(64, b), Number(c), BigInt.asIntN(64, d)))")

private fun wBindDynamoILL_I(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Long) -> Int): Unit =
    js("void (importObj.dynamo[name] = (a, b, c) => fn(ctxId, a | 0, BigInt.asIntN(64, b), BigInt.asIntN(64, c)) | 0)")

private fun wBindDynamoILIL_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Int, Long) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b, c, d) => fn(ctxId, a | 0, BigInt.asIntN(64, b), c | 0, BigInt.asIntN(64, d)))")

private fun wBindDynamoILL_L(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Long) -> Long): Unit =
    js("void (importObj.dynamo[name] = (a, b, c) => BigInt.asIntN(64, fn(ctxId, a | 0, BigInt.asIntN(64, b), BigInt.asIntN(64, c))))")

private fun wBindDynamoILLL_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Long, Long) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b, c, d) => fn(ctxId, a | 0, BigInt.asIntN(64, b), BigInt.asIntN(64, c), BigInt.asIntN(64, d)))")

private fun wBindDynamoILILL_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Int, Long, Long) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b, c, d, e) => fn(ctxId, a | 0, BigInt.asIntN(64, b), c | 0, BigInt.asIntN(64, d), BigInt.asIntN(64, e)))")

private fun wBindDynamoILLI_V(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long, Long, Int) -> Unit): Unit =
    js("void (importObj.dynamo[name] = (a, b, c, d) => fn(ctxId, a | 0, BigInt.asIntN(64, b), BigInt.asIntN(64, c), d | 0))")

private fun wBindDynamoIL_L(importObj: JsAny, name: String, ctxId: Int, fn: (Int, Int, Long) -> Long): Unit =
    js("void (importObj.dynamo[name] = (a, b) => BigInt.asIntN(64, fn(ctxId, a | 0, BigInt.asIntN(64, b))))")

private fun wInstantiateSync(u8: JsAny, importObj: JsAny): JsAny =
    js("new WebAssembly.Instance(new WebAssembly.Module(u8), importObj)")

private fun wInstantiateAsync(u8: JsAny, importObj: JsAny): JsAny =
    js("WebAssembly.instantiate(u8, importObj)")

private fun wResultInstance(result: JsAny): JsAny =
    js("result.instance")

private fun wInstanceExports(inst: JsAny): JsAny =
    js("inst.exports")

private fun wGetExport(exports: JsAny, name: String): JsAny? =
    js("exports[name] ?? null")

private fun wPromiseThen(promise: JsAny, onFulfilled: (JsAny) -> Unit, onRejected: (JsAny?) -> Unit): Unit =
    js("void promise.then(onFulfilled, onRejected)")

private fun wJsErrorMessage(err: JsAny?): String =
    js("err == null ? 'WebAssembly instantiation error' : (err.message ? String((err.name || 'Error') + ': ' + err.message) : String(err))")

private fun wNewArray(): JsAny =
    js("[]")

private fun wArrayPushI32(arr: JsAny, v: Int): Unit =
    js("void arr.push(v)")

private fun wArrayPushI64(arr: JsAny, v: Long): Unit =
    js("void arr.push(BigInt.asIntN(64, v))")

private fun wArrayPushF32(arr: JsAny, v: Float): Unit =
    js("void arr.push(v)")

private fun wArrayPushF64(arr: JsAny, v: Double): Unit =
    js("void arr.push(v)")

private fun wApplyVoid(fn: JsAny, args: JsAny): Unit =
    js("void fn.apply(undefined, args)")

private fun wApplyI32(fn: JsAny, args: JsAny): Int =
    js("fn.apply(undefined, args) | 0")

private fun wApplyI64(fn: JsAny, args: JsAny): Long =
    js("BigInt.asIntN(64, fn.apply(undefined, args))")

private fun wApplyF32(fn: JsAny, args: JsAny): Float =
    js("Math.fround(fn.apply(undefined, args))")

private fun wApplyF64(fn: JsAny, args: JsAny): Double =
    js("Number(fn.apply(undefined, args))")

private fun wApplyArenaAsInt(fn: JsAny, args: JsAny): Int =
    js("((r) => (r === undefined || r === null) ? 0 : (typeof r === 'bigint' ? Number(BigInt.asIntN(32, r)) | 0 : (r | 0)))(fn.apply(undefined, args))")

private fun wCallI32Void0(fn: JsAny): Int =
    js("fn() | 0")

private fun wCallVoidI32I32(fn: JsAny, a: Int, b: Int): Unit =
    js("void fn(a, b)")

internal actual class WasmMemoryHandle(val raw: JsAny)
internal actual class WasmBufferHandle(val raw: JsAny)
internal actual class WasmMemoryViews(val u8: JsAny, val dv: JsAny)
internal actual class WasmInstanceHandle(var raw: JsAny?, var exports: JsAny?)

internal actual object WasmPlatformBridge {
    internal fun copyBytesToUint8Array(bytes: ByteArray): JsAny {
        val len = bytes.size
        val u8 = wNewUint8Array(len)
        val dv = wNewDataViewFromBuffer(wMemoryBuffer(u8))
        var off = 0
        while (off + 4 <= len) {
            val word = (bytes[off].toInt() and 0xFF) or
                ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                ((bytes[off + 3].toInt() and 0xFF) shl 24)
            wWriteI32(dv, off, word)
            off += 4
        }
        while (off < len) {
            wWriteU8(u8, off, bytes[off].toInt() and 0xFF)
            off++
        }
        return u8
    }

    actual fun createMemory(initialPages: Int, maximumPages: Int?): WasmMemoryHandle =
        WasmMemoryHandle(wCreateMemory(initialPages, maximumPages ?: -1))

    actual fun memoryBuffer(memory: WasmMemoryHandle): WasmBufferHandle =
        WasmBufferHandle(wMemoryBuffer(memory.raw))

    actual fun isSameBuffer(a: WasmBufferHandle, b: WasmBufferHandle): Boolean =
        wSameJsRef(a.raw, b.raw)

    actual fun growMemory(memory: WasmMemoryHandle, deltaPages: Int): Int =
        wGrowMemory(memory.raw, deltaPages)

    actual fun createMemoryViews(buffer: WasmBufferHandle): WasmMemoryViews =
        WasmMemoryViews(wNewUint8ArrayFromBuffer(buffer.raw), wNewDataViewFromBuffer(buffer.raw))

    actual fun viewsByteLength(views: WasmMemoryViews): Int =
        wUint8ByteLength(views.u8)

    actual fun readU8(views: WasmMemoryViews, byteOffset: Int): Int =
        wReadU8(views.u8, byteOffset)

    actual fun writeU8(views: WasmMemoryViews, byteOffset: Int, value: Int) =
        wWriteU8(views.u8, byteOffset, value)

    actual fun readI32(views: WasmMemoryViews, byteOffset: Int): Int =
        wReadI32(views.dv, byteOffset)

    actual fun writeI32(views: WasmMemoryViews, byteOffset: Int, value: Int) =
        wWriteI32(views.dv, byteOffset, value)

    actual fun readI64(views: WasmMemoryViews, byteOffset: Int): Long =
        wReadI64(views.dv, byteOffset)

    actual fun writeI64(views: WasmMemoryViews, byteOffset: Int, value: Long) =
        wWriteI64(views.dv, byteOffset, value)

    actual fun readF64(views: WasmMemoryViews, byteOffset: Int): Double =
        wReadF64(views.dv, byteOffset)

    actual fun writeF64(views: WasmMemoryViews, byteOffset: Int, value: Double) =
        wWriteF64(views.dv, byteOffset, value)

    private fun buildImportObject(
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): JsAny {
        val importObj = wNewImportObject(memory?.raw)
        for (imp in artifact.requiredImports) {
            if (imp.module == "math") {
                when (imp.name) {
                    "erf" -> wBindMath1(importObj, "erf") { x -> ErfApproximation.erf(x) }
                    "fma" -> wBindMath3(importObj, "fma") { a, b, c -> DynamoFma.fma(a, b, c) }
                    else -> wBindStandardMath(importObj, imp.name)
                }
            } else if (imp.module == "dynamo") {
                bindDynamoImport(importObj, ctxId, imp.name)
            }
        }
        return importObj
    }

    private fun bindDynamoImport(importObj: JsAny, ctxId: Int, name: String) {
        when (name) {
            "const_str" -> wBindDynamoI_I(importObj, name, ctxId) { id, idx -> WasmContextRegistry.get(id).constStr(idx) }
            "const_bytes" -> wBindDynamoI_I(importObj, name, ctxId) { id, idx -> WasmContextRegistry.get(id).constBytes(idx) }
            "load_regex" -> wBindDynamoII_I(importObj, name, ctxId) { id, f, c -> WasmContextRegistry.get(id).loadRegex(f, c) }
            "load_template" -> wBindDynamoII_I(importObj, name, ctxId) { id, f, c -> WasmContextRegistry.get(id).loadTemplate(f, c) }
            "load_precompiled" -> wBindDynamoII_I(importObj, name, ctxId) { id, f, c -> WasmContextRegistry.get(id).loadPrecompiled(f, c) }
            "load_this" -> wBindDynamoV_I(importObj, name, ctxId) { id -> WasmContextRegistry.get(id).loadThis() }
            "load_capture" -> wBindDynamoI_I(importObj, name, ctxId) { id, idx -> WasmContextRegistry.get(id).loadCapture(idx) }
            "box_bool" -> wBindDynamoI_I(importObj, name, ctxId) { id, v -> WasmContextRegistry.get(id).boxBool(v) }
            "box_i32" -> wBindDynamoII_I(importObj, name, ctxId) { id, v, tag -> WasmContextRegistry.get(id).boxI32(v, tag) }
            "box_i64" -> wBindDynamoL_I(importObj, name, ctxId) { id, v -> WasmContextRegistry.get(id).boxI64(v) }
            "box_f32" -> wBindDynamoF_I(importObj, name, ctxId) { id, v -> WasmContextRegistry.get(id).boxF32(v) }
            "box_f64" -> wBindDynamoD_I(importObj, name, ctxId) { id, v -> WasmContextRegistry.get(id).boxF64(v) }
            "unbox_i32" -> wBindDynamoI_I(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).unboxI32(h) }
            "unbox_i64" -> wBindDynamoI_L(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).unboxI64(h) }
            "unbox_f64" -> wBindDynamoI_D(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).unboxF64(h) }
            "to_bool" -> wBindDynamoI_I(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).toBool(h) }
            "dyn_binary" -> wBindDynamoIII_I(importObj, name, ctxId) { id, op, l, r -> WasmContextRegistry.get(id).dynBinary(op, l, r) }
            "dyn_compare" -> wBindDynamoIII_I(importObj, name, ctxId) { id, op, l, r -> WasmContextRegistry.get(id).dynCompare(op, l, r) }
            "dyn_unary" -> wBindDynamoII_I(importObj, name, ctxId) { id, op, v -> WasmContextRegistry.get(id).dynUnary(op, v) }
            "dyn_concat" -> wBindDynamoII_I(importObj, name, ctxId) { id, l, r -> WasmContextRegistry.get(id).dynConcat(l, r) }
            "typeof" -> wBindDynamoI_I(importObj, name, ctxId) { id, v -> WasmContextRegistry.get(id).dynTypeOf(v) }
            "instanceof" -> wBindDynamoIII_I(importObj, name, ctxId) { id, v, t, s -> WasmContextRegistry.get(id).dynInstanceOf(v, t, s) }
            "cast" -> wBindDynamoII_I(importObj, name, ctxId) { id, v, t -> WasmContextRegistry.get(id).cast(v, t) }
            "guard_type" -> wBindDynamoII_I(importObj, name, ctxId) { id, v, t -> WasmContextRegistry.get(id).guardType(v, t) }
            "new_object" -> wBindDynamoI_I(importObj, name, ctxId) { id, s -> WasmContextRegistry.get(id).newObject(s) }
            "get_field" -> wBindDynamoII_I(importObj, name, ctxId) { id, o, s -> WasmContextRegistry.get(id).getField(o, s) }
            "set_field" -> wBindDynamoIII_V(importObj, name, ctxId) { id, o, s, v -> WasmContextRegistry.get(id).setField(o, s, v) }
            "get_prop_ic" -> wBindDynamoII_I(importObj, name, ctxId) { id, o, ic -> WasmContextRegistry.get(id).getPropIc(o, ic) }
            "set_prop_ic" -> wBindDynamoIII_V(importObj, name, ctxId) { id, o, ic, v -> WasmContextRegistry.get(id).setPropIc(o, ic, v) }
            "get_index" -> wBindDynamoII_I(importObj, name, ctxId) { id, o, i -> WasmContextRegistry.get(id).getIndex(o, i) }
            "set_index" -> wBindDynamoIII_V(importObj, name, ctxId) { id, o, i, v -> WasmContextRegistry.get(id).setIndex(o, i, v) }
            "delete_prop" -> wBindDynamoII_I(importObj, name, ctxId) { id, o, s -> WasmContextRegistry.get(id).deleteProp(o, s) }
            "delete_index" -> wBindDynamoII_I(importObj, name, ctxId) { id, o, i -> WasmContextRegistry.get(id).deleteIndex(o, i) }
            "get_static" -> wBindDynamoI_I(importObj, name, ctxId) { id, s -> WasmContextRegistry.get(id).getStatic(s) }
            "set_static" -> wBindDynamoII_V(importObj, name, ctxId) { id, s, v -> WasmContextRegistry.get(id).setStatic(s, v) }
            "alloc_cell" -> wBindDynamoI_I(importObj, name, ctxId) { id, v -> WasmContextRegistry.get(id).allocCell(v) }
            "load_cell" -> wBindDynamoI_I(importObj, name, ctxId) { id, c -> WasmContextRegistry.get(id).loadCell(c) }
            "store_cell" -> wBindDynamoII_V(importObj, name, ctxId) { id, c, v -> WasmContextRegistry.get(id).storeCell(c, v) }
            "load_env" -> wBindDynamoII_I(importObj, name, ctxId) { id, f, s -> WasmContextRegistry.get(id).loadEnv(f, s) }
            "store_env" -> wBindDynamoIII_V(importObj, name, ctxId) { id, f, s, v -> WasmContextRegistry.get(id).storeEnv(f, s, v) }
            "define_env" -> wBindDynamoII_V(importObj, name, ctxId) { id, s, v -> WasmContextRegistry.get(id).defineEnv(s, v) }
            "arg_reset" -> wBindDynamoV_V(importObj, name, ctxId) { id -> WasmContextRegistry.get(id).argReset() }
            "arg_push" -> wBindDynamoI_V(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).argPush(h) }
            "str_concat_n" -> wBindDynamoV_I(importObj, name, ctxId) { id -> WasmContextRegistry.get(id).strConcatN() }
            "new_array" -> wBindDynamoV_I(importObj, name, ctxId) { id -> WasmContextRegistry.get(id).newArray() }
            "new_instance" -> wBindDynamoI_I(importObj, name, ctxId) { id, s -> WasmContextRegistry.get(id).newInstance(s) }
            "construct" -> wBindDynamoI_I(importObj, name, ctxId) { id, c -> WasmContextRegistry.get(id).construct(c) }
            "call_direct" -> wBindDynamoI_I(importObj, name, ctxId) { id, s -> WasmContextRegistry.get(id).callDirect(s) }
            "call_virtual" -> wBindDynamoII_I(importObj, name, ctxId) { id, r, s -> WasmContextRegistry.get(id).callVirtual(r, s) }
            "call_method_ic" -> wBindDynamoII_I(importObj, name, ctxId) { id, r, ic -> WasmContextRegistry.get(id).callMethodIc(r, ic) }
            "call_dynamic" -> wBindDynamoII_I(importObj, name, ctxId) { id, c, r -> WasmContextRegistry.get(id).callDynamic(c, r) }
            "make_closure" -> wBindDynamoII_I(importObj, name, ctxId) { id, f, s -> WasmContextRegistry.get(id).makeClosure(f, s) }
            "throw" -> wBindDynamoI_V(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).throwPayload(h) }
            "throw_oob" -> wBindDynamoIII_V(importObj, name, ctxId) { id, o, w, l -> WasmContextRegistry.get(id).throwOob(o, w, l) }
            "throw_div_zero" -> wBindDynamoV_V(importObj, name, ctxId) { id -> WasmContextRegistry.get(id).throwDivZero() }
            "matches_exception" -> wBindDynamoII_I(importObj, name, ctxId) { id, h, s -> WasmContextRegistry.get(id).matchesException(h, s) }
            "await" -> wBindDynamoI_I(importObj, name, ctxId) { id, h -> WasmContextRegistry.get(id).awaitValue(h) }
            "mem_load_f64" -> wBindDynamoILL_D(importObj, name, ctxId) { id, h, idx, imm -> WasmContextRegistry.get(id).memLoadF64(h, idx, imm) }
            "mem_store_f64" -> wBindDynamoILDL_V(importObj, name, ctxId) { id, h, idx, v, imm -> WasmContextRegistry.get(id).memStoreF64(h, idx, v, imm) }
            "mem_load_i32" -> wBindDynamoILL_I(importObj, name, ctxId) { id, h, idx, imm -> WasmContextRegistry.get(id).memLoadI32(h, idx, imm) }
            "mem_store_i32" -> wBindDynamoILIL_V(importObj, name, ctxId) { id, h, idx, v, imm -> WasmContextRegistry.get(id).memStoreI32(h, idx, v, imm) }
            "mem_load_i64" -> wBindDynamoILL_L(importObj, name, ctxId) { id, h, idx, imm -> WasmContextRegistry.get(id).memLoadI64(h, idx, imm) }
            "mem_store_i64" -> wBindDynamoILLL_V(importObj, name, ctxId) { id, h, idx, v, imm -> WasmContextRegistry.get(id).memStoreI64(h, idx, v, imm) }
            "mem_load_u8" -> wBindDynamoILL_I(importObj, name, ctxId) { id, h, idx, imm -> WasmContextRegistry.get(id).memLoadU8(h, idx, imm) }
            "mem_store_u8" -> wBindDynamoILIL_V(importObj, name, ctxId) { id, h, idx, v, imm -> WasmContextRegistry.get(id).memStoreU8(h, idx, v, imm) }
            "mem_copy" -> wBindDynamoILILL_V(importObj, name, ctxId) { id, dh, dOff, sh, sOff, len -> WasmContextRegistry.get(id).memCopy(dh, dOff, sh, sOff, len) }
            "mem_fill" -> wBindDynamoILLI_V(importObj, name, ctxId) { id, h, off, len, b -> WasmContextRegistry.get(id).memFill(h, off, len, b) }
            "mem_len" -> wBindDynamoIL_L(importObj, name, ctxId) { id, h, imm -> WasmContextRegistry.get(id).memLen(h, imm) }
            "host_syscall" -> wBindDynamoIII_I(importObj, name, ctxId) { id, s, c, o -> WasmContextRegistry.get(id).hostSyscall(s, c, o) }
            "host_syscall_arena" -> wBindDynamoI7_I(importObj, name, ctxId) { id, s, c, o, ro, rl, po, pc ->
                WasmContextRegistry.get(id).hostSyscallArena(s, c, o, ro, rl, po, pc)
            }
            "fuel_exhausted" -> wBindDynamoV_V(importObj, name, ctxId) { id -> WasmContextRegistry.get(id).fuelExhausted() }
            else -> throw DynamoException(name, "Unknown WASM dynamo import '$name'")
        }
    }

    actual fun instantiateSync(
        wasmBytes: ByteArray,
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): WasmInstanceHandle {
        val u8 = copyBytesToUint8Array(wasmBytes)
        val importObj = buildImportObject(ctxId, memory, artifact)
        val inst = wInstantiateSync(u8, importObj)
        return WasmInstanceHandle(inst, wInstanceExports(inst))
    }

    actual suspend fun instantiateAsync(
        wasmBytes: ByteArray,
        ctxId: Int,
        memory: WasmMemoryHandle?,
        artifact: WasmModuleArtifact
    ): WasmInstanceHandle = suspendCoroutine { cont ->
        val u8 = copyBytesToUint8Array(wasmBytes)
        val importObj = buildImportObject(ctxId, memory, artifact)
        val promise = wInstantiateAsync(u8, importObj)
        wPromiseThen(
            promise,
            onFulfilled = { res ->
                val inst = wResultInstance(res)
                cont.resume(WasmInstanceHandle(inst, wInstanceExports(inst)))
            },
            onRejected = { err ->
                cont.resumeWithException(DynamoException(err, wJsErrorMessage(err)))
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
        val exports = instance.exports
            ?: throw DynamoException(exportName, "WASM instance has been disposed")
        val fn = wGetExport(exports, exportName)
            ?: throw DynamoException(exportName, "WASM export '$exportName' not found")
        val jsArgs = wNewArray()
        for (i in paramKinds.indices) {
            val raw = args[i]
            when (paramKinds[i]) {
                WasmRegKind.I32, WasmRegKind.REF -> wArrayPushI32(jsArgs, (raw as? Number)?.toInt() ?: 0)
                WasmRegKind.I64 -> wArrayPushI64(jsArgs, (raw as? Long) ?: (raw as? Number)?.toLong() ?: 0L)
                WasmRegKind.F32 -> wArrayPushF32(jsArgs, (raw as? Number)?.toFloat() ?: 0.0f)
                WasmRegKind.F64 -> wArrayPushF64(jsArgs, (raw as? Number)?.toDouble() ?: 0.0)
            }
        }
        return when (returnKind) {
            null -> {
                wApplyVoid(fn, jsArgs)
                Unit
            }
            WasmRegKind.I32, WasmRegKind.REF -> wApplyI32(fn, jsArgs)
            WasmRegKind.I64 -> wApplyI64(fn, jsArgs)
            WasmRegKind.F32 -> wApplyF32(fn, jsArgs)
            WasmRegKind.F64 -> wApplyF64(fn, jsArgs)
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
        val exports = instance.exports
            ?: throw DynamoException(exportName, "WASM instance has been disposed")
        val fn = wGetExport(exports, exportName)
            ?: throw DynamoException(exportName, "WASM export '$exportName' not found")
        val jsArgs = wNewArray()
        for (i in paramKinds.indices) {
            val slot = if (passArenaParam) i - 1 else i
            when (paramKinds[i]) {
                WasmRegKind.I32, WasmRegKind.REF -> {
                    val v = when (slot) {
                        0 -> iArg0
                        1 -> iArg1
                        2 -> fArg0.toInt()
                        else -> 0
                    }
                    wArrayPushI32(jsArgs, v)
                }
                WasmRegKind.I64 -> {
                    val v = when (slot) {
                        0 -> iArg0.toLong()
                        1 -> iArg1.toLong()
                        2 -> fArg0.toLong()
                        else -> 0L
                    }
                    wArrayPushI64(jsArgs, v)
                }
                WasmRegKind.F32 -> {
                    val v = when (slot) {
                        0 -> iArg0.toFloat()
                        1 -> iArg1.toFloat()
                        2 -> fArg0.toFloat()
                        else -> 0.0f
                    }
                    wArrayPushF32(jsArgs, v)
                }
                WasmRegKind.F64 -> {
                    val v = when (slot) {
                        0 -> iArg0.toDouble()
                        1 -> iArg1.toDouble()
                        2 -> fArg0
                        else -> 0.0
                    }
                    wArrayPushF64(jsArgs, v)
                }
            }
        }
        return wApplyArenaAsInt(fn, jsArgs)
    }

    actual fun callExportI32Void0(instance: WasmInstanceHandle, exportName: String): Int {
        val exports = instance.exports ?: return 0
        val fn = wGetExport(exports, exportName) ?: return 0
        return wCallI32Void0(fn)
    }

    actual fun callExportVoidI32I32(instance: WasmInstanceHandle, exportName: String, a: Int, b: Int) {
        val exports = instance.exports ?: return
        val fn = wGetExport(exports, exportName) ?: return
        wCallVoidI32I32(fn, a, b)
    }

    actual fun callExportVoidI64(instance: WasmInstanceHandle, exportName: String, value: Long) {
        val exports = instance.exports
            ?: throw DynamoException(exportName, "WASM instance has been disposed")
        val fn = wGetExport(exports, exportName)
            ?: throw DynamoException(exportName, "WASM export '$exportName' not found")
        wCallVoidI64(fn, value)
    }

    actual fun disposeInstance(instance: WasmInstanceHandle) {
        instance.raw = null
        instance.exports = null
    }
}
