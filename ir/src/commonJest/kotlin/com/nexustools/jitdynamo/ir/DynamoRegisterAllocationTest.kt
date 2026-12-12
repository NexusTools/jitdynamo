package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoRegisterAllocationSuite = jestSuite("DynamoRegisterAllocationTest") {
    it("loopCarriedRegisterRemainsLiveAcrossBackEdgeAndForcesSpillWhenConstrained") {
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

        expect(rLimit in liveIn[body]).toBe(true)
        expect(rLimit in liveOut[body]).toBe(true)
        expect(rOne in liveIn[body]).toBe(true)
        expect(rSum in liveIn[header]).toBe(true)

        val intervals = analyzer.analyze(fn).associateBy { it.virtualReg }
        expect(intervals.getValue(rLimit).endPos >= 8).toBe(true)

        val constrainedAlloc = DynamoLinearScanAllocator(maxIntGprs = 3, maxFpRegs = 2, maxObjRefs = 2).allocate(fn)
        expect(constrainedAlloc.intGprCount <= 3).toBe(true)
        expect(constrainedAlloc.spillSlotCount).toBe(2)
        expect(constrainedAlloc.totalFrameSlots >= constrainedAlloc.intGprCount + constrainedAlloc.spillSlotCount).toBe(true)

        val unconstrainedAlloc = DynamoLinearScanAllocator(maxIntGprs = 8).allocate(fn)
        expect(unconstrainedAlloc.spillSlotCount).toBe(0)
        expect(unconstrainedAlloc.isSpilled(rSum)).toBe(false)
    }

    it("sequentialNonOverlappingRegistersReusePhysicalRegistersPerClass") {
        val builder = DynamoIrBuilder("reuse", returnType = DynamoType.F64)
        val rI0 = builder.allocReg(DynamoType.I64)
        val rI1 = builder.allocReg(DynamoType.I64)
        val rF0 = builder.allocReg(DynamoType.F64)
        val rF1 = builder.allocReg(DynamoType.F64)
        val rObj = builder.allocReg(DynamoType.Str)

        builder.constI64(rI0, 1L)
        builder.convI64ToF64(rF0, rI0)
        builder.constI64(rI1, 2L)
        builder.convI64ToF64(rF1, rI1)
        builder.addF64(rF0, rF0, rF1)
        builder.constStr(rObj, "done")
        builder.ret(rF0)

        val fn = builder.build()
        val alloc = DynamoLinearScanAllocator(maxIntGprs = 1, maxFpRegs = 2, maxObjRefs = 1).allocate(fn)

        expect(alloc.spillSlotCount).toBe(0)
        expect(alloc.physicalRegisterOrNull(rI1)).toBe(alloc.physicalRegisterOrNull(rI0))
        expect(alloc.physicalRegisterOrNull(rF1)).not.toBe(alloc.physicalRegisterOrNull(rF0))
        expect(alloc.registerClasses[rObj]).toBe(DynamoRegisterClass.OBJ_REF)
        expect(alloc.intGprCount).toBe(1)
        expect(alloc.fpRegCount).toBe(2)
        expect(alloc.objRefCount).toBe(1)
    }
}
