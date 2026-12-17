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
    it("executesZeroArgConstantFunctionAndCleanClose") {
        val asm = X86_64Assembler()
        val expected = 0x0123_4567_89AB_CDEFL
        asm.movImm64(X86_64Register.RAX, expected)
        asm.ret()

        val mem = NativeExecutableMemory(asm.toByteArray())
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
        val asm = X86_64Assembler()
        val loop = asm.createLabel("loop")
        val done = asm.createLabel("done")

        asm.movLoadDisp(X86_64Register.R8, X86_64Register.RCX, 0)
        asm.movLoadDisp(X86_64Register.R9, X86_64Register.RDX, 0)
        asm.xorRegReg(X86_64Register.RAX, X86_64Register.RAX)
        asm.movImm32(X86_64Register.R10, 1)

        asm.bind(loop)
        asm.cmpRegReg(X86_64Register.R10, X86_64Register.R8)
        asm.jcc(X86_64Condition.G, done)
        asm.addRegReg(X86_64Register.RAX, X86_64Register.R10)
        asm.addRegImm32(X86_64Register.R10, 1)
        asm.jmp(loop)

        asm.bind(done)
        asm.imulRegReg(X86_64Register.RAX, X86_64Register.R9)
        asm.ret()

        NativeExecutableMemory(asm.toByteArray()).use { mem ->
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
        // Win64: RCX = ptr to [a, b], RDX = ptr to index (Long)
        // Saves RBX, RBP, R12, R13; computes (a + b) - data[index], stores temp in [RBP - 8]
        val asm = X86_64Assembler()
        asm.push(X86_64Register.RBP)
        asm.push(X86_64Register.RBX)
        asm.push(X86_64Register.R12)
        asm.push(X86_64Register.R13)
        asm.movRegReg(X86_64Register.RBP, X86_64Register.RSP)
        asm.subRegImm32(X86_64Register.RSP, 24) // align stack + local slot

        asm.movRegReg(X86_64Register.R12, X86_64Register.RCX)
        asm.movLoadDisp(X86_64Register.RBX, X86_64Register.R12, 0)
        asm.movLoadDisp(X86_64Register.R13, X86_64Register.R12, 8)
        asm.addRegReg(X86_64Register.RBX, X86_64Register.R13)
        asm.movStoreDisp(X86_64Register.RBP, -8, X86_64Register.RBX)

        asm.movLoadDisp(X86_64Register.R10, X86_64Register.RDX, 0)
        asm.movLoadIndexed(X86_64Register.R11, X86_64Register.R12, X86_64Register.R10)
        asm.movLoadDisp(X86_64Register.RAX, X86_64Register.RBP, -8)
        asm.subRegReg(X86_64Register.RAX, X86_64Register.R11)

        asm.addRegImm32(X86_64Register.RSP, 24)
        asm.pop(X86_64Register.R13)
        asm.pop(X86_64Register.R12)
        asm.pop(X86_64Register.RBX)
        asm.pop(X86_64Register.RBP)
        asm.ret()

        NativeExecutableMemory(asm.toByteArray()).use { mem ->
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
        val asm = X86_64Assembler()
        asm.movsdLoadDisp(X86_64XmmRegister.XMM0, X86_64Register.RCX, 0)
        asm.movsdLoadDisp(X86_64XmmRegister.XMM1, X86_64Register.RCX, 8)
        asm.movsdLoadDisp(X86_64XmmRegister.XMM2, X86_64Register.RDX, 0)
        asm.addsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.mulsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM2)
        asm.movImm32(X86_64Register.RAX, 10)
        asm.cvtsi2sd(X86_64XmmRegister.XMM3, X86_64Register.RAX)
        asm.addsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM3)
        asm.movqXmmToGpr(X86_64Register.RAX, X86_64XmmRegister.XMM0)
        asm.ret()

        NativeExecutableMemory(asm.toByteArray()).use { mem ->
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
