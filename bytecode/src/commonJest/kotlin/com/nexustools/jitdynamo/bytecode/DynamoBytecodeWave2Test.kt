package com.nexustools.jitdynamo.bytecode

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionTableDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerificationException
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
fun dynamoBytecodeWave2Suite() = jestSuite("DynamoBytecodeWave2") {
    test("maps wire codes 0x00E1..0x00F0 and round-trips functionTables") {
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_LOAD_I8)).toBe(0x00E1)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_LOAD_I16)).toBe(0x00E2)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_LOAD_U16)).toBe(0x00E3)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_LOAD_F32)).toBe(0x00E4)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_STORE_I16)).toBe(0x00E5)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_STORE_F32)).toBe(0x00E6)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.MEM_GROW)).toBe(0x00E7)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.UDIV_I32)).toBe(0x00E8)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.UREM_I32)).toBe(0x00E9)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.UDIV_I64)).toBe(0x00EA)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.UREM_I64)).toBe(0x00EB)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.CMP_U32)).toBe(0x00EC)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.CMP_U64)).toBe(0x00ED)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.F64_TO_F32)).toBe(0x00EE)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.F32_TO_F64)).toBe(0x00EF)
        expect(DynamoOpcodeWireTable.wireCodeOf(DynamoOpcode.CALL_INDIRECT_TABLE)).toBe(0x00F0)

        val target = DynamoIrBuilder(
            id = "callee",
            name = "callee",
            params = listOf(com.nexustools.jitdynamo.ir.DynamoParamDecl("x", DynamoType.I32))
        ).apply {
            val r = allocReg(DynamoType.I32)
            loadParam(r, 0)
            ret(r)
        }.build()

        val caller = DynamoIrBuilder(id = "caller", name = "caller").apply {
            val rIdx = allocReg(DynamoType.I32)
            val rArg = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I32)
            constI32(rIdx, 0)
            constI32(rArg, 7)
            callIndirectTable(rOut, "dispatch", rIdx, intArrayOf(rArg))
            cmpU32(rIdx, rOut, rArg, DynamoCmpPredicate.EQ)
            ret(rOut)
        }.build()

        val module = DynamoModule(
            name = "wave2_bc",
            functions = listOf(target, caller),
            functionTables = listOf(DynamoFunctionTableDecl("dispatch", listOf("callee")))
        )
        val bytes = DynamoBytecodeWriter.writeModule(module)
        val decoded = DynamoBytecodeVerifier().verifyBytes(bytes, profile = DynamoIrProfile.SANDBOXED_PLUGIN)
        expect(decoded.functionTables).toEqual(module.functionTables)
    }

    test("rejects unknown table in SANDBOXED_PLUGIN profile") {
        val caller = DynamoIrBuilder(id = "bad_caller", name = "bad_caller").apply {
            val rIdx = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I32)
            constI32(rIdx, 0)
            callIndirectTable(rOut, "missing", rIdx)
            ret(rOut)
        }.build()
        val module = DynamoModule(name = "bad_bc", functions = listOf(caller))

        var threw = false
        try {
            DynamoBytecodeVerifier().verifyModule(module, profile = DynamoIrProfile.SANDBOXED_PLUGIN)
        } catch (_: DynamoIrVerificationException) {
            threw = true
        }
        expect(threw).toBe(true)
    }
}
