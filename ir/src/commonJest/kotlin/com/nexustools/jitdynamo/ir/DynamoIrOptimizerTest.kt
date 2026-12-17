package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoGvnCsePass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoIrOptimizerSuite = jestSuite("DynamoIrOptimizerTest") {
    val verifier = DynamoIrVerifier()
    val optimizer = DynamoOptimizationPipeline()

    it("foldsConstantsPropagatesCopiesAndEliminatesDeadBranchesAndBlocks") {
        val builder = DynamoIrBuilder("fold_and_prune", returnType = DynamoType.I64)
        val rA = builder.allocReg(DynamoType.I64)
        val rB = builder.allocReg(DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.I64)
        val rCopy = builder.allocReg(DynamoType.I64)
        val rDead = builder.allocReg(DynamoType.I64)
        val rCmp = builder.allocReg(DynamoType.Bool)
        val rZero = builder.allocReg(DynamoType.I64)

        val entry = builder.createBlock("entry")
        val thenBlock = builder.createBlock("then")
        val deadElseBlock = builder.createBlock("dead_else")

        builder.switchToBlock(entry)
        builder.constI64(rA, 10L)
        builder.constI64(rB, 32L)
        builder.addI64(rSum, rA, rB)
        builder.move(rCopy, rSum)
        builder.constI64(rZero, 0L)
        builder.mulI64(rDead, rCopy, rZero)
        builder.cmpI64(rCmp, rCopy, rA, DynamoCmpPredicate.GT)
        builder.branchIfTrue(rCmp, thenBlock, deadElseBlock)

        builder.switchToBlock(thenBlock)
        builder.ret(rCopy)

        builder.switchToBlock(deadElseBlock)
        builder.ret(rA)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)

        expect(optimized.blocks.size).toBe(1)
        val retBlockInstrs = optimized.blocks[0].instructions
        expect(retBlockInstrs.any { it.opcode == DynamoOpcode.CONST_I64 && it.immLong == 42L }).toBe(true)
        expect(retBlockInstrs.last().opcode).toBe(DynamoOpcode.RETURN)
    }

    it("appliesAlgebraicIdentitiesPreservingDynamicValues") {
        val builder = DynamoIrBuilder(
            "algebraic",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val r0 = builder.allocReg(DynamoType.I64)
        val r1 = builder.allocReg(DynamoType.I64)
        val rAllOnes = builder.allocReg(DynamoType.I64)
        val rT1 = builder.allocReg(DynamoType.I64)
        val rT2 = builder.allocReg(DynamoType.I64)
        val rT3 = builder.allocReg(DynamoType.I64)
        val rT4 = builder.allocReg(DynamoType.I64)
        val rT5 = builder.allocReg(DynamoType.I64)
        val rT6 = builder.allocReg(DynamoType.I64)

        builder.loadParam(rX, 0)
        builder.constI64(r0, 0L)
        builder.constI64(r1, 1L)
        builder.constI64(rAllOnes, -1L)
        builder.addI64(rT1, rX, r0)
        builder.subI64(rT2, rT1, r0)
        builder.mulI64(rT3, rT2, r1)
        builder.andI64(rT4, rT3, rAllOnes)
        builder.orI64(rT5, rT4, r0)
        builder.xorI64(rT6, rT5, r0)
        builder.ret(rT6)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)

        val instrs = optimized.blocks[0].instructions
        expect(instrs.size).toBe(2)
        expect(instrs[0].opcode).toBe(DynamoOpcode.LOAD_PARAM)
        expect(instrs[1].opcode).toBe(DynamoOpcode.RETURN)
        expect(instrs[1].srcA).toBe(instrs[0].dst)
    }

    it("preservesDivisionByZeroAndCompactsTryRegions") {
        val builder = DynamoIrBuilder("div_zero_and_try", returnType = DynamoType.I64)
        val rA = builder.allocReg(DynamoType.I64)
        val rZero = builder.allocReg(DynamoType.I64)
        val rRes = builder.allocReg(DynamoType.I64)
        val rErr = builder.allocReg(DynamoType.Dynamic)
        val rFallback = builder.allocReg(DynamoType.I64)

        val entry = builder.createBlock("entry")
        val unreachable = builder.createBlock("unreachable")
        val catchBlock = builder.createBlock("catch")

        builder.switchToBlock(entry)
        builder.constI64(rA, 10L)
        builder.constI64(rZero, 0L)
        builder.divI64(rRes, rA, rZero)
        builder.ret(rRes)

        builder.switchToBlock(unreachable)
        builder.constI64(rFallback, 999L)
        builder.ret(rFallback)

        builder.switchToBlock(catchBlock)
        builder.catchException(rErr)
        builder.constI64(rFallback, -1L)
        builder.ret(rFallback)

        builder.addTryRegion(tryStartBlock = entry, tryEndBlock = entry, catchBlock = catchBlock, catchReg = rErr)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)

        expect(optimized.blocks.size).toBe(2)
        expect(optimized.blocks[0].instructions.any { it.opcode == DynamoOpcode.DIV_I64 }).toBe(true)
        expect(optimized.tryRegions.size).toBe(1)
        expect(optimized.tryRegions[0].tryStartBlock).toBe(0)
        expect(optimized.tryRegions[0].tryEndBlock).toBe(0)
        expect(optimized.tryRegions[0].catchBlock).toBe(1)
    }

    it("doesNotCsePostThrowTryConstantsIntoCatchHandler") {
        val builder = DynamoIrBuilder("gvn_try_catch_soundness", isGenerator = true, returnType = DynamoType.Dynamic)
        val rErr = builder.allocReg(DynamoType.Dynamic)
        val rThrown = builder.allocReg(DynamoType.Dynamic)
        val rYieldRes = builder.allocReg(DynamoType.Dynamic)
        val rTryStr = builder.allocReg(DynamoType.Str)
        val rCatchStr = builder.allocReg(DynamoType.Str)

        val tryBlock = builder.createBlock("try_entry")
        val catchBlock = builder.createBlock("try_catch")

        builder.switchToBlock(tryBlock)
        builder.constNull(rThrown)
        builder.yieldValue(rYieldRes, rThrown)
        builder.constStr(rTryStr, "fin")
        builder.ret(rTryStr)

        builder.switchToBlock(catchBlock)
        builder.catchException(rErr)
        builder.constStr(rCatchStr, "fin")
        builder.ret(rCatchStr)

        builder.addTryRegion(tryStartBlock = tryBlock, tryEndBlock = tryBlock, catchBlock = catchBlock, catchReg = rErr)

        val built = builder.build()
        val gvnOptimized = DynamoGvnCsePass().run(built)
        verifier.verify(gvnOptimized)

        val optimizedCatch = gvnOptimized.blocks.first { it.label == "try_catch" }
        expect(optimizedCatch.instructions.any { it.opcode == DynamoOpcode.CONST_STR }).toBe(true)
        expect(optimizedCatch.instructions.any { it.opcode == DynamoOpcode.MOVE && it.srcA == rTryStr }).toBe(false)
    }
}
