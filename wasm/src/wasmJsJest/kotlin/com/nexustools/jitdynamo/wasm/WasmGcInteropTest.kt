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
val wasmGcInteropSuite = jestSuite("WasmGcInteropTest") {
    it("executesI64ExportsLargeAsyncModulesAndZeroLeakedContextsOnWasmGc") {
        // Build a > 4 KB WASM module to exercise async WebAssembly.instantiate beyond Chromium's sync cap
        val fns = (0 until 120).map { idx ->
            DynamoIrBuilder(
                id = "fn_$idx",
                params = listOf(DynamoParamDecl("x", DynamoType.I64)),
                returnType = DynamoType.I64
            ).apply {
                val rX = allocReg(DynamoType.I64)
                val rC = allocReg(DynamoType.I64)
                val rOut = allocReg(DynamoType.I64)
                loadParam(rX, 0)
                constI64(rC, idx.toLong() + 1000L)
                addI64(rOut, rX, rC)
                ret(rOut)
            }.build()
        }
        val module = DynamoModule("large_async_wasm", functions = fns)

        val stats = DynamoExecutionStats()
        val engine = WasmDynamoEngine(
            policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false),
            stats = stats
        )
        val compiled = engine.compileModuleAsync(module, DynamoDefaultRuntimeHooks())
        try {
            expect(compiled.artifact.wasmBytes.size > 4096).toBe(true)
            val res = compiled.invokeFunction("fn_119", arrayOf(Long.MIN_VALUE)) as Long
            expect(res).toBe(Long.MIN_VALUE + 1119L)
            expect(stats.wasmInvocations).toBe(1L)
            expect(stats.interpreterInvocations).toBe(0L)
        } finally {
            compiled.close()
            engine.close()
        }
        expect(WasmContextRegistry.activeCount).toBe(0)
    }
}
