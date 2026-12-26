package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val wkWebViewBootstrapJsExecutionSuite = jestSuite("WkWebViewBootstrapJsExecutionTest") {
    it("probesWasmAvailabilityAndDetectsSimulatedLockdownMode") {
        val html = WkWebViewBootstrapScript.bootstrapHtmlSource()
        expect(html.contains("<!DOCTYPE html>")).toBe(true)
        expect(html.contains("probeWasmAvailability")).toBe(true)

        val host = WkBootstrapTestHost.createHost(simulateLockdown = false)
        val avail = WkBootstrapTestHost.probeAvailability(host)
        expect(avail.status).toBe("AVAILABLE")
        expect(avail.supportsSimd).toBe(true)

        val lockdownHost = WkBootstrapTestHost.createHost(simulateLockdown = true)
        val lockdownAvail = WkBootstrapTestHost.probeAvailability(lockdownHost)
        expect(lockdownAvail.status).toBe("UNAVAILABLE_LOCKDOWN_MODE")
        expect(lockdownAvail.supportsSimd).toBe(false)
    }

    it("executesCompiledWasmBatch100StepsBitExactAgainstInterpreterIncludingMathAndGrowth") {
        val stepFn = DynamoIrBuilder(
            id = "step_math_kernel",
            params = listOf(
                DynamoParamDecl("count", DynamoType.I32),
                DynamoParamDecl("offset", DynamoType.I32),
                DynamoParamDecl("alpha", DynamoType.F64)
            ),
            returnType = DynamoType.I32,
            effects = DynamoFunctionEffects(isNoThrow = true)
        ).apply {
            val rCount = allocReg(DynamoType.I32)
            val rOffset = allocReg(DynamoType.I32)
            val rAlpha = allocReg(DynamoType.F64)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rEight = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rByteOff = allocReg(DynamoType.I32)
            val rVal = allocReg(DynamoType.F64)
            val rSin = allocReg(DynamoType.F64)
            val rErf = allocReg(DynamoType.F64)
            val rNext = allocReg(DynamoType.F64)
            val rLen = allocReg(DynamoType.I32)
            val rAcc = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")

            switchToBlock(bEntry)
            loadParam(rCount, 0)
            loadParam(rOffset, 1)
            loadParam(rAlpha, 2)
            memLen(rLen)
            constI32(rI, 0)
            constI32(rOne, 1)
            constI32(rEight, 8)
            constF64(rAcc, 0.0)
            jump(bLoop)

            switchToBlock(bLoop)
            cmpI32(rCond, rI, rCount, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)

            switchToBlock(bBody)
            mulI32(rByteOff, rI, rEight)
            addI32(rByteOff, rByteOff, rOffset)
            memLoadF64(rVal, rByteOff)
            sinF64(rSin, rVal)
            erfF64(rErf, rSin)
            fmaF64(rNext, rAlpha, rErf, rVal)
            memStoreF64(rByteOff, rNext)
            addF64(rAcc, rAcc, rNext)
            addI32(rI, rI, rOne)
            jump(bLoop)

            switchToBlock(bExit)
            convF64ToI32(rOut, rAcc)
            addI32(rOut, rOut, rLen)
            ret(rOut)
        }.build()

        val mod = DynamoModule("bootstrap_math_mod", functions = listOf(stepFn))
        DynamoIrVerifier().verifyModule(mod)

        // Compile with HOST_IMPORTS_ONLY so JS bootstrap's math.sin, math.erf, math.fma imports are exercised!
        val compiler = WasmIrCompiler(
            optimizationLevel = DynamoOptimizationLevel.O3,
            mathStrategy = WasmMathIntrinsics.Strategy.HOST_IMPORTS_ONLY
        )
        val artifact = compiler.compileModule(mod)
        val exportName = artifact.findFunction("step_math_kernel")!!.exportName

        val host = WkBootstrapTestHost.createHost(simulateLockdown = false)
        WkBootstrapTestHost.instantiateModule(
            host = host,
            moduleId = "boot_mod",
            wasmBytes = artifact.wasmBytes,
            initialMemoryPages = 1,
            maxMemoryPages = 16
        )
        expect(WkBootstrapTestHost.activeModuleCount(host)).toBe(1)

        val interp = DynamoInterpreter(DynamoDefaultRuntimeHooks(), optimizationLevel = DynamoOptimizationLevel.O3)
        val interpCompiled = interp.compileModule(mod)
        val interpKernel = interpCompiled.resolveNumericKernel("step_math_kernel")!!

        val arenaInit = DynamoLinearArena(64)
        val arenaInterp = DynamoLinearArena(64)
        try {
            val initialValues = doubleArrayOf(0.25, -0.5, 1.125, 2.0, 42.0)
            arenaInit.copyFromDoubleArray(initialValues)
            arenaInterp.copyFromDoubleArray(initialValues)

            val initialBytes = WasmArenaDirtyTracker.readArenaRange(arenaInit, 0, arenaInit.byteLength)
            WkBootstrapTestHost.uploadSlice(host, "boot_mod", 0, initialBytes)

            val batchResult = WkBootstrapTestHost.runBatch(
                host = host,
                moduleId = "boot_mod",
                exportName = exportName,
                steps = 100,
                iArg0 = 4,
                iArg1 = 0,
                fArg0 = 0.05,
                inputSlices = emptyList(),
                outOffset = 0,
                outLength = 40
            )

            var expectedRc = 0
            for (step in 0 until 100) {
                expectedRc = interpKernel.invokeArena(arenaInterp, iArg0 = 4, iArg1 = 0, fArg0 = 0.05)
            }
            expect(batchResult.returnCode).toBe(expectedRc)
            expect(batchResult.outputSlices.size).toBe(1)
            expect(batchResult.outputSlices[0].byteOffset).toBe(0)
            expect(batchResult.outputSlices[0].bytes.size).toBe(40)

            WasmArenaDirtyTracker.writeArenaRange(arenaInit, 0, batchResult.outputSlices[0].bytes)
            for (i in 0 until 5) {
                expect(arenaInit.readF64At(i).toRawBits()).toBe(arenaInterp.readF64At(i).toRawBits())
            }

            // Verify memory growth beyond 1 WASM page (64 KiB) + uploadSlice/downloadSlice roundtrip
            val highPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            WkBootstrapTestHost.uploadSlice(host, "boot_mod", 70_000, highPayload)
            val downloaded = WkBootstrapTestHost.downloadSlice(host, "boot_mod", 70_000, 4)
            expect(downloaded.toList()).toEqual(highPayload.toList())

            expect(WkBootstrapTestHost.disposeModule(host, "boot_mod")).toBe(true)
            expect(WkBootstrapTestHost.activeModuleCount(host)).toBe(0)
        } finally {
            arenaInit.close()
            arenaInterp.close()
            interpCompiled.close()
            interp.close()
        }
    }

    it("usesSingleOriginDynamoWasmUrlsForBootWasmArenaAndPools") {
        expect(WkWebViewBootstrapScript.BOOT_URL.startsWith("dynamo-wasm://host/")).toBe(true)
        expect(WkWebViewBootstrapScript.WASM_URL_PREFIX.startsWith("dynamo-wasm://host/")).toBe(true)
        expect(WkWebViewBootstrapScript.ARENA_URL_PREFIX.startsWith("dynamo-wasm://host/")).toBe(true)
        expect(WkWebViewBootstrapScript.POOLS_URL_PREFIX.startsWith("dynamo-wasm://host/")).toBe(true)
        expect(WkWebViewBootstrapScript.HOST_ORIGIN).toBe("dynamo-wasm://host")
    }

    it("executesDynamicRuntimeOperationsWithSeedPoolsAndZeroSyscallIpc") {
        val fn = DynamoIrBuilder(
            id = "dyn_runtime_smoke",
            params = listOf(DynamoParamDecl("seed", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rSeed = allocReg(DynamoType.I32)
            val rBoxed = allocReg(DynamoType.Dynamic)
            val rStr = allocReg(DynamoType.Str)
            val rArr = allocReg(DynamoType.Dynamic)
            val rElem = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I32)
            val rZero = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            switchToBlock(bEntry)
            loadParam(rSeed, 0)
            constI32(rZero, 0)
            constStr(rStr, "dynamo")
            box(rBoxed, rSeed)
            newArray(rArr, intArrayOf(rBoxed))
            getIndex(rElem, rArr, rZero)
            unbox(rOut, rElem, DynamoType.I32)
            ret(rOut)
        }.build()

        val mod = DynamoModule("dyn_runtime_mod", functions = listOf(fn))
        DynamoIrVerifier().verifyModule(mod)
        val artifact = WasmIrCompiler(
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        ).compileModule(mod)

        val host = WkBootstrapTestHost.createHost()
        WkBootstrapTestHost.instantiateModule(host, "dyn_mod", artifact.wasmBytes, 1, 8)
        WkBootstrapTestHost.seedPools(host, "dyn_mod", WkWebViewBootstrapScript.buildPoolsJson(artifact))

        var syscallCount = 0
        val result = WkBootstrapTestHost.invokeExportAsync(
            host = host,
            moduleId = "dyn_mod",
            exportName = artifact.findFunction("dyn_runtime_smoke")!!.exportName,
            args = listOf(42),
            syscallHandler = {
                syscallCount++
                WasmHostSyscallReply(value = null)
            }
        )
        expect(result).toBe(42)
        expect(syscallCount).toBe(0)
        expect(WkBootstrapTestHost.disposeModule(host, "dyn_mod")).toBe(true)
    }

    it("executesMultiHopCooperativeNamedAndArenaSyscallsPreservingSpilledLocals") {
        val namedFn = DynamoIrBuilder(
            id = "coop_named_two_hop",
            params = listOf(
                DynamoParamDecl("seed", DynamoType.I32),
                DynamoParamDecl("wide", DynamoType.I64),
                DynamoParamDecl("ratio", DynamoType.F64)
            ),
            returnType = DynamoType.I32
        ).apply {
            val rSeed = allocReg(DynamoType.I32)
            val rWide = allocReg(DynamoType.I64)
            val rRatio = allocReg(DynamoType.F64)
            val rTag = allocReg(DynamoType.Str)
            val rRes1 = allocReg(DynamoType.Dynamic)
            val rRes2 = allocReg(DynamoType.Dynamic)
            val rUnbox1 = allocReg(DynamoType.I32)
            val rUnbox2 = allocReg(DynamoType.I32)
            val rWideI32 = allocReg(DynamoType.I32)
            val rRatioI32 = allocReg(DynamoType.I32)
            val rSum = allocReg(DynamoType.I32)

            val bEntry = createBlock("entry")
            switchToBlock(bEntry)
            loadParam(rSeed, 0)
            loadParam(rWide, 1)
            loadParam(rRatio, 2)
            constStr(rTag, "ctx")
            hostSyscall(rRes1, "host.first", intArrayOf(rTag))
            hostSyscall(rRes2, "host.second", intArrayOf(rRes1))
            unbox(rUnbox1, rRes1, DynamoType.I32)
            unbox(rUnbox2, rRes2, DynamoType.I32)
            convI64ToI32(rWideI32, rWide)
            convF64ToI32(rRatioI32, rRatio)
            addI32(rSum, rSeed, rUnbox1)
            addI32(rSum, rSum, rUnbox2)
            addI32(rSum, rSum, rWideI32)
            addI32(rSum, rSum, rRatioI32)
            ret(rSum)
        }.build()

        val arenaFn = DynamoIrBuilder(
            id = "coop_arena_echo",
            params = listOf(DynamoParamDecl("cap", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val rZero = allocReg(DynamoType.I32)
            val rLen = allocReg(DynamoType.I32)
            val rCap = allocReg(DynamoType.I32)
            val rOutLen = allocReg(DynamoType.I32)
            val bEntry = createBlock("entry")
            switchToBlock(bEntry)
            loadParam(rCap, 0)
            constI32(rZero, 0)
            constI32(rLen, 4)
            hostSyscallArena(rOutLen, "cap::arena::echo", 7, 3, rZero, rLen, rLen, rCap)
            ret(rOutLen)
        }.build()

        val mod = DynamoModule("coop_syscall_mod", functions = listOf(namedFn, arenaFn))
        DynamoIrVerifier().verifyModule(mod)
        val artifact = WasmIrCompiler(
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        ).compileModule(mod)
        expect(artifact.usesCooperativeSyscalls).toBe(true)

        val host = WkBootstrapTestHost.createHost()
        WkBootstrapTestHost.instantiateModule(host, "coop_mod", artifact.wasmBytes, 1, 8)
        WkBootstrapTestHost.seedPools(host, "coop_mod", WkWebViewBootstrapScript.buildPoolsJson(artifact))

        val seenTargets = mutableListOf<String>()
        val namedOut = WkBootstrapTestHost.invokeExportAsync(
            host = host,
            moduleId = "coop_mod",
            exportName = artifact.findFunction("coop_named_two_hop")!!.exportName,
            args = listOf(10, 20L, 3.0),
            syscallHandler = { req ->
                seenTargets.add(req.target)
                when (req.target) {
                    "host.first" -> WasmHostSyscallReply(value = 100)
                    "host.second" -> WasmHostSyscallReply(value = 5)
                    else -> WasmHostSyscallReply(errorType = "DynamoCapabilityDeniedException", errorMessage = "unexpected")
                }
            }
        )
        expect(seenTargets).toEqual(listOf("host.first", "host.second"))
        expect(namedOut).toBe(138)

        val reqPayload = byteArrayOf(1, 2, 3, 4)
        val respPayload = byteArrayOf(9, 8, 7, 6)
        WkBootstrapTestHost.uploadSlice(host, "coop_mod", 0, reqPayload)
        var arenaSawCap = -1
        var arenaSawOp = -1
        val arenaOut = WkBootstrapTestHost.invokeExportAsync(
            host = host,
            moduleId = "coop_mod",
            exportName = artifact.findFunction("coop_arena_echo")!!.exportName,
            args = listOf(4),
            syscallHandler = { req ->
                arenaSawCap = req.capId
                arenaSawOp = req.opId
                WasmHostSyscallReply(replyLength = respPayload.size, replyBytes = respPayload)
            }
        )
        expect(arenaSawCap).toBe(7)
        expect(arenaSawOp).toBe(3)
        expect(arenaOut).toBe(4)
        val echoed = WkBootstrapTestHost.downloadSlice(host, "coop_mod", 4, 4)
        expect(echoed.toList()).toEqual(respPayload.toList())
        expect(WkBootstrapTestHost.disposeModule(host, "coop_mod")).toBe(true)
    }

    it("routesDeniedCapabilitySyscallIntoUntypedAndTypedGuestCatch") {
        val untypedFn = DynamoIrBuilder(
            id = "catch_untyped_denied",
            params = emptyList(),
            returnType = DynamoType.I32
        ).apply {
            val rRes = allocReg(DynamoType.Dynamic)
            val rOk = allocReg(DynamoType.I32)
            val rCaught = allocReg(DynamoType.I32)
            val bEntry = createBlock("entry")
            val bCatch = createBlock("catch")
            addTryRegion(bEntry, bEntry, bCatch, catchTypeFqn = null)
            switchToBlock(bEntry)
            hostSyscall(rRes, "host.secret", intArrayOf())
            constI32(rOk, 1)
            ret(rOk)
            switchToBlock(bCatch)
            constI32(rCaught, 99)
            ret(rCaught)
        }.build()

        val typedFn = DynamoIrBuilder(
            id = "catch_typed_denied",
            params = emptyList(),
            returnType = DynamoType.I32
        ).apply {
            val rRes = allocReg(DynamoType.Dynamic)
            val rOk = allocReg(DynamoType.I32)
            val rCaught = allocReg(DynamoType.I32)
            val bEntry = createBlock("entry")
            val bCatch = createBlock("catch")
            addTryRegion(bEntry, bEntry, bCatch, catchTypeFqn = "DynamoCapabilityDeniedException")
            switchToBlock(bEntry)
            hostSyscall(rRes, "host.secret", intArrayOf())
            constI32(rOk, 1)
            ret(rOk)
            switchToBlock(bCatch)
            constI32(rCaught, 77)
            ret(rCaught)
        }.build()

        val mod = DynamoModule("denied_cap_mod", functions = listOf(untypedFn, typedFn))
        DynamoIrVerifier().verifyModule(mod)
        val artifact = WasmIrCompiler(
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        ).compileModule(mod)

        val host = WkBootstrapTestHost.createHost()
        WkBootstrapTestHost.instantiateModule(host, "denied_mod", artifact.wasmBytes, 1, 8)
        WkBootstrapTestHost.seedPools(host, "denied_mod", WkWebViewBootstrapScript.buildPoolsJson(artifact))

        val denyHandler = WasmHostSyscallHandler {
            WasmHostSyscallReply(errorType = "DynamoCapabilityDeniedException", errorMessage = "denied")
        }

        val untypedOut = WkBootstrapTestHost.invokeExportAsync(
            host = host,
            moduleId = "denied_mod",
            exportName = artifact.findFunction("catch_untyped_denied")!!.exportName,
            syscallHandler = denyHandler
        )
        expect(untypedOut).toBe(99)

        val typedOut = WkBootstrapTestHost.invokeExportAsync(
            host = host,
            moduleId = "denied_mod",
            exportName = artifact.findFunction("catch_typed_denied")!!.exportName,
            syscallHandler = denyHandler
        )
        expect(typedOut).toBe(77)
        expect(WkBootstrapTestHost.disposeModule(host, "denied_mod")).toBe(true)
    }

    it("stopsInfiniteLoopWithFuelWatchdogAndAllowsSubsequentFiniteCall") {
        val loopFn = DynamoIrBuilder(
            id = "bounded_or_infinite_loop",
            params = listOf(DynamoParamDecl("limit", DynamoType.I32)),
            returnType = DynamoType.I32,
            effects = DynamoFunctionEffects(isNoThrow = true)
        ).apply {
            val rLimit = allocReg(DynamoType.I32)
            val rI = allocReg(DynamoType.I32)
            val rOne = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val bEntry = createBlock("entry")
            val bLoop = createBlock("loop")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")
            switchToBlock(bEntry)
            loadParam(rLimit, 0)
            constI32(rI, 0)
            constI32(rOne, 1)
            jump(bLoop)
            switchToBlock(bLoop)
            cmpI32(rCond, rI, rLimit, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bBody, bExit)
            switchToBlock(bBody)
            addI32(rI, rI, rOne)
            jump(bLoop)
            switchToBlock(bExit)
            ret(rI)
        }.build()

        val mod = DynamoModule("fuel_watchdog_mod", functions = listOf(loopFn))
        DynamoIrVerifier().verifyModule(mod)
        val artifact = WasmIrCompiler(
            enableFuelWatchdog = true,
            enableCooperativeSyscalls = true
        ).compileModule(mod)
        expect(artifact.usesFuelGlobal).toBe(true)

        val host = WkBootstrapTestHost.createHost()
        WkBootstrapTestHost.instantiateModule(host, "fuel_mod", artifact.wasmBytes, 1, 8)
        WkBootstrapTestHost.seedPools(host, "fuel_mod", WkWebViewBootstrapScript.buildPoolsJson(artifact))
        val exportName = artifact.findFunction("bounded_or_infinite_loop")!!.exportName

        var trapped: Throwable? = null
        try {
            WkBootstrapTestHost.invokeExportAsync(
                host = host,
                moduleId = "fuel_mod",
                exportName = exportName,
                args = listOf(Int.MAX_VALUE),
                fuelLimit = 50L
            )
        } catch (t: Throwable) {
            trapped = t
        }
        expect(trapped is DynamoExecutionLimitException).toBe(true)

        val finiteOut = WkBootstrapTestHost.invokeExportAsync(
            host = host,
            moduleId = "fuel_mod",
            exportName = exportName,
            args = listOf(10),
            fuelLimit = 10_000L
        )
        expect(finiteOut).toBe(10)
        expect(WkBootstrapTestHost.disposeModule(host, "fuel_mod")).toBe(true)
    }
}
