package com.nexustools.jitdynamo.ir

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DynamoIrOptimizerCoverageTest {
    private val verifier = DynamoIrVerifier()
    private val optimizer = DynamoIrOptimizer()

    @Test
    fun foldsAllIntegerFloatConversionAndSwitchOperations() {
        val builder = DynamoIrBuilder(
            "fold_all",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.F64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val r0 = builder.allocReg(DynamoType.I64)
        val r1 = builder.allocReg(DynamoType.I64)
        val r2 = builder.allocReg(DynamoType.I64)
        val r3 = builder.allocReg(DynamoType.I64)
        val r4 = builder.allocReg(DynamoType.I64)
        val rNeg1 = builder.allocReg(DynamoType.I64)
        val rF1 = builder.allocReg(DynamoType.F64)
        val rF2 = builder.allocReg(DynamoType.F64)
        val rF3 = builder.allocReg(DynamoType.F64)
        val rB = builder.allocReg(DynamoType.Bool)
        val rSelf = builder.allocReg(DynamoType.I64)

        val bEntry = builder.createBlock("entry")
        val bCase1 = builder.createBlock("case1")
        val bCase2 = builder.createBlock("case2")
        val bDef = builder.createBlock("def")

        builder.switchToBlock(bEntry)
        builder.nop()
        builder.loadParam(rX, 0)
        builder.constI32(r0, 10)
        builder.convI32ToI64(r1, r0)
        builder.constI64(r2, 4L)
        builder.subI64(r3, r1, r2) // 6
        builder.mulI64(r3, r3, r2) // 24
        builder.divI64(r3, r3, r2) // 6
        builder.remI64(r3, r3, r2) // 2
        builder.negI64(r3, r3) // -2
        builder.andI64(r3, r3, r2) // -2 and 4 == 4
        builder.orI64(r3, r3, r2) // 4
        builder.xorI64(r3, r3, r2) // 0
        builder.constI64(rNeg1, -1L)
        builder.constI64(r4, 1L)
        builder.shlI64(r3, r4, r4) // 2
        builder.shrI64(r3, r3, r4) // 1
        builder.ushrI64(r3, r3, r4) // 0
        builder.convI64ToF64(rF1, r4) // 1.0
        builder.constF64(rF2, 3.0)
        builder.addF64(rF3, rF1, rF2) // 4.0
        builder.subF64(rF3, rF3, rF1) // 3.0
        builder.mulF64(rF3, rF3, rF2) // 9.0
        builder.divF64(rF3, rF3, rF2) // 3.0
        builder.remF64(rF3, rF3, rF2) // 0.0
        builder.negF64(rF3, rF3) // -0.0
        builder.cmpF64(rB, rF1, rF2, DynamoCmpPredicate.LT) // true
        builder.convF64ToI64(rSelf, rF2) // 3
        builder.convI64ToI32(rSelf, rSelf) // 3
        builder.move(rSelf, rSelf) // self-move -> NOP
        builder.switchTable(r4, longArrayOf(1L, 2L), intArrayOf(bCase1, bCase2), bDef)

        builder.switchToBlock(bCase1)
        builder.branchIfFalse(rB, bDef, bCase2) // rB is constant true -> jump bCase2

        builder.switchToBlock(bCase2)
        // Test algebraic identities on dynamic param rX
        builder.constI64(r0, 0L)
        builder.addI64(r1, r0, rX) // 0 + x -> x
        builder.mulI64(r1, r4, r1) // 1 * x -> x
        builder.divI64(r1, r1, r4) // x / 1 -> x
        builder.andI64(r1, rNeg1, r1) // -1 and x -> x
        builder.orI64(r1, r0, r1) // 0 or x -> x
        builder.xorI64(r1, r0, r1) // 0 xor x -> x
        builder.shlI64(r1, r1, r0) // x << 0 -> x
        builder.shrI64(r1, r1, r0) // x >> 0 -> x
        builder.ushrI64(r1, r1, r0) // x >>> 0 -> x
        builder.convI64ToF64(rF1, r1)
        builder.mulF64(rF1, rF1, rF1)
        builder.ret(rF1)

        builder.switchToBlock(bDef)
        builder.ret(rF2)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)
        // bEntry -> bCase1 -> bCase2 (bDef is unreachable and pruned, bCase1 folded to JUMP)
        assertTrue(optimized.blocks.size <= 3)
    }

    @Test
    fun optimizesModuleClassesEnumsTopInitAndSwitchDefaultAndTryFinally() {
        val swBuilder = DynamoIrBuilder("sw_def", returnType = DynamoType.I64)
        val rS = swBuilder.allocReg(DynamoType.I64)
        val rErr = swBuilder.allocReg(DynamoType.Dynamic)
        val b0 = swBuilder.createBlock("b0")
        val bUnreachable = swBuilder.createBlock("unreachable")
        val bCase = swBuilder.createBlock("case")
        val bDef = swBuilder.createBlock("def")
        val bFinally = swBuilder.createBlock("finally")

        swBuilder.switchToBlock(b0)
        swBuilder.constI64(rS, 99L)
        swBuilder.switchTable(rS, longArrayOf(1L), intArrayOf(bCase), bDef)

        swBuilder.switchToBlock(bUnreachable)
        swBuilder.ret(rS)

        swBuilder.switchToBlock(bCase)
        swBuilder.ret(rS)

        swBuilder.switchToBlock(bDef)
        swBuilder.constI64(rS, 5L)
        swBuilder.ret(rS)

        swBuilder.switchToBlock(bFinally)
        swBuilder.catchException(rErr)
        swBuilder.ret(rS)

        // Try region on unreachable block should be dropped; try region on b0 with finally should be remapped.
        swBuilder.addTryRegion(bUnreachable, bUnreachable, bFinally)
        swBuilder.addTryRegion(b0, b0, bFinally, finallyBlock = bFinally)

        val fn = swBuilder.build()
        val module = DynamoModule(
            name = "opt_mod",
            topLevelInit = fn,
            functions = listOf(fn),
            classes = listOf(
                DynamoClassDecl(
                    name = "C",
                    constructors = listOf(DynamoConstructorDecl(function = fn)),
                    methods = listOf(DynamoMethodDecl("m", function = fn)),
                    staticMethods = listOf(DynamoMethodDecl("sm", function = fn))
                )
            ),
            enums = listOf(
                DynamoEnumDecl(
                    name = "E",
                    methods = listOf(DynamoMethodDecl("em", function = fn)),
                    staticMethods = listOf(DynamoMethodDecl("esm", function = fn))
                )
            )
        )

        val optMod = optimizer.optimizeModule(module)
        verifier.verifyModule(optMod)
        val optFn = optMod.functions[0]
        assertEquals(1, optFn.tryRegions.size)
        assertEquals(0, optFn.tryRegions[0].tryStartBlock)
        assertEquals(optFn.tryRegions[0].catchBlock, optFn.tryRegions[0].finallyBlock)

        // Empty function edge case
        val emptyFn = DynamoFunctionDecl("empty", "empty", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        assertEquals(emptyFn, optimizer.optimizeFunction(emptyFn))
    }

    @Test
    fun collapsesIdenticalBranchTargetsAndCopyChainsInCallArgs() {
        val builder = DynamoIrBuilder("branch_same", returnType = DynamoType.I64)
        val rA = builder.allocReg(DynamoType.I64)
        val rB = builder.allocReg(DynamoType.I64)
        val rC = builder.allocReg(DynamoType.I64)
        val rZero = builder.allocReg(DynamoType.I64)
        val rRes = builder.allocReg(DynamoType.I64)
        val rFlag = builder.allocReg(DynamoType.Bool)

        val b0 = builder.createBlock("b0")
        val b1 = builder.createBlock("b1")

        builder.switchToBlock(b0)
        builder.constI64(rZero, 0L)
        builder.loadParam(rA, 0)
        builder.move(rB, rA)
        builder.move(rC, rB)
        builder.subI64(rRes, rC, rC) // x - x -> 0
        builder.xorI64(rRes, rC, rC) // x xor x -> 0
        builder.andI64(rRes, rC, rC) // x and x -> x
        builder.orI64(rRes, rC, rC) // x or x -> x
        builder.callDirect(rRes, "callee", intArrayOf(rC))
        builder.constBool(rFlag, false)
        builder.branchIfTrue(rFlag, b1, b1) // same target -> JUMP b1

        builder.switchToBlock(b1)
        builder.ret(rRes)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)
        assertEquals(DynamoOpcode.JUMP, optimized.blocks[0].instructions.last().opcode)
        val callInstr = optimized.blocks[0].instructions.first { it.opcode == DynamoOpcode.CALL_DIRECT }
        assertEquals(rA, callInstr.argRegs[0])
    }
}
