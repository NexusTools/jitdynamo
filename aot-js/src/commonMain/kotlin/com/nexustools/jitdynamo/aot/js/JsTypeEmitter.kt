package com.nexustools.jitdynamo.aot.js

import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Emits typed JavaScript coercions and DataView linear memory helpers for [DynamoType].
 */
object JsTypeEmitter {
    fun coerce(expr: String, type: DynamoType): String = when (type) {
        DynamoType.I32, DynamoType.I8, DynamoType.I16 -> "($expr | 0)"
        DynamoType.U8 -> "($expr & 0xff)"
        DynamoType.I64 -> "BigInt.asIntN(64, BigInt($expr))"
        DynamoType.F32 -> "Math.fround($expr)"
        DynamoType.F64 -> "(+$expr)"
        DynamoType.Bool -> "Boolean($expr)"
        DynamoType.Str -> "String($expr)"
        DynamoType.Void -> expr
        else -> expr
    }

    fun defaultValue(type: DynamoType): String = when (type) {
        DynamoType.I32, DynamoType.I8, DynamoType.U8, DynamoType.I16 -> "0"
        DynamoType.I64 -> "0n"
        DynamoType.F32 -> "0"
        DynamoType.F64 -> "0.0"
        DynamoType.Bool -> "false"
        DynamoType.Str -> "\"\""
        DynamoType.Void -> "undefined"
        else -> "null"
    }

    fun emitMemoryHelpers(indent: String = ""): String = buildString {
        appendLine("${indent}function __memView(buf) { return buf instanceof DataView ? buf : new DataView(buf instanceof ArrayBuffer ? buf : buf.buffer, buf.byteOffset || 0, buf.byteLength); }")
        appendLine("${indent}function __memLoadI32(dv, off) { return dv.getInt32(off | 0, true); }")
        appendLine("${indent}function __memStoreI32(dv, off, v) { dv.setInt32(off | 0, v | 0, true); }")
        appendLine("${indent}function __memLoadI64(dv, off) { return dv.getBigInt64(off | 0, true); }")
        appendLine("${indent}function __memStoreI64(dv, off, v) { dv.setBigInt64(off | 0, BigInt(v), true); }")
        appendLine("${indent}function __memLoadF32(dv, off) { return dv.getFloat32(off | 0, true); }")
        appendLine("${indent}function __memStoreF32(dv, off, v) { dv.setFloat32(off | 0, +v, true); }")
        appendLine("${indent}function __memLoadF64(dv, off) { return dv.getFloat64(off | 0, true); }")
        appendLine("${indent}function __memStoreF64(dv, off, v) { dv.setFloat64(off | 0, +v, true); }")
        appendLine("${indent}function __memLoadU8(dv, off) { return dv.getUint8(off | 0); }")
        appendLine("${indent}function __memStoreU8(dv, off, v) { dv.setUint8(off | 0, v & 0xff); }")
    }
}
