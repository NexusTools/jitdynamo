package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val x86_32AssemblerAndCodegenTestSuite = jestSuite("X86_32AssemblerAndCodegenTest") {
    fun bytesOf(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    it("encodesIa32GprSse2AndBranchRelocationsAndRejectsInvalid8BitRegs") {
        val asm = X86_32Assembler()
        val loop = asm.createLabel("loop")
        val done = asm.createLabel("done")

        asm.push(X86_32Register.EBP)
        asm.movRegReg(X86_32Register.EBP, X86_32Register.ESP)
        asm.movLoadDisp(X86_32Register.ESI, X86_32Register.EBP, 8)
        asm.movLoadDisp(X86_32Register.EAX, X86_32Register.EBP, 0) // mod=01 disp8=0
        asm.movStoreDisp(X86_32Register.ESP, 16, X86_32Register.EAX) // SIB 0x24
        asm.bind(loop)
        asm.cmpRegImm32(X86_32Register.EAX, 0)
        asm.jcc(X86_32Condition.E, done)
        asm.subRegImm32(X86_32Register.EAX, 1)
        asm.jmp(loop)
        asm.bind(done)
        asm.movsdLoadDisp(X86_32XmmRegister.XMM0, X86_32Register.ESI, 0)
        asm.addsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM1)
        asm.sqrtsd(X86_32XmmRegister.XMM0, X86_32XmmRegister.XMM0)
        asm.fstpF64Disp(X86_32Register.ESP, 0)
        asm.pop(X86_32Register.EBP)
        asm.ret()

        val bytes = asm.toByteArray()
        val expected = bytesOf(
            0x55,
            0x89, 0xE5,
            0x8B, 0x75, 0x08,
            0x8B, 0x45, 0x00,
            0x89, 0x44, 0x24, 0x10,
            0x83, 0xF8, 0x00,
            0x0F, 0x84, 0x08, 0x00, 0x00, 0x00,
            0x83, 0xE8, 0x01,
            0xE9, 0xEF, 0xFF, 0xFF, 0xFF,
            0xF2, 0x0F, 0x10, 0x06,
            0xF2, 0x0F, 0x58, 0xC1,
            0xF2, 0x0F, 0x51, 0xC0,
            0xDD, 0x1C, 0x24,
            0x5D,
            0xC3
        )
        expect(bytes).toEqual(expected)

        expect { asm.setcc(X86_32Condition.E, X86_32Register.ESI) }.toThrow(IllegalArgumentException::class)
        expect { asm.movzxByteToReg(X86_32Register.EAX, X86_32Register.EDI) }.toThrow(IllegalArgumentException::class)
        expect { asm.movStoreByteIndexed(X86_32Register.EAX, X86_32Register.ECX, X86_32Register.ESI) }.toThrow(IllegalArgumentException::class)
    }

    it("compilesIa32LoopSwitchI64PairsArenaAndLibmWith16ByteStackAlignment") {
        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.X86)).toBe(NativeCallingConvention.AndroidX86Abi)
        expect(NativeCallingConvention.AndroidX86Abi.stackAlignmentBytes).toBe(16)

        val helper = DynamoIrBuilder(
            id = "x86_helper",
            params = listOf(DynamoParamDecl("v", DynamoType.F64)),
            returnType = DynamoType.F64,
            effects = DynamoFunctionEffects(isNeverInline = true)
        ).apply {
            val rV = allocReg(DynamoType.F64)
            val rExp = allocReg(DynamoType.F64)
            val rSqrt = allocReg(DynamoType.F64)
            switchToBlock(createBlock("entry"))
            loadParam(rV, 0)
            expF64(rExp, rV)
            sqrtF64(rSqrt, rExp)
            ret(rSqrt)
        }.build()

        val mainFn = DynamoIrBuilder(
            id = "x86_kernel",
            params = listOf(
                DynamoParamDecl("n", DynamoType.I32),
                DynamoParamDecl("mode", DynamoType.I64),
                DynamoParamDecl("step", DynamoType.I64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rMode = allocReg(DynamoType.I64)
            val rStep = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I32)
            val rZero = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rIdx64 = allocReg(DynamoType.I64)
            val rProd64 = allocReg(DynamoType.I64)
            val rVal = allocReg(DynamoType.F64)
            val rAcc = allocReg(DynamoType.F64)
            val rCall = allocReg(DynamoType.F64)

            val entry = createBlock("entry")
            val case0 = createBlock("case0")
            val case1 = createBlock("case1")
            val loopHdr = createBlock("loop_hdr")
            val loopBody = createBlock("loop_body")
            val exitBlk = createBlock("exit")

            switchToBlock(entry)
            loadParam(rN, 0)
            loadParam(rMode, 1)
            loadParam(rStep, 2)
            constI32(rZero, 0)
            constI32(rOne, 1)
            constF64(rAcc, 0.0)
            switchTable(rMode, longArrayOf(0L, 1L), intArrayOf(case0, case1), case1)

            switchToBlock(case0)
            constF64(rAcc, 1.0)
            jump(loopHdr)

            switchToBlock(case1)
            constF64(rAcc, 3.0)
            jump(loopHdr)

            switchToBlock(loopHdr)
            move(rI, rZero)
            cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, loopBody, exitBlk)

            switchToBlock(loopBody)
            convI32ToI64(rIdx64, rI)
            mulI64(rProd64, rIdx64, rStep)
            addI64(rIdx64, rIdx64, rProd64)
            memLoadF64(rVal, rIdx64, byteScale = 8)
            callDirect(rCall, "x86_helper", intArrayOf(rVal))
            addF64(rAcc, rAcc, rCall)
            memStoreF64(rIdx64, rAcc, byteScale = 8)
            addI32(rI, rI, rOne)
            cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, loopBody, exitBlk)

            switchToBlock(exitBlk)
            ret(rAcc)
        }.build()

        val mod = DynamoModule("X86CodegenMod", functions = listOf(helper, mainFn))
        val units = NativeIrCompiler(
            abi = NativeCallingConvention.AndroidX86Abi,
            optimizationLevel = DynamoOptimizationLevel.O0
        ).compileModule(mod)

        expect(units.size).toBe(2)
        for (unit in units) {
            expect(unit.architecture).toBe(NativeArchitecture.X86)
            val code = unit.machineCode
            expect(code.isNotEmpty()).toBe(true)
            // Prologue starts with: push ebp (0x55); mov ebp, esp (0x89 0xE5); push ebx (0x53); push esi (0x56); push edi (0x57)
            expect(code[0]).toBe(0x55.toByte())
            expect(code[1]).toBe(0x89.toByte())
            expect(code[2]).toBe(0xE5.toByte())
            expect(code[3]).toBe(0x53.toByte())
            expect(code[4]).toBe(0x56.toByte())
            expect(code[5]).toBe(0x57.toByte())
            // Check 16-byte stack alignment: sub esp, imm (83 EC imm8 or 81 EC imm32) satisfies (20 + imm) % 16 == 0.
            if (code[6] == 0x83.toByte() && code[7] == 0xEC.toByte()) {
                val reserve = code[8].toInt() and 0xFF
                expect((20 + reserve) % 16).toBe(0)
            } else {
                expect(code[6]).toBe(0x81.toByte())
                expect(code[7]).toBe(0xEC.toByte())
                val reserve = (code[8].toInt() and 0xFF) or
                    ((code[9].toInt() and 0xFF) shl 8) or
                    ((code[10].toInt() and 0xFF) shl 16) or
                    ((code[11].toInt() and 0xFF) shl 24)
                expect((20 + reserve) % 16).toBe(0)
            }
        }
    }
}
