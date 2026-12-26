package com.nexustools.jitdynamo.plugin.compiler.ccpp

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val cCppPluginCompilerSuite = jestSuite("CCppPluginCompiler") {
    it("exposes curated sandboxed headers and blocks host OS headers") {
        expect(SandboxedCppHeaders.contains("cstdint")).toBe(true)
        expect(SandboxedCppHeaders.contains("cstddef")).toBe(true)
        expect(SandboxedCppHeaders.contains("cmath")).toBe(true)
        expect(SandboxedCppHeaders.contains("cstring")).toBe(true)
        expect(SandboxedCppHeaders.contains("algorithm")).toBe(true)
        expect(SandboxedCppHeaders.contains("array")).toBe(true)
        expect(SandboxedCppHeaders.contains("span_view")).toBe(true)
        expect(SandboxedCppHeaders.contains("host_sdk.hpp")).toBe(true)

        expect(SandboxedCppHeaders.isBlocked("cstdio")).toBe(true)
        expect(SandboxedCppHeaders.isBlocked("fstream")).toBe(true)
        expect(SandboxedCppHeaders.isBlocked("thread")).toBe(true)
        expect(SandboxedCppHeaders.resolve("cstdio", true)).toBeNull()
    }

    it("computes deterministic struct offsets and arena region alignment") {
        val layout = CStackAndStructLayout(arenaSizeBytes = 1024)
        val packet = layout.registerStruct(
            "Packet",
            listOf(
                CStackAndStructLayout.FieldSpec("tag", sizeBytes = 1, alignmentBytes = 1),
                CStackAndStructLayout.FieldSpec("value", sizeBytes = 8, alignmentBytes = 8),
                CStackAndStructLayout.FieldSpec("flags", sizeBytes = 4, alignmentBytes = 4)
            )
        )
        expect(packet.fieldOffset("tag")).toBe(0)
        expect(packet.fieldOffset("value")).toBe(8)
        expect(packet.fieldOffset("flags")).toBe(16)
        expect(packet.totalSizeBytes).toBe(24)

        val r1 = layout.allocateRegion("header", sizeBytes = 12, alignmentBytes = 8)
        val r2 = layout.allocateRegion("payload", sizeBytes = 32, alignmentBytes = 16)
        expect(r1.offsetBytes).toBe(0)
        expect(r2.offsetBytes).toBe(16)
        expect(layout.usedBytes).toBe(48)
    }

    it("rejects blocked host includes during preprocessing") {
        val compiler = CCppPluginCompiler()
        var threw = false
        try {
            compiler.preprocess("#include <cstdio>\nint main() { return 0; }\n", "bad.c")
        } catch (e: IllegalArgumentException) {
            threw = e.message?.contains("cstdio") == true
        }
        expect(threw).toBe(true)
    }

    it("lowers C function arithmetic and host_ns_op calls to HOST_SYSCALL") {
        val compiler = CCppPluginCompiler()
        val module = compiler.compileToModule(
            source = """
                #include <cstdint>
                int64_t compute(int64_t a, int64_t b) {
                    int64_t sum = a + b;
                    return host_log_info(sum, 1);
                }
            """.trimIndent(),
            fileName = "plugin.c"
        )
        expect(module.functions.size).toBe(1)
        val fn = module.functions.first()
        expect(fn.name).toBe("compute")
        val allOpcodes = fn.blocks.flatMap { it.instructions }.map { it.opcode }
        expect(allOpcodes.contains(DynamoOpcode.ADD_I64)).toBe(true)
        expect(allOpcodes.contains(DynamoOpcode.HOST_SYSCALL)).toBe(true)
    }

    it("lowers C++ host::ns::op calls and control flow to HOST_SYSCALL") {
        val compiler = CCppPluginCompiler()
        val module = compiler.compileToModule(
            source = """
                #include <host_sdk.hpp>
                int64_t run(int64_t x) {
                    if (x > 0) {
                        return host::io::call(1, 2, x, 0, 0, 0);
                    }
                    return 0;
                }
            """.trimIndent(),
            fileName = "plugin.cpp"
        )
        expect(module.functions.size).toBe(1)
        val fn = module.functions.first()
        expect(fn.name).toBe("run")
        val allOpcodes = fn.blocks.flatMap { it.instructions }.map { it.opcode }
        expect(allOpcodes.contains(DynamoOpcode.BRANCH_IF_TRUE)).toBe(true)
        expect(allOpcodes.contains(DynamoOpcode.HOST_SYSCALL)).toBe(true)
    }
}
