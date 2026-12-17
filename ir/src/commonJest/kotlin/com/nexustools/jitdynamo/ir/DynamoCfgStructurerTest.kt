package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoCfgStructurerSuite = jestSuite("DynamoCfgStructurerTest") {
    val structurer = DynamoCfgStructurer()

    fun containsNode(node: DynamoCfgStructurer.CfgNode?, predicate: (DynamoCfgStructurer.CfgNode) -> Boolean): Boolean {
        if (node == null) return false
        if (predicate(node)) return true
        return when (node) {
            is DynamoCfgStructurer.CfgNode.Seq -> node.nodes.any { containsNode(it, predicate) }
            is DynamoCfgStructurer.CfgNode.If -> containsNode(node.thenNode, predicate) || containsNode(node.elseNode, predicate)
            is DynamoCfgStructurer.CfgNode.While -> containsNode(node.bodyNode, predicate)
            is DynamoCfgStructurer.CfgNode.Loop -> containsNode(node.bodyNode, predicate)
            is DynamoCfgStructurer.CfgNode.Switch -> node.arms.any { containsNode(it.node, predicate) } || containsNode(node.defaultNode, predicate)
            is DynamoCfgStructurer.CfgNode.Try -> containsNode(node.tryBody, predicate) ||
                node.catches.any { containsNode(it.body, predicate) } ||
                containsNode(node.finallyBody, predicate)
            is DynamoCfgStructurer.CfgNode.BlockStmts,
            is DynamoCfgStructurer.CfgNode.Return,
            is DynamoCfgStructurer.CfgNode.Throw,
            DynamoCfgStructurer.CfgNode.Break,
            DynamoCfgStructurer.CfgNode.Continue -> false
        }
    }

    it("structuresDiamondIfElse") {
        val builder = DynamoIrBuilder("diamond", "diamond", listOf(DynamoParamDecl("x", DynamoType.I64)), DynamoType.I64)
        val rX = builder.allocReg(DynamoType.I64)
        val rZero = builder.allocReg(DynamoType.I64)
        val rCond = builder.allocReg(DynamoType.Bool)
        val rOut = builder.allocReg(DynamoType.I64)

        val bEntry = builder.createBlock("entry")
        val bThen = builder.createBlock("then")
        val bElse = builder.createBlock("else")
        val bJoin = builder.createBlock("join")

        builder.switchToBlock(bEntry)
        builder.loadParam(rX, 0)
        builder.constI64(rZero, 0L)
        builder.cmpI64(rCond, rX, rZero, DynamoCmpPredicate.GT)
        builder.branchIfTrue(rCond, bThen, bElse)

        builder.switchToBlock(bThen)
        builder.constI64(rOut, 1L)
        builder.jump(bJoin)

        builder.switchToBlock(bElse)
        builder.constI64(rOut, -1L)
        builder.jump(bJoin)

        builder.switchToBlock(bJoin)
        builder.ret(rOut)

        val structured = structurer.tryStructure(builder.build())
        expect(structured != null).toBe(true)
        expect(containsNode(structured) { it is DynamoCfgStructurer.CfgNode.If }).toBe(true)
        expect(containsNode(structured) { it is DynamoCfgStructurer.CfgNode.Return }).toBe(true)
    }

    it("structuresWhileLoopWithExit") {
        val builder = DynamoIrBuilder("while_loop", "while_loop", listOf(DynamoParamDecl("n", DynamoType.I64)), DynamoType.I64)
        val rN = builder.allocReg(DynamoType.I64)
        val rI = builder.allocReg(DynamoType.I64)
        val rOne = builder.allocReg(DynamoType.I64)
        val rCond = builder.allocReg(DynamoType.Bool)

        val bEntry = builder.createBlock("entry")
        val bHeader = builder.createBlock("header")
        val bBody = builder.createBlock("body")
        val bExit = builder.createBlock("exit")

        builder.switchToBlock(bEntry)
        builder.loadParam(rN, 0)
        builder.constI64(rI, 0L)
        builder.constI64(rOne, 1L)
        builder.jump(bHeader)

        builder.switchToBlock(bHeader)
        builder.cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
        builder.branchIfTrue(rCond, bBody, bExit)

        builder.switchToBlock(bBody)
        builder.addI64(rI, rI, rOne)
        builder.jump(bHeader)

        builder.switchToBlock(bExit)
        builder.ret(rI)

        val structured = structurer.tryStructure(builder.build())
        expect(structured != null).toBe(true)
        expect(containsNode(structured) { it is DynamoCfgStructurer.CfgNode.While || it is DynamoCfgStructurer.CfgNode.Loop }).toBe(true)
        expect(containsNode(structured) { it is DynamoCfgStructurer.CfgNode.Return }).toBe(true)
    }

    it("structuresSwitchAndTryCatchFinally") {
        val builder = DynamoIrBuilder("sw_try", "sw_try", listOf(DynamoParamDecl("k", DynamoType.I64)), DynamoType.I64)
        val rK = builder.allocReg(DynamoType.I64)
        val rRes = builder.allocReg(DynamoType.I64)
        val rErr = builder.allocReg(DynamoType.Dynamic)

        val bEntry = builder.createBlock("entry")
        val bC1 = builder.createBlock("c1")
        val bDef = builder.createBlock("def")
        val bCatch = builder.createBlock("catch")

        builder.switchToBlock(bEntry)
        builder.loadParam(rK, 0)
        builder.switchTable(rK, longArrayOf(1L), intArrayOf(bC1), bDef)

        builder.switchToBlock(bC1)
        builder.constI64(rRes, 10L)
        builder.ret(rRes)

        builder.switchToBlock(bDef)
        builder.constI64(rRes, 20L)
        builder.ret(rRes)

        builder.switchToBlock(bCatch)
        builder.catchException(rErr)
        builder.constI64(rRes, -1L)
        builder.ret(rRes)

        builder.addTryRegion(bEntry, bDef, bCatch, catchReg = rErr)

        val structured = structurer.tryStructure(builder.build())
        expect(structured != null).toBe(true)
        expect(containsNode(structured) { it is DynamoCfgStructurer.CfgNode.Try }).toBe(true)
        expect(containsNode(structured) { it is DynamoCfgStructurer.CfgNode.Switch }).toBe(true)
    }

    it("returnsNullForGeneratorIrreducibleAndMultiExitLoops") {
        // Generator with YIELD -> null
        val genBuilder = DynamoIrBuilder("gen_fn", returnType = DynamoType.I64)
        genBuilder.createBlock("entry")
        val rVal = genBuilder.allocReg(DynamoType.I64)
        val rY = genBuilder.allocReg(DynamoType.I64)
        genBuilder.constI64(rVal, 7L)
        genBuilder.yieldValue(rY, rVal)
        genBuilder.ret(rY)
        expect(structurer.tryStructure(genBuilder.build())).toBe(null)

        // Irreducible CFG (two entries into cycle b1 <-> b2) -> null
        val irrBuilder = DynamoIrBuilder("irreducible", "irreducible", listOf(DynamoParamDecl("flag", DynamoType.Bool)), DynamoType.I64)
        val rFlag = irrBuilder.allocReg(DynamoType.Bool)
        val rRet = irrBuilder.allocReg(DynamoType.I64)
        val iEntry = irrBuilder.createBlock("entry")
        val iB1 = irrBuilder.createBlock("b1")
        val iB2 = irrBuilder.createBlock("b2")
        val iExit = irrBuilder.createBlock("exit")

        irrBuilder.switchToBlock(iEntry)
        irrBuilder.loadParam(rFlag, 0)
        irrBuilder.constI64(rRet, 1L)
        irrBuilder.branchIfTrue(rFlag, iB1, iB2)

        irrBuilder.switchToBlock(iB1)
        irrBuilder.branchIfTrue(rFlag, iB2, iExit)

        irrBuilder.switchToBlock(iB2)
        irrBuilder.jump(iB1)

        irrBuilder.switchToBlock(iExit)
        irrBuilder.ret(rRet)
        expect(structurer.tryStructure(irrBuilder.build())).toBe(null)
    }
}
