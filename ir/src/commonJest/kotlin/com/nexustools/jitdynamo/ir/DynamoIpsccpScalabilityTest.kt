package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoIpsccpPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import kotlin.time.TimeSource

@JestSuite
val dynamoIpsccpScalabilitySuite = jestSuite("DynamoIpsccpScalabilityTest") {
    val ipsccp = DynamoIpsccpPass()
    val o3Pipeline = DynamoOptimizationPipeline(level = DynamoOptimizationLevel.O3)

    it("foldsConstantsAcross1000BlocksAnd5000RegistersQuickly") {
        val blockCount = 1000
        val regsPerBlock = 5
        val builder = DynamoIrBuilder(
            "large_sparse_ipsccp",
            returnType = DynamoType.I64,
            isExported = true
        )
        val blocks = IntArray(blockCount) { idx -> builder.createBlock("b$idx") }

        var prevReg = -1
        for (b in 0 until blockCount) {
            builder.switchToBlock(blocks[b])
            val r0 = builder.allocReg(DynamoType.I64)
            val r1 = builder.allocReg(DynamoType.I64)
            val r2 = builder.allocReg(DynamoType.I64)
            val r3 = builder.allocReg(DynamoType.I64)
            val r4 = builder.allocReg(DynamoType.I64)

            if (b == 0) {
                builder.constI64(r0, 1L)
            } else {
                builder.move(r0, prevReg)
            }
            builder.constI64(r1, 1L)
            builder.addI64(r2, r0, r1)
            builder.move(r3, r2)
            builder.move(r4, r3)
            prevReg = r4

            if (b < blockCount - 1) {
                builder.jump(blocks[b + 1])
            } else {
                builder.ret(r4)
            }
        }

        val fn = builder.build()
        expect(fn.blocks.size).toBe(blockCount)
        expect(fn.registerCount).toBe(blockCount * regsPerBlock)

        val module = DynamoModule(
            name = "large_ipsccp_module",
            functions = listOf(fn),
            exports = listOf(fn.id)
        )

        val mark = TimeSource.Monotonic.markNow()
        val res = ipsccp.runModuleTracked(module)
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds

        expect(elapsedMs < 2000L).toBe(true)
        val known = res.knownConstants[fn.id] ?: emptyMap()
        expect(known[prevReg]).toBe((blockCount + 1).toLong())

        val lastBlock = res.module.functions.single().blocks.last()
        val retConst = lastBlock.instructions.any {
            it.opcode == DynamoOpcode.CONST_I64 && it.dst == prevReg &&
                (it.immLong == (blockCount + 1).toLong() ||
                    (it.constIndex >= 0 && res.module.functions.single().constantPool.ints.getOrNull(it.constIndex) == (blockCount + 1).toLong()))
        }
        expect(retConst).toBe(true)

        val optimized = o3Pipeline.optimizeModule(module)
        val optFn = optimized.functions.single()
        expect(optFn.blocks.isNotEmpty()).toBe(true)
    }

    it("optimizesSingleBlockWith10000CopyConstBoxInstructionsAtO3Quickly") {
        val builder = DynamoIrBuilder(
            "large_single_block_o3",
            returnType = DynamoType.I64,
            isExported = true
        )
        val entry = builder.createBlock("entry")
        builder.switchToBlock(entry)

        val steps = 2500
        var prev = builder.allocReg(DynamoType.I64)
        builder.constI64(prev, 1L)

        for (i in 0 until steps) {
            val c = builder.allocReg(DynamoType.I64)
            builder.constI64(c, 1L)
            val cp = builder.allocReg(DynamoType.I64)
            builder.move(cp, prev)
            val boxed = builder.allocReg(DynamoType.Dynamic)
            builder.emit(DynamoInstruction(DynamoOpcode.BOX, dst = boxed, srcA = cp, typeArg = DynamoType.I64))
            val unboxed = builder.allocReg(DynamoType.I64)
            builder.emit(DynamoInstruction(DynamoOpcode.UNBOX, dst = unboxed, srcA = boxed, typeArg = DynamoType.I64))
            prev = unboxed
        }
        builder.ret(prev)

        val fn = builder.build()
        expect(fn.blocks.size).toBe(1)
        expect(fn.blocks.single().instructions.size >= 10_000).toBe(true)

        val module = DynamoModule(
            name = "large_single_block_o3_module",
            functions = listOf(fn),
            exports = listOf(fn.id)
        )

        val mark = TimeSource.Monotonic.markNow()
        val optimized = o3Pipeline.optimizeModule(module)
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds

        expect(elapsedMs < 2000L).toBe(true)
        expect(optimized.functions.single().blocks.isNotEmpty()).toBe(true)
    }
}
