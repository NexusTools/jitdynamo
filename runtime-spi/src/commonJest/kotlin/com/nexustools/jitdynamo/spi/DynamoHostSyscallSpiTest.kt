package com.nexustools.jitdynamo.spi

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoHostSyscallSpiSuite = jestSuite("DynamoHostSyscallSpiTest") {
    it("defaultRuntimeHooksDenyHostSyscallAndHostSyscallArenaByDefault") {
        val hooks: DynamoRuntimeHooks = DynamoDefaultRuntimeHooks.INSTANCE

        var deniedNamed: DynamoCapabilityDeniedException? = null
        try {
            hooks.hostSyscall("cap::fs::readFile", arrayOf("/etc/passwd"))
        } catch (e: DynamoCapabilityDeniedException) {
            deniedNamed = e
        }
        expect(deniedNamed).not.toBeNull()
        expect(deniedNamed!!.capabilityTarget).toBe("cap::fs::readFile")
        expect(deniedNamed.payload).toBe("cap::fs::readFile")
        expect(deniedNamed.message).toBe("Capability denied: cap::fs::readFile")
        expect(deniedNamed is DynamoException).toBe(true)

        val traceLine = DynamoStackTraceLine(functionName = "fn", className = "module", sourceFile = "test.kt", line = 12)
        val traced = deniedNamed.withStackTrace(listOf(traceLine))
        expect(traced is DynamoCapabilityDeniedException).toBe(true)
        expect(traced.capabilityTarget).toBe("cap::fs::readFile")
        expect(traced.stackTraceLines).toEqual(listOf(traceLine))

        DynamoLinearArena(64).use { arena ->
            var deniedArena: DynamoCapabilityDeniedException? = null
            try {
                hooks.hostSyscallArena("cap::net::fetch", 7, 3, arena, 0, 16, 32, 32)
            } catch (e: DynamoCapabilityDeniedException) {
                deniedArena = e
            }
            expect(deniedArena).not.toBeNull()
            expect(deniedArena!!.capabilityTarget).toBe("cap::net::fetch")
        }
    }

    it("constructsDynamoExecutionLimitExceptionWithMetadataAndStackTrace") {
        val rootCause = IllegalStateException("budget")
        val ex = DynamoExecutionLimitException("instruction_budget", "Exceeded 10000 steps", rootCause)
        expect(ex is DynamoException).toBe(true)
        expect(ex.limitKind).toBe("instruction_budget")
        expect(ex.payload).toBe("instruction_budget")
        expect(ex.message).toBe("Exceeded 10000 steps")
        expect(ex.cause).toBe(rootCause)

        val traceLine = DynamoStackTraceLine(functionName = "loop", className = "mod", sourceFile = "loop.kt", line = 42)
        val withTrace = ex.withStackTrace(listOf(traceLine))
        expect(withTrace is DynamoExecutionLimitException).toBe(true)
        expect(withTrace.limitKind).toBe("instruction_budget")
        expect(withTrace.stackTraceLines).toEqual(listOf(traceLine))

        val defaultMsgEx = DynamoExecutionLimitException("memory_bytes")
        expect(defaultMsgEx.message).toBe("Execution limit exceeded: memory_bytes")
    }
}
