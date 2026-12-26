@file:OptIn(ExperimentalForeignApi::class)

package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

@JestSuite
val nativeExecutableMemoryMingwTestSuite = jestSuite("NativeExecutableMemoryMingwTest") {
    fun bytesOf(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    it("executesZeroArgConstantFunctionAndCleanClose") {
        val expected = 0x0123_4567_89AB_CDEFL
        // mov rax, 0x0123456789ABCDEF; ret
        val code = bytesOf(
            0x48, 0xB8, 0xEF, 0xCD, 0xAB, 0x89, 0x67, 0x45, 0x23, 0x01,
            0xC3
        )

        val mem = NativeExecutableMemory(code)
        expect(mem.sizeBytes).toBe(11)
        expect(mem.invoke0()).toBe(expected)
        mem.close()
        mem.close() // idempotent close
        expect {
            mem.invoke0()
        }.toThrow(DynamoException::class)
    }

    it("executesSumLoopWithConditionalBranchOverArgs") {
        // Win64: RCX = ptr to N (Long), RDX = ptr to multiplier (Long)
        // mov r8, [rcx]; mov r9, [rdx]; xor rax, rax; mov r10d, 1
        // loop: cmp r10, r8; jg done; add rax, r10; add r10, 1; jmp loop
        // done: imul rax, r9; ret
        val code = bytesOf(
            0x4C, 0x8B, 0x01,
            0x4C, 0x8B, 0x0A,
            0x48, 0x31, 0xC0,
            0x41, 0xBA, 0x01, 0x00, 0x00, 0x00,
            0x4D, 0x39, 0xC2,
            0x0F, 0x8F, 0x0C, 0x00, 0x00, 0x00,
            0x4C, 0x01, 0xD0,
            0x49, 0x83, 0xC2, 0x01,
            0xE9, 0xEB, 0xFF, 0xFF, 0xFF,
            0x49, 0x0F, 0xAF, 0xC1,
            0xC3
        )

        NativeExecutableMemory(code).use { mem ->
            val nBox = longArrayOf(100L)
            val scaleBox = longArrayOf(3L)
            val res = nBox.usePinned { nPin ->
                scaleBox.usePinned { sPin ->
                    mem.invoke2(nPin.addressOf(0), sPin.addressOf(0))
                }
            }
            expect(res).toBe(15150L)

            nBox[0] = 0L
            scaleBox[0] = 7L
            val zeroRes = nBox.usePinned { nPin ->
                scaleBox.usePinned { sPin ->
                    mem.invoke2(nPin.addressOf(0), sPin.addressOf(0))
                }
            }
            expect(zeroRes).toBe(0L)
        }
    }

    it("executesWithCalleeSavedRegisterPreservationAndStackDisplacements") {
        // Win64: RCX = ptr to [a, b, c], RDX = ptr to index (Long)
        // Saves RBP, RBX, R12, R13; computes (a + b) - data[index] using [RBP - 8].
        val code = bytesOf(
            0x55,
            0x53,
            0x41, 0x54,
            0x41, 0x55,
            0x48, 0x89, 0xE5,
            0x48, 0x83, 0xEC, 0x18,
            0x49, 0x89, 0xCC,
            0x49, 0x8B, 0x1C, 0x24,
            0x4D, 0x8B, 0x6C, 0x24, 0x08,
            0x4C, 0x01, 0xEB,
            0x48, 0x89, 0x5D, 0xF8,
            0x4C, 0x8B, 0x12,
            0x4F, 0x8B, 0x1C, 0xD4,
            0x48, 0x8B, 0x45, 0xF8,
            0x4C, 0x29, 0xD8,
            0x48, 0x83, 0xC4, 0x18,
            0x41, 0x5D,
            0x41, 0x5C,
            0x5B,
            0x5D,
            0xC3
        )

        NativeExecutableMemory(code).use { mem ->
            val pair = longArrayOf(40L, 25L, 15L)
            val idx = longArrayOf(2L)
            val result = pair.usePinned { pPin ->
                idx.usePinned { iPin ->
                    mem.invoke2(pPin.addressOf(0), iPin.addressOf(0))
                }
            }
            // (40 + 25) - 15 = 50
            expect(result).toBe(50L)
        }
    }

    it("executesSse2DoubleArithmeticAndBitcastRoundTrip") {
        // Win64: RCX = ptr to [x: Double, y: Double], RDX = ptr to [z: Double]
        // Computes (x + y) * z + Double(10), returns IEEE-754 bits in RAX via movq
        val code = bytesOf(
            0xF2, 0x0F, 0x10, 0x01,
            0xF2, 0x0F, 0x10, 0x49, 0x08,
            0xF2, 0x0F, 0x10, 0x12,
            0xF2, 0x0F, 0x58, 0xC1,
            0xF2, 0x0F, 0x59, 0xC2,
            0xB8, 0x0A, 0x00, 0x00, 0x00,
            0xF2, 0x48, 0x0F, 0x2A, 0xD8,
            0xF2, 0x0F, 0x58, 0xC3,
            0x66, 0x48, 0x0F, 0x7E, 0xC0,
            0xC3
        )

        NativeExecutableMemory(code).use { mem ->
            val xy = doubleArrayOf(12.5, 3.25)
            val z = doubleArrayOf(4.0)
            val bits = xy.usePinned { xyPin ->
                z.usePinned { zPin ->
                    mem.invoke2(xyPin.addressOf(0), zPin.addressOf(0))
                }
            }
            expect(Double.fromBits(bits)).toBe(73.0)
        }
    }
}
