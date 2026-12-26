package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoStackTraceLine
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import kotlinx.cinterop.Arena
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.COpaque
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong

private enum class NativeFinallyAction {
    JUMP_TARGET,
    RETURN_VALUE,
    RETHROW_EXCEPTION
}

private class NativePendingFinally(
    val region: DynamoTryRegion,
    val action: NativeFinallyAction,
    val targetBlock: Int = -1,
    val returnRawValue: Long = 0L,
    val returnKind: Long = NativeFrameLayout.RETURN_VOID,
    val exceptionPayload: Any? = null,
    val exceptionThrowable: Throwable? = null,
    val originBlock: Int = -1,
    val originPcOffset: Int = -1
)

private class FrameFinallyState {
    val stack = ArrayList<NativePendingFinally>(2)
    val completed = HashSet<DynamoTryRegion>(2)
}

/**
 * Per-invocation managed + pinned-native execution context shared between JIT machine code
 * (pinned via `framePtr` in `R12`/`X19`) and C-ABI runtime trampolines.
 */
@OptIn(ExperimentalForeignApi::class)
internal class NativeExecutionContext(
    val hooks: DynamoRuntimeHooks,
    val primaryMeta: NativeFunctionRuntimeMeta,
    val stats: DynamoExecutionStats,
    val callTablePtr: COpaquePointer,
    val directCallTablePtr: COpaquePointer?,
    private val primaryMetaRefPtr: Long,
    private val functionLookup: Map<String, DynamoCompiledFunction>,
    private val closureExecutorFactory: (DynamoFunctionDecl, Array<Any?>) -> (Array<Any?>) -> Any?,
    val initialLoopFuel: Long = Long.MAX_VALUE,
    val maxCallDepth: Int = NativeFrameLayout.MAX_NATIVE_CALL_DEPTH
) : AutoCloseable {
    val function: DynamoFunctionDecl
        get() = primaryMeta.function
    val icSlots: Array<DynamoPolymorphicIC>
        get() = primaryMeta.icSlots
    val typePool: Array<DynamoType>
        get() = primaryMeta.typePool

    var pendingException: Throwable? = null
    var hasPendingException: Int = 0

    internal var pendingExceptionPayload: Any? = null
    internal var captures: Array<Any?> = emptyArray()
    internal var activeArena: DynamoLinearArena? = null

    private val objectHandles = ArrayList<Any?>(32).apply { add(null) }
    var peakObjectHandleCount: Int = 1
        private set
    private val nativeStackTrace = ArrayList<DynamoStackTraceLine>(8)
    private val finallyStatesByFrame = LinkedHashMap<Long, FrameFinallyState>()
    private val backEdgeRemap = HashMap<Int, Int>(16)
    private val backEdgeRetained = ArrayList<Any?>(16)
    private var scratchArgsBuffer = LongArray(16)

    private val arena = Arena()
    private val totalFrameSlots =
        NativeFrameLayout.HEADER_SLOT_COUNT + primaryMeta.unit.frameRegSlotCount + primaryMeta.unit.maxArgStagingSlots
    internal val frameSlots: CArrayPointer<LongVar> = arena.allocArray(totalFrameSlots)
    private val nativeStatsCounter: CArrayPointer<LongVar> = arena.allocArray(1)
    private val handleCountCell: CArrayPointer<LongVar> = arena.allocArray(1)
    private val contextStableRef: StableRef<NativeExecutionContext> = StableRef.create(this)
    private var closed: Boolean = false

    val framePtr: COpaquePointer
        get() {
            if (closed) throw DynamoException(null, "NativeExecutionContext has been closed")
            return frameSlots
        }

    val currentObjectHandleCount: Int
        get() = objectHandles.size

    init {
        nativeStatsCounter[0] = 0L
        handleCountCell[0] = objectHandles.size.toLong()
        frameSlots[NativeFrameLayout.SLOT_CONTEXT_REF] = contextStableRef.asCPointer().toLong()
        frameSlots[NativeFrameLayout.SLOT_CALL_TABLE] = callTablePtr.toLong()
        frameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 0L
        frameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
        frameSlots[NativeFrameLayout.SLOT_CUR_BLOCK] = 0L
        frameSlots[NativeFrameLayout.SLOT_RECEIVER_HANDLE] = 0L
        frameSlots[NativeFrameLayout.SLOT_RETURN_KIND] = NativeFrameLayout.RETURN_VOID
        frameSlots[NativeFrameLayout.SLOT_RESERVED] = 0L
        frameSlots[NativeFrameLayout.SLOT_DIRECT_CALL_TABLE] = directCallTablePtr?.toLong() ?: 0L
        frameSlots[NativeFrameLayout.SLOT_FN_META] = primaryMetaRefPtr
        frameSlots[NativeFrameLayout.SLOT_STATS_PTR] = nativeStatsCounter.toLong()
        frameSlots[NativeFrameLayout.SLOT_CUR_PC] = 0L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_WATERMARK] = 1L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_LIMIT] = 17L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_COUNT_PTR] = handleCountCell.toLong()
        frameSlots[NativeFrameLayout.SLOT_CALL_DEPTH] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_HANDLE] = -1L
        frameSlots[NativeFrameLayout.SLOT_TEMP_0] = 0L
        frameSlots[NativeFrameLayout.SLOT_LOOP_FUEL] = initialLoopFuel
    }

    fun ensureScratchArgsBuffer(minSlots: Int): LongArray {
        if (scratchArgsBuffer.size < minSlots) {
            scratchArgsBuffer = LongArray(maxOf(minSlots, scratchArgsBuffer.size * 2))
        }
        return scratchArgsBuffer
    }

    fun setActiveArena(arena: DynamoLinearArena, handle: Int = -1) {
        activeArena = arena
        frameSlots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = arena.nativeAddressOrZero()
        frameSlots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = arena.byteLength.toLong()
        frameSlots[NativeFrameLayout.SLOT_ARENA_HANDLE] = handle.toLong()
    }

    fun prepareForNumericKernel(arena: DynamoLinearArena, zeroRegSlots: Boolean) {
        if (closed) throw DynamoException(null, "NativeExecutionContext has been closed")
        this.captures = emptyArray()
        activeArena = arena
        nativeStatsCounter[0] = 0L
        handleCountCell[0] = 1L
        pendingException = null
        pendingExceptionPayload = null
        hasPendingException = 0
        frameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 0L
        frameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
        frameSlots[NativeFrameLayout.SLOT_CUR_BLOCK] = 0L
        frameSlots[NativeFrameLayout.SLOT_RECEIVER_HANDLE] = 0L
        frameSlots[NativeFrameLayout.SLOT_RETURN_KIND] = NativeFrameLayout.RETURN_VOID
        frameSlots[NativeFrameLayout.SLOT_CUR_PC] = 0L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_WATERMARK] = 1L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_LIMIT] = 17L
        frameSlots[NativeFrameLayout.SLOT_CALL_DEPTH] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = arena.nativeAddressOrZero()
        frameSlots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = arena.byteLength.toLong()
        frameSlots[NativeFrameLayout.SLOT_ARENA_HANDLE] = -1L
        frameSlots[NativeFrameLayout.SLOT_LOOP_FUEL] = initialLoopFuel
        if (zeroRegSlots) {
            for (i in 0 until primaryMeta.unit.frameRegSlotCount) {
                frameSlots[NativeFrameLayout.HEADER_SLOT_COUNT + i] = 0L
            }
        }
    }

    fun releaseNumericKernelState() {
        syncNativeStats()
        activeArena = null
        frameSlots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_HANDLE] = -1L
        if (objectHandles.size > 1) {
            objectHandles.clear()
            objectHandles.add(null)
            handleCountCell[0] = 1L
        }
    }

    fun prepareForCall(receiver: Any?, captures: Array<Any?>) {
        if (closed) throw DynamoException(null, "NativeExecutionContext has been closed")
        this.captures = captures
        activeArena = null
        objectHandles.clear()
        objectHandles.add(null) // Handle 0 always represents null.
        peakObjectHandleCount = 1
        handleCountCell[0] = 1L
        nativeStatsCounter[0] = 0L
        nativeStackTrace.clear()
        finallyStatesByFrame.clear()
        backEdgeRemap.clear()
        backEdgeRetained.clear()
        pendingException = null
        pendingExceptionPayload = null
        hasPendingException = 0
        frameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 0L
        frameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
        frameSlots[NativeFrameLayout.SLOT_CUR_BLOCK] = 0L
        frameSlots[NativeFrameLayout.SLOT_RETURN_KIND] = NativeFrameLayout.RETURN_VOID
        frameSlots[NativeFrameLayout.SLOT_CUR_PC] = 0L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_WATERMARK] = 1L
        frameSlots[NativeFrameLayout.SLOT_HANDLE_LIMIT] = 17L
        frameSlots[NativeFrameLayout.SLOT_CALL_DEPTH] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_HANDLE] = -1L
        frameSlots[NativeFrameLayout.SLOT_LOOP_FUEL] = initialLoopFuel
        for (i in 0 until primaryMeta.unit.frameRegSlotCount) {
            frameSlots[NativeFrameLayout.HEADER_SLOT_COUNT + i] = 0L
        }
        frameSlots[NativeFrameLayout.SLOT_RECEIVER_HANDLE] = internObjectHandle(receiver).toLong()
        frameSlots[NativeFrameLayout.SLOT_HANDLE_WATERMARK] = objectHandles.size.toLong()
        frameSlots[NativeFrameLayout.SLOT_HANDLE_LIMIT] = (objectHandles.size + 16).toLong()
    }

    fun releaseCallState() {
        syncNativeStats()
        captures = emptyArray()
        activeArena = null
        frameSlots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = 0L
        frameSlots[NativeFrameLayout.SLOT_ARENA_HANDLE] = -1L
        objectHandles.clear()
        objectHandles.add(null)
        handleCountCell[0] = 1L
        finallyStatesByFrame.clear()
        backEdgeRemap.clear()
        backEdgeRetained.clear()
    }

    fun syncNativeStats() {
        val delta = nativeStatsCounter[0]
        if (delta != 0L) {
            stats.nativeInvocations += delta
            nativeStatsCounter[0] = 0L
        }
    }

    fun activeMeta(activeFrameSlots: CArrayPointer<LongVar>): NativeFunctionRuntimeMeta {
        val metaAddr = activeFrameSlots[NativeFrameLayout.SLOT_FN_META]
        if (metaAddr != 0L) {
            val ptr = metaAddr.toCPointer<COpaque>()
            if (ptr != null) {
                return ptr.asStableRef<NativeFunctionRuntimeMeta>().get()
            }
        }
        return primaryMeta
    }

    fun internObjectHandle(value: Any?): Int {
        if (value == null) return 0
        val handle = objectHandles.size
        objectHandles.add(value)
        if (objectHandles.size > peakObjectHandleCount) {
            peakObjectHandleCount = objectHandles.size
        }
        handleCountCell[0] = objectHandles.size.toLong()
        return handle
    }

    fun resolveObjectHandle(handle: Int): Any? =
        if (handle in objectHandles.indices) objectHandles[handle] else null

    fun resetBackEdgeHandles(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        targetBlockId: Int
    ) {
        val watermark = activeFrameSlots[NativeFrameLayout.SLOT_HANDLE_WATERMARK].toInt().coerceAtLeast(1)
        if (objectHandles.size <= watermark) {
            activeFrameSlots[NativeFrameLayout.SLOT_HANDLE_LIMIT] = (watermark + 16).toLong()
            return
        }

        val liveObjRegs = meta.unit.liveObjRegsByBlock.getOrNull(targetBlockId) ?: IntArray(0)
        backEdgeRemap.clear()
        backEdgeRetained.clear()

        fun relocateHandle(oldHandle: Int): Int {
            if (oldHandle < watermark) return oldHandle
            backEdgeRemap[oldHandle]?.let { return it }
            val obj = if (oldHandle in objectHandles.indices) objectHandles[oldHandle] else null
            if (obj == null) return 0
            val newHandle = watermark + backEdgeRetained.size
            backEdgeRetained.add(obj)
            backEdgeRemap[oldHandle] = newHandle
            return newHandle
        }

        val recvHandle = activeFrameSlots[NativeFrameLayout.SLOT_RECEIVER_HANDLE].toInt()
        if (recvHandle >= watermark) {
            activeFrameSlots[NativeFrameLayout.SLOT_RECEIVER_HANDLE] = relocateHandle(recvHandle).toLong()
        }

        val slotMap = meta.unit.frameSlotMap
        for (vReg in liveObjRegs) {
            val slotIdx = NativeFrameLayout.HEADER_SLOT_COUNT + slotMap[vReg]
            val oldHandle = activeFrameSlots[slotIdx].toInt()
            if (oldHandle >= watermark) {
                activeFrameSlots[slotIdx] = relocateHandle(oldHandle).toLong()
            }
        }

        // Truncate objectHandles back to watermark and append only live objects.
        while (objectHandles.size > watermark) {
            objectHandles.removeAt(objectHandles.lastIndex)
        }
        for (obj in backEdgeRetained) {
            objectHandles.add(obj)
        }
        backEdgeRemap.clear()
        backEdgeRetained.clear()
        handleCountCell[0] = objectHandles.size.toLong()
        activeFrameSlots[NativeFrameLayout.SLOT_HANDLE_LIMIT] = (objectHandles.size + 16).toLong()
    }

    fun cleanupDirectReturn(watermark: Int) {
        val targetSize = watermark.coerceIn(1, objectHandles.size)
        while (objectHandles.size > targetSize) {
            objectHandles.removeAt(objectHandles.lastIndex)
        }
        handleCountCell[0] = objectHandles.size.toLong()
    }

    fun readBoxed(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        reg: Int
    ): Any? {
        val fn = meta.function
        if (reg !in 0 until fn.registerCount) return null
        val type = fn.registerTypes[reg]
        val slotIndex = NativeFrameLayout.HEADER_SLOT_COUNT + meta.unit.frameSlotMap[reg]
        return when (type) {
            DynamoType.Bool -> activeFrameSlots[slotIndex] != 0L
            DynamoType.I8 -> activeFrameSlots[slotIndex].toByte()
            DynamoType.U8 -> activeFrameSlots[slotIndex].toInt() and 0xFF
            DynamoType.I16 -> activeFrameSlots[slotIndex].toShort()
            DynamoType.I32 -> activeFrameSlots[slotIndex].toInt()
            DynamoType.I64 -> activeFrameSlots[slotIndex]
            DynamoType.F32 -> Double.fromBits(activeFrameSlots[slotIndex]).toFloat()
            DynamoType.F64 -> Double.fromBits(activeFrameSlots[slotIndex])
            else -> resolveObjectHandle(activeFrameSlots[slotIndex].toInt())
        }
    }

    fun writeBoxed(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        reg: Int,
        value: Any?
    ) {
        val fn = meta.function
        if (reg !in 0 until fn.registerCount) return
        val type = fn.registerTypes[reg]
        val slotIndex = NativeFrameLayout.HEADER_SLOT_COUNT + meta.unit.frameSlotMap[reg]
        when (type) {
            DynamoType.Bool -> activeFrameSlots[slotIndex] = if (DynamoValueCodec.toBoolean(value)) 1L else 0L
            DynamoType.I8 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toLong(value).toByte().toLong()
            DynamoType.U8 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toLong(value) and 0xFFL
            DynamoType.I16 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toLong(value).toShort().toLong()
            DynamoType.I32 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toInt(value).toLong()
            DynamoType.I64 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toLong(value)
            DynamoType.F32 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toDouble(value).toFloat().toDouble().toRawBits()
            DynamoType.F64 -> activeFrameSlots[slotIndex] = DynamoValueCodec.toDouble(value).toRawBits()
            else -> activeFrameSlots[slotIndex] = internObjectHandle(value).toLong()
        }
    }

    fun encodeToRaw64(value: Any?, targetType: DynamoType): Long = when (targetType) {
        DynamoType.Bool -> if (DynamoValueCodec.toBoolean(value)) 1L else 0L
        DynamoType.I8 -> DynamoValueCodec.toLong(value).toByte().toLong()
        DynamoType.U8 -> DynamoValueCodec.toLong(value) and 0xFFL
        DynamoType.I16 -> DynamoValueCodec.toLong(value).toShort().toLong()
        DynamoType.I32 -> DynamoValueCodec.toInt(value).toLong()
        DynamoType.I64 -> DynamoValueCodec.toLong(value)
        DynamoType.F32 -> DynamoValueCodec.toDouble(value).toFloat().toDouble().toRawBits()
        DynamoType.F64 -> DynamoValueCodec.toDouble(value).toRawBits()
        else -> internObjectHandle(value).toLong()
    }

    fun readStagedArgs(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        argCount: Int,
        firstArgIdx: Int
    ): Array<Any?> {
        if (argCount <= 0) return emptyArray()
        val baseSlot = NativeFrameLayout.HEADER_SLOT_COUNT + meta.unit.frameRegSlotCount + firstArgIdx
        return Array(argCount) { i ->
            val regIdx = activeFrameSlots[baseSlot + i].toInt()
            readBoxed(activeFrameSlots, meta, regIdx)
        }
    }

    fun findDirectFunction(nameOrId: String): DynamoCompiledFunction? =
        functionLookup[nameOrId]

    fun findClosureFunction(meta: NativeFunctionRuntimeMeta, fnId: String): DynamoFunctionDecl {
        return meta.nestedLookup[fnId]
            ?: functionLookup[fnId]?.declaration
            ?: throw DynamoException(null, "Closure target function '$fnId' not found")
    }

    fun createClosureExecutor(decl: DynamoFunctionDecl, captures: Array<Any?>): (Array<Any?>) -> Any? =
        closureExecutorFactory(decl, captures)

    fun clearCaughtExceptionState(activeFrameSlots: CArrayPointer<LongVar>) {
        pendingExceptionPayload = null
        pendingException = null
        hasPendingException = 0
        nativeStackTrace.clear()
        activeFrameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 0L
    }

    fun materializeStackTrace(): List<DynamoStackTraceLine> =
        nativeStackTrace.toList()

    fun dispatchGuestThrow(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        payload: Any?
    ) {
        stats.exceptionsThrown++
        var searchFrom = activeFrameSlots[NativeFrameLayout.SLOT_CUR_BLOCK].toInt()
        if (meta.hasFinallyRegions) {
            val state = finallyStatesByFrame[activeFrameSlots.toLong()]
            if (state != null && state.stack.isNotEmpty() && searchFrom == state.stack.last().region.finallyBlock) {
                val pending = state.stack.removeAt(state.stack.lastIndex)
                state.completed.add(pending.region)
                searchFrom = pending.originBlock
            } else if (state != null && state.stack.isEmpty()) {
                state.completed.clear()
            }
        }
        val throwable = hooks.toThrowable(payload)
        dispatchException(activeFrameSlots, meta, payload, throwable, searchFrom)
    }

    fun handleTrampolineThrowable(
        activeFrameSlots: CArrayPointer<LongVar>,
        t: Throwable,
        meta: NativeFunctionRuntimeMeta = activeMeta(activeFrameSlots)
    ) {
        stats.exceptionsThrown++
        var searchFrom = activeFrameSlots[NativeFrameLayout.SLOT_CUR_BLOCK].toInt()
        if (meta.hasFinallyRegions) {
            val state = finallyStatesByFrame[activeFrameSlots.toLong()]
            if (state != null && state.stack.isNotEmpty() && searchFrom == state.stack.last().region.finallyBlock) {
                val pending = state.stack.removeAt(state.stack.lastIndex)
                state.completed.add(pending.region)
                searchFrom = pending.originBlock
            } else if (state != null && state.stack.isEmpty()) {
                state.completed.clear()
            }
        }
        val payload = hooks.wrapException(t)
        dispatchException(activeFrameSlots, meta, payload, t, searchFrom)
    }

    fun unwindCallerFrame(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        blockId: Int,
        pcOffset: Int
    ) {
        activeFrameSlots[NativeFrameLayout.SLOT_CUR_BLOCK] = blockId.toLong()
        activeFrameSlots[NativeFrameLayout.SLOT_CUR_PC] = pcOffset.toLong()
        val payload = pendingExceptionPayload
        val throwable = pendingException ?: hooks.toThrowable(payload)
        dispatchException(activeFrameSlots, meta, payload, throwable, blockId)
    }

    fun finallyBranch(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        fromBlock: Int,
        nextBlock: Int
    ): Long {
        val frameKey = activeFrameSlots.toLong()
        val state = finallyStatesByFrame.getOrPut(frameKey) { FrameFinallyState() }

        if (state.stack.isNotEmpty() && fromBlock == state.stack.last().region.finallyBlock) {
            val pending = state.stack.removeAt(state.stack.lastIndex)
            state.completed.add(pending.region)
            return completePendingFinally(activeFrameSlots, meta, state, frameKey, pending)
        }
        if (state.stack.isEmpty()) {
            state.completed.clear()
        }
        val exitRegion = findExitingFinallyRegion(meta, state, fromBlock, nextBlock)
        if (exitRegion != null) {
            val origin = if (fromBlock == exitRegion.catchBlock) exitRegion.tryStartBlock else fromBlock
            state.stack.add(
                NativePendingFinally(
                    region = exitRegion,
                    action = NativeFinallyAction.JUMP_TARGET,
                    targetBlock = nextBlock,
                    originBlock = origin
                )
            )
            return exitRegion.finallyBlock.toLong()
        }
        return nextBlock.toLong()
    }

    fun finallyReturn(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        fromBlock: Int,
        rawRetVal: Long,
        retKind: Long,
        isVoid: Boolean
    ): Long {
        val frameKey = activeFrameSlots.toLong()
        val state = finallyStatesByFrame.getOrPut(frameKey) { FrameFinallyState() }

        if (state.stack.isNotEmpty() && fromBlock == state.stack.last().region.finallyBlock) {
            val pending = state.stack.removeAt(state.stack.lastIndex)
            state.completed.add(pending.region)
            if (isVoid) {
                return completePendingFinally(activeFrameSlots, meta, state, frameKey, pending)
            }
            // Non-void RETURN inside finally overrides pending return/jump/exception.
            val outer = findReturnFinallyRegion(meta, state, pending.originBlock)
            if (outer != null) {
                state.stack.add(
                    NativePendingFinally(
                        region = outer,
                        action = NativeFinallyAction.RETURN_VALUE,
                        returnRawValue = rawRetVal,
                        returnKind = retKind,
                        originBlock = pending.originBlock
                    )
                )
                return outer.finallyBlock.toLong()
            }
            state.completed.clear()
            finallyStatesByFrame.remove(frameKey)
            activeFrameSlots[NativeFrameLayout.SLOT_RETURN_KIND] = retKind
            activeFrameSlots[NativeFrameLayout.SLOT_RESERVED] = rawRetVal
            return -1L
        }

        if (state.stack.isEmpty()) {
            state.completed.clear()
        }
        val region = findReturnFinallyRegion(meta, state, fromBlock)
        if (region != null) {
            val origin = if (fromBlock == region.catchBlock) region.tryStartBlock else fromBlock
            state.stack.add(
                NativePendingFinally(
                    region = region,
                    action = NativeFinallyAction.RETURN_VALUE,
                    returnRawValue = rawRetVal,
                    returnKind = retKind,
                    originBlock = origin
                )
            )
            return region.finallyBlock.toLong()
        }

        finallyStatesByFrame.remove(frameKey)
        activeFrameSlots[NativeFrameLayout.SLOT_RETURN_KIND] = retKind
        activeFrameSlots[NativeFrameLayout.SLOT_RESERVED] = rawRetVal
        return -1L
    }

    private fun completePendingFinally(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        state: FrameFinallyState,
        frameKey: Long,
        pending: NativePendingFinally
    ): Long {
        return when (pending.action) {
            NativeFinallyAction.JUMP_TARGET -> {
                val outer = findExitingFinallyRegion(meta, state, pending.originBlock, pending.targetBlock)
                if (outer != null) {
                    state.stack.add(
                        NativePendingFinally(
                            region = outer,
                            action = NativeFinallyAction.JUMP_TARGET,
                            targetBlock = pending.targetBlock,
                            originBlock = pending.originBlock
                        )
                    )
                    outer.finallyBlock.toLong()
                } else {
                    state.completed.clear()
                    if (state.stack.isEmpty()) finallyStatesByFrame.remove(frameKey)
                    pending.targetBlock.toLong()
                }
            }
            NativeFinallyAction.RETURN_VALUE -> {
                val outer = findReturnFinallyRegion(meta, state, pending.originBlock)
                if (outer != null) {
                    state.stack.add(
                        NativePendingFinally(
                            region = outer,
                            action = NativeFinallyAction.RETURN_VALUE,
                            returnRawValue = pending.returnRawValue,
                            returnKind = pending.returnKind,
                            originBlock = pending.originBlock
                        )
                    )
                    outer.finallyBlock.toLong()
                } else {
                    state.completed.clear()
                    finallyStatesByFrame.remove(frameKey)
                    activeFrameSlots[NativeFrameLayout.SLOT_RETURN_KIND] = pending.returnKind
                    activeFrameSlots[NativeFrameLayout.SLOT_RESERVED] = pending.returnRawValue
                    -1L
                }
            }
            NativeFinallyAction.RETHROW_EXCEPTION -> {
                if (pending.originPcOffset >= 0) {
                    activeFrameSlots[NativeFrameLayout.SLOT_CUR_PC] = pending.originPcOffset.toLong()
                }
                val payload = pending.exceptionPayload
                val t = pending.exceptionThrowable ?: hooks.toThrowable(payload)
                if (dispatchException(activeFrameSlots, meta, payload, t, pending.originBlock)) {
                    activeFrameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 0L
                    activeFrameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK]
                } else {
                    state.completed.clear()
                    finallyStatesByFrame.remove(frameKey)
                    -1L
                }
            }
        }
    }

    private fun isCurrentlyExecutingFinally(state: FrameFinallyState, region: DynamoTryRegion): Boolean {
        for (i in state.stack.indices) {
            if (state.stack[i].region === region) return true
        }
        return false
    }

    private fun findExitingFinallyRegion(
        meta: NativeFunctionRuntimeMeta,
        state: FrameFinallyState,
        fromBlock: Int,
        nextBlock: Int
    ): DynamoTryRegion? {
        for (region in meta.sortedTryRegions) {
            if (region.finallyBlock < 0) continue
            if (region in state.completed) continue
            if (isCurrentlyExecutingFinally(state, region)) continue
            val inTry = fromBlock in region.tryStartBlock..region.tryEndBlock
            val inCatch = fromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
            if (inTry) {
                if (nextBlock !in region.tryStartBlock..region.tryEndBlock &&
                    nextBlock != region.finallyBlock &&
                    nextBlock != region.catchBlock
                ) {
                    return region
                }
            } else if (inCatch) {
                if (nextBlock != region.finallyBlock && nextBlock != region.catchBlock) {
                    return region
                }
            }
        }
        return null
    }

    private fun findReturnFinallyRegion(
        meta: NativeFunctionRuntimeMeta,
        state: FrameFinallyState,
        fromBlock: Int
    ): DynamoTryRegion? {
        for (region in meta.sortedTryRegions) {
            if (region.finallyBlock < 0) continue
            if (region in state.completed) continue
            if (isCurrentlyExecutingFinally(state, region)) continue
            val inTry = fromBlock in region.tryStartBlock..region.tryEndBlock
            val inCatch = fromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
            if (inTry || inCatch) return region
        }
        return null
    }

    private fun dispatchException(
        activeFrameSlots: CArrayPointer<LongVar>,
        meta: NativeFunctionRuntimeMeta,
        payload: Any?,
        originalThrowable: Throwable?,
        searchFromBlock: Int
    ): Boolean {
        val frameKey = activeFrameSlots.toLong()
        val state = if (meta.hasFinallyRegions) finallyStatesByFrame[frameKey] else null

        for (region in meta.sortedTryRegions) {
            if (state != null) {
                if (region in state.completed) continue
                if (isCurrentlyExecutingFinally(state, region)) continue
            }
            val inCatch = searchFromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
            if (inCatch && region.finallyBlock >= 0) {
                val activeState = state ?: FrameFinallyState().also { finallyStatesByFrame[frameKey] = it }
                activeState.stack.add(
                    NativePendingFinally(
                        region = region,
                        action = NativeFinallyAction.RETHROW_EXCEPTION,
                        exceptionPayload = payload,
                        exceptionThrowable = originalThrowable,
                        originBlock = region.tryStartBlock,
                        originPcOffset = activeFrameSlots[NativeFrameLayout.SLOT_CUR_PC].toInt()
                    )
                )
                pendingExceptionPayload = payload
                pendingException = originalThrowable ?: hooks.toThrowable(payload)
                activeFrameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = region.finallyBlock.toLong()
                hasPendingException = 1
                activeFrameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
                return true
            }
            if (searchFromBlock !in region.tryStartBlock..region.tryEndBlock) continue

            val isPureFinally = region.finallyBlock >= 0 &&
                region.catchBlock == region.finallyBlock &&
                !meta.blockHasCatchInstruction(region.finallyBlock)

            if (!isPureFinally && hooks.matchesExceptionType(payload, region.catchTypeFqn)) {
                state?.completed?.clear()
                val hasCatchInstr = meta.blockHasCatchInstruction(region.catchBlock)
                if (hasCatchInstr) {
                    pendingExceptionPayload = payload
                    pendingException = originalThrowable ?: hooks.toThrowable(payload)
                    hasPendingException = 1
                } else {
                    pendingExceptionPayload = null
                    pendingException = null
                    hasPendingException = 0
                }
                if (region.catchReg >= 0) {
                    writeBoxed(activeFrameSlots, meta, region.catchReg, payload)
                }
                activeFrameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = region.catchBlock.toLong()
                activeFrameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
                return true
            }
            if (region.finallyBlock >= 0) {
                val activeState = state ?: FrameFinallyState().also { finallyStatesByFrame[frameKey] = it }
                activeState.stack.add(
                    NativePendingFinally(
                        region = region,
                        action = NativeFinallyAction.RETHROW_EXCEPTION,
                        exceptionPayload = payload,
                        exceptionThrowable = originalThrowable,
                        originBlock = searchFromBlock,
                        originPcOffset = activeFrameSlots[NativeFrameLayout.SLOT_CUR_PC].toInt()
                    )
                )
                pendingExceptionPayload = payload
                pendingException = originalThrowable ?: hooks.toThrowable(payload)
                activeFrameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = region.finallyBlock.toLong()
                hasPendingException = 1
                activeFrameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
                return true
            }
        }

        // Uncaught in this frame: record stack trace line on demand from PC-to-descriptor table.
        val pcOffset = activeFrameSlots[NativeFrameLayout.SLOT_CUR_PC].toInt()
        nativeStackTrace.add(meta.unit.toStackTraceLine(pcOffset))
        pendingExceptionPayload = payload
        pendingException = originalThrowable ?: hooks.toThrowable(payload)
        activeFrameSlots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
        hasPendingException = 1
        activeFrameSlots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
        return false
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseCallState()
        contextStableRef.dispose()
        arena.clear()
    }
}
