package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoCfgDomTree
import com.nexustools.jitdynamo.ir.opt.isPureValueOp
import com.nexustools.jitdynamo.ir.opt.remapBlockTargets
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val irModelCfgVerifierCoverageTestSuite = jestSuite("IrModelCfgVerifierCoverageTest") {
    val verifier = DynamoIrVerifier()

    it("exercisesCfgStructurerWhileHeaderChecksLoopBreaksIfSwitchAndTryValidation") {
        val structurer = DynamoCfgStructurer()

        // 1. Empty function & generator -> null
        expect(structurer.tryStructure(DynamoFunctionDecl("empty", "empty", blocks = emptyList(), registerCount = 0, registerTypes = emptyList()))).toBeNull()
        val genFn = DynamoIrBuilder("gen", isGenerator = true, returnType = DynamoType.Void).apply {
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            yieldValue(r, r)
            retVoid()
        }.build()
        expect(structurer.tryStructure(genFn)).toBeNull()

        // 2. While header with empty body before BRANCH_IF_TRUE (inlineCondCheck = true) + getter assertions
        val emptyHeaderWhile = DynamoIrBuilder("while_empty_hdr", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.Void).apply {
            val rC = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            jump(bHdr)

            switchToBlock(bHdr)
            branchIfTrue(rC, bBody, bExit)

            switchToBlock(bBody)
            nop()
            jump(bHdr)

            switchToBlock(bExit)
            retVoid()
        }.build()
        val structuredEmptyHdr = structurer.tryStructure(emptyHeaderWhile) as DynamoCfgStructurer.CfgNode.Seq
        val wNode = structuredEmptyHdr.nodes.first { it is DynamoCfgStructurer.CfgNode.While } as DynamoCfgStructurer.CfgNode.While
        expect(wNode.inlineCondCheck).toBe(true)

        // 3. While header where condition register is read outside header -> inlineCondCheck = false,
        //    and non-CMP opcode in header -> inlineCondCheck = false, and wrong dst -> inlineCondCheck = false
        val readOutsideWhile = DynamoIrBuilder("while_read_out", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rN = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            jump(bHdr)

            switchToBlock(bHdr)
            nop()
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.GT)
            branchIfFalse(rCond, bExit, bBody)

            switchToBlock(bBody)
            move(rN, rZero)
            jump(bHdr)

            switchToBlock(bExit)
            box(rN, rCond) // reads rCond outside header!
            ret(rN)
        }.build()
        val seqOutside = structurer.tryStructure(readOutsideWhile) as DynamoCfgStructurer.CfgNode.Seq
        val wOutside = seqOutside.nodes.first { it is DynamoCfgStructurer.CfgNode.While } as DynamoCfgStructurer.CfgNode.While
        expect(wOutside.inlineCondCheck).toBe(false)

        val nonCmpHeaderWhile = DynamoIrBuilder("while_non_cmp", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.Void).apply {
            val rN = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rOne, 1L)
            jump(bHdr)

            switchToBlock(bHdr)
            subI64(rN, rN, rOne)
            branchIfTrue(rN, bBody, bExit)

            switchToBlock(bBody)
            jump(bHdr)

            switchToBlock(bExit)
            retVoid()
        }.build()
        val seqNonCmp = structurer.tryStructure(nonCmpHeaderWhile) as DynamoCfgStructurer.CfgNode.Seq
        val wNonCmp = seqNonCmp.nodes.first { it is DynamoCfgStructurer.CfgNode.While } as DynamoCfgStructurer.CfgNode.While
        expect(wNonCmp.inlineCondCheck).toBe(false)

        val wrongDstHeaderWhile = DynamoIrBuilder("while_wrong_dst", params = listOf(DynamoParamDecl("n", DynamoType.I64)), returnType = DynamoType.Void).apply {
            val rN = allocReg(DynamoType.I64)
            val rOther = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constBool(rOther, false)
            jump(bHdr)

            switchToBlock(bHdr)
            cmpI64(rOther, rN, rN, DynamoCmpPredicate.EQ)
            branchIfTrue(rN, bBody, bExit)

            switchToBlock(bBody)
            jump(bHdr)

            switchToBlock(bExit)
            retVoid()
        }.build()
        val seqWrongDst = structurer.tryStructure(wrongDstHeaderWhile) as DynamoCfgStructurer.CfgNode.Seq
        val wWrongDst = seqWrongDst.nodes.first { it is DynamoCfgStructurer.CfgNode.While } as DynamoCfgStructurer.CfgNode.While
        expect(wWrongDst.inlineCondCheck).toBe(false)

        // 4. General Loop (JUMP header) with Switch + Try + If containing Break (exercises containsBreak across all CfgNode types)
        val loopWithBreakAndSwitch = DynamoIrBuilder("loop_break_switch", params = listOf(DynamoParamDecl("x", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rX = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rErr = allocReg(DynamoType.Dynamic)
            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bSwDef = createBlock("sw_def")
            val bTry = createBlock("try_b")
            val bCatch = createBlock("catch_b")
            val bFin = createBlock("fin_b")
            val bAfterTry = createBlock("after_try")
            val bContinueJoin = createBlock("cont_join")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rX, 0)
            jump(bLoop)

            switchToBlock(bLoop)
            switchTable(rX, longArrayOf(1L, 2L), intArrayOf(bExit, bContinueJoin), bSwDef)

            switchToBlock(bSwDef)
            jump(bTry)

            switchToBlock(bTry)
            constI64(rX, 2L)
            jump(bFin)

            switchToBlock(bCatch)
            catchException(rErr)
            jump(bFin)

            switchToBlock(bFin)
            nop()
            jump(bAfterTry)

            switchToBlock(bAfterTry)
            cmpI64(rCond, rX, rX, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bContinueJoin, bExit)

            switchToBlock(bContinueJoin)
            jump(bLoop)

            switchToBlock(bExit)
            ret(rX)

            addTryRegion(bTry, bTry, catchBlock = bCatch, finallyBlock = bFin, catchReg = rErr)
        }.build()
        val seqLoop = structurer.tryStructure(loopWithBreakAndSwitch) as DynamoCfgStructurer.CfgNode.Seq
        val loopNode = seqLoop.nodes.first { it is DynamoCfgStructurer.CfgNode.Loop } as DynamoCfgStructurer.CfgNode.Loop
        expect(loopNode.headerBlockId).toBe(1)
        expect(loopNode.hasBreakExit).toBe(true)

        // 5. Infinite Loop (no exit -> hasBreakExit = false)
        val infiniteLoop = DynamoIrBuilder("inf_loop", returnType = DynamoType.Void).apply {
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            switchToBlock(bEntry)
            jump(bHdr)
            switchToBlock(bHdr)
            nop()
            jump(bHdr)
        }.build()
        val infStructured = structurer.tryStructure(infiniteLoop)!!
        val infNode = when (infStructured) {
            is DynamoCfgStructurer.CfgNode.Loop -> infStructured
            is DynamoCfgStructurer.CfgNode.Seq -> infStructured.nodes.first { it is DynamoCfgStructurer.CfgNode.Loop } as DynamoCfgStructurer.CfgNode.Loop
            else -> throw AssertionError("Expected Loop or Seq for inf_loop, got $infStructured")
        }
        expect(infNode.hasBreakExit).toBe(false)

        // 6. If with t == merge (invert = true, elseNode = null), t == f, and merge == null (both arms return)
        val invertIf = DynamoIrBuilder("invert_if", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bFalseOnly = createBlock("false_only")
            val bMerge = createBlock("merge")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            constI64(rOut, 1L)
            branchIfTrue(rC, bMerge, bFalseOnly)

            switchToBlock(bFalseOnly)
            constI64(rOut, 2L)
            jump(bMerge)

            switchToBlock(bMerge)
            ret(rOut)
        }.build()
        val invSeq = structurer.tryStructure(invertIf) as DynamoCfgStructurer.CfgNode.Seq
        val ifInv = invSeq.nodes.first { it is DynamoCfgStructurer.CfgNode.If } as DynamoCfgStructurer.CfgNode.If
        expect(ifInv.condBlockId).toBe(0)
        expect(ifInv.invert).toBe(true)
        expect(ifInv.elseNode).toBeNull()

        val sameBranchTargets = DynamoIrBuilder("same_branch", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.Void).apply {
            val rC = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bNext = createBlock("next")
            switchToBlock(bEntry)
            loadParam(rC, 0)
            branchIfTrue(rC, bNext, bNext)
            switchToBlock(bNext)
            retVoid()
        }.build()
        expect(structurer.tryStructure(sameBranchTargets) != null).toBe(true)

        val bothReturnIf = DynamoIrBuilder("both_ret_if", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rA = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bT = createBlock("t")
            val bF = createBlock("f")
            switchToBlock(bEntry)
            loadParam(rC, 0)
            constI64(rA, 1L)
            branchIfTrue(rC, bT, bF)
            switchToBlock(bT)
            ret(rA)
            switchToBlock(bF)
            ret(rA)
        }.build()
        val brSeq = structurer.tryStructure(bothReturnIf) as DynamoCfgStructurer.CfgNode.Seq
        val brIf = brSeq.nodes.first { it is DynamoCfgStructurer.CfgNode.If } as DynamoCfgStructurer.CfgNode.If
        expect(brIf.elseNode != null).toBe(true)

        // 7. Switch where arm == merge (empty fallthrough arm) and switch where default == merge (defNode = null)
        val switchArmAtMerge = DynamoIrBuilder("sw_arm_merge", params = listOf(DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rK = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bArm1 = createBlock("arm1")
            val bDef = createBlock("def")
            val bMerge = createBlock("merge")
            switchToBlock(bEntry)
            loadParam(rK, 0)
            constI64(rOut, 0L)
            switchTable(rK, longArrayOf(1L, 2L), intArrayOf(bArm1, bMerge), bDef)
            switchToBlock(bArm1)
            constI64(rOut, 10L)
            jump(bMerge)
            switchToBlock(bDef)
            constI64(rOut, 20L)
            jump(bMerge)
            switchToBlock(bMerge)
            ret(rOut)
        }.build()
        val swSeq = structurer.tryStructure(switchArmAtMerge) as DynamoCfgStructurer.CfgNode.Seq
        val swNode = swSeq.nodes.first { it is DynamoCfgStructurer.CfgNode.Switch } as DynamoCfgStructurer.CfgNode.Switch
        expect(swNode.defaultNode != null).toBe(true)
        expect(swNode.arms.any { it.node == DynamoCfgStructurer.CfgNode.Seq(emptyList()) }).toBe(true)

        val switchDefaultAtMerge = DynamoIrBuilder("sw_def_merge", params = listOf(DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rK = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bArm1 = createBlock("arm1")
            val bMerge = createBlock("merge")
            switchToBlock(bEntry)
            loadParam(rK, 0)
            constI64(rOut, 0L)
            switchTable(rK, longArrayOf(1L), intArrayOf(bArm1), bMerge)
            switchToBlock(bArm1)
            constI64(rOut, 10L)
            jump(bMerge)
            switchToBlock(bMerge)
            ret(rOut)
        }.build()
        val swDefSeq = structurer.tryStructure(switchDefaultAtMerge) as DynamoCfgStructurer.CfgNode.Seq
        val swDefNode = swDefSeq.nodes.first { it is DynamoCfgStructurer.CfgNode.Switch } as DynamoCfgStructurer.CfgNode.Switch
        expect(swDefNode.defaultNode).toBeNull()

        val switchAllRet = DynamoIrBuilder("sw_all_ret", params = listOf(DynamoParamDecl("k", DynamoType.I64)), returnType = DynamoType.I64).apply {
            val rK = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bA = createBlock("a")
            val bD = createBlock("d")
            switchToBlock(bEntry)
            loadParam(rK, 0)
            switchTable(rK, longArrayOf(1L), intArrayOf(bA), bD)
            switchToBlock(bA)
            ret(rK)
            switchToBlock(bD)
            ret(rK)
        }.build()
        expect(structurer.tryStructure(switchAllRet) != null).toBe(true)

        // 8. Nested try sharing tryStartBlock + catch flowing to afterTry + Try node getters
        val nestedSameStartTry = DynamoIrBuilder("nested_try_start", returnType = DynamoType.I64).apply {
            val rOut = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val bOuterTry = createBlock("t0")
            val bInnerEnd = createBlock("t1")
            val bInnerCatch = createBlock("c_inner")
            val bOuterCatch = createBlock("c_outer")
            val bAfter = createBlock("after")

            switchToBlock(bOuterTry)
            constI64(rOut, 1L)
            jump(bInnerEnd)

            switchToBlock(bInnerEnd)
            jump(bAfter)

            switchToBlock(bInnerCatch)
            catchException(rErr)
            constI64(rOut, 2L)
            jump(bAfter)

            switchToBlock(bOuterCatch)
            catchException(rErr)
            constI64(rOut, 3L)
            jump(bAfter)

            switchToBlock(bAfter)
            ret(rOut)

            addTryRegion(bOuterTry, bInnerEnd, catchBlock = bOuterCatch, catchReg = rErr)
            addTryRegion(bOuterTry, bOuterTry, catchBlock = bInnerCatch, catchReg = rErr)
        }.build()
        val tryStruct = structurer.tryStructure(nestedSameStartTry) as DynamoCfgStructurer.CfgNode.Seq
        val outerTryNode = tryStruct.nodes.first { it is DynamoCfgStructurer.CfgNode.Try } as DynamoCfgStructurer.CfgNode.Try
        expect(outerTryNode.tryStartBlock).toBe(0)
        expect(outerTryNode.tryEndBlock).toBe(1)
        expect(outerTryNode.finallyBlock).toBe(-1)
        expect(outerTryNode.catches[0].catchBlock).toBe(3)

        // 9. Failure cases returning null: bad tryRegions, overlapping try, normal pred to catch,
        //    multi-exit loop, negative branch target, missing terminator, non-structured terminator, shared non-loop block
        val baseBlock = DynamoBasicBlock(0, "b0", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
        expect(structurer.tryStructure(DynamoFunctionDecl("bad_try_start", "bad", blocks = listOf(baseBlock), registerCount = 0, registerTypes = emptyList(), tryRegions = listOf(DynamoTryRegion(99, 99, 0))))).toBeNull()
        expect(structurer.tryStructure(DynamoFunctionDecl("bad_try_catch", "bad", blocks = listOf(baseBlock), registerCount = 0, registerTypes = emptyList(), tryRegions = listOf(DynamoTryRegion(0, 0, 99))))).toBeNull()
        expect(structurer.tryStructure(DynamoFunctionDecl("bad_try_fin", "bad", blocks = listOf(baseBlock), registerCount = 0, registerTypes = emptyList(), tryRegions = listOf(DynamoTryRegion(0, 0, 0, finallyBlock = 99))))).toBeNull()
        expect(structurer.tryStructure(DynamoFunctionDecl("bad_try_conflicting_fin", "bad", blocks = listOf(baseBlock, baseBlock.copy(id = 1), baseBlock.copy(id = 2)), registerCount = 0, registerTypes = emptyList(), tryRegions = listOf(DynamoTryRegion(0, 0, 1, finallyBlock = 2), DynamoTryRegion(0, 0, 1, finallyBlock = -1))))).toBeNull()
        expect(structurer.tryStructure(DynamoFunctionDecl("bad_catch_in_try", "bad", blocks = listOf(baseBlock, baseBlock.copy(id = 1)), registerCount = 0, registerTypes = emptyList(), tryRegions = listOf(DynamoTryRegion(0, 1, 1))))).toBeNull()
        expect(structurer.tryStructure(DynamoFunctionDecl("bad_fin_in_try", "bad", blocks = listOf(baseBlock, baseBlock.copy(id = 1), baseBlock.copy(id = 2)), registerCount = 0, registerTypes = emptyList(), tryRegions = listOf(DynamoTryRegion(0, 1, 2, finallyBlock = 1))))).toBeNull()

        val catchWithPred = DynamoIrBuilder("catch_pred", returnType = DynamoType.Void).apply {
            val rErr = allocReg(DynamoType.Dynamic)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            switchToBlock(b0)
            jump(b1)
            switchToBlock(b1)
            retVoid()
            addTryRegion(b0, b0, catchBlock = b1, catchReg = rErr)
        }.build()
        expect(structurer.tryStructure(catchWithPred)).toBeNull()

        val overlapTry = DynamoIrBuilder("overlap_try", returnType = DynamoType.Void).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bC1 = createBlock("c1")
            val bC2 = createBlock("c2")
            switchToBlock(b0)
            jump(b1)
            switchToBlock(b1)
            jump(b2)
            switchToBlock(b2)
            retVoid()
            switchToBlock(bC1)
            retVoid()
            switchToBlock(bC2)
            retVoid()
            addTryRegion(b0, b1, catchBlock = bC1)
            addTryRegion(b1, b2, catchBlock = bC2)
        }.build()
        expect(structurer.tryStructure(overlapTry)).toBeNull()

        val multiExitLoop = DynamoIrBuilder("multi_exit_loop", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.Void).apply {
            val rC = allocReg(DynamoType.Bool)
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            switchToBlock(b0)
            loadParam(rC, 0)
            jump(b1)
            switchToBlock(b1)
            branchIfTrue(rC, b2, b3) // exit 1 -> b3
            switchToBlock(b2)
            branchIfTrue(rC, b1, b0) // exit 2 -> b0 (also irreducible or multi-exit)
            switchToBlock(b3)
            retVoid()
        }.build()
        expect(structurer.tryStructure(multiExitLoop)).toBeNull()

        val negBranchFn = DynamoFunctionDecl(
            id = "neg_branch", name = "neg_branch",
            blocks = listOf(DynamoBasicBlock(0, "b0", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 0, falseBlock = -1)))),
            registerCount = 1, registerTypes = listOf(DynamoType.Bool)
        )
        expect(structurer.tryStructure(negBranchFn)).toBeNull()

        val noTermFn = DynamoFunctionDecl("no_term", "no_term", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(DynamoInstruction(DynamoOpcode.NOP)))), registerCount = 0, registerTypes = emptyList())
        expect(structurer.tryStructure(noTermFn)).toBeNull()
    }

    it("exercisesDomTreeMultiBlockLoopLinearScanSpillsAndIrVerifierErrors") {
        // 1. DynamoCfgDomTree: multi-block loop body bitset, unreachable block dominates = false, GUARD_TYPE remap, STR_CONCAT_N isPureValueOp
        val multiLoopFn = DynamoIrBuilder("dom_loop", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.Void).apply {
            val rC = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bExit = createBlock("exit")
            val bDead = createBlock("dead")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            jump(bHdr)

            switchToBlock(bHdr)
            branchIfTrue(rC, b1, bExit)

            switchToBlock(b1)
            jump(b2)

            switchToBlock(b2)
            jump(bHdr)

            switchToBlock(bExit)
            retVoid()

            switchToBlock(bDead)
            retVoid()
        }.build()
        val domTree = DynamoCfgDomTree(multiLoopFn)
        expect(domTree.dominates(0, 5)).toBe(false)
        expect(domTree.dominates(-1, 0)).toBe(false)
        val loops = domTree.computeNaturalLoops(multiLoopFn)
        expect(loops.size).toBe(1)
        expect(loops[0].body.size).toBe(3)

        val guardInstr = DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = 0, srcA = 0, targetBlock = 1, falseBlock = 2, typeArg = DynamoType.I64)
        val remappedGuard = guardInstr.remapBlockTargets(intArrayOf(0, 3, 4))
        expect(remappedGuard.targetBlock).toBe(3)
        expect(remappedGuard.falseBlock).toBe(4)
        val inlineGuard = DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = 0, srcA = 0, targetBlock = -1, falseBlock = -1, typeArg = DynamoType.I64)
        expect(inlineGuard.remapBlockTargets(intArrayOf(0))).toBe(inlineGuard)
        expect(DynamoOpcode.STR_CONCAT_N.isPureValueOp()).toBe(true)

        // 2. DynamoLinearScanAllocator: invalid config guards, free-reg sorted return, spilling, spillSlotOrNull, LiveInterval tie-break
        expect { DynamoLinearScanAllocator(maxIntGprs = -1) }.toThrow(IllegalArgumentException::class)
        expect { DynamoLinearScanAllocator(maxFpRegs = -1) }.toThrow(IllegalArgumentException::class)
        expect { DynamoLinearScanAllocator(maxObjRefs = -1) }.toThrow(IllegalArgumentException::class)

        val spillFn = DynamoIrBuilder("spill_fn", returnType = DynamoType.I64).apply {
            val r0 = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val r2 = allocReg(DynamoType.I64)
            val r3 = allocReg(DynamoType.I64)
            constI64(r0, 1L)
            constI64(r1, 2L)
            constI64(r2, 3L)
            addI64(r3, r0, r1)
            addI64(r3, r3, r2)
            addI64(r3, r3, r0)
            ret(r3)
        }.build()
        val alloc = DynamoLinearScanAllocator(maxIntGprs = 2).allocate(spillFn)
        expect(alloc.spillSlotCount > 0).toBe(true)
        val spilledReg = alloc.virtualToSpillSlot.keys.first()
        expect(alloc.spillSlotOrNull(spilledReg)).toBe(alloc.virtualToSpillSlot[spilledReg])
        expect(alloc.spillSlotOrNull(999)).toBeNull()

        val ivA = DynamoLiveInterval(virtualReg = 1, registerClass = DynamoRegisterClass.INT_GPR, startPos = 0, endPos = 5)
        val ivB = DynamoLiveInterval(virtualReg = 2, registerClass = DynamoRegisterClass.INT_GPR, startPos = 0, endPos = 5)
        expect(ivA.compareTo(ivB) < 0).toBe(true)

        // 3. DynamoIrVerifier negative branches + DynamoIrBuilder negative checks & helpers
        val badIcFn = DynamoFunctionDecl(
            id = "bad_ic", name = "bad_ic",
            blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = 0, srcA = 0, icSlot = 0, symbolIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))),
            registerCount = 1, registerTypes = listOf(DynamoType.Dynamic),
            constantPool = DynamoConstantPool(symbols = arrayOf("x")),
            icSlotNames = emptyList()
        )
        expect { verifier.verify(badIcFn) }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_sym", "bad_sym", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.GET_FIELD, dst = 0, srcA = 0, symbolIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.Dynamic)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_int", "bad_const_int", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.CONST_I64, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.I64)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_dbl", "bad_const_dbl", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.CONST_F64, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.F64)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_str", "bad_const_str", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.CONST_STR, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.Str)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_bytes", "bad_const_bytes", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.CONST_BYTES, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.Dynamic)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_rx", "bad_const_rx", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_REGEX, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.Dynamic)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_fmt", "bad_const_fmt", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.LOAD_FORMAT_TEMPLATE, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.Dynamic)))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("bad_const_art", "bad_const_art", blocks = listOf(DynamoBasicBlock(0, "b0", listOf(
                DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = 0, constIndex = 0),
                DynamoInstruction(DynamoOpcode.RETURN_VOID)
            ))), registerCount = 1, registerTypes = listOf(DynamoType.Dynamic)))
        }.toThrow(DynamoIrVerificationException::class)

        val builder = DynamoIrBuilder("b_checks")
        builder.createBlock("b0")
        val r0 = builder.allocReg(DynamoType.Dynamic)
        val r1 = builder.allocReg(DynamoType.Dynamic)
        expect(builder.blockHasTerminator(0)).toBe(false)
        expect { builder.blockHasTerminator(99) }.toThrow(IllegalArgumentException::class)
        expect { builder.switchToBlock(99) }.toThrow(IllegalArgumentException::class)
        expect { builder.regType(99) }.toThrow(IllegalArgumentException::class)
        expect { builder.blockHasTerminator(-1) }.toThrow(IllegalArgumentException::class)
        builder.box(r1, r0)
        builder.construct(r1, r0)
        builder.retVoid()
        expect(builder.blockHasTerminator()).toBe(true)

        // 4. Data class equals / hashCode / fields across IR model classes
        val art1 = DynamoPrecompiledArtifactDescriptor("k", "id1", mapOf("a" to 1), byteArrayOf(1, 2))
        val art2 = DynamoPrecompiledArtifactDescriptor("k", "id2", mapOf("a" to 1), byteArrayOf(1, 2))
        expect(art1.equals("not_art")).toBe(false)
        expect(art1 == art2).toBe(false)

        val pool1 = DynamoConstantPool(
            ints = longArrayOf(1L),
            doubles = doubleArrayOf(1.5),
            strings = arrayOf("s"),
            symbols = arrayOf("sym"),
            byteBlobs = arrayOf(byteArrayOf(3)),
            regexDescriptors = arrayOf(DynamoRegexDescriptor("a", "")),
            formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s"))
        )
        expect(pool1.equals("not_pool")).toBe(false)
        expect(pool1 == DynamoConstantPool(ints = longArrayOf(1L), doubles = doubleArrayOf(2.5), strings = arrayOf("s"), symbols = arrayOf("sym"), byteBlobs = arrayOf(byteArrayOf(3)), regexDescriptors = arrayOf(DynamoRegexDescriptor("a", "")), formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")))).toBe(false)
        expect(pool1 == DynamoConstantPool(ints = longArrayOf(1L), doubles = doubleArrayOf(1.5), strings = arrayOf("x"), symbols = arrayOf("sym"), byteBlobs = arrayOf(byteArrayOf(3)), regexDescriptors = arrayOf(DynamoRegexDescriptor("a", "")), formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")))).toBe(false)
        expect(pool1 == DynamoConstantPool(ints = longArrayOf(1L), doubles = doubleArrayOf(1.5), strings = arrayOf("s"), symbols = arrayOf("y"), byteBlobs = arrayOf(byteArrayOf(3)), regexDescriptors = arrayOf(DynamoRegexDescriptor("a", "")), formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")))).toBe(false)
        expect(pool1 == DynamoConstantPool(ints = longArrayOf(1L), doubles = doubleArrayOf(1.5), strings = arrayOf("s"), symbols = arrayOf("sym"), byteBlobs = emptyArray(), regexDescriptors = arrayOf(DynamoRegexDescriptor("a", "")), formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")))).toBe(false)
        expect(pool1 == DynamoConstantPool(ints = longArrayOf(1L), doubles = doubleArrayOf(1.5), strings = arrayOf("s"), symbols = arrayOf("sym"), byteBlobs = arrayOf(byteArrayOf(3)), regexDescriptors = emptyArray(), formatTemplates = arrayOf(DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s")))).toBe(false)
        expect(pool1 == DynamoConstantPool(ints = longArrayOf(1L), doubles = doubleArrayOf(1.5), strings = arrayOf("s"), symbols = arrayOf("sym"), byteBlobs = arrayOf(byteArrayOf(3)), regexDescriptors = arrayOf(DynamoRegexDescriptor("a", "")), formatTemplates = emptyArray())).toBe(false)

        val mod1 = DynamoModule("m1", byteBlobs = listOf(byteArrayOf(1, 2)))
        val mod2 = DynamoModule("m1", byteBlobs = listOf(byteArrayOf(1, 3)))
        expect(mod1.equals("not_mod")).toBe(false)
        expect(mod1 == mod2).toBe(false)
        expect(mod1.hashCode() != mod2.hashCode()).toBe(true)
        val initDecl = DynamoFunctionDecl("init_f", "init_f", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        val mod3 = mod1.copy(
            topLevelInit = initDecl,
            sourceLanguage = "js",
            moduleFormat = "esm",
            reflectionMetadata = DynamoReflectionMetadata(originalName = "m1"),
            defaultHooksFactoryFqn = "Hooks"
        )
        expect(mod3 == mod1).toBe(false)
        expect(mod3.hashCode() != mod1.hashCode()).toBe(true)

        val fnA = DynamoFunctionDecl("f", "f", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        val fnB = fnA.copy(
            reflection = DynamoReflectionMetadata(originalName = "f"),
            frameDescriptor = DynamoStackFrameDescriptor(canonicalId = "f", originalFunctionName = "f", originalNamespace = "ns")
        )
        expect(fnA == fnB).toBe(false)
        expect(fnA.hashCode() != fnB.hashCode()).toBe(true)

        val cacheEntry = DynamoFileIrCacheEntry("/a.js", "hash", mtimeMs = 1L, byteLength = 2L, stage1IrModule = mod1, declaredSymbols = setOf("f"), dependencyPaths = setOf("/b.js"))
        expect(cacheEntry.mtimeMs).toBe(1L)
        expect(cacheEntry.byteLength).toBe(2L)
        expect(cacheEntry.declaredSymbols).toEqual(setOf("f"))
        expect(cacheEntry.dependencyPaths).toEqual(setOf("/b.js"))

        val ex = DynamoIrVerificationException("msg")
        expect(ex.functionId).toBeNull()
        expect(ex.blockId).toBeNull()
        expect(ex.instructionIndex).toBeNull()
        expect(ex.message).toBe("msg")
    }

    it("exercisesCfgStructurerIfThenOnlyTryExitMergeAndFailurePaths") {
        val structurer = DynamoCfgStructurer()

        // 1. If with f == merge (invert = false, elseNode = null)
        val thenOnlyIf = DynamoIrBuilder("then_only_if", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I64)
            val bEntry = createBlock("entry")
            val bThen = createBlock("then_only")
            val bMerge = createBlock("merge")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            constI64(rOut, 1L)
            branchIfTrue(rC, bThen, bMerge)

            switchToBlock(bThen)
            constI64(rOut, 2L)
            jump(bMerge)

            switchToBlock(bMerge)
            ret(rOut)
        }.build()
        val thenOnlySeq = structurer.tryStructure(thenOnlyIf) as DynamoCfgStructurer.CfgNode.Seq
        val thenOnlyNode = thenOnlySeq.nodes.first { it is DynamoCfgStructurer.CfgNode.If } as DynamoCfgStructurer.CfgNode.If
        expect(thenOnlyNode.condBlockId).toBe(0)
        expect(thenOnlyNode.invert).toBe(false)
        expect(thenOnlyNode.elseNode).toBeNull()

        // 2. Try with 2 exit targets that have no common merge block (rpoIndex fallback for afterTry)
        val tryMultiExitNoMerge = DynamoIrBuilder("try_multi_exit", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rOut = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val bTry = createBlock("try_b")
            val bExitA = createBlock("exit_a")
            val bExitB = createBlock("exit_b")
            val bCatch = createBlock("catch_b")

            switchToBlock(bTry)
            loadParam(rC, 0)
            branchIfTrue(rC, bExitA, bExitB)

            switchToBlock(bExitA)
            constI64(rOut, 10L)
            ret(rOut)

            switchToBlock(bExitB)
            constI64(rOut, 20L)
            ret(rOut)

            switchToBlock(bCatch)
            catchException(rErr)
            constI64(rOut, 30L)
            ret(rOut)

            addTryRegion(bTry, bTry, catchBlock = bCatch, catchReg = rErr)
        }.build()
        val multiExitStruct = structurer.tryStructure(tryMultiExitNoMerge)
        val multiExitTry = when (multiExitStruct) {
            is DynamoCfgStructurer.CfgNode.Try -> multiExitStruct
            is DynamoCfgStructurer.CfgNode.Seq -> multiExitStruct.nodes.first { it is DynamoCfgStructurer.CfgNode.Try } as DynamoCfgStructurer.CfgNode.Try
            else -> throw AssertionError("Expected Try or Seq, got $multiExitStruct")
        }
        expect(multiExitTry.catches.size).toBe(1)

        // 3. Loop containing a non-breaking Try (with catch + finally) before a breaking If -> exercises containsBreak(CfgNode.Try)
        val loopWithNonBreakingTry = DynamoIrBuilder("loop_try_contains_break", params = listOf(DynamoParamDecl("c", DynamoType.Bool)), returnType = DynamoType.I64).apply {
            val rC = allocReg(DynamoType.Bool)
            val rX = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Dynamic)
            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bTry = createBlock("try_b")
            val bCatch = createBlock("catch_b")
            val bFin = createBlock("fin_b")
            val bAfter = createBlock("after_try")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rC, 0)
            constI64(rX, 0L)
            jump(bLoop)

            switchToBlock(bLoop)
            jump(bTry)

            switchToBlock(bTry)
            constI64(rX, 1L)
            jump(bFin)

            switchToBlock(bCatch)
            catchException(rErr)
            jump(bFin)

            switchToBlock(bFin)
            nop()
            jump(bAfter)

            switchToBlock(bAfter)
            branchIfTrue(rC, bLoop, bExit)

            switchToBlock(bExit)
            ret(rX)

            addTryRegion(bTry, bTry, catchBlock = bCatch, finallyBlock = bFin, catchReg = rErr)
        }.build()
        val loopTrySeq = structurer.tryStructure(loopWithNonBreakingTry) as DynamoCfgStructurer.CfgNode.Seq
        val loopTryNode = loopTrySeq.nodes.first { it is DynamoCfgStructurer.CfgNode.Loop } as DynamoCfgStructurer.CfgNode.Loop
        expect(loopTryNode.hasBreakExit).toBe(true)

        // 4. Failure cases where nested structureFrom returns null (tryBody, finallyBody, while body, if then/else, switch arm/default)
        val failTryBody = DynamoFunctionDecl(
            id = "fail_try_body", name = "fail_try_body",
            blocks = listOf(
                DynamoBasicBlock(0, "try_b", listOf(DynamoInstruction(DynamoOpcode.NOP))),
                DynamoBasicBlock(1, "catch_b", listOf(DynamoInstruction(DynamoOpcode.CATCH_EXCEPTION, dst = 0), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            registerCount = 1, registerTypes = listOf(DynamoType.Dynamic),
            tryRegions = listOf(DynamoTryRegion(0, 0, catchBlock = 1, catchReg = 0))
        )
        expect(structurer.tryStructure(failTryBody)).toBeNull()

        val failFinallyBody = DynamoFunctionDecl(
            id = "fail_fin_body", name = "fail_fin_body",
            blocks = listOf(
                DynamoBasicBlock(0, "try_b", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 2))),
                DynamoBasicBlock(1, "catch_b", listOf(DynamoInstruction(DynamoOpcode.CATCH_EXCEPTION, dst = 0), DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 2))),
                DynamoBasicBlock(2, "fin_b", listOf(DynamoInstruction(DynamoOpcode.NOP)))
            ),
            registerCount = 1, registerTypes = listOf(DynamoType.Dynamic),
            tryRegions = listOf(DynamoTryRegion(0, 0, catchBlock = 1, finallyBlock = 2, catchReg = 0))
        )
        expect(structurer.tryStructure(failFinallyBody)).toBeNull()

        val failWhileBody = DynamoFunctionDecl(
            id = "fail_while_body", name = "fail_while_body",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 1))),
                DynamoBasicBlock(1, "hdr", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 2, falseBlock = 3))),
                DynamoBasicBlock(2, "body", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 1, falseBlock = -1))),
                DynamoBasicBlock(3, "exit", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("c", DynamoType.Bool)),
            registerCount = 1, registerTypes = listOf(DynamoType.Bool)
        )
        expect(structurer.tryStructure(failWhileBody)).toBeNull()

        val failIfThenOnly = DynamoFunctionDecl(
            id = "fail_if_then_only", name = "fail_if_then_only",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 1, falseBlock = 2))),
                DynamoBasicBlock(1, "then", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 2, falseBlock = -1))),
                DynamoBasicBlock(2, "merge", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("c", DynamoType.Bool)),
            registerCount = 1, registerTypes = listOf(DynamoType.Bool)
        )
        expect(structurer.tryStructure(failIfThenOnly)).toBeNull()

        val failIfInvert = DynamoFunctionDecl(
            id = "fail_if_invert", name = "fail_if_invert",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 2, falseBlock = 1))),
                DynamoBasicBlock(1, "else_b", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 2, falseBlock = -1))),
                DynamoBasicBlock(2, "merge", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("c", DynamoType.Bool)),
            registerCount = 1, registerTypes = listOf(DynamoType.Bool)
        )
        expect(structurer.tryStructure(failIfInvert)).toBeNull()

        val failIfElseThen = DynamoFunctionDecl(
            id = "fail_if_else_then", name = "fail_if_else_then",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 1, falseBlock = 2))),
                DynamoBasicBlock(1, "then_b", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 3, falseBlock = -1))),
                DynamoBasicBlock(2, "else_b", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 3))),
                DynamoBasicBlock(3, "merge", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("c", DynamoType.Bool)),
            registerCount = 1, registerTypes = listOf(DynamoType.Bool)
        )
        expect(structurer.tryStructure(failIfElseThen)).toBeNull()

        val failIfElseElse = DynamoFunctionDecl(
            id = "fail_if_else_else", name = "fail_if_else_else",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 1, falseBlock = 2))),
                DynamoBasicBlock(1, "then_b", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 3))),
                DynamoBasicBlock(2, "else_b", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 3, falseBlock = -1))),
                DynamoBasicBlock(3, "merge", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("c", DynamoType.Bool)),
            registerCount = 1, registerTypes = listOf(DynamoType.Bool)
        )
        expect(structurer.tryStructure(failIfElseElse)).toBeNull()

        val failSwitchArm = DynamoFunctionDecl(
            id = "fail_sw_arm", name = "fail_sw_arm",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.SWITCH_TABLE, srcA = 0, switchKeys = longArrayOf(1L), switchTargets = intArrayOf(1), targetBlock = 2))),
                DynamoBasicBlock(1, "arm", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 3, falseBlock = -1))),
                DynamoBasicBlock(2, "def", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 3))),
                DynamoBasicBlock(3, "merge", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            registerCount = 1, registerTypes = listOf(DynamoType.I64)
        )
        expect(structurer.tryStructure(failSwitchArm)).toBeNull()

        val failSwitchDef = DynamoFunctionDecl(
            id = "fail_sw_def", name = "fail_sw_def",
            blocks = listOf(
                DynamoBasicBlock(0, "entry", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = 0L), DynamoInstruction(DynamoOpcode.SWITCH_TABLE, srcA = 0, switchKeys = longArrayOf(1L), switchTargets = intArrayOf(1), targetBlock = 2))),
                DynamoBasicBlock(1, "arm", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 3))),
                DynamoBasicBlock(2, "def", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 3, falseBlock = -1))),
                DynamoBasicBlock(3, "merge", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))
            ),
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            registerCount = 1, registerTypes = listOf(DynamoType.I64)
        )
        expect(structurer.tryStructure(failSwitchDef)).toBeNull()
    }
}
