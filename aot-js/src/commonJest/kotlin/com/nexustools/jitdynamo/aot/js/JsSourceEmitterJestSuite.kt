package com.nexustools.jitdynamo.aot.js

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
val jsSourceEmitterJestSuite = jestSuite("JsSourceEmitter") {
    it("sanitizes reserved keywords and leading digits deterministically") {
        expect(JsIdentifierSanitizer.sanitize("class")).toBe("_class")
        expect(JsIdentifierSanitizer.sanitize("return")).toBe("_return")
        expect(JsIdentifierSanitizer.sanitize("123abc")).toBe("_123abc")
        expect(JsIdentifierSanitizer.sanitize("validName")).toBe("validName")
        expect(JsIdentifierSanitizer.sanitize("")).toBe("_empty")
    }

    it("tracks JS_JIT invocations in DynamoExecutionStats") {
        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.JS_JIT)
        stats.recordInvocation(DynamoExecutionTier.JS_JIT)
        expect(stats.jsInvocations).toBe(2L)
        expect(stats.totalInvocations()).toBe(2L)
        expect(stats.toString().contains("jsInvocations=2")).toBe(true)
        stats.reset()
        expect(stats.jsInvocations).toBe(0L)
        expect(stats.totalInvocations()).toBe(0L)
    }

    it("emits ESM, CommonJS, and FUNCTION_FACTORY modules from IR") {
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
        val module = DynamoModule(name = "math_mod", functions = listOf(addFn))

        val esm = JsSourceEmitter(JsEmitterOptions(moduleFormat = JsModuleFormat.ESM)).emit(module)
        expect(esm.contains("\"use strict\";")).toBe(true)
        expect(esm.contains("function add(a, b)")).toBe(true)
        expect(esm.contains("export { add };")).toBe(true)

        val cjs = JsSourceEmitter(JsEmitterOptions(moduleFormat = JsModuleFormat.COMMONJS)).emit(module)
        expect(cjs.contains("module.exports = { add };")).toBe(true)

        val factory = JsSourceEmitter(JsEmitterOptions(moduleFormat = JsModuleFormat.FUNCTION_FACTORY)).emit(module)
        expect(factory.contains("return {")).toBe(true)
        expect(factory.contains("\"add\": add")).toBe(true)
    }

    it("emits async function with native await for isAsync IR functions") {
        val asyncFn = DynamoFunctionDecl(
            id = "2",
            name = "fetchValue",
            params = listOf(DynamoParamDecl("p", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic,
            registerCount = 2,
            registerTypes = listOf(DynamoType.Dynamic, DynamoType.Dynamic),
            isAsync = true,
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    instructions = listOf(
                        DynamoInstruction(opcode = DynamoOpcode.AWAIT, dst = 1, srcA = 0),
                        DynamoInstruction(opcode = DynamoOpcode.RETURN, srcA = 1)
                    )
                )
            )
        )
        val module = DynamoModule(name = "async_mod", functions = listOf(asyncFn))
        val source = JsSourceEmitter().emit(module)
        expect(source.contains("async function fetchValue(p)")).toBe(true)
        expect(source.contains("await __awaitValue(__r0)")).toBe(true)
    }
}
