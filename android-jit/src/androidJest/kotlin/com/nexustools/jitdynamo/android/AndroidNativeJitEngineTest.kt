package com.nexustools.jitdynamo.android

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.native.NativeArchitecture
import com.nexustools.jitdynamo.native.NativeCallingConvention
import com.nexustools.jitdynamo.native.NativeFrameLayout
import com.nexustools.jitdynamo.native.NativeIrCompiler
import com.nexustools.jitdynamo.native.NativeModuleCompileContext
import com.nexustools.jitdynamo.spi.DynamoCapabilityDeniedException
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.nio.ByteBuffer
import java.nio.ByteOrder

private class MockAndroidNativeBridgeOps(
    override val isLoaded: Boolean = true,
    private val abi: String = "arm64-v8a",
    private val pageSize: Int = 16384,
    private val probeCode: Int = 0
) : AndroidNativeBridgeOps {
    data class SealedBlock(val handlePtr: Long, val code: ByteArray)
    data class KernelCall(
        val entryPtr: Long,
        val directCallTablePtr: Long,
        val arenaPtr: Long,
        val arenaBytes: Int,
        val paramValues: LongArray,
        val maxFrameSlots: Int
    )

    private var nextCodeHandle = 0x1000_0000L
    private var nextBufferAddr = 0x2000_0000L
    private val bufferAddresses = LinkedHashMap<ByteBuffer, Long>()

    val sealedBlocks = LinkedHashMap<Long, SealedBlock>()
    val freedHandles = ArrayList<Pair<Long, Int>>()
    val kernelCalls = ArrayList<KernelCall>()
    var nextKernelReturnKind: Long = NativeFrameLayout.RETURN_I32
    var nextKernelReturnValue: Long = 0L
    var customKernelHandler: ((KernelCall) -> LongArray)? = null

    override fun abiName(): String = abi

    override fun pageSizeBytes(): Int = pageSize

    override fun probeWxCapability(): Int = probeCode

    override fun allocAndSealCode(code: ByteArray): Long {
        if (!isLoaded) throw DynamoException(null, "JNI not loaded")
        val handle = nextCodeHandle
        nextCodeHandle += 0x1000L
        sealedBlocks[handle] = SealedBlock(handle, code.copyOf())
        return handle
    }

    override fun freeCode(handlePtr: Long, byteLength: Int) {
        sealedBlocks.remove(handlePtr)
        freedHandles.add(handlePtr to byteLength)
    }

    override fun directBufferAddress(buffer: ByteBuffer?): Long {
        if (buffer == null || !buffer.isDirect) return 0L
        return bufferAddresses.getOrPut(buffer) {
            val addr = nextBufferAddr
            nextBufferAddr += 0x1_0000L
            addr
        }
    }

    override fun executeKernel(
        entryPtr: Long,
        directCallTablePtr: Long,
        fnMetaPtr: Long,
        arenaPtr: Long,
        arenaBytes: Int,
        argKindFlags: Int,
        paramValues: LongArray,
        hookBridge: Any?,
        maxFrameSlots: Int,
        loopFuel: Long,
        maxCallDepth: Int
    ): LongArray {
        val call = KernelCall(
            entryPtr = entryPtr,
            directCallTablePtr = directCallTablePtr,
            arenaPtr = arenaPtr,
            arenaBytes = arenaBytes,
            paramValues = paramValues.copyOf(),
            maxFrameSlots = maxFrameSlots
        )
        kernelCalls.add(call)
        customKernelHandler?.let { return it(call) }
        return longArrayOf(nextKernelReturnKind, nextKernelReturnValue, 1L)
    }
}

private fun buildSampleNumericModule(sourceFile: String = "android_numeric.dyn"): DynamoModule {
    val addFn = DynamoIrBuilder(
        id = "add_i32",
        params = listOf(DynamoParamDecl("a", DynamoType.I32), DynamoParamDecl("b", DynamoType.I32)),
        returnType = DynamoType.I32
    ).apply {
        val rA = allocReg(DynamoType.I32)
        val rB = allocReg(DynamoType.I32)
        val rSum = allocReg(DynamoType.I32)
        loadParam(rA, 0)
        loadParam(rB, 1)
        addI32(rSum, rA, rB)
        ret(rSum)
    }.build()

    val arenaKernel = DynamoIrBuilder(
        id = "sum_arena",
        params = listOf(
            DynamoParamDecl("count", DynamoType.I32),
            DynamoParamDecl("offset", DynamoType.I32),
            DynamoParamDecl("scale", DynamoType.F64)
        ),
        returnType = DynamoType.I32
    ).apply {
        val rCount = allocReg(DynamoType.I32)
        val rOffset = allocReg(DynamoType.I32)
        val rScale = allocReg(DynamoType.F64)
        val rIdx = allocReg(DynamoType.I32)
        val rOne = allocReg(DynamoType.I32)
        val rEight = allocReg(DynamoType.I32)
        val rCond = allocReg(DynamoType.Bool)
        val rByteOff = allocReg(DynamoType.I32)
        val rVal = allocReg(DynamoType.F64)
        val rAcc = allocReg(DynamoType.F64)
        val rOut = allocReg(DynamoType.I32)

        val bEntry = createBlock("entry")
        val bLoop = createBlock("loop")
        val bBody = createBlock("body")
        val bExit = createBlock("exit")

        switchToBlock(bEntry)
        loadParam(rCount, 0)
        loadParam(rOffset, 1)
        loadParam(rScale, 2)
        constI32(rIdx, 0)
        constI32(rOne, 1)
        constI32(rEight, 8)
        constF64(rAcc, 0.0)
        jump(bLoop)

        switchToBlock(bLoop)
        cmpI32(rCond, rIdx, rCount, DynamoCmpPredicate.LT)
        branchIfTrue(rCond, bBody, bExit)

        switchToBlock(bBody)
        mulI32(rByteOff, rIdx, rEight)
        addI32(rByteOff, rByteOff, rOffset)
        memLoadF64(rVal, rByteOff)
        mulF64(rVal, rVal, rScale)
        memStoreF64(rByteOff, rVal)
        addF64(rAcc, rAcc, rVal)
        addI32(rIdx, rIdx, rOne)
        jump(bLoop)

        switchToBlock(bExit)
        convF64ToI32(rOut, rAcc)
        ret(rOut)
    }.build()

    val initFn = DynamoIrBuilder(
        id = "__top_init",
        params = emptyList(),
        returnType = DynamoType.I32
    ).apply {
        val rOut = allocReg(DynamoType.I32)
        constI32(rOut, 7)
        ret(rOut)
    }.build()

    val module = DynamoModule(
        name = "android_numeric_module",
        sourceFile = sourceFile,
        topLevelInit = initFn,
        functions = listOf(addFn, arenaKernel)
    )
    DynamoIrVerifier().verifyModule(module)
    return module
}

@JestSuite
val androidNativeJitEngineSuite = jestSuite("AndroidNativeJitEngineTest") {
    it("mapsAllFourAndroidAbisAndRejectsUnsupportedAbis") {
        expect(NativeArchitecture.fromAndroidAbi("arm64-v8a")).toBe(NativeArchitecture.AArch64)
        expect(NativeArchitecture.fromAndroidAbi("armeabi-v7a")).toBe(NativeArchitecture.Arm32)
        expect(NativeArchitecture.fromAndroidAbi("x86_64")).toBe(NativeArchitecture.X86_64)
        expect(NativeArchitecture.fromAndroidAbi("x86")).toBe(NativeArchitecture.X86)
        expect(NativeArchitecture.fromAndroidAbi("riscv64")).toBe(null)
        expect(NativeArchitecture.fromAndroidAbi("mips64")).toBe(null)

        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.AArch64))
            .toBe(NativeCallingConvention.AndroidArm64Abi)
        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.Arm32))
            .toBe(NativeCallingConvention.AndroidArm32Abi)
        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.X86_64))
            .toBe(NativeCallingConvention.SysVAmd64Abi)
        expect(NativeArchitecture.androidAbiFor(NativeArchitecture.X86))
            .toBe(NativeCallingConvention.AndroidX86Abi)
    }

    it("usesDirectLittleEndianByteBufferInAndroidDynamoLinearArena") {
        val arena = DynamoLinearArena(64)
        try {
            val backing = arena.platformBackingOrNull()
            expect(backing is ByteBuffer).toBe(true)
            val buf = backing as ByteBuffer
            expect(buf.isDirect).toBe(true)
            expect(buf.order()).toBe(ByteOrder.LITTLE_ENDIAN)

            arena.writeF64(0, -0.0)
            expect(arena.readF64(0).toRawBits()).toBe((-0.0).toRawBits())
            arena.writeF64At(1, 12.5)
            expect(arena.readF64At(1)).toBe(12.5)
            expect(buf.getDouble(8)).toBe(12.5)

            arena.writeI32(16, -0x01020304)
            expect(arena.readI32(16)).toBe(-0x01020304)
            expect(buf.getInt(16)).toBe(-0x01020304)

            arena.writeI64(24, 0x1122334455667788L)
            expect(arena.readI64(24)).toBe(0x1122334455667788L)
            expect(buf.getLong(24)).toBe(0x1122334455667788L)

            arena.writeU8(32, 0xFE)
            expect(arena.readU8(32)).toBe(0xFE)

            // Overlapping forward & backward copyRange (> 8 bytes and < 8 bytes)
            for (i in 0 until 20) {
                arena.writeU8(i, i + 10)
            }
            arena.copyRange(dstByteOffset = 9, srcByteOffset = 0, length = 11)
            for (i in 0 until 11) {
                expect(arena.readU8(9 + i)).toBe(i + 10)
            }
            arena.copyRange(dstByteOffset = 0, srcByteOffset = 9, length = 11)
            for (i in 0 until 11) {
                expect(arena.readU8(i)).toBe(i + 10)
            }

            // Fill & grow to a larger direct ByteBuffer
            arena.fillBytes(40, 12, 0x3C.toByte())
            for (i in 40 until 52) {
                expect(arena.readU8(i)).toBe(0x3C)
            }
            arena.grow(256)
            val grownBuf = arena.platformBackingOrNull() as ByteBuffer
            expect(grownBuf.isDirect).toBe(true)
            expect(grownBuf !== buf).toBe(true)
            expect(arena.readU8(45)).toBe(0x3C)
            expect(arena.readI64(200)).toBe(0L)
        } finally {
            arena.close()
        }

        expect(arena.isClosed).toBe(true)
        expect(arena.platformBackingOrNull()).toBe(null)
    }

    it("compilesIrModulesForAllFourAndroidAbis") {
        val module = buildSampleNumericModule()
        val abis = listOf("arm64-v8a", "x86_64", "armeabi-v7a", "x86")
        for (abiName in abis) {
            val arch = NativeArchitecture.fromAndroidAbi(abiName)!!
            val abi = NativeArchitecture.androidAbiFor(arch)
            val compiler = NativeIrCompiler(abi = abi, optimizationLevel = DynamoOptimizationLevel.O3)
            val optimized = compiler.optimizeModule(module)
            val ctx = NativeModuleCompileContext(optimized)
            val units = ctx.functions.map { fn -> compiler.compileOptimized(fn, ctx) }
            expect(units.size).toBe(3)
            for (unit in units) {
                expect(unit.architecture).toBe(arch)
                expect(unit.abi).toBe(abi)
                expect(unit.machineCode.isNotEmpty()).toBe(true)
            }
        }
    }

    it("fallsBackToInterpreterOrThrowsBasedOnPolicyWhenJniOrWxUnavailable") {
        val module = buildSampleNumericModule()
        val hooks = DynamoDefaultRuntimeHooks()

        // 1. JNI not loaded + allowInterpreterFallback = true
        val jniMissingStats = DynamoExecutionStats()
        val jniMissingEngine = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = true),
            stats = jniMissingStats,
            optimizationLevel = DynamoOptimizationLevel.O3,
            bridgeOps = MockAndroidNativeBridgeOps(isLoaded = false, abi = "arm64-v8a"),
            hostAbiOverride = "arm64-v8a"
        )
        try {
            expect(jniMissingEngine.capability.state)
                .toBe(AndroidJitCapabilityStatus.State.UNAVAILABLE_JNI_NOT_LOADED)
            expect(jniMissingEngine.capability.isJitAvailable).toBe(false)

            val compiled = jniMissingEngine.compileModule(module, hooks)
            expect(compiled.tier).toBe(DynamoExecutionTier.INTERPRETER)
            expect(compiled.invokeFunction("add_i32", arrayOf(19, 23))).toBe(42)

            val arena = DynamoLinearArena(64)
            try {
                arena.writeF64At(0, 2.0)
                arena.writeF64At(1, 3.0)
                val kernel = compiled.resolveNumericKernel("sum_arena")!!
                val sum = kernel.invokeArena(arena, iArg0 = 2, iArg1 = 0, fArg0 = 4.0)
                expect(sum).toBe(20)
                expect(arena.readF64At(0)).toBe(8.0)
                expect(arena.readF64At(1)).toBe(12.0)
            } finally {
                arena.close()
            }
            expect(jniMissingStats.interpreterInvocations > 0L).toBe(true)
            expect(jniMissingStats.nativeInvocations).toBe(0L)
        } finally {
            jniMissingEngine.close()
        }

        // 2. W^X execmem denied + allowInterpreterFallback = false -> throws DynamoException
        val wxDeniedEngine = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false),
            stats = DynamoExecutionStats(),
            optimizationLevel = DynamoOptimizationLevel.O3,
            bridgeOps = MockAndroidNativeBridgeOps(isLoaded = true, abi = "arm64-v8a", probeCode = -13),
            hostAbiOverride = "arm64-v8a"
        )
        try {
            expect(wxDeniedEngine.capability.state)
                .toBe(AndroidJitCapabilityStatus.State.UNAVAILABLE_WX_EXECMEM_DENIED)
            expect { wxDeniedEngine.compileModule(module, hooks) }.toThrow(DynamoException::class)
        } finally {
            wxDeniedEngine.close()
        }

        // 3. Unsupported ABI (riscv64) + allowInterpreterFallback = false -> throws DynamoException
        val riscvEngine = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false),
            stats = DynamoExecutionStats(),
            optimizationLevel = DynamoOptimizationLevel.O3,
            bridgeOps = MockAndroidNativeBridgeOps(isLoaded = true, abi = "riscv64", probeCode = 0),
            hostAbiOverride = "riscv64"
        )
        try {
            expect(riscvEngine.capability.state)
                .toBe(AndroidJitCapabilityStatus.State.UNAVAILABLE_UNSUPPORTED_ABI)
            expect(riscvEngine.capability.architecture).toBe(null)
            expect { riscvEngine.compileModule(module, hooks) }.toThrow(DynamoException::class)
        } finally {
            riscvEngine.close()
        }
    }

    it("executesNativeJitWithZeroCopyDirectArenaAndReclaimsSealedCodeOnEvictAndClose") {
        val module = buildSampleNumericModule(sourceFile = "src/math/kernel.dyn")
        val hooks = DynamoDefaultRuntimeHooks()
        val stats = DynamoExecutionStats()
        val mockBridge = MockAndroidNativeBridgeOps(
            isLoaded = true,
            abi = "arm64-v8a",
            pageSize = 16384,
            probeCode = 0
        )

        val engine = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false),
            stats = stats,
            optimizationLevel = DynamoOptimizationLevel.O3,
            bridgeOps = mockBridge,
            hostAbiOverride = "arm64-v8a"
        )
        try {
            expect(engine.capability.state).toBe(AndroidJitCapabilityStatus.State.AVAILABLE)
            expect(engine.capability.isJitAvailable).toBe(true)
            expect(engine.capability.architecture).toBe(NativeArchitecture.AArch64)
            expect(engine.capability.pageSizeBytes).toBe(16384)

            val compiled = engine.compileModule(module, hooks, moduleKey = "mod_v1")
            expect(compiled.tier).toBe(DynamoExecutionTier.NATIVE_JIT)
            expect(engine.activeModuleCount).toBe(1)
            expect(mockBridge.sealedBlocks.size).toBe(3)

            // Verify top-level init & function invocation
            mockBridge.nextKernelReturnKind = NativeFrameLayout.RETURN_I32
            mockBridge.nextKernelReturnValue = 7L
            expect(compiled.executeTopLevelInit()).toBe(7)

            mockBridge.customKernelHandler = { call ->
                val sum = call.paramValues[0] + call.paramValues[1]
                longArrayOf(NativeFrameLayout.RETURN_I32, sum, 1L)
            }
            expect(compiled.invokeFunction("add_i32", arrayOf(15, 27))).toBe(42)

            // Verify zero-copy direct ByteBuffer arena resolution in resolveNumericKernel
            val arena = DynamoLinearArena(128)
            try {
                val directBuf = arena.platformBackingOrNull() as ByteBuffer
                val expectedArenaAddr = mockBridge.directBufferAddress(directBuf)
                expect(expectedArenaAddr != 0L).toBe(true)

                mockBridge.customKernelHandler = { call ->
                    expect(call.arenaPtr).toBe(expectedArenaAddr)
                    expect(call.arenaBytes).toBe(128)
                    expect(call.directCallTablePtr != 0L).toBe(true)
                    expect(call.paramValues[0]).toBe(4L)
                    expect(call.paramValues[1]).toBe(16L)
                    expect(Double.fromBits(call.paramValues[2])).toBe(2.5)
                    longArrayOf(NativeFrameLayout.RETURN_I32, 99L, 1L)
                }
                val kernel = compiled.resolveNumericKernel("sum_arena")!!
                expect(kernel.invokeArena(arena, iArg0 = 4, iArg1 = 16, fArg0 = 2.5)).toBe(99)
            } finally {
                arena.close()
            }

            expect(stats.nativeInvocations).toBe(3L)
            expect(stats.interpreterInvocations).toBe(0L)

            // Evict by key and verify all 3 sealed machine-code blocks are freed
            expect(engine.evictModule("mod_v1")).toBe(true)
            expect(engine.activeModuleCount).toBe(0)
            expect(mockBridge.sealedBlocks.isEmpty()).toBe(true)
            expect(mockBridge.freedHandles.size).toBe(3)
            expect { compiled.invokeFunction("add_i32", arrayOf(1, 2)) }.toThrow(DynamoException::class)

            // Recompile & test invalidateFile
            val compiled2 = engine.compileModule(module, hooks, moduleKey = "mod_v2")
            expect(mockBridge.sealedBlocks.size).toBe(3)
            expect(engine.invalidateFile("src\\math\\kernel.dyn")).toBe(1)
            expect(compiled2.isClosed).toBe(true)
            expect(mockBridge.sealedBlocks.isEmpty()).toBe(true)
            expect(mockBridge.freedHandles.size).toBe(6)
        } finally {
            engine.close()
        }
    }

    it("bridgesArenaHostSyscallsCapabilityDenialsAndLoopFuelExhaustion") {
        val arena = DynamoLinearArena(128)
        try {
            arena.writeI32(0, 77)
            var backEdgeCalls = 0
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
                    if (target == "fs::denied") {
                        throw DynamoCapabilityDeniedException(target)
                    }
                    val input = arena.readI32(reqOffset)
                    arena.writeI32(respOffset, input + capId * 10 + opId)
                    return 4
                }

                override fun onLoopBackEdge() {
                    backEdgeCalls++
                }
            }

            val bridge = AndroidPluginHookBridge(
                hooks = hooks,
                symbols = arrayOf("fs::read", "fs::denied"),
                arena = arena
            )

            // Allowed arena syscall
            val written = bridge.onHostSyscallArena(
                symbolIndex = 0,
                capId = 2,
                opId = 3,
                reqOff = 0,
                reqLen = 4,
                respOff = 16,
                respCap = 32
            )
            expect(written).toBe(4)
            expect(arena.readI32(16)).toBe(100)

            // Denied capability throws DynamoCapabilityDeniedException
            expect {
                bridge.onHostSyscallArena(
                    symbolIndex = 1,
                    capId = 2,
                    opId = 9,
                    reqOff = 0,
                    reqLen = 4,
                    respOff = 16,
                    respCap = 32
                )
            }.toThrow(DynamoCapabilityDeniedException::class)

            // Out-of-bounds symbol index throws DynamoException
            expect {
                bridge.onHostSyscallArena(
                    symbolIndex = 99,
                    capId = 0,
                    opId = 0,
                    reqOff = 0,
                    reqLen = 0,
                    respOff = 0,
                    respCap = 0
                )
            }.toThrow(DynamoException::class)

            // Null arena throws DynamoException
            val noArenaBridge = AndroidPluginHookBridge(
                hooks = hooks,
                symbols = arrayOf("fs::read"),
                arena = null
            )
            expect {
                noArenaBridge.onHostSyscallArena(0, 0, 0, 0, 0, 0, 0)
            }.toThrow(DynamoException::class)

            // Loop fuel exhaustion calls hook and throws DynamoExecutionLimitException
            expect { bridge.onLoopFuelExhausted() }.toThrow(DynamoExecutionLimitException::class)
            expect(backEdgeCalls).toBe(1)
        } finally {
            arena.close()
        }
    }

    it("compilesWithLoopFuelCheckEnabledAndFallsBackWhenWxDenied") {
        val module = buildSampleNumericModule()
        val hooks = DynamoDefaultRuntimeHooks()

        // Compilation with enableLoopFuelCheck = true produces larger sealed native code
        val mockUnchecked = MockAndroidNativeBridgeOps(isLoaded = true, abi = "arm64-v8a", probeCode = 0)
        val mockChecked = MockAndroidNativeBridgeOps(isLoaded = true, abi = "arm64-v8a", probeCode = 0)
        val engineUnchecked = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false),
            stats = DynamoExecutionStats(),
            optimizationLevel = DynamoOptimizationLevel.O2,
            enableLoopFuelCheck = false,
            bridgeOps = mockUnchecked,
            hostAbiOverride = "arm64-v8a"
        )
        val engineChecked = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = false),
            stats = DynamoExecutionStats(),
            optimizationLevel = DynamoOptimizationLevel.O2,
            enableLoopFuelCheck = true,
            bridgeOps = mockChecked,
            hostAbiOverride = "arm64-v8a"
        )
        try {
            engineUnchecked.compileModule(module, hooks, moduleKey = "unchecked")
            engineChecked.compileModule(module, hooks, moduleKey = "checked")
            val uncheckedBytes = mockUnchecked.sealedBlocks.values.sumOf { it.code.size }
            val checkedBytes = mockChecked.sealedBlocks.values.sumOf { it.code.size }
            expect(checkedBytes > uncheckedBytes).toBe(true)
        } finally {
            engineUnchecked.close()
            engineChecked.close()
        }

        // Tier 0 fallback when W^X is denied and allowInterpreterFallback = true
        val fallbackEngine = AndroidNativeJitEngine(
            policy = DynamoTieringPolicy(allowInterpreterFallback = true),
            stats = DynamoExecutionStats(),
            optimizationLevel = DynamoOptimizationLevel.O2,
            enableLoopFuelCheck = true,
            bridgeOps = MockAndroidNativeBridgeOps(isLoaded = true, abi = "arm64-v8a", probeCode = -13),
            hostAbiOverride = "arm64-v8a"
        )
        try {
            val compiled = fallbackEngine.compileModule(module, hooks, moduleKey = "fallback")
            expect(compiled.tier).toBe(DynamoExecutionTier.INTERPRETER)
            expect(compiled.invokeFunction("add_i32", arrayOf(15, 27))).toBe(42)
        } finally {
            fallbackEngine.close()
        }
    }
}
