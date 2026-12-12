package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoIrBuilderCoverageSuite = jestSuite("DynamoIrBuilderCoverageTest") {
    val verifier = DynamoIrVerifier()

    it("exercisesAllBuilderMethodsAndVerifiesOutput") {
        val builder = DynamoIrBuilder(
            id = "all_ops",
            name = "all_ops",
            params = listOf(DynamoParamDecl("a", DynamoType.I64)),
            returnType = DynamoType.Dynamic,
            isAsync = true,
            isGenerator = true
        )
        val r0 = builder.allocReg(DynamoType.I64)
        val r1 = builder.allocReg(DynamoType.I64)
        val r2 = builder.allocReg(DynamoType.I64)
        val rF0 = builder.allocReg(DynamoType.F64)
        val rF1 = builder.allocReg(DynamoType.F64)
        val rF2 = builder.allocReg(DynamoType.F64)
        val rBool = builder.allocReg(DynamoType.Bool)
        val rDyn = builder.allocReg(DynamoType.Dynamic)
        val rDyn2 = builder.allocReg(DynamoType.Dynamic)
        val rCell = builder.allocReg(DynamoType.ByRef(DynamoType.Dynamic))

        expect(builder.registerCount).toBe(10)
        expect(builder.regType(r0)).toEqual(DynamoType.I64)
        builder.setRegType(rDyn2, DynamoType.Dynamic)
        expect { builder.regType(99) }.toThrow(IllegalArgumentException::class)
        expect { builder.setRegType(-1, DynamoType.Void) }.toThrow(IllegalArgumentException::class)

        val b0 = builder.currentBlock()
        val b1 = builder.createBlock("b1")
        val bCatch = builder.createBlock("catch")
        expect(builder.blockCount).toBe(3)
        expect(builder.blockHasTerminator(b0)).toBe(false)
        expect { builder.switchToBlock(99) }.toThrow(IllegalArgumentException::class)

        builder.switchToBlock(b0)
        builder.nop()
        builder.constI32(r0, 7)
        builder.constI64(r1, 3L)
        builder.constBool(rBool, true)
        builder.constNull(rDyn)
        builder.loadThis(rDyn2)

        builder.subI64(r2, r0, r1)
        builder.mulI64(r2, r2, r1)
        builder.divI64(r2, r2, r1)
        builder.remI64(r2, r2, r1)
        builder.negI64(r2, r2)
        builder.andI64(r2, r2, r1)
        builder.orI64(r2, r2, r1)
        builder.xorI64(r2, r2, r1)
        builder.shlI64(r2, r2, r1)
        builder.shrI64(r2, r2, r1)
        builder.ushrI64(r2, r2, r1)

        builder.constF64(rF0, 4.5)
        builder.constF64(rF1, 1.5)
        builder.addF64(rF2, rF0, rF1)
        builder.subF64(rF2, rF2, rF1)
        builder.mulF64(rF2, rF2, rF1)
        builder.divF64(rF2, rF2, rF1)
        builder.remF64(rF2, rF2, rF1)
        builder.negF64(rF2, rF2)
        builder.cmpF64(rBool, rF2, rF0, DynamoCmpPredicate.LE)

        builder.convI64ToF64(rF0, r0)
        builder.convF64ToI64(r0, rF0)
        builder.convI32ToI64(r1, r0)
        builder.convI64ToI32(r1, r1)
        builder.box(rDyn, r1, DynamoType.I64)
        builder.unbox(r1, rDyn, DynamoType.I64)

        builder.dynBinary(DynamoOpcode.DYN_ADD, rDyn, rDyn, rDyn2)
        builder.dynUnary(DynamoOpcode.DYN_NEG, rDyn, rDyn)
        builder.dynInstanceOf(rBool, rDyn, rDyn2, "Foo")
        builder.dynInstanceOf(rBool, rDyn)
        builder.dynCast(rDyn, rDyn, DynamoType.Dynamic)

        builder.newObject(rDyn, "MyObj")
        builder.newObject(rDyn)
        builder.newArray(rDyn2, intArrayOf(rDyn))
        builder.newInstance(rDyn, "Widget", intArrayOf(rDyn2))
        builder.construct(rDyn, rDyn2, intArrayOf(rDyn))

        builder.getField(rDyn2, rDyn, "f")
        builder.setField(rDyn, "f", rDyn2)
        builder.setPropIc(rDyn, "p", rDyn2)
        builder.getIndex(rDyn2, rDyn, r0)
        builder.setIndex(rDyn, r0, rDyn2)
        builder.deleteProp(rBool, rDyn, "p")
        builder.deleteIndex(rBool, rDyn, r0)
        builder.getStatic(rDyn, "Cls.S")
        builder.setStatic("Cls.S", rDyn)

        builder.callVirtual(rDyn2, rDyn, "m", intArrayOf(r0))
        builder.callMethodIc(rDyn2, rDyn, "mic", intArrayOf(r0))
        builder.callDynamic(rDyn2, rDyn, intArrayOf(r0), receiverReg = rDyn)
        builder.allocCell(rCell, rDyn)
        builder.loadCell(rDyn2, rCell)
        builder.storeCell(rCell, rDyn)
        builder.defineEnv("g", rDyn)
        builder.storeEnv("g", rDyn)
        builder.loadEnv(rDyn, "g")

        builder.yieldValue(rDyn2, rDyn)
        builder.awaitValue(rDyn2, rDyn2)
        builder.branchIfFalse(rBool, b1, b1)
        expect(builder.blockHasTerminator(b0)).toBe(true)

        builder.switchToBlock(b1)
        builder.retVoid()

        builder.switchToBlock(bCatch)
        builder.catchException(rDyn)
        builder.throwEx(rDyn)

        builder.addTryRegion(DynamoTryRegion(b0, b0, bCatch, catchReg = rDyn))
        builder.addTryRegion(b1, b1, bCatch, finallyBlock = b1, catchReg = rDyn, catchTypeFqn = "Err")

        val nested = DynamoIrBuilder("nested").apply { retVoid() }.build()
        builder.addNestedFunction(nested)

        val fn = builder.build()
        verifier.verifyModule(DynamoModule("m", functions = listOf(fn)))
    }

    it("verifierRejectsAllMalformedRegisterPoolTargetAndTryRegionCases") {
        val baseBlock = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID))))

        expect {
            verifier.verify(DynamoFunctionDecl("negRegCount", "n", blocks = baseBlock, registerCount = -1, registerTypes = emptyList()))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("mismatchRegTypes", "n", blocks = baseBlock, registerCount = 1, registerTypes = emptyList()))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "mismatchCap",
                    "n",
                    captureNames = listOf("a"),
                    captureIsByRef = booleanArrayOf(true, false),
                    blocks = baseBlock,
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badArgReg",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(
                            0,
                            "bb0",
                            listOf(
                                DynamoInstruction(DynamoOpcode.NEW_ARRAY, dst = 0, argRegs = intArrayOf(5)),
                                DynamoInstruction(DynamoOpcode.RETURN_VOID)
                            )
                        )
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Dynamic)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "negFields",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(
                            0,
                            "bb0",
                            listOf(
                                DynamoInstruction(DynamoOpcode.NOP, dst = -2),
                                DynamoInstruction(DynamoOpcode.RETURN_VOID)
                            )
                        )
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Dynamic)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "negConstIdx",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP, constIndex = -2), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "negSymIdx",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP, symbolIndex = -2), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "negIcSlot",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP, icSlot = -2), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badSymBounds",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP, symbolIndex = 3), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badIcBounds",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.NOP, icSlot = 2), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 0,
                    registerTypes = emptyList()
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badIntConst",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.CONST_I64, dst = 0, constIndex = 0), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badF64Const",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.CONST_F64, dst = 0, constIndex = 0), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.F64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "missingSymForField",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.GET_FIELD, dst = 0, srcA = 0), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Dynamic)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "missingSymForIc",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.GET_PROP_IC, dst = 0, srcA = 0, icSlot = 0), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Dynamic),
                    icSlotNames = listOf("x")
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badBranchTargets",
                    "n",
                    blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_TRUE, srcA = 0, targetBlock = 9, falseBlock = 0)))),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Bool)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badFalseTarget",
                    "n",
                    blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.BRANCH_IF_FALSE, srcA = 0, targetBlock = 0, falseBlock = 9)))),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.Bool)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badSwitchDefault",
                    "n",
                    blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.SWITCH_TABLE, srcA = 0, targetBlock = 9)))),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badSwitchSizes",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.SWITCH_TABLE, srcA = 0, targetBlock = 0, switchKeys = longArrayOf(1L), switchTargets = intArrayOf())))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badSwitchTarget",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.SWITCH_TABLE, srcA = 0, targetBlock = 0, switchKeys = longArrayOf(1L), switchTargets = intArrayOf(7))))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badReturn",
                    "n",
                    blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.RETURN, srcA = -1)))),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badMove",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.MOVE, dst = 0, srcA = -1), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badLoadParam",
                    "n",
                    blocks = listOf(
                        DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.LOAD_PARAM, dst = 0, immLong = -1L), DynamoInstruction(DynamoOpcode.RETURN_VOID)))
                    ),
                    registerCount = 1,
                    registerTypes = listOf(DynamoType.I64)
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("badTryStart", "n", blocks = baseBlock, tryRegions = listOf(DynamoTryRegion(5, 5, 0)), registerCount = 0, registerTypes = emptyList()))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("badTryEnd", "n", blocks = baseBlock, tryRegions = listOf(DynamoTryRegion(0, 5, 0)), registerCount = 0, registerTypes = emptyList()))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("badTryCatch", "n", blocks = baseBlock, tryRegions = listOf(DynamoTryRegion(0, 0, 5)), registerCount = 0, registerTypes = emptyList()))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(DynamoFunctionDecl("badTryFinally", "n", blocks = baseBlock, tryRegions = listOf(DynamoTryRegion(0, 0, 0, finallyBlock = 5)), registerCount = 0, registerTypes = emptyList()))
        }.toThrow(DynamoIrVerificationException::class)
        expect {
            verifier.verify(
                DynamoFunctionDecl(
                    "badNested",
                    "n",
                    blocks = baseBlock,
                    registerCount = 0,
                    registerTypes = emptyList(),
                    nestedFunctions = listOf(DynamoFunctionDecl("inner", "inner", blocks = emptyList(), registerCount = 0, registerTypes = emptyList()))
                )
            )
        }.toThrow(DynamoIrVerificationException::class)
    }
}
