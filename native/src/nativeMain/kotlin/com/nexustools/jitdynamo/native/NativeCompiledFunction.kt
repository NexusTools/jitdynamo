package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.interpreter.DynamoInterpretedFunction
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Tiered executable handle for a [DynamoFunctionDecl] capable of executing in Tier 0
 * ([DynamoInterpretedFunction]) and promoting to Tier 1 ([NativeExecutableMemory] or module
 * [NativeCodeSlab]), supporting direct native-to-native `CALL_DIRECT` dispatch and deterministic cleanup.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)
class NativeCompiledFunction internal constructor(
    override val declaration: DynamoFunctionDecl,
    private val hooks: DynamoRuntimeHooks,
    private val policy: DynamoTieringPolicy,
    private val stats: DynamoExecutionStats,
    private val trampoline: NativeRuntimeTrampoline,
    private val compiler: NativeIrCompiler,
    private val targetArchitecture: NativeArchitecture,
    private val functionLookup: MutableMap<String, DynamoCompiledFunction>,
    private val closureCompiler: (DynamoFunctionDecl) -> NativeCompiledFunction,
    private val interpretedFn: DynamoInterpretedFunction?,
    private val moduleCompileContext: NativeModuleCompileContext? = null,
    private val classHierarchy: NativeClassHierarchyTable? = moduleCompileContext?.classHierarchy,
    private val directCallTable: CArrayPointer<LongVar>? = null,
    private val moduleCalleeSlot: Int = -1,
    private val ownerSlab: NativeCodeSlab? = null,
    private val moduleAlreadyOptimized: Boolean = true,
    private val defaultLoopFuel: Long = Long.MAX_VALUE
) : DynamoCompiledFunction, AutoCloseable {

    private class NativeState(
        val unit: NativeCompiledUnit,
        val standaloneMemory: NativeExecutableMemory?,
        val slabSlice: NativeCodeSlab.Slice?,
        val meta: NativeFunctionRuntimeMeta,
        val metaRef: StableRef<NativeFunctionRuntimeMeta>
    ) {
        val entryAddressLong: Long
            get() = standaloneMemory?.entryAddressLong ?: slabSlice?.entryAddressLong ?: 0L

        fun invoke2(arg0: COpaquePointer?, arg1: COpaquePointer?): Long =
            standaloneMemory?.invoke2(arg0, arg1)
                ?: slabSlice?.invoke2(arg0, arg1)
                ?: throw DynamoException(null, "NativeState has no executable backing")
    }

    private val nativeState = AtomicReference<NativeState?>(null)
    private val compileAndPoolLockRef = AtomicReference<NativeConditionLock?>(null)
    private val contextPool = ArrayList<NativeExecutionContext>()

    private fun getOrCreateCompileAndPoolLock(): NativeConditionLock {
        compileAndPoolLockRef.load()?.let { return it }
        val created = NativeConditionLock()
        return if (compileAndPoolLockRef.compareAndSet(null, created)) {
            created
        } else {
            created.close()
            compileAndPoolLockRef.load() ?: created
        }
    }
    private val allContexts = ArrayList<NativeExecutionContext>()
    private val closedFlag = AtomicInt(0)
    private val reclaimedFlag = AtomicInt(0)
    private val promotionFailed = AtomicInt(0)
    private val nativeInvocationCounter = AtomicLong(0L)
    private val standaloneDrainGuard: NativeCallDrainGuard? =
        if (ownerSlab == null) NativeCallDrainGuard() else null
    private var ownerModule: NativeCompiledModule? = null

    var lastCallPeakObjectHandles: Int = 0
        private set

    override val icSlots: List<DynamoPolymorphicIC> =
        interpretedFn?.icSlots ?: declaration.icSlotNames.map { DynamoPolymorphicIC(it) }

    private val icSlotArray: Array<DynamoPolymorphicIC> = icSlots.toTypedArray()

    override val tier: DynamoExecutionTier
        get() = if (nativeState.load() != null) DynamoExecutionTier.NATIVE_JIT else DynamoExecutionTier.INTERPRETER

    override val invocationCount: Long
        get() = (interpretedFn?.invocationCount ?: 0L) + nativeInvocationCounter.load()

    override val backEdgeCount: Long
        get() = interpretedFn?.backEdgeCount ?: 0L

    val compiledCodeSizeBytes: Int
        get() = nativeState.load()?.unit?.machineCode?.size ?: 0

    internal val isClosed: Boolean
        get() = closedFlag.load() != 0

    internal val compiledUnitOrNull: NativeCompiledUnit?
        get() = nativeState.load()?.unit

    internal fun attachOwnerModule(module: NativeCompiledModule) {
        ownerModule = module
    }

    internal fun compileNativeNow(deferSlabSeal: Boolean = false) {
        if (closedFlag.load() != 0) {
            throw DynamoException(null, "NativeCompiledFunction '${declaration.name}' has been closed")
        }
        if (nativeState.load() != null) return

        getOrCreateCompileAndPoolLock().withLock {
            if (closedFlag.load() != 0) {
                throw DynamoException(null, "NativeCompiledFunction '${declaration.name}' has been closed")
            }
            if (nativeState.load() != null) return

            val unit = try {
                if (moduleCompileContext != null) {
                    val fnToEmit = if (moduleAlreadyOptimized) declaration else compiler.optimizeFunction(declaration, optimizeNested = false)
                    compiler.compileOptimized(fnToEmit, moduleCompileContext, originalFunction = declaration)
                } else {
                    compiler.compile(declaration)
                }
            } catch (e: Error) {
                throw e
            } catch (t: Throwable) {
                if (!policy.allowInterpreterFallback) {
                    throw DynamoException(
                        t,
                        "Native JIT compilation failed for '${declaration.name}' with allowInterpreterFallback=false: ${t.message}",
                        t
                    )
                }
                throw t
            }

            var standaloneMem: NativeExecutableMemory? = null
            var slabSlice: NativeCodeSlab.Slice? = null
            try {
                if (ownerSlab != null) {
                    slabSlice = if (deferSlabSeal) {
                        ownerSlab.allocateSliceDeferred(unit.machineCode)
                    } else {
                        ownerSlab.allocateAndSealSlice(unit.machineCode)
                    }
                } else {
                    standaloneMem = NativeExecutableMemory(unit.machineCode)
                }
            } catch (e: Error) {
                throw e
            } catch (t: Throwable) {
                if (!policy.allowInterpreterFallback) {
                    throw DynamoException(
                        t,
                        "Native executable memory allocation failed for '${declaration.name}': ${t.message}",
                        t
                    )
                }
                throw t
            }

            val meta = NativeFunctionRuntimeMeta(unit, icSlotArray, classHierarchy)
            val metaRef = StableRef.create(meta)
            val state = NativeState(unit, standaloneMem, slabSlice, meta, metaRef)
            nativeState.store(state)

            if (directCallTable != null && moduleCalleeSlot >= 0 && moduleAlreadyOptimized) {
                val baseIdx = moduleCalleeSlot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
                directCallTable[baseIdx + 1] = metaRef.asCPointer().toLong()
                // Full atomic seq_cst fence orders metaRef visibility before publishing fnPtr for ARM64 LDAR.
                directCallPublishFence.exchange(1)
                directCallTable[baseIdx] = state.entryAddressLong
            }
        }
    }

    internal fun tryPromoteToNative() {
        if (nativeState.load() != null || closedFlag.load() != 0 || promotionFailed.load() != 0) return
        if (policy.forceTier == DynamoExecutionTier.INTERPRETER) return
        if (!moduleAlreadyOptimized && invocationCount <= 1L && declaration.blocks.sumOf { it.instructions.size } > 2000) return
        try {
            compileNativeNow(deferSlabSeal = false)
        } catch (e: Error) {
            throw e
        } catch (t: Throwable) {
            promotionFailed.store(1)
            stats.recordPromotionFailure()
            policy.onPromotionFailure?.invoke(declaration.name, t)
            if (!policy.allowInterpreterFallback) {
                throw t
            }
        }
    }

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? =
        invokeWithCaptures(args, receiver, emptyArray())

    internal fun invokeWithCaptures(
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        val mod = ownerModule
        if (mod != null) {
            mod.enterCallFrame()
        } else {
            standaloneDrainGuard?.enterFrame("NativeCompiledFunction '${declaration.name}' has been closed")
        }
        return try {
            if (closedFlag.load() != 0) {
                val reentrantModuleDrain = reclaimedFlag.load() == 0 && (
                    (mod != null && mod.isClosed && mod.isActiveOnCurrentThread()) ||
                        (mod == null && standaloneDrainGuard?.isActiveOnCurrentThread == true)
                    )
                if (!reentrantModuleDrain) {
                    throw DynamoException(null, "NativeCompiledFunction '${declaration.name}' has been closed")
                }
            }
            val activeNative = nativeState.load()
            if (activeNative != null) {
                nativeInvocationCounter.fetchAndAdd(1)
                stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
                executeNative(activeNative, args, receiver, captures)
            } else if (policy.forceTier == DynamoExecutionTier.NATIVE_JIT || policy.invocationThreshold <= 0) {
                compileNativeNow(deferSlabSeal = false)
                val promoted = nativeState.load()
                    ?: throw DynamoException(null, "Native compilation produced null state for '${declaration.name}'")
                nativeInvocationCounter.fetchAndAdd(1)
                stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
                executeNative(promoted, args, receiver, captures)
            } else {
                val tier0 = interpretedFn
                    ?: throw DynamoException(null, "Interpreter fallback unavailable for '${declaration.name}'")
                if (captures.isEmpty()) {
                    tier0.invoke(args, receiver)
                } else {
                    tier0.invokeWithCaptures(args, receiver, captures)
                }
            }
        } finally {
            if (mod != null) {
                mod.exitCallFrame()
            } else {
                standaloneDrainGuard?.exitFrame(::reclaimResources)
            }
        }
    }

    private fun executeNative(
        state: NativeState,
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        if (state.unit.architecture != HOST_ARCH || targetArchitecture != HOST_ARCH) {
            throw DynamoException(
                null,
                "Cannot execute ${state.unit.architecture} machine code on host architecture $HOST_ARCH"
            )
        }

        val ctx = acquireContext(state)
        return try {
            ctx.prepareForCall(receiver, captures)
            val paramSlots = state.unit.paramSlotTypes
            val totalArgSlots = maxOf(paramSlots.size, args.size + captures.size, 1)
            val argsBuffer = ctx.ensureScratchArgsBuffer(totalArgSlots)
            val declaredParamCount = state.unit.compiledFunction.params.size
            for (i in paramSlots.indices) {
                val argVal = when {
                    i < declaredParamCount -> if (i < args.size) args[i] else null
                    (i - declaredParamCount) in captures.indices ->
                        captures[i - declaredParamCount]
                    i in args.indices -> args[i]
                    else -> null
                }
                val encoded = ctx.encodeToRaw64(argVal, paramSlots[i])
                argsBuffer[i] = encoded
                if (argVal is DynamoLinearArena && ctx.activeArena == null) {
                    val handle = if (DynamoRegisterClass.fromType(paramSlots[i]) == DynamoRegisterClass.OBJ_REF) {
                        encoded.toInt()
                    } else {
                        -1
                    }
                    ctx.setActiveArena(argVal, handle)
                }
            }
            if (ctx.activeArena == null) {
                for (arg in args) {
                    if (arg is DynamoLinearArena) {
                        ctx.setActiveArena(arg, -1)
                        break
                    }
                }
            }

            val rawRet = argsBuffer.usePinned { argsPin ->
                state.invoke2(ctx.framePtr, argsPin.addressOf(0))
            }
            lastCallPeakObjectHandles = ctx.peakObjectHandleCount

            rethrowIfPendingException(ctx)

            when (ctx.frameSlots[NativeFrameLayout.SLOT_RETURN_KIND]) {
                NativeFrameLayout.RETURN_VOID -> Unit
                NativeFrameLayout.RETURN_BOOL -> rawRet != 0L
                NativeFrameLayout.RETURN_I8 -> rawRet.toByte()
                NativeFrameLayout.RETURN_U8 -> rawRet.toInt() and 0xFF
                NativeFrameLayout.RETURN_I16 -> rawRet.toShort()
                NativeFrameLayout.RETURN_I32 -> rawRet.toInt()
                NativeFrameLayout.RETURN_I64 -> rawRet
                NativeFrameLayout.RETURN_F32 -> Double.fromBits(rawRet).toFloat()
                NativeFrameLayout.RETURN_F64 -> Double.fromBits(rawRet)
                NativeFrameLayout.RETURN_OBJ_HANDLE -> ctx.resolveObjectHandle(rawRet.toInt())
                else -> rawRet
            }
        } finally {
            ctx.releaseCallState()
            releaseContext(ctx)
        }
    }

    internal fun executeNumericKernel(
        arena: DynamoLinearArena,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        passArenaParam: Boolean
    ): Int {
        val mod = ownerModule
        if (mod != null) {
            mod.enterCallFrame()
        } else {
            standaloneDrainGuard?.enterFrame("NativeCompiledFunction '${declaration.name}' has been closed")
        }
        return try {
            if (closedFlag.load() != 0) {
                val reentrantModuleDrain = reclaimedFlag.load() == 0 && (
                    (mod != null && mod.isClosed && mod.isActiveOnCurrentThread()) ||
                        (mod == null && standaloneDrainGuard?.isActiveOnCurrentThread == true)
                    )
                if (!reentrantModuleDrain) {
                    throw DynamoException(null, "NativeCompiledFunction '${declaration.name}' has been closed")
                }
            }
            var state = nativeState.load()
            if (state == null) {
                if (policy.forceTier == DynamoExecutionTier.INTERPRETER) {
                    val tier0 = interpretedFn
                        ?: throw DynamoException(null, "Interpreter unavailable for '${declaration.name}'")
                    val callArgs: Array<Any?> = if (passArenaParam) {
                        arrayOf(arena, iArg0, iArg1, fArg0)
                    } else {
                        arrayOf(iArg0, iArg1, fArg0)
                    }
                    val raw = tier0.invoke(callArgs, null)
                    return when (raw) {
                        null, Unit -> 0
                        is Int -> raw
                        is Number -> raw.toInt()
                        is Boolean -> if (raw) 1 else 0
                        else -> DynamoValueCodec.toInt(raw)
                    }
                }
                compileNativeNow(deferSlabSeal = false)
                state = nativeState.load()
                    ?: throw DynamoException(null, "Native compilation produced null state for '${declaration.name}'")
            }
            if (state.unit.architecture != HOST_ARCH || targetArchitecture != HOST_ARCH) {
                throw DynamoException(
                    null,
                    "Cannot execute ${state.unit.architecture} machine code on host architecture $HOST_ARCH"
                )
            }
            nativeInvocationCounter.fetchAndAdd(1)
            stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)

            val ctx = acquireContext(state)
            try {
                val hasObjRefs = state.unit.compiledFunction.registerTypes.any {
                    DynamoRegisterClass.fromType(it) == DynamoRegisterClass.OBJ_REF
                }
                ctx.prepareForNumericKernel(arena, zeroRegSlots = hasObjRefs)
                val paramSlots = state.unit.paramSlotTypes
                val argsBuffer = ctx.ensureScratchArgsBuffer(maxOf(paramSlots.size, 4))
                if (passArenaParam) {
                    if (paramSlots.isNotEmpty()) {
                        argsBuffer[0] = arena.nativeAddressOrZero()
                    }
                    if (paramSlots.size > 1) {
                        argsBuffer[1] = encodeNumericArg(iArg0.toLong(), iArg0.toDouble(), paramSlots[1])
                    }
                    if (paramSlots.size > 2) {
                        argsBuffer[2] = encodeNumericArg(iArg1.toLong(), iArg1.toDouble(), paramSlots[2])
                    }
                    if (paramSlots.size > 3) {
                        argsBuffer[3] = encodeNumericArg(fArg0.toLong(), fArg0, paramSlots[3])
                    }
                } else {
                    if (paramSlots.isNotEmpty()) {
                        argsBuffer[0] = encodeNumericArg(iArg0.toLong(), iArg0.toDouble(), paramSlots[0])
                    }
                    if (paramSlots.size > 1) {
                        argsBuffer[1] = encodeNumericArg(iArg1.toLong(), iArg1.toDouble(), paramSlots[1])
                    }
                    if (paramSlots.size > 2) {
                        argsBuffer[2] = encodeNumericArg(fArg0.toLong(), fArg0, paramSlots[2])
                    }
                }

                val rawRet = argsBuffer.usePinned { argsPin ->
                    state.invoke2(ctx.framePtr, argsPin.addressOf(0))
                }
                lastCallPeakObjectHandles = ctx.peakObjectHandleCount
                rethrowIfPendingException(ctx)

                when (ctx.frameSlots[NativeFrameLayout.SLOT_RETURN_KIND]) {
                    NativeFrameLayout.RETURN_VOID -> 0
                    NativeFrameLayout.RETURN_BOOL -> if (rawRet != 0L) 1 else 0
                    NativeFrameLayout.RETURN_I8,
                    NativeFrameLayout.RETURN_U8,
                    NativeFrameLayout.RETURN_I16,
                    NativeFrameLayout.RETURN_I32,
                    NativeFrameLayout.RETURN_I64 -> rawRet.toInt()
                    NativeFrameLayout.RETURN_F32 -> Double.fromBits(rawRet).toFloat().toInt()
                    NativeFrameLayout.RETURN_F64 -> Double.fromBits(rawRet).toInt()
                    NativeFrameLayout.RETURN_OBJ_HANDLE -> DynamoValueCodec.toInt(ctx.resolveObjectHandle(rawRet.toInt()))
                    else -> rawRet.toInt()
                }
            } finally {
                ctx.releaseNumericKernelState()
                releaseContext(ctx)
            }
        } finally {
            if (mod != null) {
                mod.exitCallFrame()
            } else {
                standaloneDrainGuard?.exitFrame(::reclaimResources)
            }
        }
    }

    private fun encodeNumericArg(intVal: Long, doubleVal: Double, targetType: DynamoType): Long = when (targetType) {
        DynamoType.Bool -> if (intVal != 0L) 1L else 0L
        DynamoType.I8 -> intVal.toByte().toLong()
        DynamoType.U8 -> intVal and 0xFFL
        DynamoType.I16 -> intVal.toShort().toLong()
        DynamoType.I32 -> intVal.toInt().toLong()
        DynamoType.I64 -> intVal
        DynamoType.F32 -> doubleVal.toFloat().toDouble().toRawBits()
        DynamoType.F64 -> doubleVal.toRawBits()
        else -> intVal
    }

    private fun rethrowIfPendingException(ctx: NativeExecutionContext) {
        if (ctx.hasPendingException != 0 || ctx.frameSlots[NativeFrameLayout.SLOT_EXC_FLAG] != 0L) {
            val traceLines = ctx.materializeStackTrace()
            val pending = ctx.pendingException
            when {
                pending is DynamoException -> throw pending.withStackTrace(traceLines)
                pending != null -> throw DynamoException(
                    payload = ctx.pendingExceptionPayload ?: pending,
                    message = pending.message ?: "Dynamo runtime exception",
                    cause = pending,
                    stackTraceLines = traceLines
                )
                else -> throw DynamoException(
                    payload = ctx.pendingExceptionPayload,
                    stackTraceLines = traceLines
                )
            }
        }
    }

    private fun acquireContext(state: NativeState): NativeExecutionContext {
        getOrCreateCompileAndPoolLock().withLock {
            if (contextPool.isNotEmpty()) {
                return contextPool.removeAt(contextPool.lastIndex)
            }
        }
        val ctx = NativeExecutionContext(
            hooks = hooks,
            primaryMeta = state.meta,
            stats = stats,
            callTablePtr = trampoline.callTablePtr,
            directCallTablePtr = directCallTable,
            primaryMetaRefPtr = state.metaRef.asCPointer().toLong(),
            functionLookup = functionLookup,
            closureExecutorFactory = { decl, captures ->
                val compiledClosure = closureCompiler(decl)
                val executor: (Array<Any?>) -> Any? = { callArgs ->
                    compiledClosure.invokeWithCaptures(callArgs, null, captures)
                }
                executor
            },
            initialLoopFuel = defaultLoopFuel
        )
        val closedDuringAlloc = getOrCreateCompileAndPoolLock().withLock {
            if (reclaimedFlag.load() != 0) {
                true
            } else {
                allContexts.add(ctx)
                false
            }
        }
        if (closedDuringAlloc) {
            ctx.close()
            throw DynamoException(null, "NativeCompiledFunction '${declaration.name}' has been closed")
        }
        return ctx
    }

    private fun releaseContext(ctx: NativeExecutionContext) {
        val closeImmediately = getOrCreateCompileAndPoolLock().withLock {
            if (closedFlag.load() != 0) {
                allContexts.remove(ctx)
                true
            } else {
                contextPool.add(ctx)
                false
            }
        }
        if (closeImmediately) {
            ctx.close()
        }
    }

    internal fun markClosedFromModule() {
        if (!closedFlag.compareAndSet(0, 1)) return
        if (directCallTable != null && moduleCalleeSlot >= 0) {
            val baseIdx = moduleCalleeSlot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
            directCallTable[baseIdx] = 0L
            directCallTable[baseIdx + 1] = 0L
        }
    }

    internal fun reclaimFromModule() {
        markClosedFromModule()
        reclaimResources()
    }

    override fun close() {
        if (ownerModule != null) {
            // Module owns W^X slab & call draining; mark closed & unlink directCallTable slot immediately.
            markClosedFromModule()
            return
        }
        standaloneDrainGuard?.close(
            onBeforeWait = { markClosedFromModule() },
            onReclaim = ::reclaimResources
        )
    }

    private fun reclaimResources() {
        val lock = compileAndPoolLockRef.load()
        if (lock == null) {
            reclaimedFlag.store(1)
            for (ic in icSlots) {
                ic.reset()
            }
            return
        }
        val contextsSnapshot = lock.withLock {
            reclaimedFlag.store(1)
            val snapshot = allContexts.toList()
            allContexts.clear()
            contextPool.clear()
            snapshot
        }
        for (ctx in contextsSnapshot) {
            ctx.close()
        }
        for (ic in icSlots) {
            ic.reset()
        }
        val state = nativeState.exchange(null)
        if (state != null) {
            state.standaloneMemory?.close()
            state.meta.close()
            state.metaRef.dispose()
        }
        lock.close()
    }

    private companion object {
        val HOST_ARCH: NativeArchitecture = NativeArchitecture.currentHost()
        val directCallPublishFence = AtomicInt(0)
    }
}
