package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class WasmSyscallTestHooks : DynamoDefaultRuntimeHooks() {
    val log = ArrayList<String>()

    override fun hostSyscall(target: String, args: Array<Any?>): Any? {
        log.add("$target(${args.joinToString(",")})")
        return when (target) {
            "cap::math::scale" -> ((args[0] as Number).toInt() * 10) + (args[1] as Number).toInt()
            else -> throw DynamoCapabilityDeniedException(target)
        }
    }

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
        if (target != "cap::ipc::add") throw DynamoCapabilityDeniedException(target)
        log.add("$target#$capId:$opId[$reqOffset+$reqLength->$respOffset/$respCapacity]")
        arena.writeI32(respOffset, arena.readI32(reqOffset) + arena.readI32(reqOffset + 4))
        return 4
    }
}

private fun buildSyscallModule(): DynamoModule {
    val namedFn = DynamoIrBuilder(
        id = "named_syscall",
        params = listOf(DynamoParamDecl("x", DynamoType.I32), DynamoParamDecl("y", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val rX = allocReg(DynamoType.I32)
        val rY = allocReg(DynamoType.I32)
        val rRes = allocReg(DynamoType.I32)
        loadParam(rX, 0)
        loadParam(rY, 1)
        hostSyscall(rRes, "cap::math::scale", intArrayOf(rX, rY), capId = 2, opId = 1)
        ret(rRes)
    }.build()

    val caughtFn = DynamoIrBuilder(id = "caught_syscall", returnType = DynamoType.I32).apply {
        val bEntry = createBlock("entry")
        val bTry = createBlock("try")
        val bCatch = createBlock("catch")
        val rRes = allocReg(DynamoType.Dynamic)
        val rExc = allocReg(DynamoType.Dynamic)
        val rOut = allocReg(DynamoType.I32)
        switchToBlock(bEntry)
        jump(bTry)
        addTryRegion(bTry, bTry, bCatch, catchReg = rExc)
        switchToBlock(bTry)
        hostSyscall(rRes, "cap::forbidden::op")
        constI32(rOut, 0)
        ret(rOut)
        switchToBlock(bCatch)
        constI32(rOut, 42)
        ret(rOut)
    }.build()

    val arenaFn = DynamoIrBuilder(
        id = "arena_syscall",
        params = listOf(DynamoParamDecl("arena", DynamoType.Dynamic)),
        returnType = DynamoType.I32
    ).apply {
        val rArena = allocReg(DynamoType.Dynamic)
        val rReqOff = allocReg(DynamoType.I32)
        val rReqLen = allocReg(DynamoType.I32)
        val rRespOff = allocReg(DynamoType.I32)
        val rRespCap = allocReg(DynamoType.I32)
        val rLen = allocReg(DynamoType.I32)
        loadParam(rArena, 0)
        constI32(rReqOff, 0)
        constI32(rReqLen, 8)
        constI32(rRespOff, 16)
        constI32(rRespCap, 16)
        hostSyscallArena(rLen, "cap::ipc::add", 3, 7, rReqOff, rReqLen, rRespOff, rRespCap)
        ret(rLen)
    }.build()

    return DynamoModule(
        name = "WasmSyscallMod",
        functions = listOf(namedFn, caughtFn, arenaFn),
        exports = listOf("named_syscall", "caught_syscall", "arena_syscall")
    )
}

private fun buildSpinModule(): DynamoModule {
    val spinFn = DynamoIrBuilder(
        id = "spin",
        params = listOf(DynamoParamDecl("n", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val bEntry = createBlock("entry")
        val bHead = createBlock("head")
        val bBody = createBlock("body")
        val bExit = createBlock("exit")
        val rN = allocReg(DynamoType.I32)
        val rI = allocReg(DynamoType.I32)
        val rOne = allocReg(DynamoType.I32)
        val rCond = allocReg(DynamoType.Bool)
        switchToBlock(bEntry)
        loadParam(rN, 0)
        constI32(rI, 0)
        constI32(rOne, 1)
        jump(bHead)
        switchToBlock(bHead)
        cmpI32(rCond, rI, rN, DynamoCmpPredicate.LT)
        branchIfTrue(rCond, bBody, bExit)
        switchToBlock(bBody)
        addI32(rI, rI, rOne)
        jump(bHead)
        switchToBlock(bExit)
        ret(rI)
    }.build()
    return DynamoModule(name = "WasmSpinMod", functions = listOf(spinFn), exports = listOf("spin"))
}

@JestSuite
val wasmHostSyscallAndFuelExecutionSuite = jestSuite("WasmHostSyscallAndFuelExecutionTest") {
    val verifier = DynamoIrVerifier()
    val policy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.WASM_JIT, allowInterpreterFallback = false)

    it("executesNamedAndArenaHostSyscallsAndCatchesDeniedCapabilitiesInGuestTryRegions") {
        val module = buildSyscallModule()
        verifier.verifyModule(module)
        val hooks = WasmSyscallTestHooks()
        val stats = DynamoExecutionStats()
        WasmDynamoEngine(policy = policy, stats = stats, optimizationLevel = DynamoOptimizationLevel.O3).use { engine ->
            val compiled = engine.compileModule(module, hooks)
            expect(compiled.invokeFunction("named_syscall", arrayOf(4, 7))).toBe(47)
            expect(compiled.invokeFunction("caught_syscall")).toBe(42)

            val arena = DynamoLinearArena(64)
            arena.writeI32(0, 30)
            arena.writeI32(4, 12)
            expect(compiled.invokeFunction("arena_syscall", arrayOf(arena))).toBe(4)
            expect(arena.readI32(16)).toBe(42)
            arena.close()

            expect(hooks.log).toEqual(
                listOf(
                    "cap::math::scale(4,7)",
                    "cap::forbidden::op()",
                    "cap::ipc::add#3:7[0+8->16/16]"
                )
            )
            expect(stats.wasmInvocations > 0L).toBe(true)
            expect(stats.interpreterInvocations).toBe(0L)
        }
    }

    it("trapsInfiniteLoopsCleanlyWithLoopFuelWatchdog") {
        val module = buildSpinModule()
        verifier.verifyModule(module)
        WasmDynamoEngine(policy = policy, optimizationLevel = DynamoOptimizationLevel.O3, loopFuelLimit = 1_000L).use { engine ->
            val compiled = engine.compileModule(module, DynamoDefaultRuntimeHooks())
            expect(compiled.artifact.usesFuelGlobal).toBe(true)
            expect(compiled.invokeFunction("spin", arrayOf(100))).toBe(100)
            expect { compiled.invokeFunction("spin", arrayOf(1_000_000)) }.toThrow(DynamoExecutionLimitException::class)
            expect(compiled.invokeFunction("spin", arrayOf(500))).toBe(500)
        }
    }
}
