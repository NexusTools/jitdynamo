package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.util.concurrent.atomic.AtomicInteger

private class JvmSyscallAndFuelHooks(
    private val maxLoopCallbacks: Int = Int.MAX_VALUE
) : DynamoDefaultRuntimeHooks() {
    val log = ArrayList<String>()
    val backEdgeCallbacks = AtomicInteger(0)

    override fun hostSyscall(target: String, args: Array<Any?>): Any? {
        log.add("$target(${args.joinToString(",")})")
        return when (target) {
            "cap::audit::ping" -> "pong"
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
        if (target != "cap::ipc::add") {
            throw DynamoCapabilityDeniedException(target)
        }
        log.add("$target#$capId:$opId[$reqOffset+$reqLength->$respOffset/$respCapacity]")
        val a = arena.readI32(reqOffset)
        val b = arena.readI32(reqOffset + 4)
        arena.writeI32(respOffset, a + b)
        return 4
    }

    override fun onLoopBackEdge() {
        val count = backEdgeCallbacks.incrementAndGet()
        if (count >= maxLoopCallbacks) {
            throw DynamoExecutionLimitException("loop_fuel", "Loop fuel exhausted at callback $count")
        }
    }
}

@JestSuite
val jvmHostSyscallAndCacheSuite = jestSuite("JvmHostSyscallAndCacheTest") {
    val verifier = DynamoIrVerifier()

    fun newEngine(cache: JvmBytecodeCache = JvmBytecodeCache()): JvmDynamoEngine = JvmDynamoEngine(
        policy = DynamoTieringPolicy(allowInterpreterFallback = false, forceTier = DynamoExecutionTier.JVM_BYTECODE),
        bytecodeCache = cache,
        optimizationLevel = DynamoOptimizationLevel.O3
    )

    it("executesNamedAndArenaHostSyscallsAndRoutesDeniedCapsThroughTryCatchUnderO3") {
        val hooks = JvmSyscallAndFuelHooks()

        val namedFn = DynamoIrBuilder(
            id = "jvm_named_syscall",
            params = listOf(DynamoParamDecl("x", DynamoType.I32), DynamoParamDecl("y", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rX = allocReg(DynamoType.I32)
            val rY = allocReg(DynamoType.I32)
            val rRes = allocReg(DynamoType.I32)
            loadParam(rX, 0)
            loadParam(rY, 1)
            hostSyscall(-1, "cap::audit::ping")
            hostSyscall(rRes, "cap::math::scale", intArrayOf(rX, rY), capId = 2, opId = 1)
            ret(rRes)
        }.build()

        val arenaAllowedFn = DynamoIrBuilder(
            id = "jvm_arena_syscall",
            params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rA = allocReg(DynamoType.I32)
            val rB = allocReg(DynamoType.I32)
            val rOff0 = allocReg(DynamoType.I32)
            val rOff4 = allocReg(DynamoType.I32)
            val rReqLen = allocReg(DynamoType.I32)
            val rRespOff = allocReg(DynamoType.I32)
            val rRespCap = allocReg(DynamoType.I32)
            val rReplyLen = allocReg(DynamoType.I32)
            val rReplyVal = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I32)

            loadParam(rA, 0)
            loadParam(rB, 1)
            constI32(rOff0, 0)
            constI32(rOff4, 4)
            constI32(rReqLen, 8)
            constI32(rRespOff, 16)
            constI32(rRespCap, 32)
            memStoreI32(rOff0, rA)
            memStoreI32(rOff4, rB)
            hostSyscallArena(rReplyLen, "cap::ipc::add", 3, 7, rOff0, rReqLen, rRespOff, rRespCap)
            memLoadI32(rReplyVal, rRespOff)
            addI32(rOut, rReplyVal, rReplyLen)
            ret(rOut)
        }.build()

        val arenaDeniedCaughtFn = DynamoIrBuilder(
            id = "jvm_arena_denied_caught",
            returnType = DynamoType.Dynamic
        ).apply {
            val bEntry = createBlock("entry")
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")
            val bDone = createBlock("done")
            val rZ = allocReg(DynamoType.I32)
            val rReply = allocReg(DynamoType.I32)
            val rCaught = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)

            switchToBlock(bEntry)
            constI32(rZ, 0)
            constNull(rOut)
            jump(bTry)

            addTryRegion(bTry, bTry, bCatch, catchReg = rCaught)
            switchToBlock(bTry)
            hostSyscallArena(rReply, "cap::forbidden::arena", 9, 1, rZ, rZ, rZ, rZ)
            move(rOut, rReply)
            jump(bDone)

            switchToBlock(bCatch)
            catchException(rOut)
            jump(bDone)

            switchToBlock(bDone)
            ret(rOut)
        }.build()

        val namedDeniedUncaughtFn = DynamoIrBuilder(
            id = "jvm_named_denied_uncaught",
            returnType = DynamoType.Dynamic
        ).apply {
            val rOut = allocReg(DynamoType.Dynamic)
            hostSyscall(rOut, "cap::forbidden::named")
            ret(rOut)
        }.build()

        val arenaMissingOnlyFn = DynamoIrBuilder(
            id = "jvm_arena_missing_only",
            returnType = DynamoType.I32
        ).apply {
            val rZ = allocReg(DynamoType.I32)
            val rReply = allocReg(DynamoType.I32)
            constI32(rZ, 0)
            hostSyscallArena(rReply, "cap::ipc::missing", 1, 1, rZ, rZ, rZ, rZ)
            ret(rReply)
        }.build()

        val module = DynamoModule(
            name = "JvmHostSyscallMod",
            packageName = "com.example.syscall",
            functions = listOf(namedFn, arenaAllowedFn, arenaDeniedCaughtFn, namedDeniedUncaughtFn, arenaMissingOnlyFn),
            exports = listOf(
                "jvm_named_syscall",
                "jvm_arena_syscall",
                "jvm_arena_denied_caught",
                "jvm_named_denied_uncaught",
                "jvm_arena_missing_only"
            )
        )
        verifier.verifyModule(module)

        val engine = newEngine()
        engine.compileModule(module, hooks).use { compiled ->
            expect(compiled.invokeFunction("jvm_named_syscall", arrayOf(4, 7))).toBe(47)

            val kernel = compiled.resolveNumericKernel("jvm_arena_syscall")!!
            DynamoLinearArena(64).use { arena ->
                val arenaRes = kernel.invokeArena(arena, iArg0 = 15, iArg1 = 27)
                expect(arenaRes).toBe(46)
                expect(arena.readI32(16)).toBe(42)

                val caughtTarget = JvmDynamoRuntimeSupport.withArena(arena) {
                    compiled.invokeFunction("jvm_arena_denied_caught")
                }
                expect(caughtTarget).toBe("cap::forbidden::arena")
            }

            var denied: DynamoCapabilityDeniedException? = null
            try {
                compiled.invokeFunction("jvm_named_denied_uncaught")
            } catch (e: DynamoCapabilityDeniedException) {
                denied = e
            }
            expect(denied).not.toBeNull()
            expect(denied!!.capabilityTarget).toBe("cap::forbidden::named")

            var missingArena: DynamoException? = null
            try {
                compiled.invokeFunction("jvm_arena_missing_only")
            } catch (e: DynamoException) {
                missingArena = e
            }
            expect(missingArena).not.toBeNull()
            expect(missingArena!!.payload).toBe("cap::ipc::missing")

            expect(hooks.log).toEqual(
                listOf(
                    "cap::audit::ping()",
                    "cap::math::scale(4,7)",
                    "cap::ipc::add#3:7[0+8->16/32]",
                    "cap::forbidden::named()"
                )
            )
            expect(compiled.stats.jvmInvocations > 0L).toBe(true)
            expect(compiled.stats.interpreterInvocations).toBe(0L)
        }
    }

    it("enforcesLoopFuelExhaustionViaOnLoopBackEdgeUnderO3AndKeysCacheWithDynbc") {
        val fuelHooks = JvmSyscallAndFuelHooks(maxLoopCallbacks = 2)
        val loopFn = DynamoIrBuilder(
            id = "sum_loop",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val bEntry = createBlock("entry")
            val bHeader = createBlock("header")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rI, 0L)
            constI64(rSum, 0L)
            constI64(rOne, 1L)
            jump(bHeader)

            switchToBlock(bHeader)
            cmpI64(rCond, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)

            switchToBlock(bBody)
            addI64(rSum, rSum, rI)
            addI64(rI, rI, rOne)
            jump(bHeader)

            switchToBlock(bExit)
            ret(rSum)
        }.build()

        val mod = DynamoModule(
            name = "LoopFuelAndCacheMod",
            packageName = "com.example.fuel",
            functions = listOf(loopFn),
            exports = listOf("sum_loop")
        )
        verifier.verifyModule(mod)

        val cache = JvmBytecodeCache()
        val engine = newEngine(cache)
        engine.compileModule(mod, fuelHooks).use { compiled ->
            // 100 iterations (< 256) completes normally without triggering fuel exhaustion
            expect(compiled.invokeFunction("sum_loop", arrayOf(100L))).toBe(4950L)
            expect(fuelHooks.backEdgeCallbacks.get()).toBe(0)

            // 1000 iterations triggers throttled onLoopBackEdge() every 256 iterations and aborts on callback #2
            var limitEx: DynamoExecutionLimitException? = null
            try {
                compiled.invokeFunction("sum_loop", arrayOf(1000L))
            } catch (e: DynamoExecutionLimitException) {
                limitEx = e
            }
            expect(limitEx).not.toBeNull()
            expect(limitEx!!.limitKind).toBe("loop_fuel")
            expect(fuelHooks.backEdgeCallbacks.get()).toBe(2)
            expect(compiled.stats.jvmInvocations > 0L).toBe(true)
            expect(compiled.stats.interpreterInvocations).toBe(0L)
        }

        // Verify cache hit with another custom-hook instance and miss when requiresLoopHooks differs
        engine.compileModule(mod, JvmSyscallAndFuelHooks()).use { hitMod ->
            expect(hitMod.cacheHit).toBe(true)
            expect(cache.hitCount).toBe(1L)
        }
        engine.compileModule(mod, DynamoDefaultRuntimeHooks.INSTANCE).use { defaultHooksMod ->
            expect(defaultHooksMod.cacheHit).toBe(false)
            expect(defaultHooksMod.invokeFunction("sum_loop", arrayOf(1000L))).toBe(499500L)
        }

        val keyWithLoop = cache.computeModuleKey(mod, requiresLoopHooks = true)
        val keyWithoutLoop = cache.computeModuleKey(mod, requiresLoopHooks = false)
        expect(keyWithLoop).not.toBe(keyWithoutLoop)
        expect(cache.computeFunctionKey(loopFn)).toBe(cache.computeFunctionKey(loopFn))
        expect(cache.computeFunctionKey(loopFn.copy(id = "sum_loop_v2"))).not.toBe(cache.computeFunctionKey(loopFn))
    }
}
