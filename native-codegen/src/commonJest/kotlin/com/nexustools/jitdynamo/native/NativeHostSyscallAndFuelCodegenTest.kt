package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val nativeHostSyscallAndFuelCodegenTestSuite = jestSuite("NativeHostSyscallAndFuelCodegenTest") {
    val allAbis = listOf(
        NativeCallingConvention.Win64Abi,
        NativeCallingConvention.SysVAmd64Abi,
        NativeCallingConvention.AndroidArm64Abi,
        NativeCallingConvention.AndroidArm32Abi,
        NativeCallingConvention.AndroidX86Abi
    )

    it("compilesModeAAndModeBHostSyscallsAcrossAllFourArchitectures") {
        val fn = DynamoIrBuilder(
            id = "host_syscall_fn",
            name = "host_syscall_fn",
            params = listOf(
                DynamoParamDecl("reqOff", DynamoType.I32),
                DynamoParamDecl("reqLen", DynamoType.I32),
                DynamoParamDecl("respOff", DynamoType.I32),
                DynamoParamDecl("respCap", DynamoType.I32)
            ),
            returnType = DynamoType.I64
        ).apply {
            val rReqOff = allocReg(DynamoType.I32)
            val rReqLen = allocReg(DynamoType.I32)
            val rRespOff = allocReg(DynamoType.I32)
            val rRespCap = allocReg(DynamoType.I32)
            val rNamedRes = allocReg(DynamoType.Dynamic)
            val rArenaRes = allocReg(DynamoType.I64)

            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rReqOff, 0)
            loadParam(rReqLen, 1)
            loadParam(rRespOff, 2)
            loadParam(rRespCap, 3)
            hostSyscall(
                dst = rNamedRes,
                target = "host::echo",
                argRegs = intArrayOf(rReqOff, rReqLen),
                capId = 1,
                opId = 2
            )
            hostSyscallArena(
                dst = rArenaRes,
                target = "host::arena_op",
                capId = 3,
                opId = 4,
                reqOffReg = rReqOff,
                reqLenReg = rReqLen,
                respOffReg = rRespOff,
                respCapReg = rRespCap
            )
            ret(rArenaRes)
        }.build()

        for (abi in allAbis) {
            val compiler = NativeIrCompiler(
                abi = abi,
                optimizationLevel = DynamoOptimizationLevel.O2,
                enableLoopFuelCheck = false
            )
            val unit = compiler.compile(fn)
            expect(unit.machineCode.isNotEmpty()).toBe(true)
            expect(unit.machineCode.size > 32).toBe(true)
        }
    }

    it("compilesLoopWithFuelCheckEnabledLargerThanUncheckedAcrossAllFourArchitectures") {
        val fn = DynamoIrBuilder(
            id = "fuel_loop_fn",
            name = "fuel_loop_fn",
            params = listOf(DynamoParamDecl("n", DynamoType.I32)),
            returnType = DynamoType.I64
        ).apply {
            val rN = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rAcc = allocReg(DynamoType.I64)
            val rOneI32 = allocReg(DynamoType.I32)
            val rOneI64 = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)

            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI32(rI, 0)
            constI64(rAcc, 0L)
            constI32(rOneI32, 1)
            constI64(rOneI64, 1L)
            jump(bLoop)

            switchToBlock(bLoop)
            cmpI32(rCmp, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCmp, bBody, bExit)

            switchToBlock(bBody)
            addI64(rAcc, rAcc, rOneI64)
            addI32(rI, rI, rOneI32)
            jump(bLoop)

            switchToBlock(bExit)
            ret(rAcc)
        }.build()

        for (abi in allAbis) {
            val uncheckedUnit = NativeIrCompiler(
                abi = abi,
                optimizationLevel = DynamoOptimizationLevel.O2,
                enableLoopFuelCheck = false
            ).compile(fn)
            val checkedUnit = NativeIrCompiler(
                abi = abi,
                optimizationLevel = DynamoOptimizationLevel.O2,
                enableLoopFuelCheck = true
            ).compile(fn)

            expect(uncheckedUnit.machineCode.isNotEmpty()).toBe(true)
            expect(checkedUnit.machineCode.isNotEmpty()).toBe(true)
            expect(checkedUnit.machineCode.size > uncheckedUnit.machineCode.size).toBe(true)
        }
    }
}
