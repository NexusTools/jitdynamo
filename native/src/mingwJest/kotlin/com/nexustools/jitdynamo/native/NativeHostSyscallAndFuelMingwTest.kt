package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val nativeHostSyscallAndFuelMingwTestSuite = jestSuite("NativeHostSyscallAndFuelMingwTest") {
    fun strictNativePolicy() = DynamoTieringPolicy(
        invocationThreshold = 0,
        loopBackEdgeThreshold = 0,
        allowInterpreterFallback = false,
        forceTier = DynamoExecutionTier.NATIVE_JIT
    )

    it("executesModeANamedHostSyscallAndPropagatesCapabilityDeniedException") {
        val namedFn = DynamoIrBuilder(
            id = "named_syscall",
            name = "named_syscall",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.Dynamic
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val rRes = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rX, 0)
            hostSyscall(
                dst = rRes,
                target = "host::double",
                argRegs = intArrayOf(rX),
                capId = 1,
                opId = 1
            )
            ret(rRes)
        }.build()

        val deniedFn = DynamoIrBuilder(
            id = "denied_syscall",
            name = "denied_syscall",
            params = emptyList(),
            returnType = DynamoType.Dynamic
        ).apply {
            val rRes = allocReg(DynamoType.Dynamic)
            val entry = createBlock("entry")
            switchToBlock(entry)
            hostSyscall(dst = rRes, target = "host::forbidden", argRegs = IntArray(0))
            ret(rRes)
        }.build()

        val caughtFn = DynamoIrBuilder(
            id = "caught_syscall",
            name = "caught_syscall",
            params = emptyList(),
            returnType = DynamoType.I32
        ).apply {
            val rRes = allocReg(DynamoType.Dynamic)
            val rExc = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I32)
            val bTry = createBlock("try_blk")
            val bCatch = createBlock("catch_blk")

            switchToBlock(bTry)
            hostSyscall(dst = rRes, target = "host::forbidden", argRegs = IntArray(0))
            constI32(rOut, 0)
            ret(rOut)

            switchToBlock(bCatch)
            constI32(rOut, 42)
            ret(rOut)

            addTryRegion(
                tryStartBlock = bTry,
                tryEndBlock = bTry,
                catchBlock = bCatch,
                catchReg = rExc,
                catchTypeFqn = null
            )
        }.build()

        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun hostSyscall(target: String, args: Array<Any?>): Any? = when (target) {
                "host::double" -> ((args[0] as Number).toInt() * 2)
                else -> throw DynamoCapabilityDeniedException(target)
            }
        }

        val module = DynamoModule("HostSyscallMod", functions = listOf(namedFn, deniedFn, caughtFn))
        NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O2).use { engine ->
            val compiled = engine.compileModule(module, hooks)
            expect(compiled.getFunction("named_syscall")!!.invoke(arrayOf(21))).toBe(42)
            expect { compiled.getFunction("denied_syscall")!!.invoke(emptyArray()) }
                .toThrow(DynamoCapabilityDeniedException::class)
            expect(compiled.getFunction("caught_syscall")!!.invoke(emptyArray())).toBe(42)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            engine.evictModule("HostSyscallMod")
            expect(engine.activeModuleCount).toBe(0)
        }
    }

    it("executesModeBArenaHostSyscallWithZeroCopyLinearArena") {
        val arenaFn = DynamoIrBuilder(
            id = "arena_syscall_kernel",
            name = "arena_syscall_kernel",
            params = listOf(
                DynamoParamDecl("reqOff", DynamoType.I32),
                DynamoParamDecl("reqLen", DynamoType.I32)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rReqOff = allocReg(DynamoType.I32)
            val rReqLen = allocReg(DynamoType.I32)
            val rRespOff = allocReg(DynamoType.I32)
            val rRespCap = allocReg(DynamoType.I32)
            val rRes64 = allocReg(DynamoType.I64)
            val rRes32 = allocReg(DynamoType.I32)
            val entry = createBlock("entry")
            switchToBlock(entry)
            loadParam(rReqOff, 0)
            loadParam(rReqLen, 1)
            constI32(rRespOff, 8)
            constI32(rRespCap, 16)
            hostSyscallArena(
                dst = rRes64,
                target = "fs::read",
                capId = 7,
                opId = 3,
                reqOffReg = rReqOff,
                reqLenReg = rReqLen,
                respOffReg = rRespOff,
                respCapReg = rRespCap
            )
            convI64ToI32(rRes32, rRes64)
            ret(rRes32)
        }.build()

        var observedCapId = -1
        var observedOpId = -1
        var observedTarget = ""
        val hooks = object : DynamoDefaultRuntimeHooks() {
            override fun hostSyscallArena(
                target: String,
                capId: Int,
                opId: Int,
                arena: DynamoLinearArena,
                reqOffset: Int,
                reqLength: Int,
                respOffset: Int,
                respCapacity: Int
            ): Int {
                observedTarget = target
                observedCapId = capId
                observedOpId = opId
                val v = arena.readI32(reqOffset)
                arena.writeI32(respOffset, v + 100)
                return 4
            }
        }

        val arena = DynamoLinearArena(128)
        try {
            arena.writeI32(0, 55)
            val module = DynamoModule("ArenaSyscallMod", functions = listOf(arenaFn))
            NativeJitEngine(policy = strictNativePolicy(), optimizationLevel = DynamoOptimizationLevel.O2).use { engine ->
                val compiled = engine.compileModule(module, hooks)
                val kernel = compiled.resolveNumericKernel("arena_syscall_kernel")
                expect(kernel).not.toBeNull()
                val written = kernel!!.invokeArena(arena, iArg0 = 0, iArg1 = 4, fArg0 = 0.0)
                expect(written).toBe(4)
                expect(observedTarget).toBe("fs::read")
                expect(observedCapId).toBe(7)
                expect(observedOpId).toBe(3)
                expect(arena.readI32(8)).toBe(155)
                expect(engine.stats.nativeInvocations > 0L).toBe(true)
            }
        } finally {
            arena.close()
        }
    }

    it("throwsDynamoExecutionLimitExceptionWhenLoopFuelExhausts") {
        val loopFn = DynamoIrBuilder(
            id = "bounded_loop",
            name = "bounded_loop",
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

        val module = DynamoModule("FuelMod", functions = listOf(loopFn))
        NativeJitEngine(
            policy = strictNativePolicy(),
            optimizationLevel = DynamoOptimizationLevel.O0,
            enableLoopFuelCheck = true,
            defaultLoopFuel = 10L
        ).use { engine ->
            val compiled = engine.compileModule(module, DynamoDefaultRuntimeHooks())
            val fn = compiled.getFunction("bounded_loop")!!
            // Small loop within fuel succeeds.
            expect(fn.invoke(arrayOf(5))).toBe(5L)
            // Loop exceeding fuel throws DynamoExecutionLimitException.
            expect { fn.invoke(arrayOf(100)) }.toThrow(DynamoExecutionLimitException::class)
            expect(engine.stats.nativeInvocations > 0L).toBe(true)
            engine.evictModule("FuelMod")
            expect(engine.activeModuleCount).toBe(0)
        }
    }
}
