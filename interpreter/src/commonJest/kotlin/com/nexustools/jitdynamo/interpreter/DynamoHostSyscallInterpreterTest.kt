package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class RecordingSyscallHooks : DynamoDefaultRuntimeHooks() {
    val log = ArrayList<String>()

    override fun hostSyscall(target: String, args: Array<Any?>): Any? {
        log.add("$target(${args.joinToString(",")})")
        return when (target) {
            "cap::math::scale" -> ((args[0] as Number).toInt() * 10) + (args[1] as Number).toInt()
            "cap::audit::ping" -> "pong"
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
        log.add("$target#$capId:$opId[$reqOffset+$reqLength->$respOffset/$respCapacity]")
        val a = arena.readI32(reqOffset)
        val b = arena.readI32(reqOffset + 4)
        arena.writeI32(respOffset, a + b)
        return 4
    }
}

@JestSuite
val dynamoHostSyscallInterpreterSuite = jestSuite("DynamoHostSyscallInterpreterTest") {
    val verifier = DynamoIrVerifier()

    it("executesNamedAndArenaHostSyscallsInInterpreter") {
        val hooks = RecordingSyscallHooks()

        val namedFn = DynamoIrBuilder(
            id = "call_named_syscall",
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
        verifier.verify(namedFn)

        val arenaFn = DynamoIrBuilder(
            id = "call_arena_syscall",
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
        verifier.verify(arenaFn)

        val module = DynamoModule(
            name = "host_syscall_mod",
            functions = listOf(namedFn, arenaFn),
            exports = listOf("call_named_syscall", "call_arena_syscall")
        )

        val interp = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O3)
        val compiled = interp.compileModule(module)
        try {
            val namedResult = compiled.invokeFunction("call_named_syscall", arrayOf(4, 7))
            expect(namedResult).toBe(47)

            val kernel = compiled.resolveNumericKernel("call_arena_syscall")!!
            DynamoLinearArena(64).use { arena ->
                val arenaResult = kernel.invokeArena(arena, iArg0 = 15, iArg1 = 27)
                // (15 + 27) + replyLen(4) = 46
                expect(arenaResult).toBe(46)
                expect(arena.readI32(16)).toBe(42)
            }
            expect(hooks.log).toEqual(
                listOf(
                    "cap::audit::ping()",
                    "cap::math::scale(4,7)",
                    "cap::ipc::add#3:7[0+8->16/32]"
                )
            )
        } finally {
            compiled.close()
        }
    }

    it("routesDeniedAndMissingArenaHostSyscallsThroughTryCatchAndPreservesUncaughtType") {
        val deniedUncaughtFn = DynamoIrBuilder(
            id = "denied_uncaught",
            returnType = DynamoType.Dynamic
        ).apply {
            val rRes = allocReg(DynamoType.Dynamic)
            hostSyscall(rRes, "cap::forbidden::op", line = 19)
            ret(rRes)
        }.build()

        val caughtFn = DynamoIrBuilder(
            id = "denied_caught",
            returnType = DynamoType.Dynamic
        ).apply {
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")
            val bDone = createBlock("done")
            val rRes = allocReg(DynamoType.Dynamic)
            val rCaught = allocReg(DynamoType.Dynamic)

            addTryRegion(tryStartBlock = bTry, tryEndBlock = bTry, catchBlock = bCatch, catchReg = rCaught)

            switchToBlock(bTry)
            hostSyscall(rRes, "cap::forbidden::caught")
            jump(bDone)

            switchToBlock(bCatch)
            catchException(rRes)
            jump(bDone)

            switchToBlock(bDone)
            ret(rRes)
        }.build()

        val missingArenaFn = DynamoIrBuilder(
            id = "missing_arena",
            returnType = DynamoType.I32
        ).apply {
            val rZ = allocReg(DynamoType.I32)
            val rLen = allocReg(DynamoType.I32)
            constI32(rZ, 0)
            hostSyscallArena(rLen, "cap::ipc::op", 1, 1, rZ, rZ, rZ, rZ)
            ret(rLen)
        }.build()

        verifier.verify(deniedUncaughtFn)
        verifier.verify(caughtFn)
        verifier.verify(missingArenaFn)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)

        var uncaught: DynamoCapabilityDeniedException? = null
        try {
            interp.execute(deniedUncaughtFn)
        } catch (e: DynamoCapabilityDeniedException) {
            uncaught = e
        }
        expect(uncaught).not.toBeNull()
        expect(uncaught!!.capabilityTarget).toBe("cap::forbidden::op")
        expect(uncaught.stackTraceLines.isNotEmpty()).toBe(true)

        val caughtPayload = interp.execute(caughtFn)
        expect(caughtPayload).toBe("cap::forbidden::caught")

        var missingArenaEx: DynamoException? = null
        try {
            interp.execute(missingArenaFn)
        } catch (e: DynamoException) {
            missingArenaEx = e
        }
        expect(missingArenaEx).not.toBeNull()
        expect(missingArenaEx!!.payload).toBe("cap::ipc::op")
    }
}
