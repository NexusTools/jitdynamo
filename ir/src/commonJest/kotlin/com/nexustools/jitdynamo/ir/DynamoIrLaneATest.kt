package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoIrLaneASuite = jestSuite("DynamoIrLaneATest") {
    it("reusesEmptyArraySingletonsAndMatchesReadRegsAndSuccessors") {
        val nop = DynamoInstruction(opcode = DynamoOpcode.NOP)
        expect(nop.argRegs === DynamoInstruction.EMPTY_INT_ARRAY).toBe(true)
        expect(nop.switchKeys === DynamoInstruction.EMPTY_LONG_ARRAY).toBe(true)
        expect(nop.switchTargets === DynamoInstruction.EMPTY_INT_ARRAY).toBe(true)

        val switchInstr = DynamoInstruction(
            opcode = DynamoOpcode.SWITCH_TABLE,
            srcA = 3,
            targetBlock = 9,
            switchKeys = longArrayOf(10L, 20L),
            switchTargets = intArrayOf(1, 2)
        )
        val callInstr = DynamoInstruction(
            opcode = DynamoOpcode.CALL_DIRECT,
            dst = 0,
            srcA = 1,
            argRegs = intArrayOf(4, 5)
        )
        val guardInstr = DynamoInstruction(
            opcode = DynamoOpcode.GUARD_TYPE,
            dst = 2,
            srcA = 1,
            targetBlock = 7,
            falseBlock = 8
        )

        for (instr in listOf(nop, switchInstr, callInstr, guardInstr)) {
            val reads = mutableListOf<Int>()
            instr.forEachReadReg { reads.add(it) }
            expect(reads).toEqual(instr.readRegisters())

            val succs = mutableListOf<Int>()
            instr.forEachSuccessor { succs.add(it) }
            expect(succs).toEqual(instr.successorBlocks())
        }
    }

    it("enforcesImmutableDefaultIntrinsicRegistryAndSupportsMutableCopyUnregister") {
        val defaultReg = DynamoPureIntrinsicRegistry.DEFAULT
        expect {
            defaultReg.registerPure("custom.fn") { _, _ -> DynamoConstantEvalResult.Leave }
        }.toThrow(UnsupportedOperationException::class)
        expect {
            defaultReg.unregister("math.abs")
        }.toThrow(UnsupportedOperationException::class)

        val custom = defaultReg.withIntrinsic("custom.double", isPure = true) { _, args ->
            val v = (args[0] as? Long)?.times(2L)
            if (v != null) DynamoConstantEvalResult.Value(v) else DynamoConstantEvalResult.Leave
        }
        expect(custom.isPure("custom.double")).toBe(true)
        expect(custom.evaluate("custom.double", listOf(21L))).toEqual(DynamoConstantEvalResult.Value(42L))
        expect(defaultReg.isPure("custom.double")).toBe(false)

        expect(custom.unregister("custom.double")).toBe(true)
        expect(custom.unregister("custom.double")).toBe(false)
        expect(custom.isPure("custom.double")).toBe(false)
    }

    it("computesAccurateBitsetLivenessAbove128RegistersAndRunsCustomPassesAtO0") {
        val builder = DynamoIrBuilder("wide_liveness", returnType = DynamoType.I64)
        val regs = (0 until 140).map { builder.allocReg(DynamoType.I64) }
        val b0 = builder.createBlock("b0")
        val b1 = builder.createBlock("b1")
        builder.switchToBlock(b0)
        builder.constI64(regs[135], 7L)
        builder.jump(b1)
        builder.switchToBlock(b1)
        builder.ret(regs[135])

        val fn = builder.build().copy(isExported = true)
        val analyzer = DynamoLivenessAnalyzer()
        val (liveInBits, liveOutBits) = analyzer.computeBlockLivenessBitsets(fn)
        val targetReg = regs[135]
        val wordIdx = targetReg ushr 6
        val bitMask = 1L shl (targetReg and 63)
        expect((liveInBits[1][wordIdx] and bitMask) != 0L).toBe(true)
        expect((liveOutBits[0][wordIdx] and bitMask) != 0L).toBe(true)
        expect(analyzer.analyze(fn).any { it.virtualReg == targetReg }).toBe(true)

        val calls = mutableListOf<String>()
        val customPass = object : DynamoIrOptimizationPass {
            override val id: String = "o0.marker"
            override val phase: DynamoOptimizationPhase = DynamoOptimizationPhase.POST_IPSCCP
            override fun optimize(module: DynamoModule, context: DynamoOptimizationPassContext): DynamoModule {
                calls.add(module.name)
                return module
            }
        }
        val module = DynamoModule("m0", functions = listOf(fn), exports = listOf("wide_liveness"))
        val pipeline = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O0, customPasses = listOf(customPass))
        pipeline.optimizeModule(module)
        expect(calls).toEqual(listOf("m0"))
        expect(pipeline.lastStats.roundsExecuted).toBe(1)
    }
}
