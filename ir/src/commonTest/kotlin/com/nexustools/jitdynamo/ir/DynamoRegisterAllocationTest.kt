package com.nexustools.jitdynamo.ir

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DynamoRegisterAllocationTest {
    @Test
    fun loopCarriedRegisterRemainsLiveAcrossBackEdgeAndForcesSpillWhenConstrained() {
        val builder = DynamoIrBuilder("loop_sum", returnType = DynamoType.I64)
        val rSum = builder.allocReg(DynamoType.I64)
        val rIdx = builder.allocReg(DynamoType.I64)
        val rLimit = builder.allocReg(DynamoType.I64)
        val rOne = builder.allocReg(DynamoType.I64)
        val rCond = builder.allocReg(DynamoType.Bool)

        val entry = builder.createBlock("entry")
        val header = builder.createBlock("header")
        val body = builder.createBlock("body")
        val exit = builder.createBlock("exit")

        builder.switchToBlock(entry)
        builder.constI64(rSum, 0L)
        builder.constI64(rIdx, 0L)
        builder.constI64(rLimit, 10L)
        builder.constI64(rOne, 1L)
        builder.jump(header)

        builder.switchToBlock(header)
        builder.cmpI64(rCond, rIdx, rLimit, DynamoCmpPredicate.LT)
        builder.branchIfTrue(rCond, body, exit)

        builder.switchToBlock(body)
        builder.addI64(rSum, rSum, rIdx)
        builder.addI64(rIdx, rIdx, rOne)
        builder.jump(header)

        builder.switchToBlock(exit)
        builder.ret(rSum)

        val fn = builder.build()
        DynamoIrVerifier().verify(fn)

        val analyzer = DynamoLivenessAnalyzer()
        val liveIn = analyzer.computeBlockLiveIn(fn)
        val liveOut = analyzer.computeBlockLiveOut(fn)

        // rLimit and rOne are not defined/written in body, yet must be live across the loop body back-edge.
        assertTrue(rLimit in liveIn[body])
        assertTrue(rLimit in liveOut[body])
        assertTrue(rOne in liveIn[body])
        assertTrue(rSum in liveIn[header])

        val intervals = analyzer.analyze(fn).associateBy { it.virtualReg }
        assertTrue(intervals.getValue(rLimit).endPos >= 8)

        // With 5 simultaneously live INT_GPRs in the loop and only 3 physical INT_GPRs, spilling must occur.
        val constrainedAlloc = DynamoLinearScanAllocator(maxIntGprs = 3, maxFpRegs = 2, maxObjRefs = 2).allocate(fn)
        assertTrue(constrainedAlloc.intGprCount <= 3)
        assertEquals(2, constrainedAlloc.spillSlotCount)
        assertTrue(constrainedAlloc.totalFrameSlots >= constrainedAlloc.intGprCount + constrainedAlloc.spillSlotCount)

        // With sufficient registers, no spilling occurs.
        val unconstrainedAlloc = DynamoLinearScanAllocator(maxIntGprs = 8).allocate(fn)
        assertEquals(0, unconstrainedAlloc.spillSlotCount)
        assertFalse(unconstrainedAlloc.isSpilled(rSum))
    }

    @Test
    fun sequentialNonOverlappingRegistersReusePhysicalRegistersPerClass() {
        val builder = DynamoIrBuilder("reuse", returnType = DynamoType.F64)
        val rI0 = builder.allocReg(DynamoType.I64)
        val rI1 = builder.allocReg(DynamoType.I64)
        val rF0 = builder.allocReg(DynamoType.F64)
        val rF1 = builder.allocReg(DynamoType.F64)
        val rObj = builder.allocReg(DynamoType.Str)

        builder.constI64(rI0, 1L)
        builder.convI64ToF64(rF0, rI0)
        builder.constI64(rI1, 2L) // rI0 is already dead -> rI1 can reuse rI0's physical INT_GPR
        builder.convI64ToF64(rF1, rI1)
        builder.addF64(rF0, rF0, rF1)
        builder.constStr(rObj, "done")
        builder.ret(rF0)

        val fn = builder.build()
        val alloc = DynamoLinearScanAllocator(maxIntGprs = 1, maxFpRegs = 2, maxObjRefs = 1).allocate(fn)

        assertEquals(0, alloc.spillSlotCount)
        assertEquals(alloc.physicalRegisterOrNull(rI0), alloc.physicalRegisterOrNull(rI1))
        assertNotEquals(alloc.physicalRegisterOrNull(rF0), alloc.physicalRegisterOrNull(rF1))
        assertEquals(DynamoRegisterClass.OBJ_REF, alloc.registerClasses[rObj])
        assertEquals(1, alloc.intGprCount)
        assertEquals(2, alloc.fpRegCount)
        assertEquals(1, alloc.objRefCount)
    }
}
