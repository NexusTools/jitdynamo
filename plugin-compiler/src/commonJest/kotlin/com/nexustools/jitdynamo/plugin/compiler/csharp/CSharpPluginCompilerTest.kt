package com.nexustools.jitdynamo.plugin.compiler.csharp

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.plugin.compiler.PluginCompileRequest
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val cSharpPluginCompilerTest = jestSuite("CSharpPluginCompiler") {
    it("exports PluginEntrypoint and RequiresCapability and lowers arithmetic and Host syscalls") {
        val source = """
            namespace Demo {
                [RequiresCapability("cap::audio")]
                public class FilterPlugin {
                    [PluginEntrypoint]
                    public static int Process(int input) {
                        int acc = 0;
                        for (int i = 0; i < input; i++) {
                            acc = acc + i;
                        }
                        if (acc > 10) {
                            Host.Audio.Emit(acc);
                        }
                        return acc;
                    }
                }
            }
        """.trimIndent()

        val compiler = CSharpPluginCompiler()
        expect(compiler.languageId).toBe("csharp")
        expect(compiler.fileExtensions.contains("cs")).toBe(true)
        expect(compiler.astPluginId).toBe("csharp")

        val result = compiler.compileToIr(
            PluginCompileRequest(
                pluginId = "demo.filter",
                languageId = "csharp",
                sources = mapOf("FilterPlugin.cs" to source)
            )
        )

        expect(result.hasErrors).toBe(false)
        expect(result.modules.size).toBe(1)
        expect(result.entrypoints.size).toBe(1)
        expect(result.entrypoints[0].name).toBe("Process")
        expect(result.entrypoints[0].paramTypes).toEqual(listOf(DynamoType.I32))
        expect(result.entrypoints[0].returnType).toBe(DynamoType.I32)
        expect(result.discoveredCapabilities.contains("cap::audio")).toBe(true)

        val fn = result.modules[0].functions.first { it.name == "Process" }
        val opcodes = fn.blocks.flatMap { it.instructions }.map { it.opcode }
        expect(opcodes.contains(DynamoOpcode.HOST_SYSCALL)).toBe(true)
        expect(opcodes.contains(DynamoOpcode.ADD_I32)).toBe(true)
        expect(opcodes.contains(DynamoOpcode.RETURN)).toBe(true)
    }

    it("lowers while loop and unary negation") {
        val source = """
            public class MathPlugin {
                public static double Sum(double n) {
                    double total = 0.0;
                    while (n > 0.0) {
                        total = total + n;
                        n = n - 1.0;
                    }
                    return -total;
                }
            }
        """.trimIndent()

        val compiler = CSharpPluginCompiler()
        val result = compiler.compileToIr(
            PluginCompileRequest(
                pluginId = "demo.math",
                languageId = "csharp",
                sources = mapOf("MathPlugin.cs" to source)
            )
        )

        expect(result.hasErrors).toBe(false)
        expect(result.entrypoints.size).toBe(1)
        expect(result.entrypoints[0].returnType).toBe(DynamoType.F64)
        val fn = result.modules[0].functions.first { it.name == "Sum" }
        val opcodes = fn.blocks.flatMap { it.instructions }.map { it.opcode }
        expect(opcodes.contains(DynamoOpcode.ADD_F64)).toBe(true)
        expect(opcodes.contains(DynamoOpcode.SUB_F64)).toBe(true)
        expect(opcodes.contains(DynamoOpcode.NEG_F64)).toBe(true)
    }
}
