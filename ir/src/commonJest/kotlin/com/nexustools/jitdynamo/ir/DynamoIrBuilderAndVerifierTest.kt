package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoIrBuilderAndVerifierSuite = jestSuite("DynamoIrBuilderAndVerifierTest") {
    val verifier = DynamoIrVerifier()

    it("builderDeduplicatesConstantsAndBuildsValidFunction") {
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
        expect(ic0).toBe(0)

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

        expect(fn.constantPool.ints.size).toBe(1)
        expect(fn.constantPool.ints[0]).toBe(42L)
        expect(fn.constantPool.doubles.size).toBe(2)
        expect(fn.constantPool.strings.size).toBe(1)
        expect(fn.constantPool.symbols.size).toBe(1)
        expect(fn.icSlotNames).toEqual(listOf("value"))
    }

    it("verifierRejectsEmptyFunctionAndEmptyBlocks") {
        val noBlocks = DynamoFunctionDecl(
            id = "empty",
            name = "empty",
            blocks = emptyList(),
            registerCount = 0,
            registerTypes = emptyList()
        )
        expect { verifier.verify(noBlocks) }.toThrow(DynamoIrVerificationException::class)

        val emptyBlock = DynamoFunctionDecl(
            id = "emptyBlock",
            name = "emptyBlock",
            blocks = listOf(DynamoBasicBlock(0, "bb0", emptyList())),
            registerCount = 0,
            registerTypes = emptyList()
        )
        expect { verifier.verify(emptyBlock) }.toThrow(DynamoIrVerificationException::class)
    }

    it("verifierRejectsNonSequentialBlockIdsAndBadTerminators") {
        val badId = DynamoFunctionDecl(
            id = "badId",
            name = "badId",
            blocks = listOf(DynamoBasicBlock(2, "bb2", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            registerCount = 0,
            registerTypes = emptyList()
        )
        expect { verifier.verify(badId) }.toThrow(DynamoIrVerificationException::class)

        val missingTerminator = DynamoFunctionDecl(
            id = "noTerm",
            name = "noTerm",
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP)))),
            registerCount = 0,
            registerTypes = emptyList()
        )
        expect { verifier.verify(missingTerminator) }.toThrow(DynamoIrVerificationException::class)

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
        expect { verifier.verify(midTerminator) }.toThrow(DynamoIrVerificationException::class)
    }

    it("verifierRejectsInvalidTargetsRegistersConstantsAndTryRegions") {
        val badJump = DynamoFunctionDecl(
            id = "badJump",
            name = "badJump",
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = 5)))),
            registerCount = 0,
            registerTypes = emptyList()
        )
        expect { verifier.verify(badJump) }.toThrow(DynamoIrVerificationException::class)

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
        expect { verifier.verify(badReg) }.toThrow(DynamoIrVerificationException::class)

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
        expect { verifier.verify(badConst) }.toThrow(DynamoIrVerificationException::class)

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
        expect { verifier.verify(badIc) }.toThrow(DynamoIrVerificationException::class)

        val badTry = DynamoFunctionDecl(
            id = "badTry",
            name = "badTry",
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            tryRegions = listOf(DynamoTryRegion(0, 0, catchBlock = 0, catchReg = 3)),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic)
        )
        var ex: DynamoIrVerificationException? = null
        try {
            verifier.verify(badTry)
        } catch (e: DynamoIrVerificationException) {
            ex = e
        }
        expect(ex).toBeNotNull()
        expect(ex!!.message!!.contains("catchReg")).toBe(true)
    }
}
