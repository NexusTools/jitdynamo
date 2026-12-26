package com.nexustools.jitdynamo.plugin.compiler.typescript

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val TypeScriptPluginCompilerTest = jestSuite("TypeScriptPluginCompiler") {
    val compiler = TypeScriptPluginCompiler()

    it("exposes expected metadata") {
        expect(compiler.languageId).toBe("typescript")
        expect(compiler.astPluginId).toBe("typescript")
        expect(compiler.fileExtensions).toContain("ts")
        expect(compiler.fileExtensions).toContain("mts")
        expect(compiler.fileExtensions).toContain("cts")
    }

    it("compiles exported arithmetic function into Dynamo IR") {
        val source = """
            export function addNumbers(a: i64, b: i64): i64 {
                return a + b;
            }
        """.trimIndent()
        val result = compiler.compileToIr(
            PluginCompileRequest(
                pluginId = "math_ts_plugin",
                languageId = "typescript",
                entryModule = "math_ts",
                sources = mapOf("math.ts" to source)
            )
        )
        expect(result.diagnostics.size).toBe(0)
        expect(result.entrypoints.size).toBe(1)
        val entry = result.entrypoints[0]
        expect(entry.name).toBe("addNumbers")
        expect(entry.moduleName).toBe("math_ts")
        expect(entry.returnType).toBe(DynamoType.I64)
        expect(entry.paramTypes).toEqual(listOf(DynamoType.I64, DynamoType.I64))

        val fn = result.modules[0].functions[0]
        val opcodes = fn.blocks.flatMap { it.instructions }.map { it.opcode }
        expect(opcodes).toContain(DynamoOpcode.ADD_I64)
        expect(opcodes).toContain(DynamoOpcode.RETURN)
    }

    it("lowers host capability calls to HOST_SYSCALL") {
        val source = """
            export function ping(x: i32): i32 {
                return host.log.info(x);
            }
        """.trimIndent()
        val result = compiler.compileToIr(
            PluginCompileRequest(
                pluginId = "host_ts_plugin",
                languageId = "typescript",
                entryModule = "host_ts",
                sources = mapOf("host.ts" to source)
            )
        )
        expect(result.diagnostics.size).toBe(0)
        val fn = result.modules[0].functions[0]
        val syscalls = fn.blocks.flatMap { it.instructions }.filter { it.opcode == DynamoOpcode.HOST_SYSCALL }
        expect(syscalls.size).toBe(1)
        expect(fn.constantPool.symbols[syscalls[0].symbolIndex]).toBe("cap::log::info")
    }

    it("lowers control flow with if/else, while, and for loops") {
        val source = """
            export function sumLoop(n: i32): i32 {
                let acc: i32 = 0;
                for (let i: i32 = 0; i < n; i++) {
                    if (i > 0) {
                        acc += i;
                    }
                }
                while (acc < 0) {
                    acc = acc + 1;
                }
                return acc;
            }
        """.trimIndent()
        val result = compiler.compileToIr(
            PluginCompileRequest(
                pluginId = "loop_ts_plugin",
                languageId = "typescript",
                entryModule = "loop_ts",
                sources = mapOf("loop.ts" to source)
            )
        )
        expect(result.diagnostics.size).toBe(0)
        val fn = result.modules[0].functions[0]
        expect(fn.blocks.size > 3).toBe(true)
    }
}
