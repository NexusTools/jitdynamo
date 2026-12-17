package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoIrOptimizerCoverageSuite = jestSuite("DynamoIrOptimizerCoverageTest") {
    val verifier = DynamoIrVerifier()
    val optimizer = DynamoOptimizationPipeline()

    it("foldsAllIntegerFloatConversionAndSwitchOperations") {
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
        builder.subI64(r3, r1, r2)
        builder.mulI64(r3, r3, r2)
        builder.divI64(r3, r3, r2)
        builder.remI64(r3, r3, r2)
        builder.negI64(r3, r3)
        builder.andI64(r3, r3, r2)
        builder.orI64(r3, r3, r2)
        builder.xorI64(r3, r3, r2)
        builder.constI64(rNeg1, -1L)
        builder.constI64(r4, 1L)
        builder.shlI64(r3, r4, r4)
        builder.shrI64(r3, r3, r4)
        builder.ushrI64(r3, r3, r4)
        builder.convI64ToF64(rF1, r4)
        builder.constF64(rF2, 3.0)
        builder.addF64(rF3, rF1, rF2)
        builder.subF64(rF3, rF3, rF1)
        builder.mulF64(rF3, rF3, rF2)
        builder.divF64(rF3, rF3, rF2)
        builder.remF64(rF3, rF3, rF2)
        builder.negF64(rF3, rF3)
        builder.cmpF64(rB, rF1, rF2, DynamoCmpPredicate.LT)
        builder.convF64ToI64(rSelf, rF2)
        builder.convI64ToI32(rSelf, rSelf)
        builder.move(rSelf, rSelf)
        builder.switchTable(r4, longArrayOf(1L, 2L), intArrayOf(bCase1, bCase2), bDef)

        builder.switchToBlock(bCase1)
        builder.branchIfFalse(rB, bDef, bCase2)

        builder.switchToBlock(bCase2)
        builder.constI64(r0, 0L)
        builder.addI64(r1, r0, rX)
        builder.mulI64(r1, r4, r1)
        builder.divI64(r1, r1, r4)
        builder.andI64(r1, rNeg1, r1)
        builder.orI64(r1, r0, r1)
        builder.xorI64(r1, r0, r1)
        builder.shlI64(r1, r1, r0)
        builder.shrI64(r1, r1, r0)
        builder.ushrI64(r1, r1, r0)
        builder.convI64ToF64(rF1, r1)
        builder.mulF64(rF1, rF1, rF1)
        builder.ret(rF1)

        builder.switchToBlock(bDef)
        builder.ret(rF2)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)
        expect(optimized.blocks.size <= 3).toBe(true)
    }

    it("optimizesModuleClassesEnumsTopInitAndSwitchDefaultAndTryFinally") {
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

        swBuilder.addTryRegion(bUnreachable, bUnreachable, bFinally)
        swBuilder.addTryRegion(b0, b0, bFinally, finallyBlock = bFinally)

        val fn = swBuilder.build().copy(isExported = true)
        val module = DynamoModule(
            name = "opt_mod",
            topLevelInit = fn,
            functions = listOf(fn),
            exports = listOf("sw_def"),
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
        expect(optFn.tryRegions.size).toBe(1)
        expect(optFn.tryRegions[0].tryStartBlock).toBe(0)
        expect(optFn.tryRegions[0].finallyBlock).toBe(optFn.tryRegions[0].catchBlock)

        val emptyFn = DynamoFunctionDecl("empty", "empty", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        expect(optimizer.optimizeFunction(emptyFn)).toEqual(emptyFn)
    }

    it("collapsesIdenticalBranchTargetsAndCopyChainsInCallArgs") {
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
        builder.subI64(rRes, rC, rC)
        builder.xorI64(rRes, rC, rC)
        builder.andI64(rRes, rC, rC)
        builder.orI64(rRes, rC, rC)
        builder.callDirect(rRes, "callee", intArrayOf(rC))
        builder.constBool(rFlag, false)
        builder.branchIfTrue(rFlag, b1, b1)

        builder.switchToBlock(b1)
        builder.ret(rRes)

        val optimized = optimizer.optimizeFunction(builder.build())
        verifier.verify(optimized)
        expect(optimized.blocks.size).toBe(1)
        expect(optimized.blocks[0].instructions.last().opcode).toBe(DynamoOpcode.RETURN)
        val callInstr = optimized.blocks[0].instructions.first { it.opcode == DynamoOpcode.CALL_DIRECT }
        expect(callInstr.argRegs[0]).toBe(rA)
    }
}
