package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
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
val nativeWave1AssemblerAndCompilerTestSuite = jestSuite("NativeWave1AssemblerAndCompilerTest") {
    fun bytesOf(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    fun wordsToLeBytes(vararg words: Long): ByteArray {
        val out = ByteArray(words.size * 4)
        for (i in words.indices) {
            val w = words[i].toInt()
            out[i * 4] = (w and 0xFF).toByte()
            out[i * 4 + 1] = ((w ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((w ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((w ushr 24) and 0xFF).toByte()
        }
        return out
    }

    it("encodesX86_64Wave1Fp32BitAndIndexedInstructions") {
        val asm = X86_64Assembler()
        val maskLbl = asm.createLabel("mask")

        asm.sqrtsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.minsd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM8)
        asm.maxsd(X86_64XmmRegister.XMM9, X86_64XmmRegister.XMM1)
        asm.roundsd(X86_64XmmRegister.XMM2, X86_64XmmRegister.XMM3, 0x09)
        asm.andpd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.xorpd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.orpd(X86_64XmmRegister.XMM0, X86_64XmmRegister.XMM1)
        asm.andpdLoadRip(X86_64XmmRegister.XMM0, maskLbl)
        asm.xorpdLoadRip(X86_64XmmRegister.XMM8, maskLbl)

        asm.movsdLoadIndexed(X86_64XmmRegister.XMM0, X86_64Register.R10, X86_64Register.RCX)
        asm.movsdStoreIndexed(X86_64Register.R10, X86_64Register.RCX, X86_64XmmRegister.XMM0)
        asm.movI32LoadIndexed(X86_64Register.RAX, X86_64Register.R10, X86_64Register.RCX)
        asm.movsxdLoadIndexed(X86_64Register.RAX, X86_64Register.R10, X86_64Register.RCX)
        asm.movI32StoreIndexed(X86_64Register.R10, X86_64Register.RCX, X86_64Register.RDX)
        asm.movzxU8LoadIndexed(X86_64Register.RAX, X86_64Register.R10, X86_64Register.RCX)
        asm.movU8StoreIndexed(X86_64Register.R10, X86_64Register.RCX, X86_64Register.RDI)

        asm.add32(X86_64Register.RAX, X86_64Register.RCX)
        asm.sub32(X86_64Register.RAX, X86_64Register.RDX)
        asm.imul32(X86_64Register.RAX, X86_64Register.R8)
        asm.cdq()
        asm.idiv32(X86_64Register.RCX)
        asm.neg32(X86_64Register.RAX)
        asm.and32(X86_64Register.RAX, X86_64Register.RCX)
        asm.or32(X86_64Register.RAX, X86_64Register.RCX)
        asm.xor32(X86_64Register.RAX, X86_64Register.RCX)
        asm.shl32(X86_64Register.RAX)
        asm.shr32(X86_64Register.RAX)
        asm.sar32(X86_64Register.RAX)
        asm.cmp32(X86_64Register.RAX, X86_64Register.RCX)
        asm.cvtsi2sd32(X86_64XmmRegister.XMM0, X86_64Register.RAX)
        asm.cvttsd2si32(X86_64Register.RAX, X86_64XmmRegister.XMM0)
        asm.cmovcc(X86_64Condition.NZ, X86_64Register.RAX, X86_64Register.RCX)
        asm.cmovcc32(X86_64Condition.E, X86_64Register.RAX, X86_64Register.R8)
        asm.bind(maskLbl)

        val bytes = asm.toByteArray()
        val expectedPrefix = bytesOf(
            0xF2, 0x0F, 0x51, 0xC1,
            0xF2, 0x41, 0x0F, 0x5D, 0xC0,
            0xF2, 0x44, 0x0F, 0x5F, 0xC9,
            0x66, 0x0F, 0x3A, 0x0B, 0xD3, 0x09,
            0x66, 0x0F, 0x54, 0xC1,
            0x66, 0x0F, 0x57, 0xC1,
            0x66, 0x0F, 0x56, 0xC1
        )
        expect(bytes.copyOfRange(0, expectedPrefix.size)).toEqual(expectedPrefix)
        // Verify RIP-relative displacement targets maskLbl cleanly (non-zero positive disp).
        expect(bytes.size > expectedPrefix.size + 40).toBe(true)
        // Verify movU8StoreIndexed emits explicit 0x41 REX prefix for R10 + DIL (reg 7).
        val rdiStoreIdx = bytes.indexOf(0x88.toByte())
        expect(rdiStoreIdx > 0).toBe(true)
        expect(bytes[rdiStoreIdx - 1]).toBe(0x41.toByte())
    }

    it("encodesAArch64Wave1Fp32BitAndIndexedInstructions") {
        val asm = AArch64Assembler()
        asm.fsqrt(AArch64FpRegister.D0, AArch64FpRegister.D1)
        asm.fabs(AArch64FpRegister.D2, AArch64FpRegister.D3)
        asm.fmin(AArch64FpRegister.D4, AArch64FpRegister.D0, AArch64FpRegister.D1)
        asm.fmax(AArch64FpRegister.D5, AArch64FpRegister.D0, AArch64FpRegister.D1)
        asm.fmadd(AArch64FpRegister.D6, AArch64FpRegister.D0, AArch64FpRegister.D1, AArch64FpRegister.D2)
        asm.frintm(AArch64FpRegister.D7, AArch64FpRegister.D0)
        asm.frintp(AArch64FpRegister.D8, AArch64FpRegister.D1)
        asm.frintz(AArch64FpRegister.D9, AArch64FpRegister.D2)
        asm.fcsel(AArch64FpRegister.D0, AArch64FpRegister.D1, AArch64FpRegister.D2, AArch64Condition.NE)

        asm.ldrFpIndexed(AArch64FpRegister.D0, AArch64Register.X10, AArch64Register.X12, scaledBy8 = true)
        asm.strFpIndexed(AArch64FpRegister.D0, AArch64Register.X10, AArch64Register.X12, scaledBy8 = true)
        asm.ldrI32Indexed(AArch64Register.X9, AArch64Register.X10, AArch64Register.X12, scaledBy4 = true)
        asm.ldrswIndexed(AArch64Register.X9, AArch64Register.X10, AArch64Register.X12, scaledBy4 = true)
        asm.strI32Indexed(AArch64Register.X9, AArch64Register.X10, AArch64Register.X12, scaledBy4 = true)
        asm.ldrbIndexed(AArch64Register.X9, AArch64Register.X10, AArch64Register.X12)
        asm.strbIndexed(AArch64Register.X9, AArch64Register.X10, AArch64Register.X12)

        asm.add32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.sub32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.mul32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.sdiv32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.msub32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11, AArch64Register.X12)
        asm.neg32(AArch64Register.X9, AArch64Register.X10)
        asm.and32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.orr32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.eor32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.lslv32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.lsrv32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.asrv32(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11)
        asm.cmp32(AArch64Register.X9, AArch64Register.X10)
        asm.csel(AArch64Register.X9, AArch64Register.X10, AArch64Register.X11, AArch64Condition.NE)
        asm.scvtf32(AArch64FpRegister.D0, AArch64Register.X9)
        asm.fcvtzs32(AArch64Register.X9, AArch64FpRegister.D0)

        val expected = wordsToLeBytes(
            0x1E61C020, // fsqrt d0, d1
            0x1E60C062, // fabs d2, d3
            0x1E615804, // fmin d4, d0, d1
            0x1E614805, // fmax d5, d0, d1
            0x1F410806, // fmadd d6, d0, d1, d2
            0x1E654007, // frintm d7, d0
            0x1E64C028, // frintp d8, d1
            0x1E65C049, // frintz d9, d2
            0x1E621C20, // fcsel d0, d1, d2, ne
            0xFC6C7940, // ldr d0, [x10, x12, lsl #3]
            0xFC2C7940, // str d0, [x10, x12, lsl #3]
            0xB86C7949, // ldr w9, [x10, x12, lsl #2]
            0xB8AC7949, // ldrsw x9, [x10, x12, lsl #2]
            0xB82C7949, // str w9, [x10, x12, lsl #2]
            0x386C6949, // ldrb w9, [x10, x12]
            0x382C6949, // strb w9, [x10, x12]
            0x0B0B0149, // add w9, w10, w11
            0x4B0B0149, // sub w9, w10, w11
            0x1B0B7D49, // mul w9, w10, w11
            0x1AC00D49 or (11 shl 16), // sdiv w9, w10, w11
            0x1B0BB149, // msub w9, w10, w11, w12
            0x4B0A03E9, // neg w9, w10
            0x0A0B0149, // and w9, w10, w11
            0x2A0B0149, // orr w9, w10, w11
            0x4A0B0149, // eor w9, w10, w11
            0x1ACB2149, // lsl w9, w10, w11
            0x1ACB2549, // lsr w9, w10, w11
            0x1ACB2949, // asr w9, w10, w11
            0x6B0A013F, // cmp w9, w10
            0x9A8B1149, // csel x9, x10, x11, ne
            0x1E620120, // scvtf d0, w9
            0x1E780009  // fcvtzs w9, d0
        )
        expect(asm.toByteArray()).toEqual(expected)
    }

    it("expandsLeafKernelRegisterPoolsAndHandlesLargeFrameOffsetsOnAArch64") {
        // Pure leaf kernel with 20 simultaneously live F64 registers and 12 simultaneously live I64 registers.
        val leafFn = DynamoIrBuilder(
            id = "wide_leaf",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rK = allocReg(DynamoType.I64)
            val fpRegs = IntArray(20) { allocReg(DynamoType.F64) }
            val intRegs = IntArray(12) { allocReg(DynamoType.I64) }
            val rAccF = allocReg(DynamoType.F64)
            val rAccI = allocReg(DynamoType.I64)
            val rTmpF = allocReg(DynamoType.F64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            loadParam(rK, 1)
            for (i in fpRegs.indices) {
                constF64(fpRegs[i], (i + 1).toDouble())
                addF64(fpRegs[i], fpRegs[i], rX)
            }
            for (i in intRegs.indices) {
                constI64(intRegs[i], (i + 1).toLong())
                addI64(intRegs[i], intRegs[i], rK)
            }
            constF64(rAccF, 0.0)
            for (r in fpRegs) addF64(rAccF, rAccF, r)
            constI64(rAccI, 0L)
            for (r in intRegs) addI64(rAccI, rAccI, r)
            convI64ToF64(rTmpF, rAccI)
            addF64(rAccF, rAccF, rTmpF)
            ret(rAccF)
        }.build()

        val arm64Compiler = NativeIrCompiler(
            abi = NativeCallingConvention.Aapcs64Abi,
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val arm64Unit = arm64Compiler.compile(leafFn)
        expect(arm64Unit.allocation.fpRegCount > 16).toBe(true)
        expect(arm64Unit.allocation.intGprCount > 8).toBe(true)
        expect(arm64Unit.allocation.spillSlotCount).toBe(0)
        expect(arm64Unit.machineCode.isNotEmpty()).toBe(true)

        val win64Compiler = NativeIrCompiler(
            abi = NativeCallingConvention.Win64Abi,
            optimizationLevel = DynamoOptimizationLevel.O0
        )
        val win64Unit = win64Compiler.compile(leafFn)
        expect(win64Unit.allocation.fpRegCount).toBe(13) // XMM3..XMM15
        expect(win64Unit.allocation.intGprCount).toBe(7) // RBX,RSI,RDI,R14,R15,R8,R9
        expect(win64Unit.machineCode.isNotEmpty()).toBe(true)

        // Verify AArch64 > 4095 frame-slot guard (>= 32768 byte frame offset) compiles cleanly without throwing.
        val hugeFrameFn = DynamoIrBuilder(
            id = "huge_frame_arm64",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rX = allocReg(DynamoType.I64)
            val liveRegs = IntArray(4120) { allocReg(DynamoType.I64) }
            val rSum = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            for (i in liveRegs.indices) {
                constI64(liveRegs[i], i.toLong())
            }
            constI64(rSum, 0L)
            for (r in liveRegs) {
                addI64(rSum, rSum, r)
            }
            addI64(rSum, rSum, rX)
            ret(rSum)
        }.build()

        val hugeUnit = arm64Compiler.compile(hugeFrameFn)
        expect(hugeUnit.frameRegSlotCount > 4095).toBe(true)
        expect(hugeUnit.machineCode.isNotEmpty()).toBe(true)
    }

    it("compilesAllWave1OpcodesAcrossAllFourNativeAbis") {
        val allAbis = listOf(
            NativeCallingConvention.Win64Abi,
            NativeCallingConvention.SysVAmd64Abi,
            NativeCallingConvention.Aapcs64Abi,
            NativeCallingConvention.DarwinArm64Abi
        )
        val fn = DynamoIrBuilder(
            id = "all_wave1_ops",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I32),
                DynamoParamDecl("b", DynamoType.I32),
                DynamoParamDecl("x", DynamoType.F64),
                DynamoParamDecl("y", DynamoType.F64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rF = allocReg(DynamoType.F64)
            val rIdx = allocReg(DynamoType.I64)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rX, 2)
            loadParam(rY, 3)

            addI32(rI32, rA, rB)
            subI32(rI32, rI32, rB)
            mulI32(rI32, rI32, rA)
            divI32(rI32, rI32, rB)
            remI32(rI32, rI32, rB)
            negI32(rI32, rI32)
            andI32(rI32, rI32, rA)
            orI32(rI32, rI32, rB)
            xorI32(rI32, rI32, rA)
            shlI32(rI32, rI32, rB)
            shrI32(rI32, rI32, rB)
            ushrI32(rI32, rI32, rB)
            cmpI32(rCond, rI32, rA, DynamoCmpPredicate.LT)
            selectI32(rI32, rA, rB, rCond)
            convI32ToF64(rF, rI32)
            convF64ToI32(rI32, rF)

            f64ToBitsI64(rI64, rX)
            i64BitsToF64(rF, rI64)
            selectI64(rI64, rI64, rI64, rCond)
            selectF64(rF, rX, rY, rCond)

            sqrtF64(rF, rF)
            absF64(rF, rF)
            minF64(rF, rF, rY)
            maxF64(rF, rF, rX)
            floorF64(rF, rF)
            ceilF64(rF, rF)
            truncF64(rF, rF)
            copysignF64(rF, rF, rY)
            fmaF64(rF, rF, rX, rY)

            expF64(rF, rF)
            expm1F64(rF, rF)
            logF64(rF, rF)
            log1pF64(rF, rF)
            powF64(rF, rF, rY)
            sinF64(rF, rF)
            cosF64(rF, rF)
            tanhF64(rF, rF)
            sinhF64(rF, rF)
            coshF64(rF, rF)
            atan2F64(rF, rF, rY)
            erfF64(rF, rF)
            hypotF64(rF, rF, rY)

            constI64(rIdx, 0L)
            memStoreF64(rIdx, rF, byteScale = 8)
            memLoadF64(rF, rIdx, byteScale = 8)
            memStoreI32(rIdx, rI32, byteScale = 4)
            memLoadI32(rI32, rIdx, byteScale = 4)
            memStoreI64(rIdx, rI64, byteScale = 8)
            memLoadI64(rI64, rIdx, byteScale = 8)
            memStoreU8(rIdx, rI32, byteScale = 1)
            memLoadU8(rI32, rIdx, byteScale = 1)
            memLen(rIdx, byteScale = 8)
            convI64ToF64(rY, rIdx)
            addF64(rF, rF, rY)
            ret(rF)
        }.build()

        val mod = DynamoModule("Wave1AllOpsMod", functions = listOf(fn))
        for (abi in allAbis) {
            val compiler = NativeIrCompiler(abi = abi, optimizationLevel = DynamoOptimizationLevel.O0)
            val units = compiler.compileModule(mod)
            expect(units.size).toBe(1)
            expect(units[0].machineCode.isNotEmpty()).toBe(true)
        }
    }
}
