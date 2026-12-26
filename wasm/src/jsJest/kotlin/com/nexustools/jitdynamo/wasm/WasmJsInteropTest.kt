package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val wasmJsInteropSuite = jestSuite("WasmJsInteropTest") {
    it("roundTrips64BitLongsViaBigIntAndZeroCopyByteArrayViews") {
        val testLongs = longArrayOf(
            0L,
            1L,
            -1L,
            Int.MAX_VALUE.toLong(),
            Int.MIN_VALUE.toLong(),
            0x0123456789ABCDEFL,
            Long.MAX_VALUE,
            Long.MIN_VALUE
        )
        for (v in testLongs) {
            val bi = WasmPlatformBridge.longToBigInt(v)
            val back = WasmPlatformBridge.bigIntToLong(bi)
            expect(back).toBe(v)
        }

        val raw = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x7F.toByte(), 0x80.toByte())
        val view = WasmPlatformBridge.byteArrayToUint8View(raw)
        expect((view.byteLength as Number).toInt()).toBe(raw.size)
        expect((view[3] as Number).toInt()).toBe(0x6D)

        // End-to-end i64 WASM export/import execution on JS
        val i64Fn = DynamoIrBuilder(
            id = "xor_i64",
            params = listOf(DynamoParamDecl("a", DynamoType.I64), DynamoParamDecl("b", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            loadParam(rA, 0)
            loadParam(rB, 1)
            xorI64(rOut, rA, rB)
            ret(rOut)
        }.build()

        val stats = DynamoExecutionStats()
        val engine = WasmDynamoEngine(
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            stats = stats
        )
        val mod = engine.compileModule(DynamoModule("js_i64", functions = listOf(i64Fn)), DynamoDefaultRuntimeHooks())
        try {
            val res = mod.invokeFunction("xor_i64", arrayOf(Long.MIN_VALUE, 0x0123456789ABCDEFL)) as Long
            expect(res).toBe(Long.MIN_VALUE xor 0x0123456789ABCDEFL)
            expect(stats.wasmInvocations).toBe(1L)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            mod.close()
            engine.close()
        }
    }
}
