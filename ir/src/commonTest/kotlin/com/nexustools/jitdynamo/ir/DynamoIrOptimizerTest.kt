package com.nexustools.jitdynamo.ir

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DynamoIrOptimizerTest {
    private val verifier = DynamoIrVerifier()
    private val optimizer = DynamoIrOptimizer()

    @Test
    fun foldsConstantsPropagatesCopiesAndEliminatesDeadBranchesAndBlocks() {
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
        builder.mulI64(rDead, rCopy, rZero) // dead pure instruction
        builder.cmpI64(rCmp, rCopy, rA, DynamoCmpPredicate.GT) // 42 > 10 == true
        builder.branchIfTrue(rCmp, thenBlock, deadElseBlock)

        builder.switchToBlock(thenBlock)
        builder.ret(rCopy)

        builder.switchToBlock(deadElseBlock)
        builder.ret(rA)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)

        // deadElseBlock should be eliminated -> only 2 blocks remain with sequential IDs 0, 1.
        assertEquals(2, optimized.blocks.size)
        assertEquals(DynamoOpcode.JUMP, optimized.blocks[0].instructions.last().opcode)
        assertEquals(1, optimized.blocks[0].instructions.last().targetBlock)
        // Entry block should have folded/DCE'd all pure dead arithmetic down to just JUMP.
        assertEquals(1, optimized.blocks[0].instructions.size)
        // Return block should materialize constant 42 directly before RETURN.
        val retBlockInstrs = optimized.blocks[1].instructions
        assertTrue(retBlockInstrs.any { it.opcode == DynamoOpcode.CONST_I64 && it.immLong == 42L })
    }

    @Test
    fun appliesAlgebraicIdentitiesPreservingDynamicValues() {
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
        // All identity ops + copy chain should collapse to LOAD_PARAM rX -> RETURN rX.
        assertEquals(2, instrs.size)
        assertEquals(DynamoOpcode.LOAD_PARAM, instrs[0].opcode)
        assertEquals(DynamoOpcode.RETURN, instrs[1].opcode)
        assertEquals(instrs[0].dst, instrs[1].srcA)
    }

    @Test
    fun preservesDivisionByZeroAndCompactsTryRegions() {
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
        builder.divI64(rRes, rA, rZero) // must NOT be constant-folded away!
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

        assertEquals(2, optimized.blocks.size)
        assertTrue(optimized.blocks[0].instructions.any { it.opcode == DynamoOpcode.DIV_I64 })
        assertEquals(1, optimized.tryRegions.size)
        assertEquals(0, optimized.tryRegions[0].tryStartBlock)
        assertEquals(0, optimized.tryRegions[0].tryEndBlock)
        assertEquals(1, optimized.tryRegions[0].catchBlock)
    }
}
