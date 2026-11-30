package com.nexustools.jitdynamo.ir

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DynamoIrBuilderAndVerifierTest {
    private val verifier = DynamoIrVerifier()

    @Test
    fun builderDeduplicatesConstantsAndBuildsValidFunction() {
        val builder = DynamoIrBuilder(
            id = "math_fn",
            name = "math_fn",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64
        )
        val rX = builder.allocReg(DynamoType.I64)
        val rC1 = builder.allocReg(DynamoType.I64)
        val rC2 = builder.allocReg(DynamoType.I64)
        val rF1 = builder.allocReg(DynamoType.F64)
        val rF2 = builder.allocReg(DynamoType.F64)
        val rS1 = builder.allocReg(DynamoType.Str)
        val rS2 = builder.allocReg(DynamoType.Str)
        val rObj = builder.allocReg(DynamoType.Dynamic)
        val rProp = builder.allocReg(DynamoType.Dynamic)
        val rSum = builder.allocReg(DynamoType.I64)

        val ic0 = builder.allocIcSlot("value")
        assertEquals(0, ic0)

        builder.loadParam(rX, 0)
        builder.constI64(rC1, 42L)
        builder.constI64(rC2, 42L)
        builder.constF64(rF1, 0.0)
        builder.constF64(rF2, -0.0)
        builder.constStr(rS1, "hello")
        builder.constStr(rS2, "hello")
        builder.newObject(rObj)
        builder.getPropIc(rProp, rObj, "value", ic0)
        builder.addI64(rSum, rX, rC1)
        builder.ret(rSum)

        val fn = builder.build()
        verifier.verify(fn)

        assertEquals(1, fn.constantPool.ints.size)
        assertEquals(42L, fn.constantPool.ints[0])
        assertEquals(2, fn.constantPool.doubles.size) // +0.0 and -0.0 have distinct raw bits
        assertEquals(1, fn.constantPool.strings.size)
        assertEquals(1, fn.constantPool.symbols.size)
        assertEquals(listOf("value"), fn.icSlotNames)
    }

    @Test
    fun verifierRejectsEmptyFunctionAndEmptyBlocks() {
        val noBlocks = DynamoFunctionDecl(
            id = "empty",
            name = "empty",
            blocks = emptyList(),
            registerCount = 0,
            registerTypes = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(noBlocks) }

        val emptyBlock = DynamoFunctionDecl(
            id = "emptyBlock",
            name = "emptyBlock",
            blocks = listOf(DynamoBasicBlock(0, "bb0", emptyList())),
            registerCount = 0,
            registerTypes = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(emptyBlock) }
    }

    @Test
    fun verifierRejectsNonSequentialBlockIdsAndBadTerminators() {
        val badId = DynamoFunctionDecl(
            id = "badId",
            name = "badId",
            blocks = listOf(DynamoBasicBlock(2, "bb2", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            registerCount = 0,
            registerTypes = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badId) }

        val missingTerminator = DynamoFunctionDecl(
            id = "noTerm",
            name = "noTerm",
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP)))),
            registerCount = 0,
            registerTypes = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(missingTerminator) }

        val midTerminator = DynamoFunctionDecl(
            id = "midTerm",
            name = "midTerm",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.RETURN_VOID),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 0,
            registerTypes = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(midTerminator) }
    }

    @Test
    fun verifierRejectsInvalidTargetsRegistersConstantsAndTryRegions() {
        val badJump = DynamoFunctionDecl(
            id = "badJump",
            name = "badJump",
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 5)))),
            registerCount = 0,
            registerTypes = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badJump) }

        val badReg = DynamoFunctionDecl(
            id = "badReg",
            name = "badReg",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.CONST_I64, dst = 1, immLong = 1L),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.I64)
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badReg) }

        val badConst = DynamoFunctionDecl(
            id = "badConst",
            name = "badConst",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.CONST_STR, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Str)
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badConst) }

        val badIc = DynamoFunctionDecl(
            id = "badIc",
            name = "badIc",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "bb0",
                    listOf(
                        DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = 0, srcA = 0, symbolIndex = 0, icSlot = 0),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic),
            constantPool = DynamoConstantPool(symbols = arrayOf("x")),
            icSlotNames = emptyList()
        )
        assertFailsWith<DynamoIrVerificationException> { verifier.verify(badIc) }

        val badTry = DynamoFunctionDecl(
            id = "badTry",
            name = "badTry",
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            tryRegions = listOf(DynamoTryRegion(0, 0, catchBlock = 0, catchReg = 3)),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        val ex = assertFailsWith<DynamoIrVerificationException> { verifier.verify(badTry) }
        assertTrue(ex.message!!.contains("catchReg"))
    }
}
