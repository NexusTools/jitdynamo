package com.nexustools.jitdynamo.spi

import com.nexustools.knode.jest.annotation.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.jest.expect

@JestSuite
fun dynamoLinearArenaWave2Suite() = jestSuite("DynamoLinearArenaWave2") {
    test("supports narrow integer, float32, and growBounded operations") {
        DynamoLinearArena(initialByteLength = 16).use { arena ->
            arena.writeU8(0, 0xFF)
            expect(arena.readU8(0)).toBe(255)
            expect(arena.readI8(0)).toBe(-1)

            arena.writeI16(2, -12345)
            expect(arena.readI16(2)).toBe(-12345)
            expect(arena.readU16(2)).toBe((-12345) and 0xFFFF)

            arena.writeF32(4, 3.25f)
            expect(arena.readF32(4)).toBe(3.25f)

            val prev = arena.growBounded(16, maxBytes = 64)
            expect(prev).toBe(16)
            expect(arena.byteLength).toBe(32)

            expect(arena.growBounded(64, maxBytes = 64)).toBe(-1)
            expect(arena.growBounded(-1, maxBytes = 64)).toBe(-1)
            expect(arena.growBounded(Int.MAX_VALUE, maxBytes = Int.MAX_VALUE)).toBe(-1)
            expect(arena.byteLength).toBe(32)
        }
    }
}
