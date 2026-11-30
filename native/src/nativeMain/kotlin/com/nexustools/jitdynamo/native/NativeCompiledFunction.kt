package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.interpreter.DynamoInterpretedFunction
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Tiered executable handle for a [DynamoFunctionDecl] capable of executing in Tier 0
 * ([DynamoInterpretedFunction]) and promoting to Tier 1 ([NativeExecutableMemory]),
 * supporting direct native-to-native `CALL_DIRECT` dispatch and deterministic W^X cleanup.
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
    private val moduleCalleeSlot: Int = -1
) : DynamoCompiledFunction, AutoCloseable {

    private class NativeState(
        val unit: NativeCompiledUnit,
        val memory: NativeExecutableMemory,
        val meta: NativeFunctionRuntimeMeta,
        val metaRef: StableRef<NativeFunctionRuntimeMeta>
    )

    private var nativeState: NativeState? = null
    private val contextPool = ArrayList<NativeExecutionContext>()
    private val allContexts = ArrayList<NativeExecutionContext>()
    private val closedFlag = AtomicInt(0)
    private val inFlightCalls = AtomicInt(0)
    private var nativeInvocationCounter: Long = 0L

    var lastCallPeakObjectHandles: Int = 0
        private set

    override val icSlots: List<DynamoPolymorphicIC> =
        interpretedFn?.icSlots ?: declaration.icSlotNames.map { DynamoPolymorphicIC(it) }

    private val icSlotArray: Array<DynamoPolymorphicIC> = icSlots.toTypedArray()

    override val tier: DynamoExecutionTier
        get() = if (nativeState != null) DynamoExecutionTier.NATIVE_JIT else DynamoExecutionTier.INTERPRETER

    override val invocationCount: Long
        get() = (interpretedFn?.invocationCount ?: 0L) + nativeInvocationCounter

    override val backEdgeCount: Long
        get() = interpretedFn?.backEdgeCount ?: 0L

    internal val isClosed: Boolean
        get() = closedFlag.load() != 0

    internal val compiledUnitOrNull: NativeCompiledUnit?
        get() = nativeState?.unit

    internal fun compileNativeNow() {
        check(closedFlag.load() == 0) { "NativeCompiledFunction '${declaration.name}' has been closed" }
        if (nativeState != null) return
        val unit = try {
            if (moduleCompileContext != null) {
                compiler.compileOptimized(declaration, moduleCompileContext)
            } else {
                compiler.compile(declaration)
            }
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
        val memory = try {
            NativeExecutableMemory(unit.machineCode)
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
        val state = NativeState(unit, memory, meta, metaRef)
        nativeState = state

        if (directCallTable != null && moduleCalleeSlot >= 0) {
            val baseIdx = moduleCalleeSlot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
            directCallTable[baseIdx + 1] = metaRef.asCPointer().toLong()
            directCallTable[baseIdx] = memory.entryAddressLong
        }
    }

    internal fun tryPromoteToNative() {
        if (nativeState != null || closedFlag.load() != 0) return
        if (policy.forceTier == DynamoExecutionTier.INTERPRETER) return
        try {
            compileNativeNow()
        } catch (t: Throwable) {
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
        check(closedFlag.load() == 0) { "NativeCompiledFunction '${declaration.name}' has been closed" }
        inFlightCalls.fetchAndAdd(1)
        if (closedFlag.load() != 0) {
            inFlightCalls.fetchAndAdd(-1)
            throw IllegalStateException("NativeCompiledFunction '${declaration.name}' has been closed")
        }
        return try {
            val activeNative = nativeState
            if (activeNative != null) {
                nativeInvocationCounter++
                stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
                executeNative(activeNative, args, receiver, captures)
            } else if (policy.forceTier == DynamoExecutionTier.NATIVE_JIT || policy.invocationThreshold <= 0) {
                compileNativeNow()
                val promoted = nativeState
                    ?: throw DynamoException(null, "Native compilation produced null state for '${declaration.name}'")
                nativeInvocationCounter++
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
            inFlightCalls.fetchAndAdd(-1)
        }
    }

    private fun executeNative(
        state: NativeState,
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        val hostArch = NativeArchitecture.currentHost()
        if (state.unit.architecture != hostArch || targetArchitecture != hostArch) {
            throw DynamoException(
                null,
                "Cannot execute ${state.unit.architecture} machine code on host architecture $hostArch"
            )
        }

        val ctx = acquireContext(state)
        return try {
            ctx.prepareForCall(receiver, captures)
            val paramSlots = state.unit.paramSlotTypes
            val totalArgSlots = maxOf(paramSlots.size, args.size + captures.size, 1)
            val argsBuffer = LongArray(totalArgSlots)
            val declaredParamCount = state.unit.compiledFunction.params.size
            for (i in paramSlots.indices) {
                val argVal = when {
                    i < declaredParamCount -> if (i < args.size) args[i] else null
                    (i - declaredParamCount) in captures.indices ->
                        captures[i - declaredParamCount]
                    i in args.indices -> args[i]
                    else -> null
                }
                argsBuffer[i] = ctx.encodeToRaw64(argVal, paramSlots[i])
            }

            val rawRet = argsBuffer.usePinned { argsPin ->
                state.memory.invoke2(ctx.framePtr, argsPin.addressOf(0))
            }
            lastCallPeakObjectHandles = ctx.peakObjectHandleCount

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

    private fun acquireContext(state: NativeState): NativeExecutionContext {
        if (contextPool.isNotEmpty()) {
            return contextPool.removeAt(contextPool.lastIndex)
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
            }
        )
        allContexts.add(ctx)
        return ctx
    }

    private fun releaseContext(ctx: NativeExecutionContext) {
        if (closedFlag.load() != 0) {
            ctx.close()
        } else {
            contextPool.add(ctx)
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(0, 1)) return
        if (directCallTable != null && moduleCalleeSlot >= 0) {
            val baseIdx = moduleCalleeSlot * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
            directCallTable[baseIdx] = 0L
            directCallTable[baseIdx + 1] = 0L
        }
        while (inFlightCalls.load() > 0) {
            yieldNativeThread()
        }
        for (ctx in allContexts) {
            ctx.close()
        }
        allContexts.clear()
        contextPool.clear()
        for (ic in icSlots) {
            ic.reset()
        }
        nativeState?.let { state ->
            state.memory.close()
            state.meta.clearCaches()
            state.metaRef.dispose()
        }
        nativeState = null
    }
}
