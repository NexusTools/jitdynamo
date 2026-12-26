package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoEffectAnalyzer
import com.nexustools.jitdynamo.ir.opt.DynamoGvnCsePass
import com.nexustools.jitdynamo.ir.opt.DynamoLicmPass
import com.nexustools.jitdynamo.ir.opt.DynamoModuleDcePass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoHostSyscallIrSuite = jestSuite("DynamoHostSyscallIrTest") {
    val verifier = DynamoIrVerifier()

    it("verifiesHostSyscallNamedAndArenaEncodingsAndRejectsMalformedForms") {
        expect(DynamoOpcode.HOST_SYSCALL.isTerminator()).toBe(false)
        expect(DynamoOpcode.HOST_SYSCALL.isPure()).toBe(false)

        val namedBuilder = DynamoIrBuilder(
            id = "host_named_valid",
            params = listOf(DynamoParamDecl("arg0", DynamoType.Str)),
            returnType = DynamoType.Dynamic
        )
        val rArg = namedBuilder.allocReg(DynamoType.Str)
        val rOut = namedBuilder.allocReg(DynamoType.Dynamic)
        namedBuilder.loadParam(rArg, 0)
        namedBuilder.hostSyscall(rOut, "cap::fs::readText", intArrayOf(rArg), capId = 1, opId = 2)
        namedBuilder.hostSyscall(-1, "cap::log::info", intArrayOf(rArg))
        namedBuilder.ret(rOut)
        val namedFn = namedBuilder.build()
        verifier.verify(namedFn)

        val namedInstr = namedFn.blocks[0].instructions.first { it.opcode == DynamoOpcode.HOST_SYSCALL }
        expect(namedInstr.immBool).toBe(false)
        expect((namedInstr.immLong ushr 32).toInt()).toBe(1)
        expect(namedInstr.immLong.toInt()).toBe(2)
        expect(namedInstr.readRegisters()).toEqual(listOf(rArg))

        val arenaBuilder = DynamoIrBuilder(
            id = "host_arena_valid",
            returnType = DynamoType.I32
        )
        val rReqOff = arenaBuilder.allocReg(DynamoType.I32)
        val rReqLen = arenaBuilder.allocReg(DynamoType.I32)
        val rRespOff = arenaBuilder.allocReg(DynamoType.I32)
        val rRespCap = arenaBuilder.allocReg(DynamoType.I32)
        val rReplyLen = arenaBuilder.allocReg(DynamoType.I32)
        arenaBuilder.constI32(rReqOff, 0)
        arenaBuilder.constI32(rReqLen, 16)
        arenaBuilder.constI32(rRespOff, 64)
        arenaBuilder.constI32(rRespCap, 128)
        arenaBuilder.hostSyscallArena(rReplyLen, "cap::crypto::digest", 5, 9, rReqOff, rReqLen, rRespOff, rRespCap)
        arenaBuilder.ret(rReplyLen)
        val arenaFn = arenaBuilder.build()
        verifier.verify(arenaFn)

        val arenaInstr = arenaFn.blocks[0].instructions.first { it.opcode == DynamoOpcode.HOST_SYSCALL }
        expect(arenaInstr.immBool).toBe(true)
        expect((arenaInstr.immLong ushr 32).toInt()).toBe(5)
        expect(arenaInstr.immLong.toInt()).toBe(9)
        expect(arenaInstr.readRegisters()).toEqual(listOf(rReqOff, rReqLen, rRespOff, rRespCap))

        // Invalid: missing symbolIndex
        val missingSymbol = DynamoFunctionDecl(
            id = "missing_symbol",
            name = "missing_symbol",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "entry",
                    listOf(
                        DynamoInstruction(DynamoOpcode.HOST_SYSCALL, dst = -1, symbolIndex = -1),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 0,
            registerTypes = emptyList()
        )
        expect { verifier.verify(missingSymbol) }.toThrow(DynamoIrVerificationException::class)

        // Invalid: arena mode missing srcC
        val missingSrcC = DynamoFunctionDecl(
            id = "arena_missing_srcc",
            name = "arena_missing_srcc",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "entry",
                    listOf(
                        DynamoInstruction(
                            DynamoOpcode.HOST_SYSCALL,
                            dst = 0,
                            srcA = 0,
                            srcB = 0,
                            srcC = -1,
                            symbolIndex = 0,
                            immBool = true,
                            argRegs = intArrayOf(0)
                        ),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.I32),
            constantPool = DynamoConstantPool(symbols = arrayOf("cap::test::op"))
        )
        expect { verifier.verify(missingSrcC) }.toThrow(DynamoIrVerificationException::class)

        // Invalid: arena mode with argRegs.size != 1
        val badArgCount = DynamoFunctionDecl(
            id = "arena_bad_args",
            name = "arena_bad_args",
            blocks = listOf(
                DynamoBasicBlock(
                    0,
                    "entry",
                    listOf(
                        DynamoInstruction(
                            DynamoOpcode.HOST_SYSCALL,
                            dst = 0,
                            srcA = 0,
                            srcB = 0,
                            srcC = 0,
                            symbolIndex = 0,
                            immBool = true,
                            argRegs = IntArray(0)
                        ),
                        DynamoInstruction(DynamoOpcode.RETURN_VOID)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.I32),
            constantPool = DynamoConstantPool(symbols = arrayOf("cap::test::op"))
        )
        expect { verifier.verify(badArgCount) }.toThrow(DynamoIrVerificationException::class)
    }

    it("classifiesHostSyscallAsImpureThrowingAndPreservesAcrossDceLicmGvnAndO3") {
        val fn = DynamoIrBuilder(
            id = "host_syscall_loop",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val bEntry = createBlock("entry")
            val bHeader = createBlock("header")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            val rN = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rZero = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rUnused = allocReg(DynamoType.Dynamic)
            val rSecond = allocReg(DynamoType.Dynamic)

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI32(rZero, 0)
            constI32(rOne, 1)
            move(rI, rZero)
            jump(bHeader)

            switchToBlock(bHeader)
            cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)

            switchToBlock(bBody)
            // Duplicate identical HOST_SYSCALL with unused destination inside loop:
            // neither DCE, GVN/CSE, nor LICM may remove or hoist either call.
            hostSyscall(rUnused, "cap::clock::tick", intArrayOf(rZero))
            hostSyscall(rSecond, "cap::clock::tick", intArrayOf(rZero))
            addI32(rI, rI, rOne)
            jump(bHeader)

            switchToBlock(bExit)
            ret(rI)
        }.build()

        val module = DynamoModule(name = "host_syscall_opt", functions = listOf(fn), exports = listOf("host_syscall_loop"))
        val analyzed = DynamoEffectAnalyzer().analyzeModule(module)
        val effects = analyzed.functions.single().effects
        expect(effects.isPure).toBe(false)
        expect(effects.isReadOnly).toBe(false)
        expect(effects.isNoThrow).toBe(false)
        expect(effects.isLeaf).toBe(false)
        expect(effects.mayMutateGlobals).toBe(true)
        expect(effects.mayEscapeArgs).toBe(true)

        val afterGvn = DynamoGvnCsePass().runModule(analyzed)
        val afterLicm = DynamoLicmPass().runModule(afterGvn)
        val afterDce = DynamoModuleDcePass().runModule(afterLicm)
        val afterO3 = DynamoOptimizationPipeline(DynamoOptimizationLevel.O3).optimizeModule(module)

        val countCalls: (DynamoModule) -> Int = { mod ->
            mod.functions.single().blocks.sumOf { b ->
                b.instructions.count { it.opcode == DynamoOpcode.HOST_SYSCALL }
            }
        }
        expect(countCalls(afterGvn)).toBe(2)
        expect(countCalls(afterLicm)).toBe(2)
        expect(countCalls(afterDce)).toBe(2)
        expect(countCalls(afterO3)).toBe(2)

        // Ensure HOST_SYSCALL remained inside the loop body (not hoisted into entry/preheader).
        val o3Fn = afterO3.functions.single()
        verifier.verify(o3Fn)
        expect(o3Fn.blocks[0].instructions.none { it.opcode == DynamoOpcode.HOST_SYSCALL }).toBe(true)
    }
}
