package com.nexustools.jitdynamo.android

import com.nexustools.jitdynamo.interpreter.DynamoInterpretedFunction
import com.nexustools.jitdynamo.interpreter.DynamoInterpretedModule
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.native.NativeClassHierarchyTable
import com.nexustools.jitdynamo.native.NativeCompiledUnit
import com.nexustools.jitdynamo.native.NativeFrameLayout
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Compiled Android module handle owning sealed W^X code allocations (or Tier 0 fallback),
 * direct call tables, zero-copy direct [ByteBuffer] arena bindings, and condition-drained teardown.
 */
class AndroidNativeCompiledModule internal constructor(
    override val declaration: DynamoModule,
    val moduleKey: String,
    val generation: Long,
    val capability: AndroidJitCapabilityStatus,
    val activeTierReason: String,
    private val stats: DynamoExecutionStats,
    private val bridgeOps: AndroidNativeBridgeOps,
    private val nativeFunctions: List<AndroidNativeFunctionEntry>,
    private val interpretedModule: DynamoInterpretedModule?,
    private val directCallTableBuffer: ByteBuffer?,
    private val directCallTablePtr: Long,
    private val classHierarchyTable: NativeClassHierarchyTable?,
    private val hooks: DynamoRuntimeHooks? = null,
    private val onCloseCallback: ((AndroidNativeCompiledModule) -> Unit)? = null
) : DynamoCompiledModule, AutoCloseable {

    internal class AndroidNativeFunctionEntry(
        val unit: NativeCompiledUnit,
        val codeHandlePtr: Long,
        val codeByteLength: Int
    ) {
        val invocationCounter = AtomicLong(0L)
        val icSlots: List<DynamoPolymorphicIC> =
            unit.compiledFunction.icSlotNames.map { DynamoPolymorphicIC(it) }
        val maxFrameSlots: Int =
            NativeFrameLayout.HEADER_SLOT_COUNT + unit.frameRegSlotCount + unit.maxArgStagingSlots
    }

    private inner class NativeCompiledFunctionAdapter(
        private val entry: AndroidNativeFunctionEntry
    ) : DynamoCompiledFunction {
        override val declaration: DynamoFunctionDecl
            get() = entry.unit.compiledFunction

        override val tier: DynamoExecutionTier
            get() = DynamoExecutionTier.NATIVE_JIT

        override val invocationCount: Long
            get() = entry.invocationCounter.get()

        override val backEdgeCount: Long
            get() = 0L

        override val icSlots: List<DynamoPolymorphicIC>
            get() = entry.icSlots

        override fun invoke(args: Array<Any?>, receiver: Any?): Any? {
            enterCallFrame()
            return try {
                invokeNativeEntry(entry, args)
            } finally {
                exitCallFrame()
            }
        }
    }

    private val drainLock = Any()
    private var closed = false
    private var inFlightCalls = 0
    private var reclaimed = false
    private val activeThreadDepth = ThreadLocal.withInitial { 0 }

    private val functionsById = LinkedHashMap<String, DynamoCompiledFunction>()
    private val functionsByName = LinkedHashMap<String, DynamoCompiledFunction>()
    private val nativeEntriesById = LinkedHashMap<String, AndroidNativeFunctionEntry>()
    private val nativeEntriesByName = LinkedHashMap<String, AndroidNativeFunctionEntry>()

    init {
        if (interpretedModule != null) {
            for ((id, fn) in interpretedModule.compiledFunctionsById) {
                functionsById[id] = fn
                if (fn.declaration.name !in functionsByName) {
                    functionsByName[fn.declaration.name] = fn
                }
            }
        } else {
            for (entry in nativeFunctions) {
                val fn = NativeCompiledFunctionAdapter(entry)
                val decl = entry.unit.compiledFunction
                functionsById[decl.id] = fn
                if (decl.name !in functionsByName) {
                    functionsByName[decl.name] = fn
                }
                nativeEntriesById[decl.id] = entry
                if (decl.name !in nativeEntriesByName) {
                    nativeEntriesByName[decl.name] = entry
                }
            }
        }
    }

    val isClosed: Boolean
        get() = synchronized(drainLock) { closed }

    override val tier: DynamoExecutionTier
        get() = if (interpretedModule != null) {
            DynamoExecutionTier.INTERPRETER
        } else {
            DynamoExecutionTier.NATIVE_JIT
        }

    override val functions: Map<String, DynamoCompiledFunction>
        get() = functionsById

    override fun getFunction(idOrName: String): DynamoCompiledFunction? =
        functionsById[idOrName] ?: functionsByName[idOrName]

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        enterCallFrame()
        return try {
            val fn = getFunction(idOrName)
                ?: throw IllegalArgumentException("Function '$idOrName' not found in module '${declaration.name}'")
            val nativeEntry = nativeEntriesById[idOrName] ?: nativeEntriesByName[idOrName]
            if (nativeEntry != null) {
                invokeNativeEntry(nativeEntry, args)
            } else {
                fn.invoke(args, receiver)
            }
        } finally {
            exitCallFrame()
        }
    }

    override fun executeTopLevelInit(): Any? {
        enterCallFrame()
        return try {
            val topInit = declaration.topLevelInit ?: return Unit
            val nativeEntry = nativeEntriesById[topInit.id]
            if (nativeEntry != null) {
                invokeNativeEntry(nativeEntry, emptyArray())
            } else {
                interpretedModule?.executeTopLevelInit() ?: Unit
            }
        } finally {
            exitCallFrame()
        }
    }

    override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? {
        val nativeEntry = nativeEntriesById[idOrName] ?: nativeEntriesByName[idOrName]
        if (nativeEntry != null) {
            val decl = nativeEntry.unit.compiledFunction
            val firstType = decl.params.firstOrNull()?.type
            val passArenaParam = firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
            return object : DynamoNumericKernel {
                override val name: String = decl.name

                override fun invokeArena(arena: DynamoLinearArena, iArg0: Int, iArg1: Int, fArg0: Double): Int {
                    enterCallFrame()
                    return try {
                        executeNativeNumericKernel(nativeEntry, arena, iArg0, iArg1, fArg0, passArenaParam)
                    } finally {
                        exitCallFrame()
                    }
                }
            }
        }

        val interpKernel = interpretedModule?.resolveNumericKernel(idOrName) ?: return null
        return object : DynamoNumericKernel {
            override val name: String = interpKernel.name

            override fun invokeArena(arena: DynamoLinearArena, iArg0: Int, iArg1: Int, fArg0: Double): Int {
                enterCallFrame()
                return try {
                    interpKernel.invokeArena(arena, iArg0, iArg1, fArg0)
                } finally {
                    exitCallFrame()
                }
            }
        }
    }

    override fun close() {
        var shouldReclaim = false
        synchronized(drainLock) {
            if (closed) return
            closed = true
            if (activeThreadDepth.get() == 0) {
                while (inFlightCalls > 0) {
                    (drainLock as Object).wait()
                }
                if (!reclaimed) {
                    reclaimed = true
                    shouldReclaim = true
                }
            }
        }
        if (shouldReclaim) {
            reclaimResources()
        }
    }

    private fun enterCallFrame() {
        synchronized(drainLock) {
            val depth = activeThreadDepth.get()
            if (closed && depth == 0) {
                throw DynamoException(null, "AndroidNativeCompiledModule '${declaration.name}' has been closed")
            }
            inFlightCalls++
            activeThreadDepth.set(depth + 1)
        }
    }

    private fun exitCallFrame() {
        var shouldReclaim = false
        synchronized(drainLock) {
            val depth = activeThreadDepth.get()
            if (depth > 0) {
                activeThreadDepth.set(depth - 1)
            }
            inFlightCalls--
            if (closed && inFlightCalls == 0 && !reclaimed) {
                reclaimed = true
                shouldReclaim = true
                (drainLock as Object).notifyAll()
            }
        }
        if (shouldReclaim) {
            reclaimResources()
        }
    }

    private fun invokeNativeEntry(entry: AndroidNativeFunctionEntry, args: Array<Any?>): Any? {
        val paramSlots = entry.unit.paramSlotTypes
        val paramValues = LongArray(paramSlots.size)
        var arenaPtr = 0L
        var arenaBytes = 0
        var activeArena: DynamoLinearArena? = null

        for (i in paramSlots.indices) {
            val argVal = if (i < args.size) args[i] else null
            if (argVal is DynamoLinearArena) {
                val resolvedPtr = resolveArenaAddress(argVal)
                if (arenaPtr == 0L) {
                    arenaPtr = resolvedPtr
                    arenaBytes = argVal.byteLength
                    activeArena = argVal
                }
                paramValues[i] = if (DynamoRegisterClass.fromType(paramSlots[i]) == DynamoRegisterClass.OBJ_REF) {
                    resolvedPtr
                } else {
                    encodeArgToRaw64(argVal, paramSlots[i], resolvedPtr)
                }
            } else {
                paramValues[i] = encodeArgToRaw64(argVal, paramSlots[i], 0L)
            }
        }
        if (arenaPtr == 0L) {
            for (arg in args) {
                if (arg is DynamoLinearArena) {
                    arenaPtr = resolveArenaAddress(arg)
                    arenaBytes = arg.byteLength
                    activeArena = arg
                    break
                }
            }
        }

        val hookBridge = hooks?.let { activeHooks ->
            AndroidPluginHookBridge(
                hooks = activeHooks,
                symbols = entry.unit.compiledFunction.constantPool.symbols,
                arena = activeArena
            )
        }

        entry.invocationCounter.incrementAndGet()
        val result = bridgeOps.executeKernel(
            entryPtr = entry.codeHandlePtr,
            directCallTablePtr = directCallTablePtr,
            fnMetaPtr = 0L,
            arenaPtr = arenaPtr,
            arenaBytes = arenaBytes,
            argKindFlags = 0,
            paramValues = paramValues,
            hookBridge = hookBridge,
            maxFrameSlots = entry.maxFrameSlots
        )
        recordNativeStats(result)
        checkResultStatus(entry.unit.compiledFunction.name, result)
        return decodeReturnValue(entry.unit.compiledFunction.returnType, result)
    }

    private fun executeNativeNumericKernel(
        entry: AndroidNativeFunctionEntry,
        arena: DynamoLinearArena,
        iArg0: Int,
        iArg1: Int,
        fArg0: Double,
        passArenaParam: Boolean
    ): Int {
        val arenaPtr = resolveArenaAddress(arena)
        val arenaBytes = arena.byteLength
        val paramSlots = entry.unit.paramSlotTypes
        val paramValues = LongArray(paramSlots.size)

        if (passArenaParam) {
            if (paramSlots.isNotEmpty()) paramValues[0] = arenaPtr
            if (paramSlots.size > 1) paramValues[1] = encodeNumericArg(iArg0.toLong(), iArg0.toDouble(), paramSlots[1])
            if (paramSlots.size > 2) paramValues[2] = encodeNumericArg(iArg1.toLong(), iArg1.toDouble(), paramSlots[2])
            if (paramSlots.size > 3) paramValues[3] = encodeNumericArg(fArg0.toLong(), fArg0, paramSlots[3])
        } else {
            if (paramSlots.isNotEmpty()) paramValues[0] = encodeNumericArg(iArg0.toLong(), iArg0.toDouble(), paramSlots[0])
            if (paramSlots.size > 1) paramValues[1] = encodeNumericArg(iArg1.toLong(), iArg1.toDouble(), paramSlots[1])
            if (paramSlots.size > 2) paramValues[2] = encodeNumericArg(fArg0.toLong(), fArg0, paramSlots[2])
        }

        val hookBridge = hooks?.let { activeHooks ->
            AndroidPluginHookBridge(
                hooks = activeHooks,
                symbols = entry.unit.compiledFunction.constantPool.symbols,
                arena = arena
            )
        }

        entry.invocationCounter.incrementAndGet()
        val result = bridgeOps.executeKernel(
            entryPtr = entry.codeHandlePtr,
            directCallTablePtr = directCallTablePtr,
            fnMetaPtr = 0L,
            arenaPtr = arenaPtr,
            arenaBytes = arenaBytes,
            argKindFlags = 0,
            paramValues = paramValues,
            hookBridge = hookBridge,
            maxFrameSlots = entry.maxFrameSlots
        )
        recordNativeStats(result)
        checkResultStatus(entry.unit.compiledFunction.name, result)
        return decodeNumericInt(result)
    }

    private fun resolveArenaAddress(arena: DynamoLinearArena): Long {
        if (arena.isClosed) {
            throw IllegalStateException("DynamoLinearArena is closed")
        }
        val directBuf = arena.platformBackingOrNull() as? ByteBuffer
        if (directBuf != null && directBuf.isDirect) {
            return bridgeOps.directBufferAddress(directBuf)
        }
        return arena.nativeAddressOrZero()
    }

    private fun recordNativeStats(result: LongArray) {
        stats.recordInvocation(DynamoExecutionTier.NATIVE_JIT)
        if (result.size > 2 && result[2] > 1L) {
            stats.nativeInvocations += (result[2] - 1L)
        }
    }

    private fun checkResultStatus(fnName: String, result: LongArray) {
        if (result.isEmpty()) {
            throw DynamoException(null, "Native execution returned empty result for '$fnName'")
        }
        if (result[0] < 0L) {
            throw DynamoException(null, "Native execution raised runtime exception in '$fnName'")
        }
    }

    private fun decodeReturnValue(declaredReturnType: DynamoType, result: LongArray): Any? {
        val kind = result[0]
        val raw = if (result.size > 1) result[1] else 0L
        return when (kind) {
            NativeFrameLayout.RETURN_VOID -> if (declaredReturnType == DynamoType.Void) Unit else raw
            NativeFrameLayout.RETURN_BOOL -> raw != 0L
            NativeFrameLayout.RETURN_I8 -> raw.toByte()
            NativeFrameLayout.RETURN_U8 -> raw.toInt() and 0xFF
            NativeFrameLayout.RETURN_I16 -> raw.toShort()
            NativeFrameLayout.RETURN_I32 -> raw.toInt()
            NativeFrameLayout.RETURN_I64 -> raw
            NativeFrameLayout.RETURN_F32 -> Double.fromBits(raw).toFloat()
            NativeFrameLayout.RETURN_F64 -> Double.fromBits(raw)
            else -> raw
        }
    }

    private fun decodeNumericInt(result: LongArray): Int {
        val kind = result[0]
        val raw = if (result.size > 1) result[1] else 0L
        return when (kind) {
            NativeFrameLayout.RETURN_VOID -> 0
            NativeFrameLayout.RETURN_BOOL -> if (raw != 0L) 1 else 0
            NativeFrameLayout.RETURN_I8,
            NativeFrameLayout.RETURN_U8,
            NativeFrameLayout.RETURN_I16,
            NativeFrameLayout.RETURN_I32,
            NativeFrameLayout.RETURN_I64 -> raw.toInt()
            NativeFrameLayout.RETURN_F32 -> Double.fromBits(raw).toFloat().toInt()
            NativeFrameLayout.RETURN_F64 -> Double.fromBits(raw).toInt()
            else -> raw.toInt()
        }
    }

    private fun encodeArgToRaw64(value: Any?, targetType: DynamoType, arenaAddr: Long): Long {
        if (value is DynamoLinearArena) return arenaAddr
        return when (targetType) {
            DynamoType.Bool -> if (DynamoValueCodec.toBoolean(value)) 1L else 0L
            DynamoType.I8 -> DynamoValueCodec.toLong(value).toByte().toLong()
            DynamoType.U8 -> DynamoValueCodec.toLong(value) and 0xFFL
            DynamoType.I16 -> DynamoValueCodec.toLong(value).toShort().toLong()
            DynamoType.I32 -> DynamoValueCodec.toInt(value).toLong()
            DynamoType.I64 -> DynamoValueCodec.toLong(value)
            DynamoType.F32 -> DynamoValueCodec.toDouble(value).toFloat().toDouble().toRawBits()
            DynamoType.F64 -> DynamoValueCodec.toDouble(value).toRawBits()
            else -> when (value) {
                null -> 0L
                is Boolean -> if (value) 1L else 0L
                is Double -> value.toRawBits()
                is Float -> value.toDouble().toRawBits()
                is Number -> value.toLong()
                else -> 0L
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

    private fun coerceToInt(raw: Any?): Int = when (raw) {
        null, Unit -> 0
        is Int -> raw
        is Number -> raw.toInt()
        is Boolean -> if (raw) 1 else 0
        else -> DynamoValueCodec.toInt(raw)
    }

    private fun reclaimResources() {
        try {
            onCloseCallback?.invoke(this)
        } finally {
            if (directCallTableBuffer != null) {
                val cap = directCallTableBuffer.capacity()
                var off = 0
                while (off + 8 <= cap) {
                    directCallTableBuffer.putLong(off, 0L)
                    off += 8
                }
            }
            for (entry in nativeFunctions) {
                if (entry.codeHandlePtr != 0L && entry.codeByteLength > 0) {
                    bridgeOps.freeCode(entry.codeHandlePtr, entry.codeByteLength)
                }
                for (ic in entry.icSlots) {
                    ic.reset()
                }
            }
            functionsById.clear()
            functionsByName.clear()
            nativeEntriesById.clear()
            nativeEntriesByName.clear()
            classHierarchyTable?.clear()
        }
    }
}
