package com.nexustools.jitdynamo.plugin.compiler.python

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.describe
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val pythonPluginCompilerSuite = jestSuite("PythonPluginCompiler") {
    val compiler = PythonPluginCompiler()

    describe("frontend metadata") {
        it("exposes python language id, extension, and ast plugin id") {
            expect(compiler.languageId).toBe("python")
            expect(compiler.fileExtensions).toContain("py")
            expect(compiler.astPluginId).toBe("python")
        }
    }

    describe("compileToIr") {
        it("exports top-level functions, extracts capabilities, and lowers typed arithmetic and control flow") {
            val source = """
                @entrypoint
                @requires_capability("cap::log")
                def compute(a: int, b: i32) -> int:
                    total = a + 1
                    if total > 10:
                        total = total * 2
                    elif total == 10:
                        total = 0
                    else:
                        total = total - 1
                    while total < 20:
                        total += 1
                    host.log.info("done")
                    return total

                def _helper(x: float) -> float:
                    return -x
            """.trimIndent()

            val result = compiler.compileToIr(
                PluginCompileRequest(
                    pluginId = "test-py-plugin",
                    languageId = "python",
                    sources = mapOf("main.py" to source)
                )
            )

            expect(result.hasErrors).toBe(false)
            expect(result.discoveredCapabilities).toContain("cap::log")
            expect(result.entrypoints.map { it.name }).toEqual(listOf("compute"))

            val entry = result.entrypoints.single()
            expect(entry.paramTypes).toEqual(listOf(DynamoType.I64, DynamoType.I32))
            expect(entry.returnType).toBe(DynamoType.I64)

            val module = result.modules.single()
            expect(module.functions.size).toBe(2)

            val computeFn = module.functions.first { it.id == "compute" }
            val opcodes = computeFn.blocks.flatMap { it.instructions }.map { it.opcode }
            expect(opcodes).toContain(DynamoOpcode.HOST_SYSCALL)
            expect(opcodes).toContain(DynamoOpcode.BRANCH_IF_TRUE)
            expect(opcodes).toContain(DynamoOpcode.RETURN)
        }
    }
}
