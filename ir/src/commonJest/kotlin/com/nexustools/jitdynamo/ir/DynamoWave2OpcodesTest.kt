package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
fun dynamoWave2OpcodesSuite() = jestSuite("DynamoWave2Opcodes") {
    test("builds and verifies all 16 new opcodes and functionTables") {
        val builder = DynamoIrBuilder(id = "wave2_fn", name = "wave2_fn")
        val rOff = builder.allocReg(DynamoType.I32)
        val rVal = builder.allocReg(DynamoType.I32)
        val rF64 = builder.allocReg(DynamoType.F64)
        val rOut = builder.allocReg(DynamoType.I32)
        val rCmp = builder.allocReg(DynamoType.Bool)

        builder.constI32(rOff, 0)
        builder.constI32(rVal, -42)
        builder.memStoreI16(rOff, rVal)
        builder.memLoadI8(rOut, rOff)
        builder.memLoadI16(rOut, rOff)
        builder.memLoadU16(rOut, rOff)
        builder.constF64(rF64, 1.5)
        builder.f64ToF32(rOut, rF64)
        builder.memStoreF32(rOff, rOut)
        builder.memLoadF32(rOut, rOff)
        builder.f32ToF64(rF64, rOut)
        builder.memGrow(rOut, rOff, maxBytes = 65536L)
        builder.udivI32(rOut, rVal, rOff)
        builder.uremI32(rOut, rVal, rOff)
        builder.udivI64(rOut, rVal, rOff)
        builder.uremI64(rOut, rVal, rOff)
        builder.cmpU32(rCmp, rVal, rOff, DynamoCmpPredicate.LT)
        builder.cmpU64(rCmp, rVal, rOff, DynamoCmpPredicate.GE)
        builder.callIndirectTable(rOut, "tbl", rOff, intArrayOf(rVal))
        builder.ret(rOut)

        val fn = builder.build()
        val module = DynamoModule(
            name = "wave2_mod",
            functions = listOf(fn),
            functionTables = listOf(DynamoFunctionTableDecl("tbl", listOf(fn.id)))
        )

        expect(module.functionTables.size).toBe(1)
        expect(DynamoOpcode.CMP_U32.isPure()).toBe(true)
        expect(DynamoOpcode.CMP_U64.isPure()).toBe(true)
        expect(DynamoOpcode.F64_TO_F32.isPure()).toBe(true)
        expect(DynamoOpcode.F32_TO_F64.isPure()).toBe(true)
        expect(DynamoOpcode.MEM_GROW.isPure()).toBe(false)
        expect(DynamoOpcode.CALL_INDIRECT_TABLE.isPure()).toBe(false)
        DynamoIrVerifier().verifyModule(module)
    }
}
