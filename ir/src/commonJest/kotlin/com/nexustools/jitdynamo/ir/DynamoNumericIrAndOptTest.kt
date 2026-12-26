package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoEffectAnalyzer
import com.nexustools.jitdynamo.ir.opt.DynamoGvnCsePass
import com.nexustools.jitdynamo.ir.opt.DynamoLicmPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.math.abs

@JestSuite
val dynamoNumericIrAndOptSuite = jestSuite("DynamoNumericIrAndOptTest") {
    val verifier = DynamoIrVerifier()
    val pipeline = DynamoOptimizationPipeline(DynamoOptimizationLevel.O3)

    it("verifiesAndTracksSrcCForSelectFmaAndMemoryOpcodes") {
        val builder = DynamoIrBuilder(
            id = "verify_srcC",
            params = listOf(
                DynamoParamDecl("cond", DynamoType.Bool),
                DynamoParamDecl("a", DynamoType.F64),
                DynamoParamDecl("b", DynamoType.F64),
                DynamoParamDecl("c", DynamoType.F64)
            ),
            returnType = DynamoType.F64
        )
        val rCond = builder.allocReg(DynamoType.Bool)
        val rA = builder.allocReg(DynamoType.F64)
        val rB = builder.allocReg(DynamoType.F64)
        val rC = builder.allocReg(DynamoType.F64)
        val rFma = builder.allocReg(DynamoType.F64)
        val rSel = builder.allocReg(DynamoType.F64)
        val rOff = builder.allocReg(DynamoType.I32)

        builder.loadParam(rCond, 0)
        builder.loadParam(rA, 1)
        builder.loadParam(rB, 2)
        builder.loadParam(rC, 3)
        builder.fmaF64(rFma, rA, rB, rC)
        builder.selectF64(rSel, rFma, rA, rCond)
        builder.constI32(rOff, 0)
        builder.memStoreF64(rOff, rSel)
        builder.ret(rSel)

        val fn = builder.build()
        verifier.verify(fn)

        val fmaInstr = fn.blocks[0].instructions.first { it.opcode == DynamoOpcode.FMA_F64 }
        expect(fmaInstr.readRegisters()).toEqual(listOf(rA, rB, rC))

        val selInstr = fn.blocks[0].instructions.first { it.opcode == DynamoOpcode.SELECT_F64 }
        expect(selInstr.readRegisters()).toEqual(listOf(rFma, rA, rCond))

        val storeInstr = fn.blocks[0].instructions.first { it.opcode == DynamoOpcode.MEM_STORE_F64 }
        expect(storeInstr.readRegisters()).toEqual(listOf(rOff, rSel))

        // Verifier must reject missing required srcC on SELECT_F64 / FMA_F64 / MEM_STORE_F64
        val badSelect = DynamoFunctionDecl(
            id = "bad_select",
            name = "bad_select",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "entry",
                    listOf(
                        DynamoInstruction(DynamoOpcode.SELECT_F64, dst = 0, srcA = 0, srcB = 0, srcC = -1),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.F64)
        )
        expect { verifier.verify(badSelect) }.toThrow(DynamoIrVerificationException::class)
    }

    it("evaluatesNewPureMathIntrinsicsIncludingErfFmaAndCopysign") {
        val reg = DynamoPureIntrinsicRegistry.DEFAULT
        expect(reg.isPure("math.erf")).toBe(true)
        expect(reg.isPure("math.expm1")).toBe(true)
        expect(reg.isPure("math.log1p")).toBe(true)
        expect(reg.isPure("math.tanh")).toBe(true)
        expect(reg.isPure("math.sinh")).toBe(true)
        expect(reg.isPure("math.cosh")).toBe(true)
        expect(reg.isPure("math.atan2")).toBe(true)
        expect(reg.isPure("math.hypot")).toBe(true)
        expect(reg.isPure("math.cbrt")).toBe(true)
        expect(reg.isPure("math.fma")).toBe(true)
        expect(reg.isPure("math.copysign")).toBe(true)

        val erf1 = (reg.evaluate("math.erf", listOf(1.0)) as DynamoConstantEvalResult.Value).value as Double
        expect(abs(erf1 - 0.8427007929497149) < 1e-14).toBe(true)

        val erfNegZero = (reg.evaluate("math.erf", listOf(-0.0)) as DynamoConstantEvalResult.Value).value as Double
        expect(erfNegZero.toRawBits()).toBe((-0.0).toRawBits())

        val erfInf = (reg.evaluate("math.erf", listOf(Double.POSITIVE_INFINITY)) as DynamoConstantEvalResult.Value).value as Double
        expect(erfInf).toBe(1.0)

        val erfNan = (reg.evaluate("math.erf", listOf(Double.NaN)) as DynamoConstantEvalResult.Value).value as Double
        expect(erfNan.isNaN()).toBe(true)

        val fmaRes = (reg.evaluate("math.fma", listOf(2.0, 3.0, 4.0)) as DynamoConstantEvalResult.Value).value as Double
        expect(fmaRes).toBe(10.0)

        val copyRes = (reg.evaluate("math.copysign", listOf(5.5, -0.0)) as DynamoConstantEvalResult.Value).value as Double
        expect(copyRes.toRawBits()).toBe((-5.5).toRawBits())

        val hypotRes = (reg.evaluate("math.hypot", listOf(3.0, 4.0)) as DynamoConstantEvalResult.Value).value as Double
        expect(hypotRes).toBe(5.0)

        val cbrtRes = (reg.evaluate("math.cbrt", listOf(27.0)) as DynamoConstantEvalResult.Value).value as Double
        expect(abs(cbrtRes - 3.0) < 1e-14).toBe(true)
    }

    it("classifiesEffectsForI32BitcastsSelectMathAndReadOnlyMemLoads") {
        val pureFn = DynamoIrBuilder(
            id = "pure_num",
            params = listOf(DynamoParamDecl("x", DynamoType.I32), DynamoParamDecl("f", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val rF = allocReg(DynamoType.F64)
            val rI = allocReg(DynamoType.I32)
            val rLoaded = allocReg(DynamoType.F64)
            val rBits = allocReg(DynamoType.I64)
            val rBack = allocReg(DynamoType.F64)
            val rErf = allocReg(DynamoType.F64)
            val rCond = allocReg(DynamoType.Bool)
            val rSel = allocReg(DynamoType.F64)

            loadParam(rX, 0)
            loadParam(rF, 1)
            addI32(rI, rX, rX)
            memLoadF64(rLoaded, rI, readOnly = true)
            f64ToBitsI64(rBits, rLoaded)
            i64BitsToF64(rBack, rBits)
            erfF64(rErf, rBack)
            cmpI32(rCond, rI, rX, DynamoCmpPredicate.GT)
            selectF64(rSel, rErf, rF, rCond)
            ret(rSel)
        }.build()

        val mutFn = DynamoIrBuilder(
            id = "mut_mem",
            params = listOf(DynamoParamDecl("x", DynamoType.I32), DynamoParamDecl("f", DynamoType.F64)),
            returnType = DynamoType.I32
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val rF = allocReg(DynamoType.F64)
            loadParam(rX, 0)
            loadParam(rF, 1)
            memStoreF64(rX, rF)
            ret(rX)
        }.build()

        val divFn = DynamoIrBuilder(
            id = "div_i32_var",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rD = allocReg(DynamoType.I32)
            loadParam(rA, 0)
            loadParam(rB, 1)
            divI32(rD, rA, rB)
            ret(rD)
        }.build()

        val analyzed = DynamoEffectAnalyzer().analyzeFunctions(listOf(pureFn, mutFn, divFn))
        val pe = analyzed.getValue("pure_num")
        expect(pe.isPure).toBe(true)
        expect(pe.isReadOnly).toBe(true)
        expect(pe.isNoThrow).toBe(true)

        val me = analyzed.getValue("mut_mem")
        expect(me.isPure).toBe(false)
        expect(me.isReadOnly).toBe(false)
        expect(me.isNoThrow).toBe(false)
        expect(me.mayMutateGlobals).toBe(true)

        val de = analyzed.getValue("div_i32_var")
        expect(de.isNoThrow).toBe(false)
    }

    it("optimizesI32AlgebraicIdentitiesWhilePreservingIeee754FloatSemantics") {
        // Integer identities: x + 0, x * 1, x * 0, x - x
        val intFn = DynamoIrBuilder(
            id = "i32_identities",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val r0 = allocReg(DynamoType.I32)
            val r1 = allocReg(DynamoType.I32)
            val rT1 = allocReg(DynamoType.I32)
            val rT2 = allocReg(DynamoType.I32)
            val rT3 = allocReg(DynamoType.I32)
            val rT4 = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I32)

            loadParam(rX, 0)
            constI32(r0, 0)
            constI32(r1, 1)
            addI32(rT1, rX, r0)
            mulI32(rT2, rT1, r1)
            subI32(rT3, rX, rX)
            mulI32(rT4, rX, r0)
            addI32(rOut, rT2, rT3)
            addI32(rOut, rOut, rT4)
            ret(rOut)
        }.build()

        val optInt = pipeline.optimizeFunction(intFn)
        verifier.verify(optInt)
        val instrs = optInt.blocks[0].instructions
        expect(instrs.none { it.opcode == DynamoOpcode.MUL_I32 || it.opcode == DynamoOpcode.SUB_I32 }).toBe(true)

        // Float IEEE-754 preservation: MUST NOT fold x * 0.0 -> 0.0 or x - x -> 0.0 or x + 0.0 -> x!
        val fpFn = DynamoIrBuilder(
            id = "f64_preserve",
            params = listOf(DynamoParamDecl("x", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rZero = allocReg(DynamoType.F64)
            val rMulZero = allocReg(DynamoType.F64)
            val rSubSelf = allocReg(DynamoType.F64)
            val rAddZero = allocReg(DynamoType.F64)
            val rSum = allocReg(DynamoType.F64)

            loadParam(rX, 0)
            constF64(rZero, 0.0)
            mulF64(rMulZero, rX, rZero)
            subF64(rSubSelf, rX, rX)
            addF64(rAddZero, rX, rZero)
            addF64(rSum, rMulZero, rSubSelf)
            addF64(rSum, rSum, rAddZero)
            ret(rSum)
        }.build()

        val optFp = pipeline.optimizeFunction(fpFn)
        verifier.verify(optFp)
        val fpInstrs = optFp.blocks[0].instructions
        expect(fpInstrs.any { it.opcode == DynamoOpcode.MUL_F64 }).toBe(true)
        expect(fpInstrs.any { it.opcode == DynamoOpcode.SUB_F64 }).toBe(true)
        expect(fpInstrs.any { it.opcode == DynamoOpcode.ADD_F64 }).toBe(true)
    }

    it("gvnAndLicmHoistPureMathAndReadOnlyMemLoadsOnlyWhenUnaliased") {
        // GVN on pure math + read-only MEM_LOAD_F64
        val gvnFn = DynamoIrBuilder(
            id = "gvn_math_mem",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("idx", DynamoType.I32)),
            returnType = DynamoType.F64
        ).apply {
            val rX = allocReg(DynamoType.F64)
            val rIdx = allocReg(DynamoType.I32)
            val rSin1 = allocReg(DynamoType.F64)
            val rSin2 = allocReg(DynamoType.F64)
            val rLoad1 = allocReg(DynamoType.F64)
            val rLoad2 = allocReg(DynamoType.F64)
            val rSum1 = allocReg(DynamoType.F64)
            val rSum2 = allocReg(DynamoType.F64)

            loadParam(rX, 0)
            loadParam(rIdx, 1)
            sinF64(rSin1, rX)
            sinF64(rSin2, rX)
            memLoadF64(rLoad1, rIdx, readOnly = true)
            memLoadF64(rLoad2, rIdx, readOnly = true)
            addF64(rSum1, rSin1, rLoad1)
            addF64(rSum2, rSin2, rLoad2)
            addF64(rSum1, rSum1, rSum2)
            ret(rSum1)
        }.build()

        val afterGvn = DynamoGvnCsePass().run(gvnFn)
        verifier.verify(afterGvn)
        expect(afterGvn.blocks[0].instructions.count { it.opcode == DynamoOpcode.SIN_F64 }).toBe(1)
        expect(afterGvn.blocks[0].instructions.count { it.opcode == DynamoOpcode.MEM_LOAD_F64 }).toBe(1)

        // LICM: read-only MEM_LOAD_F64 hoisted out of loop when block dominates loop exits and no aliasing store exists
        fun buildLoopWithMemLoad(includeStoreInLoop: Boolean): DynamoFunctionDecl {
            val b = DynamoIrBuilder(
                id = if (includeStoreInLoop) "licm_aliased" else "licm_readonly",
                params = listOf(DynamoParamDecl("n", DynamoType.I32), DynamoParamDecl("idx", DynamoType.I32)),
                returnType = DynamoType.F64
            )
            val rN = b.allocReg(DynamoType.I32)
            val rIdx = b.allocReg(DynamoType.I32)
            val rI = b.allocReg(DynamoType.I32)
            val rOne = b.allocReg(DynamoType.I32)
            val rAcc = b.allocReg(DynamoType.F64)
            val rCond = b.allocReg(DynamoType.Bool)
            val rVal = b.allocReg(DynamoType.F64)

            val bEntry = b.createBlock("entry")
            val bBody = b.createBlock("body")
            val bExit = b.createBlock("exit")

            b.switchToBlock(bEntry)
            b.loadParam(rN, 0)
            b.loadParam(rIdx, 1)
            b.constI32(rI, 0)
            b.constI32(rOne, 1)
            b.constF64(rAcc, 0.0)
            b.jump(bBody)

            b.switchToBlock(bBody)
            b.memLoadF64(rVal, rIdx, readOnly = true)
            b.addF64(rAcc, rAcc, rVal)
            if (includeStoreInLoop) {
                b.memStoreF64(rIdx, rAcc)
            }
            b.addI32(rI, rI, rOne)
            b.cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            b.branchIfTrue(rCond, bBody, bExit)

            b.switchToBlock(bExit)
            b.ret(rAcc)
            return b.build()
        }

        val unaliasedAfterLicm = DynamoLicmPass().run(buildLoopWithMemLoad(includeStoreInLoop = false))
        verifier.verify(unaliasedAfterLicm)
        // Entry or preheader block should now hold the hoisted MEM_LOAD_F64, not the loop body!
        val loopBodyIdx = unaliasedAfterLicm.blocks.indexOfFirst { it.label == "body" }
        expect(unaliasedAfterLicm.blocks[loopBodyIdx].instructions.any { it.opcode == DynamoOpcode.MEM_LOAD_F64 }).toBe(false)

        val aliasedAfterLicm = DynamoLicmPass().run(buildLoopWithMemLoad(includeStoreInLoop = true))
        verifier.verify(aliasedAfterLicm)
        val aliasedBodyIdx = aliasedAfterLicm.blocks.indexOfFirst { it.label == "body" }
        expect(aliasedAfterLicm.blocks[aliasedBodyIdx].instructions.any { it.opcode == DynamoOpcode.MEM_LOAD_F64 }).toBe(true)
    }
}
