package com.nexustools.jitdynamo.spi

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoLinearArenaAndWasmTierSuite = jestSuite("DynamoLinearArenaAndWasmTierTest") {
    it("supportsMultiViewReadsWritesBulkCopiesOverlapAndGrow") {
        val arena = DynamoLinearArena(64)
        try {
            expect(arena.byteLength).toBe(64)
            expect(arena.f64Length).toBe(8)
            expect(arena.i32Length).toBe(16)
            expect(arena.i64Length).toBe(8)
            expect(arena.isClosed).toBe(false)

            arena.writeF64(0, -0.0)
            expect(arena.readF64(0).toRawBits()).toBe((-0.0).toRawBits())

            arena.writeF64At(1, 3.25)
            expect(arena.readF64At(1)).toBe(3.25)
            expect(arena.readF64(8)).toBe(3.25)

            arena.writeI32(16, -0x12345678)
            expect(arena.readI32(16)).toBe(-0x12345678)
            arena.writeI32At(5, 999)
            expect(arena.readI32At(5)).toBe(999)

            arena.writeI64(24, 0x0123456789ABCDEFL)
            expect(arena.readI64(24)).toBe(0x0123456789ABCDEFL)
            arena.writeI64At(4, -42L)
            expect(arena.readI64At(4)).toBe(-42L)

            arena.writeU8(40, 0xAB)
            expect(arena.readU8(40)).toBe(0xAB)

            // Bulk double & int array round-trips
            val doublesIn = doubleArrayOf(1.5, -2.5, 3.5)
            arena.copyFromDoubleArray(doublesIn, dstByteOffset = 0)
            val doublesOut = DoubleArray(3)
            arena.copyToDoubleArray(doublesOut, srcByteOffset = 0)
            expect(doublesOut).toEqual(doublesIn)

            val intsIn = intArrayOf(10, -20, 30, 40)
            arena.copyFromIntArray(intsIn, dstByteOffset = 32)
            val intsOut = IntArray(4)
            arena.copyToIntArray(intsOut, srcByteOffset = 32)
            expect(intsOut).toEqual(intsIn)

            // Fill and overlapping copyRange (memmove semantics)
            arena.fillBytes(0, 8, 0)
            for (i in 0 until 6) {
                arena.writeU8(i, i + 1)
            }
            arena.copyRange(dstByteOffset = 2, srcByteOffset = 0, length = 4)
            expect(arena.readU8(0)).toBe(1)
            expect(arena.readU8(1)).toBe(2)
            expect(arena.readU8(2)).toBe(1)
            expect(arena.readU8(3)).toBe(2)
            expect(arena.readU8(4)).toBe(3)
            expect(arena.readU8(5)).toBe(4)

            // Grow preserves existing contents and zeroes newly exposed bytes
            arena.writeI32(60, 777)
            arena.grow(128)
            expect(arena.byteLength).toBe(128)
            expect(arena.f64Length).toBe(16)
            expect(arena.readI32(60)).toBe(777)
            expect(arena.readI32(64)).toBe(0)

            // Bounds checks
            expect { arena.readF64(-8) }.toThrow(IndexOutOfBoundsException::class)
            expect { arena.readF64(124) }.toThrow(IndexOutOfBoundsException::class)
            expect { arena.readI32(126) }.toThrow(IndexOutOfBoundsException::class)
            expect { arena.readU8(128) }.toThrow(IndexOutOfBoundsException::class)
        } finally {
            arena.close()
        }

        expect(arena.isClosed).toBe(true)
        expect(arena.byteLength).toBe(0)
        expect(arena.nativeAddressOrZero()).toBe(0L)
        expect { arena.readI32(0) }.toThrow(IllegalStateException::class)
        // Idempotent close
        arena.close()
    }

    it("tracksWasmJitTierInDynamoExecutionStats") {
        val stats = DynamoExecutionStats()
        stats.recordInvocation(DynamoExecutionTier.WASM_JIT)
        stats.recordInvocation(DynamoExecutionTier.WASM_JIT)
        stats.recordInvocation(DynamoExecutionTier.INTERPRETER)

        expect(stats.wasmInvocations).toBe(2L)
        expect(stats.interpreterInvocations).toBe(1L)
        expect(stats.totalInvocations()).toBe(3L)
        expect(stats.toString().contains("wasmInvocations=2")).toBe(true)

        stats.wasmInvocations = 5L
        expect(stats.wasmInvocations).toBe(5L)
        expect(stats.totalInvocations()).toBe(6L)

        stats.reset()
        expect(stats.wasmInvocations).toBe(0L)
        expect(stats.totalInvocations()).toBe(0L)
    }
}
