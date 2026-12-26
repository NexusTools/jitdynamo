package com.nexustools.jitdynamo.js

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val webDynamoEngineJestSuite = jestSuite("WebDynamoEngine") {
    it("probes WebAssembly capability on JS/Wasm hosts") {
        val status = WebWasmCapabilityProbe.probe()
        expect(status in WebWasmCapabilityStatus.entries).toBe(true)
    }

    it("compiles and executes JS_JIT when forceWasmUnavailable is true") {
        val addFn = DynamoFunctionDecl(
            id = "1",
            name = "add",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I32),
                DynamoParamDecl("b", DynamoType.I32)
            ),
            returnType = DynamoType.I32,
            registerCount = 3,
            registerTypes = listOf(DynamoType.I32, DynamoType.I32, DynamoType.I32),
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    instructions = listOf(
                        DynamoInstruction(opcode = DynamoOpcode.ADD_I32, dst = 2, srcA = 0, srcB = 1),
                        DynamoInstruction(opcode = DynamoOpcode.RETURN, srcA = 2)
                    )
                )
            )
        )
        val module = DynamoModule(name = "web_add", functions = listOf(addFn))
        val stats = DynamoExecutionStats()
        val engine = WebDynamoEngine(
            allowInterpreterFallback = false,
            stats = stats,
            forceWasmUnavailable = true
        )
        engine.use {
            val compiled = it.compile(module)
            expect(compiled.tier).toBe(DynamoExecutionTier.JS_JIT)
            val fn = compiled.getFunction("add")
            expect(fn != null).toBe(true)
            val result = fn?.invoke(arrayOf(20, 22))
            expect(result.toString()).toBe("42")
            expect(stats.jsInvocations).toBe(1L)
        }
    }
}
