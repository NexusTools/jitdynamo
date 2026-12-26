package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFma
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.ErfApproximation
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueAdapter
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import kotlinx.cinterop.Arena
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.COpaque
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tanh

/**
 * Owns the pinned native `DynamoNativeCallTable` populated with Kotlin/Native `staticCFunction`
 * C-ABI trampolines that recover [NativeExecutionContext] and active frame slots from `framePtr`
 * (`R12`/`X19`) and dispatch dynamic, inline-cached, object, call, closure, environment,
 * precompiled-artifact, type-guard, finally-unwind, recursion-guard, and back-edge handle-reset operations.
 */
@OptIn(ExperimentalForeignApi::class)
internal class NativeRuntimeTrampoline : AutoCloseable {
    private val arena = Arena()
    private val callTable: CArrayPointer<LongVar> = arena.allocArray(NativeFrameLayout.CALL_TABLE_ENTRY_COUNT)
    private var closed: Boolean = false

    val callTablePtr: COpaquePointer
        get() {
            if (closed) throw DynamoException(null, "NativeRuntimeTrampoline has been closed")
            return callTable
        }

    init {
        callTable[NativeFrameLayout.FN_DYN_BINARY] = staticCFunction(::trampolineDynBinary).toLong()
        callTable[NativeFrameLayout.FN_DYN_COMPARE] = staticCFunction(::trampolineDynCompare).toLong()
        callTable[NativeFrameLayout.FN_DYN_UNARY] = staticCFunction(::trampolineDynUnary).toLong()
        callTable[NativeFrameLayout.FN_GET_PROP_IC] = staticCFunction(::trampolineGetPropIC).toLong()
        callTable[NativeFrameLayout.FN_SET_PROP_IC] = staticCFunction(::trampolineSetPropIC).toLong()
        callTable[NativeFrameLayout.FN_CALL_DIRECT] = staticCFunction(::trampolineCallDirect).toLong()
        callTable[NativeFrameLayout.FN_CALL_METHOD_IC] = staticCFunction(::trampolineCallMethodIC).toLong()
        callTable[NativeFrameLayout.FN_CALL_DYNAMIC] = staticCFunction(::trampolineCallDynamic).toLong()
        callTable[NativeFrameLayout.FN_CONSTRUCT] = staticCFunction(::trampolineConstruct).toLong()
        callTable[NativeFrameLayout.FN_NEW_INSTANCE] = staticCFunction(::trampolineNewInstance).toLong()
        callTable[NativeFrameLayout.FN_INDEX_OP] = staticCFunction(::trampolineIndexOp).toLong()
        callTable[NativeFrameLayout.FN_STATIC_OP] = staticCFunction(::trampolineStaticOp).toLong()
        callTable[NativeFrameLayout.FN_CLOSURE_OR_CELL] = staticCFunction(::trampolineClosureOrCell).toLong()
        callTable[NativeFrameLayout.FN_ENV_OP] = staticCFunction(::trampolineEnvOp).toLong()
        callTable[NativeFrameLayout.FN_CONST_STR] = staticCFunction(::trampolineConstStr).toLong()
        callTable[NativeFrameLayout.FN_CONST_NULL] = staticCFunction(::trampolineConstNull).toLong()
        callTable[NativeFrameLayout.FN_THROW] = staticCFunction(::trampolineThrow).toLong()
        callTable[NativeFrameLayout.FN_READ_CATCH] = staticCFunction(::trampolineReadCatch).toLong()
        callTable[NativeFrameLayout.FN_BOX] = staticCFunction(::trampolineBox).toLong()
        callTable[NativeFrameLayout.FN_UNBOX] = staticCFunction(::trampolineUnbox).toLong()
        callTable[NativeFrameLayout.FN_IS_TRUTHY] = staticCFunction(::trampolineIsTruthy).toLong()
        callTable[NativeFrameLayout.FN_INSTANCE_OF] = staticCFunction(::trampolineInstanceOf).toLong()
        callTable[NativeFrameLayout.FN_CAST] = staticCFunction(::trampolineCast).toLong()
        callTable[NativeFrameLayout.FN_NEW_OBJECT] = staticCFunction(::trampolineNewObject).toLong()
        callTable[NativeFrameLayout.FN_NEW_ARRAY] = staticCFunction(::trampolineNewArray).toLong()
        callTable[NativeFrameLayout.FN_FIELD_OP] = staticCFunction(::trampolineFieldOp).toLong()
        callTable[NativeFrameLayout.FN_CALL_VIRTUAL] = staticCFunction(::trampolineCallVirtual).toLong()
        callTable[NativeFrameLayout.FN_AWAIT] = staticCFunction(::trampolineAwait).toLong()
        callTable[NativeFrameLayout.FN_REM_F64] = staticCFunction(::trampolineRemF64).toLong()
        callTable[NativeFrameLayout.FN_THROW_DIV_ZERO] = staticCFunction(::trampolineThrowDivZero).toLong()
        callTable[NativeFrameLayout.FN_CONST_BYTES] = staticCFunction(::trampolineConstBytes).toLong()
        callTable[NativeFrameLayout.FN_LOAD_PRECOMPILED_REGEX] = staticCFunction(::trampolineLoadPrecompiledRegex).toLong()
        callTable[NativeFrameLayout.FN_LOAD_FORMAT_TEMPLATE] = staticCFunction(::trampolineLoadFormatTemplate).toLong()
        callTable[NativeFrameLayout.FN_LOAD_PRECOMPILED_OBJECT] = staticCFunction(::trampolineLoadPrecompiledObject).toLong()
        callTable[NativeFrameLayout.FN_STR_CONCAT_N] = staticCFunction(::trampolineStrConcatN).toLong()
        callTable[NativeFrameLayout.FN_GUARD_TYPE] = staticCFunction(::trampolineGuardType).toLong()
        callTable[NativeFrameLayout.FN_RESET_BACKEDGE_HANDLES] = staticCFunction(::trampolineResetBackEdgeHandles).toLong()
        callTable[NativeFrameLayout.FN_FINALLY_BRANCH] = staticCFunction(::trampolineFinallyBranch).toLong()
        callTable[NativeFrameLayout.FN_FINALLY_RETURN] = staticCFunction(::trampolineFinallyReturn).toLong()
        callTable[NativeFrameLayout.FN_UNWIND_FRAME] = staticCFunction(::trampolineUnwindFrame).toLong()
        callTable[NativeFrameLayout.FN_BOX_RAW] = staticCFunction(::trampolineBoxRaw).toLong()
        callTable[NativeFrameLayout.FN_UNBOX_RAW] = staticCFunction(::trampolineUnboxRaw).toLong()
        callTable[NativeFrameLayout.FN_CLEANUP_DIRECT_RETURN] = staticCFunction(::trampolineCleanupDirectReturn).toLong()
        callTable[NativeFrameLayout.FN_THROW_STACK_OVERFLOW] = staticCFunction(::trampolineThrowStackOverflow).toLong()
        callTable[NativeFrameLayout.FN_LIBM_EXP] = staticCFunction(::libmExp).toLong()
        callTable[NativeFrameLayout.FN_LIBM_EXPM1] = staticCFunction(::libmExpm1).toLong()
        callTable[NativeFrameLayout.FN_LIBM_LOG] = staticCFunction(::libmLog).toLong()
        callTable[NativeFrameLayout.FN_LIBM_LOG1P] = staticCFunction(::libmLog1p).toLong()
        callTable[NativeFrameLayout.FN_LIBM_POW] = staticCFunction(::libmPow).toLong()
        callTable[NativeFrameLayout.FN_LIBM_SIN] = staticCFunction(::libmSin).toLong()
        callTable[NativeFrameLayout.FN_LIBM_COS] = staticCFunction(::libmCos).toLong()
        callTable[NativeFrameLayout.FN_LIBM_TANH] = staticCFunction(::libmTanh).toLong()
        callTable[NativeFrameLayout.FN_LIBM_SINH] = staticCFunction(::libmSinh).toLong()
        callTable[NativeFrameLayout.FN_LIBM_COSH] = staticCFunction(::libmCosh).toLong()
        callTable[NativeFrameLayout.FN_LIBM_ATAN2] = staticCFunction(::libmAtan2).toLong()
        callTable[NativeFrameLayout.FN_LIBM_ERF] = staticCFunction(::libmErf).toLong()
        callTable[NativeFrameLayout.FN_LIBM_HYPOT] = staticCFunction(::libmHypot).toLong()
        callTable[NativeFrameLayout.FN_LIBM_FMA] = staticCFunction(::libmFma).toLong()
        callTable[NativeFrameLayout.FN_LIBM_FMOD] = staticCFunction(::libmFmod).toLong()
        callTable[NativeFrameLayout.FN_MEM_LOAD] = staticCFunction(::trampolineMemLoad).toLong()
        callTable[NativeFrameLayout.FN_MEM_STORE] = staticCFunction(::trampolineMemStore).toLong()
        callTable[NativeFrameLayout.FN_MEM_COPY] = staticCFunction(::trampolineMemCopy).toLong()
        callTable[NativeFrameLayout.FN_MEM_FILL] = staticCFunction(::trampolineMemFill).toLong()
        callTable[NativeFrameLayout.FN_MEM_LEN] = staticCFunction(::trampolineMemLen).toLong()
        callTable[NativeFrameLayout.FN_THROW_MEM_OOB] = staticCFunction(::trampolineThrowMemOob).toLong()
        callTable[NativeFrameLayout.FN_HOST_SYSCALL] = staticCFunction(::trampolineHostSyscall).toLong()
        callTable[NativeFrameLayout.FN_HOST_SYSCALL_ARENA] = staticCFunction(::trampolineHostSyscallArena).toLong()
        callTable[NativeFrameLayout.FN_LOOP_FUEL_EXHAUSTED] = staticCFunction(::trampolineLoopFuelExhausted).toLong()
        callTable[NativeFrameLayout.FN_MEM_GROW] = staticCFunction(::trampolineMemGrow).toLong()
        callTable[NativeFrameLayout.FN_CALL_INDIRECT_TABLE] = staticCFunction(::trampolineCallIndirectTable).toLong()
    }

    override fun close() {
        if (closed) return
        closed = true
        arena.clear()
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun recoverContextOrNull(slots: CArrayPointer<LongVar>): NativeExecutionContext? {
    val stableRefAddr = slots[NativeFrameLayout.SLOT_CONTEXT_REF]
    val refPtr = stableRefAddr.toCPointer<COpaque>() ?: return null
    return refPtr.asStableRef<NativeExecutionContext>().get()
}

@OptIn(ExperimentalForeignApi::class)
private fun recordTrampolineFailureSafely(
    ctx: NativeExecutionContext?,
    slots: CArrayPointer<LongVar>,
    meta: NativeFunctionRuntimeMeta?,
    t: Throwable
) {
    if (ctx == null) {
        slots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
        slots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
        return
    }
    try {
        ctx.handleTrampolineThrowable(slots, t, meta ?: ctx.activeMeta(slots))
    } catch (_: Throwable) {
        // Secondary fallback: never invoke guest hooks again or let a throwable escape C ABI.
        ctx.pendingException = t
        ctx.pendingExceptionPayload = t
        ctx.hasPendingException = 1
        slots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
        slots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun runGuarded(
    ctxPtr: COpaquePointer?,
    block: (NativeExecutionContext, CArrayPointer<LongVar>, NativeFunctionRuntimeMeta) -> Unit
) {
    val ptr = ctxPtr ?: return
    val slots = ptr.reinterpret<LongVar>()
    var ctx: NativeExecutionContext? = null
    var meta: NativeFunctionRuntimeMeta? = null
    try {
        ctx = recoverContextOrNull(slots)
        if (ctx == null) {
            slots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
            slots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
            return
        }
        meta = ctx.activeMeta(slots)
        block(ctx, slots, meta)
    } catch (t: Throwable) {
        recordTrampolineFailureSafely(ctx, slots, meta, t)
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun runGuardedLong(
    ctxPtr: COpaquePointer?,
    block: (NativeExecutionContext, CArrayPointer<LongVar>, NativeFunctionRuntimeMeta) -> Long
): Long {
    val ptr = ctxPtr ?: return 0L
    val slots = ptr.reinterpret<LongVar>()
    var ctx: NativeExecutionContext? = null
    var meta: NativeFunctionRuntimeMeta? = null
    return try {
        ctx = recoverContextOrNull(slots)
        if (ctx == null) {
            slots[NativeFrameLayout.SLOT_CATCH_BLOCK] = -1L
            slots[NativeFrameLayout.SLOT_EXC_FLAG] = 1L
            return 0L
        }
        meta = ctx.activeMeta(slots)
        block(ctx, slots, meta)
    } catch (t: Throwable) {
        recordTrampolineFailureSafely(ctx, slots, meta, t)
        0L
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineDynBinary(
    ctxPtr: COpaquePointer?,
    opcodeOrdinal: Int,
    regA: Int,
    regB: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val op = DynamoOpcode.entries[opcodeOrdinal]
    val left = ctx.readBoxed(slots, meta, regA)
    val right = ctx.readBoxed(slots, meta, regB)
    val res = if (op == DynamoOpcode.DYN_CONCAT) {
        ctx.hooks.dynamicConcat(left, right)
    } else {
        ctx.hooks.dynamicBinary(op, left, right)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineDynCompare(
    ctxPtr: COpaquePointer?,
    opcodeOrdinal: Int,
    regA: Int,
    regB: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val op = DynamoOpcode.entries[opcodeOrdinal]
    val res = ctx.hooks.dynamicCompare(
        op,
        ctx.readBoxed(slots, meta, regA),
        ctx.readBoxed(slots, meta, regB)
    )
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineDynUnary(
    ctxPtr: COpaquePointer?,
    opcodeOrdinal: Int,
    regA: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val op = DynamoOpcode.entries[opcodeOrdinal]
    val value = ctx.readBoxed(slots, meta, regA)
    val res: Any? = when (op) {
        DynamoOpcode.DYN_TO_BOOL -> ctx.hooks.isTruthy(value)
        DynamoOpcode.DYN_TYPEOF -> ctx.hooks.typeOf(value)
        else -> ctx.hooks.dynamicUnary(op, value)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineGetPropIC(
    ctxPtr: COpaquePointer?,
    icSlotIdx: Int,
    objReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val ic = meta.icSlots[icSlotIdx]
    val prevHits = ic.hitCount
    val prevMisses = ic.missCount
    val res = ic.getProperty(ctx.readBoxed(slots, meta, objReg), ctx.hooks)
    ctx.stats.icHits += (ic.hitCount - prevHits)
    ctx.stats.icMisses += (ic.missCount - prevMisses)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineSetPropIC(
    ctxPtr: COpaquePointer?,
    icSlotIdx: Int,
    objReg: Int,
    valReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val ic = meta.icSlots[icSlotIdx]
    val prevHits = ic.hitCount
    val prevMisses = ic.missCount
    ic.setProperty(
        ctx.readBoxed(slots, meta, objReg),
        ctx.readBoxed(slots, meta, valReg),
        ctx.hooks
    )
    ctx.stats.icHits += (ic.hitCount - prevHits)
    ctx.stats.icMisses += (ic.missCount - prevMisses)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCallDirect(
    ctxPtr: COpaquePointer?,
    symbolIdx: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    ctx.syncNativeStats()
    val fnName = meta.function.constantPool.symbols[symbolIdx]
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val targetFn = ctx.findDirectFunction(fnName)
    val res = if (targetFn != null) {
        targetFn.invoke(callArgs, null)
    } else {
        ctx.hooks.callDirect(fnName, callArgs)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCallMethodIC(
    ctxPtr: COpaquePointer?,
    icSlotIdx: Int,
    recvReg: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val ic = meta.icSlots[icSlotIdx]
    val methodName = ic.name
    val receiverObj = ctx.readBoxed(slots, meta, recvReg)
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res: Any? = if (receiverObj is DynamoShapeObject &&
        ic.state != DynamoPolymorphicIC.State.MEGAMORPHIC
    ) {
        val cachedSlot = ic.lookupSlot(receiverObj.dynamoShapeId)
        if (cachedSlot >= 0) {
            ic.hitCount++
            ctx.stats.icHits++
            val member = receiverObj.readDynamoSlot(cachedSlot)
            if (member != null) {
                ctx.hooks.callDynamic(member, receiverObj, callArgs)
            } else {
                ctx.hooks.callMethod(receiverObj, methodName, callArgs)
            }
        } else {
            ic.missCount++
            ctx.stats.icMisses++
            val resolved = receiverObj.resolveDynamoSlot(methodName)
            if (resolved >= 0) {
                ic.recordShape(receiverObj.dynamoShapeId, resolved)
                val member = receiverObj.readDynamoSlot(resolved)
                if (member != null) {
                    ctx.hooks.callDynamic(member, receiverObj, callArgs)
                } else {
                    ctx.hooks.callMethod(receiverObj, methodName, callArgs)
                }
            } else {
                ctx.hooks.callMethod(receiverObj, methodName, callArgs)
            }
        }
    } else {
        ic.missCount++
        ctx.stats.icMisses++
        ctx.hooks.callMethod(receiverObj, methodName, callArgs)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCallDynamic(
    ctxPtr: COpaquePointer?,
    calleeReg: Int,
    recvReg: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val callee = ctx.readBoxed(slots, meta, calleeReg)
    val receiver = if (recvReg >= 0) ctx.readBoxed(slots, meta, recvReg) else null
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.callDynamic(callee, receiver, callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstruct(
    ctxPtr: COpaquePointer?,
    calleeReg: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val callee = ctx.readBoxed(slots, meta, calleeReg)
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.construct(callee, callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineNewInstance(
    ctxPtr: COpaquePointer?,
    symbolIdx: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val className = meta.function.constantPool.symbols[symbolIdx]
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.newInstance(className, callArgs)
    val hierarchy = meta.classHierarchy
    if (hierarchy != null && res is DynamoShapeObject && res.dynamoShapeId > 0) {
        hierarchy.resolveTypeId(className)?.let { typeId ->
            hierarchy.recordShapeMatchesType(res.dynamoShapeId, typeId)
        }
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineIndexOp(
    ctxPtr: COpaquePointer?,
    opKind: Int,
    targetReg: Int,
    idxReg: Int,
    valReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val target = ctx.readBoxed(slots, meta, targetReg)
    val idx = ctx.readBoxed(slots, meta, idxReg)
    when (opKind) {
        NativeFrameLayout.INDEX_OP_GET -> {
            val res = ctx.hooks.getIndex(target, idx)
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
        }
        NativeFrameLayout.INDEX_OP_SET -> {
            ctx.hooks.setIndex(target, idx, ctx.readBoxed(slots, meta, valReg))
        }
        NativeFrameLayout.INDEX_OP_DELETE -> {
            val res = ctx.hooks.deleteIndex(target, idx)
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
        }
        else -> throw DynamoException(null, "Unknown index opKind: $opKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineStaticOp(
    ctxPtr: COpaquePointer?,
    isSet: Int,
    symbolIdx: Int,
    valReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val name = meta.function.constantPool.symbols[symbolIdx]
    if (isSet != 0) {
        ctx.hooks.setStatic(name, ctx.readBoxed(slots, meta, valReg))
    } else {
        val res = ctx.hooks.getStatic(name)
        if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineClosureOrCell(
    ctxPtr: COpaquePointer?,
    opKind: Int,
    idxOrReg: Int,
    auxReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    when (opKind) {
        NativeFrameLayout.CLOSURE_OP_MAKE -> {
            val fnId = meta.function.constantPool.symbols[idxOrReg]
            val closureDecl = ctx.findClosureFunction(meta, fnId)
            val captures = ctx.readStagedArgs(slots, meta, auxReg, 0)
            val executor = ctx.createClosureExecutor(closureDecl, captures)
            val closureObj = ctx.hooks.createClosure(closureDecl, captures, executor)
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, closureObj)
        }
        NativeFrameLayout.CELL_OP_ALLOC -> {
            val initVal = if (idxOrReg >= 0) ctx.readBoxed(slots, meta, idxOrReg) else null
            val cell = ctx.hooks.allocCell(initVal)
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, cell)
        }
        NativeFrameLayout.CELL_OP_LOAD -> {
            val value = ctx.hooks.loadCell(ctx.readBoxed(slots, meta, idxOrReg))
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, value)
        }
        NativeFrameLayout.CELL_OP_STORE -> {
            ctx.hooks.storeCell(
                ctx.readBoxed(slots, meta, idxOrReg),
                ctx.readBoxed(slots, meta, auxReg)
            )
        }
        else -> throw DynamoException(null, "Unknown closure/cell opKind: $opKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineEnvOp(
    ctxPtr: COpaquePointer?,
    opKind: Int,
    symbolIdx: Int,
    valReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val name = meta.function.constantPool.symbols[symbolIdx]
    val capIdx = meta.function.captureNames.indexOf(name)
    when (opKind) {
        NativeFrameLayout.ENV_OP_LOAD -> {
            val res = if (capIdx >= 0 && capIdx < ctx.captures.size) {
                val isByRef = meta.function.captureIsByRef.getOrNull(capIdx) ?: false
                if (isByRef) ctx.hooks.loadCell(ctx.captures[capIdx]) else ctx.captures[capIdx]
            } else {
                ctx.hooks.loadEnv(name)
            }
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
        }
        NativeFrameLayout.ENV_OP_STORE -> {
            val value = ctx.readBoxed(slots, meta, valReg)
            if (capIdx >= 0 && capIdx < ctx.captures.size) {
                val isByRef = meta.function.captureIsByRef.getOrNull(capIdx) ?: false
                if (isByRef) {
                    ctx.hooks.storeCell(ctx.captures[capIdx], value)
                } else {
                    ctx.captures[capIdx] = value
                }
            } else {
                ctx.hooks.storeEnv(name, value)
            }
        }
        NativeFrameLayout.ENV_OP_DEFINE -> {
            ctx.hooks.defineEnv(name, ctx.readBoxed(slots, meta, valReg))
        }
        else -> throw DynamoException(null, "Unknown env opKind: $opKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstStr(ctxPtr: COpaquePointer?, strIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, meta, dstReg, meta.function.constantPool.strings[strIdx])
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstBytes(ctxPtr: COpaquePointer?, blobIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, meta, dstReg, meta.function.constantPool.byteBlobs[blobIdx].copyOf())
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoadPrecompiledRegex(ctxPtr: COpaquePointer?, constIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, meta, dstReg, meta.resolveRegex(constIdx, ctx.hooks))
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoadFormatTemplate(ctxPtr: COpaquePointer?, constIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, meta, dstReg, meta.resolveFormatTemplate(constIdx, ctx.hooks))
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoadPrecompiledObject(ctxPtr: COpaquePointer?, constIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, meta, dstReg, meta.resolvePrecompiledArtifact(constIdx, ctx.hooks))
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineStrConcatN(
    ctxPtr: COpaquePointer?,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val parts = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.concatStrings(parts)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstNull(ctxPtr: COpaquePointer?, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, meta, dstReg, null)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineThrow(ctxPtr: COpaquePointer?, errReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        val payload = ctx.readBoxed(slots, meta, errReg)
        ctx.dispatchGuestThrow(slots, meta, payload)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineReadCatch(ctxPtr: COpaquePointer?, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        val payload = ctx.pendingExceptionPayload
        ctx.clearCaughtExceptionState(slots)
        if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, payload)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineBox(
    ctxPtr: COpaquePointer?,
    kind: Int,
    valRegOrBits: Long,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val boxed = boxFromKind(ctx, slots, meta, kind, valRegOrBits)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, boxed)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineBoxRaw(
    ctxPtr: COpaquePointer?,
    kind: Int,
    valRegOrBits: Long
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val boxed = boxFromKind(ctx, slots, meta, kind, valRegOrBits)
    ctx.internObjectHandle(boxed).toLong()
}

@OptIn(ExperimentalForeignApi::class)
private fun boxFromKind(
    ctx: NativeExecutionContext,
    slots: CArrayPointer<LongVar>,
    meta: NativeFunctionRuntimeMeta,
    kind: Int,
    valRegOrBits: Long
): Any? = when (kind) {
    NativeFrameLayout.BOX_KIND_BOOL -> valRegOrBits != 0L
    NativeFrameLayout.BOX_KIND_I8 -> valRegOrBits.toByte()
    NativeFrameLayout.BOX_KIND_U8 -> valRegOrBits.toInt() and 0xFF
    NativeFrameLayout.BOX_KIND_I16 -> valRegOrBits.toShort()
    NativeFrameLayout.BOX_KIND_I32 -> valRegOrBits.toInt()
    NativeFrameLayout.BOX_KIND_I64 -> valRegOrBits
    NativeFrameLayout.BOX_KIND_F32 -> Double.fromBits(valRegOrBits).toFloat()
    NativeFrameLayout.BOX_KIND_F64 -> Double.fromBits(valRegOrBits)
    NativeFrameLayout.BOX_KIND_NONE -> ctx.readBoxed(slots, meta, valRegOrBits.toInt())
    else -> {
        val typeIdx = kind - NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE
        val targetType = meta.typePool[typeIdx]
        if (targetType == DynamoType.Void) {
            Unit
        } else {
            DynamoValueCodec.coerceToType(ctx.readBoxed(slots, meta, valRegOrBits.toInt()), targetType)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineUnbox(
    ctxPtr: COpaquePointer?,
    kind: Int,
    srcReg: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val raw = ctx.readBoxed(slots, meta, srcReg)
    unboxValueByKind(ctx, meta, kind, raw)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineUnboxRaw(
    ctxPtr: COpaquePointer?,
    kind: Int,
    handle: Int
): Long = runGuardedLong(ctxPtr) { ctx, _, meta ->
    val raw = ctx.resolveObjectHandle(handle)
    unboxValueByKind(ctx, meta, kind, raw)
}

private fun unboxValueByKind(
    ctx: NativeExecutionContext,
    meta: NativeFunctionRuntimeMeta,
    kind: Int,
    raw: Any?
): Long = when (kind) {
    NativeFrameLayout.BOX_KIND_BOOL -> if (DynamoValueCodec.toBoolean(raw)) 1L else 0L
    NativeFrameLayout.BOX_KIND_I8 -> DynamoValueCodec.toLong(raw).toByte().toLong()
    NativeFrameLayout.BOX_KIND_U8 -> DynamoValueCodec.toLong(raw) and 0xFFL
    NativeFrameLayout.BOX_KIND_I16 -> DynamoValueCodec.toLong(raw).toShort().toLong()
    NativeFrameLayout.BOX_KIND_I32 -> DynamoValueCodec.toInt(raw).toLong()
    NativeFrameLayout.BOX_KIND_I64 -> DynamoValueCodec.toLong(raw)
    NativeFrameLayout.BOX_KIND_F32 -> DynamoValueCodec.toDouble(raw).toFloat().toDouble().toRawBits()
    NativeFrameLayout.BOX_KIND_F64 -> DynamoValueCodec.toDouble(raw).toRawBits()
    NativeFrameLayout.BOX_KIND_NONE -> DynamoValueCodec.toLong(raw)
    else -> {
        val typeIdx = kind - NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE
        val targetType = meta.typePool[typeIdx]
        val coerced = DynamoValueCodec.coerceToType(raw, targetType)
        ctx.encodeToRaw64(coerced, targetType)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineIsTruthy(ctxPtr: COpaquePointer?, srcReg: Int): Long =
    runGuardedLong(ctxPtr) { ctx, slots, meta ->
        if (ctx.hooks.isTruthy(ctx.readBoxed(slots, meta, srcReg))) 1L else 0L
    }

@OptIn(ExperimentalForeignApi::class)
private fun checkClassHierarchyMatch(
    meta: NativeFunctionRuntimeMeta,
    value: Any?,
    knownTypeId: Int,
    targetTypeName: String?
): Boolean? {
    val hierarchy = meta.classHierarchy ?: return null
    if (value == null || knownTypeId < 0) return null
    val hostVal = if (value is com.nexustools.jitdynamo.spi.DynamoForeignValue) {
        DynamoValueAdapter.toHostValue(value) ?: return false
    } else {
        value
    }
    if (hostVal is DynamoShapeObject && hostVal.dynamoShapeId > 0) {
        hierarchy.isShapeSubtype(hostVal.dynamoShapeId, knownTypeId)?.let { matched ->
            if (matched) return true
        }
    }
    val simple = hostVal::class.simpleName
    if (simple != null && hierarchy.isSubtypeByName(simple, targetTypeName)) {
        return true
    }
    return null
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineInstanceOf(
    ctxPtr: COpaquePointer?,
    objReg: Int,
    targetReg: Int,
    symbolIdx: Int,
    knownTypeId: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val value = ctx.readBoxed(slots, meta, objReg)
    val typeName = if (symbolIdx >= 0) meta.function.constantPool.symbols[symbolIdx] else null
    val fastResult = checkClassHierarchyMatch(meta, value, knownTypeId, typeName)
    val res = if (fastResult != null) {
        fastResult
    } else {
        val target = if (targetReg >= 0) ctx.readBoxed(slots, meta, targetReg) else null
        val hookResult = ctx.hooks.instanceOf(value, target, typeName)
        if (hookResult && knownTypeId >= 0 && value is DynamoShapeObject && value.dynamoShapeId > 0) {
            meta.classHierarchy?.recordShapeMatchesType(value.dynamoShapeId, knownTypeId)
        }
        hookResult
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineGuardType(
    ctxPtr: COpaquePointer?,
    srcReg: Int,
    typeIdx: Int,
    knownTypeId: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val targetType = meta.typePool[typeIdx]
    val value = ctx.readBoxed(slots, meta, srcReg)
    val typeName = when (targetType) {
        is DynamoType.Ref -> targetType.fqn
        is DynamoType.GenericRef -> targetType.fqn
        else -> null
    }
    val fastResult = if (typeName != null) {
        checkClassHierarchyMatch(meta, value, knownTypeId, typeName)
    } else {
        null
    }
    val matched = fastResult ?: ctx.hooks.matchesGuardType(value, targetType).also { hookMatch ->
        if (hookMatch && knownTypeId >= 0 && value is DynamoShapeObject && value.dynamoShapeId > 0) {
            meta.classHierarchy?.recordShapeMatchesType(value.dynamoShapeId, knownTypeId)
        }
    }
    if (matched) 1L else 0L
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCast(
    ctxPtr: COpaquePointer?,
    srcReg: Int,
    typeIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val targetType = meta.typePool[typeIdx]
    val res = ctx.hooks.cast(ctx.readBoxed(slots, meta, srcReg), targetType)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineNewObject(
    ctxPtr: COpaquePointer?,
    symbolIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val className = if (symbolIdx >= 0) meta.function.constantPool.symbols[symbolIdx] else null
    val obj = ctx.hooks.newObject(className)
    if (className != null && obj is DynamoShapeObject && obj.dynamoShapeId > 0) {
        meta.classHierarchy?.resolveTypeId(className)?.let { typeId ->
            meta.classHierarchy.recordShapeMatchesType(obj.dynamoShapeId, typeId)
        }
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, obj)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineNewArray(
    ctxPtr: COpaquePointer?,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val elements = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val arr = ctx.hooks.newArray(elements)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, arr)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineFieldOp(
    ctxPtr: COpaquePointer?,
    opKind: Int,
    objReg: Int,
    symbolIdx: Int,
    valReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val name = meta.function.constantPool.symbols[symbolIdx]
    val obj = ctx.readBoxed(slots, meta, objReg)
    when (opKind) {
        NativeFrameLayout.FIELD_OP_GET -> {
            val res = ctx.hooks.getProperty(obj, name)
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
        }
        NativeFrameLayout.FIELD_OP_SET -> {
            ctx.hooks.setProperty(obj, name, ctx.readBoxed(slots, meta, valReg))
        }
        NativeFrameLayout.FIELD_OP_DELETE -> {
            val res = ctx.hooks.deleteProperty(obj, name)
            if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
        }
        else -> throw DynamoException(null, "Unknown field opKind: $opKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCallVirtual(
    ctxPtr: COpaquePointer?,
    recvReg: Int,
    symbolIdx: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val methodName = meta.function.constantPool.symbols[symbolIdx]
    val receiver = ctx.readBoxed(slots, meta, recvReg)
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.callMethod(receiver, methodName, callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineAwait(ctxPtr: COpaquePointer?, srcReg: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        val res = ctx.hooks.awaitValue(ctx.readBoxed(slots, meta, srcReg))
        if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
    }

private fun trampolineRemF64(aBits: Long, bBits: Long): Long = try {
    val a = Double.fromBits(aBits)
    val b = Double.fromBits(bBits)
    (a % b).toRawBits()
} catch (_: Throwable) {
    Double.NaN.toRawBits()
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineThrowDivZero(ctxPtr: COpaquePointer?) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.handleTrampolineThrowable(slots, ArithmeticException("/ by zero"), meta)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineThrowStackOverflow(ctxPtr: COpaquePointer?) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.handleTrampolineThrowable(
            slots,
            DynamoException(null, "Native call stack depth limit (${ctx.maxCallDepth}) exceeded"),
            meta
        )
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineResetBackEdgeHandles(ctxPtr: COpaquePointer?, targetBlockId: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.resetBackEdgeHandles(slots, meta, targetBlockId)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCleanupDirectReturn(ctxPtr: COpaquePointer?, watermark: Int) =
    runGuarded(ctxPtr) { ctx, _, _ ->
        ctx.cleanupDirectReturn(watermark)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineFinallyBranch(ctxPtr: COpaquePointer?, fromBlock: Int, nextBlock: Int): Long =
    runGuardedLong(ctxPtr) { ctx, slots, meta ->
        ctx.finallyBranch(slots, meta, fromBlock, nextBlock)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineFinallyReturn(
    ctxPtr: COpaquePointer?,
    fromBlock: Int,
    rawRetVal: Long,
    retKind: Long,
    isVoid: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    ctx.finallyReturn(slots, meta, fromBlock, rawRetVal, retKind, isVoid != 0)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineUnwindFrame(ctxPtr: COpaquePointer?, blockId: Int, pcOffset: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.unwindCallerFrame(slots, meta, blockId, pcOffset)
    }

private fun libmExp(x: Double): Double = exp(x)
private fun libmExpm1(x: Double): Double = expm1(x)
private fun libmLog(x: Double): Double = ln(x)
private fun libmLog1p(x: Double): Double = ln1p(x)
private fun libmPow(base: Double, exponent: Double): Double = base.pow(exponent)
private fun libmSin(x: Double): Double = sin(x)
private fun libmCos(x: Double): Double = cos(x)
private fun libmTanh(x: Double): Double = tanh(x)
private fun libmSinh(x: Double): Double = sinh(x)
private fun libmCosh(x: Double): Double = cosh(x)
private fun libmAtan2(y: Double, x: Double): Double = atan2(y, x)
private fun libmErf(x: Double): Double = ErfApproximation.erf(x)
private fun libmHypot(x: Double, y: Double): Double = hypot(x, y)
private fun libmFma(a: Double, b: Double, c: Double): Double = DynamoFma.fma(a, b, c)
private fun libmFmod(a: Double, b: Double): Double = a % b

@OptIn(ExperimentalForeignApi::class)
private fun trampolineThrowMemOob(
    ctxPtr: COpaquePointer?,
    byteOffset: Long,
    byteLen: Long,
    missingOrClosed: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val ex: Throwable = if (missingOrClosed != 0) {
        val active = ctx.activeArena
        if (active == null) {
            DynamoException(null, "Memory operation requires active DynamoLinearArena")
        } else {
            IllegalStateException("DynamoLinearArena is closed")
        }
    } else {
        IndexOutOfBoundsException(
            "Arena access out of bounds: offset=$byteOffset, byteLength=$byteLen"
        )
    }
    ctx.handleTrampolineThrowable(slots, ex, meta)
}

@OptIn(ExperimentalForeignApi::class)
private fun readMemInt64(
    ctx: NativeExecutionContext,
    slots: CArrayPointer<LongVar>,
    meta: NativeFunctionRuntimeMeta,
    reg: Int
): Long {
    val cls = DynamoRegisterClass.fromType(meta.function.registerTypes[reg])
    val slotIndex = NativeFrameLayout.HEADER_SLOT_COUNT + meta.unit.frameSlotMap[reg]
    return when (cls) {
        DynamoRegisterClass.INT_GPR -> slots[slotIndex]
        DynamoRegisterClass.FP_REG -> Double.fromBits(slots[slotIndex]).toLong()
        DynamoRegisterClass.OBJ_REF -> DynamoValueCodec.toLong(ctx.resolveObjectHandle(slots[slotIndex].toInt()))
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readMemF64(
    ctx: NativeExecutionContext,
    slots: CArrayPointer<LongVar>,
    meta: NativeFunctionRuntimeMeta,
    reg: Int
): Double {
    val cls = DynamoRegisterClass.fromType(meta.function.registerTypes[reg])
    val slotIndex = NativeFrameLayout.HEADER_SLOT_COUNT + meta.unit.frameSlotMap[reg]
    return when (cls) {
        DynamoRegisterClass.FP_REG -> Double.fromBits(slots[slotIndex])
        DynamoRegisterClass.INT_GPR -> slots[slotIndex].toDouble()
        DynamoRegisterClass.OBJ_REF -> DynamoValueCodec.toDouble(ctx.resolveObjectHandle(slots[slotIndex].toInt()))
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun resolveMemoryTarget(
    ctx: NativeExecutionContext,
    slots: CArrayPointer<LongVar>,
    meta: NativeFunctionRuntimeMeta,
    baseReg: Int
): Pair<Any?, Long> {
    if (baseReg < 0) {
        val arena = ctx.activeArena
            ?: throw DynamoException(null, "Memory operation requires DynamoLinearArena or buffer in srcA")
        return arena to 0L
    }
    val cls = DynamoRegisterClass.fromType(meta.function.registerTypes[baseReg])
    val slotIndex = NativeFrameLayout.HEADER_SLOT_COUNT + meta.unit.frameSlotMap[baseReg]
    if (cls == DynamoRegisterClass.INT_GPR) {
        val arena = ctx.activeArena
            ?: throw DynamoException(null, "Memory operation with integer base offset requires active DynamoLinearArena")
        return arena to slots[slotIndex]
    }
    val raw = slots[slotIndex]
    val active = ctx.activeArena
    if (raw == 0L || (active != null && (raw == slots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] || raw == slots[NativeFrameLayout.SLOT_ARENA_HANDLE]))) {
        val arena = active
            ?: throw DynamoException(null, "Memory operation base is null and no active DynamoLinearArena")
        return arena to 0L
    }
    val obj = ctx.resolveObjectHandle(raw.toInt())
    return when (obj) {
        is DynamoLinearArena, is DoubleArray, is IntArray, is LongArray, is ByteArray -> obj to 0L
        is Number -> {
            val arena = active
                ?: throw DynamoException(null, "Memory operation with numeric base offset requires active DynamoLinearArena")
            arena to obj.toLong()
        }
        null -> {
            val arena = active
                ?: throw DynamoException(null, "Memory operation base is null and no active DynamoLinearArena")
            arena to 0L
        }
        else -> throw DynamoException(obj, "Unsupported memory buffer type: ${obj::class.simpleName}")
    }
}

private fun Long.toIntChecked(label: String): Int {
    if (this < 0L || this > Int.MAX_VALUE.toLong()) {
        throw IndexOutOfBoundsException("$label out of bounds: $this")
    }
    return toInt()
}

private fun computeArenaByteOffset(baseOff: Long, idxOrOff: Long, immLong: Long): Int {
    val scale = DynamoMemoryFlags.byteScale(immLong)
    val effectiveScale = if (scale > 0) scale.toLong() else 1L
    return (baseOff + idxOrOff * effectiveScale).toIntChecked("Memory byte offset")
}

private fun computeArrayIndex(baseOff: Long, idxOrOff: Long, immLong: Long, elemBytes: Int): Int {
    val scale = DynamoMemoryFlags.byteScale(immLong)
    val idx = when (scale) {
        0, elemBytes -> baseOff / elemBytes + idxOrOff
        1 -> (baseOff + idxOrOff) / elemBytes
        else -> (baseOff + idxOrOff * scale) / elemBytes
    }
    return idx.toIntChecked("Array element index")
}

private fun checkByteRange(bytes: ByteArray, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || offset > bytes.size - length) {
        throw IndexOutOfBoundsException("ByteArray range out of bounds: offset=$offset, length=$length, size=${bytes.size}")
    }
}

private fun readI32FromBytes(b: ByteArray, off: Int): Int {
    checkByteRange(b, off, 4)
    return (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or
        ((b[off + 3].toInt() and 0xFF) shl 24)
}

private fun writeI32ToBytes(b: ByteArray, off: Int, value: Int) {
    checkByteRange(b, off, 4)
    b[off] = (value and 0xFF).toByte()
    b[off + 1] = ((value ushr 8) and 0xFF).toByte()
    b[off + 2] = ((value ushr 16) and 0xFF).toByte()
    b[off + 3] = ((value ushr 24) and 0xFF).toByte()
}

private fun readI64FromBytes(b: ByteArray, off: Int): Long {
    checkByteRange(b, off, 8)
    return (b[off].toLong() and 0xFFL) or
        ((b[off + 1].toLong() and 0xFFL) shl 8) or
        ((b[off + 2].toLong() and 0xFFL) shl 16) or
        ((b[off + 3].toLong() and 0xFFL) shl 24) or
        ((b[off + 4].toLong() and 0xFFL) shl 32) or
        ((b[off + 5].toLong() and 0xFFL) shl 40) or
        ((b[off + 6].toLong() and 0xFFL) shl 48) or
        ((b[off + 7].toLong() and 0xFFL) shl 56)
}

private fun writeI64ToBytes(b: ByteArray, off: Int, value: Long) {
    checkByteRange(b, off, 8)
    b[off] = (value and 0xFFL).toByte()
    b[off + 1] = ((value ushr 8) and 0xFFL).toByte()
    b[off + 2] = ((value ushr 16) and 0xFFL).toByte()
    b[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    b[off + 4] = ((value ushr 32) and 0xFFL).toByte()
    b[off + 5] = ((value ushr 40) and 0xFFL).toByte()
    b[off + 6] = ((value ushr 48) and 0xFFL).toByte()
    b[off + 7] = ((value ushr 56) and 0xFFL).toByte()
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineMemLoad(
    ctxPtr: COpaquePointer?,
    memKind: Int,
    baseReg: Int,
    idxReg: Int,
    immLong: Long
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val (target, baseOff) = resolveMemoryTarget(ctx, slots, meta, baseReg)
    val idxOrOff = readMemInt64(ctx, slots, meta, idxReg)
    when (memKind) {
        NativeFrameLayout.MEM_KIND_F64 -> when (target) {
            is DynamoLinearArena -> target.readF64(computeArenaByteOffset(baseOff, idxOrOff, immLong)).toRawBits()
            is DoubleArray -> target[computeArrayIndex(baseOff, idxOrOff, immLong, 8)].toRawBits()
            is ByteArray -> readI64FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong))
            else -> throw DynamoException(target, "MEM_LOAD_F64 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_I32 -> when (target) {
            is DynamoLinearArena -> target.readI32(computeArenaByteOffset(baseOff, idxOrOff, immLong)).toLong()
            is IntArray -> target[computeArrayIndex(baseOff, idxOrOff, immLong, 4)].toLong()
            is ByteArray -> readI32FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong)).toLong()
            else -> throw DynamoException(target, "MEM_LOAD_I32 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_I64 -> when (target) {
            is DynamoLinearArena -> target.readI64(computeArenaByteOffset(baseOff, idxOrOff, immLong))
            is LongArray -> target[computeArrayIndex(baseOff, idxOrOff, immLong, 8)]
            is ByteArray -> readI64FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong))
            else -> throw DynamoException(target, "MEM_LOAD_I64 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_U8 -> when (target) {
            is DynamoLinearArena -> target.readU8(computeArenaByteOffset(baseOff, idxOrOff, immLong)).toLong()
            is ByteArray -> (target[computeArenaByteOffset(baseOff, idxOrOff, immLong)].toInt() and 0xFF).toLong()
            else -> throw DynamoException(target, "MEM_LOAD_U8 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_I8 -> when (target) {
            is DynamoLinearArena -> target.readU8(computeArenaByteOffset(baseOff, idxOrOff, immLong)).toByte().toLong()
            is ByteArray -> target[computeArenaByteOffset(baseOff, idxOrOff, immLong)].toLong()
            else -> throw DynamoException(target, "MEM_LOAD_I8 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_I16 -> when (target) {
            is DynamoLinearArena -> {
                val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                val lo = target.readU8(off) and 0xFF
                val hi = target.readU8(off + 1) and 0xFF
                ((lo or (hi shl 8)).toShort()).toLong()
            }
            is ByteArray -> {
                val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                checkByteRange(target, off, 2)
                val lo = target[off].toInt() and 0xFF
                val hi = target[off + 1].toInt() and 0xFF
                ((lo or (hi shl 8)).toShort()).toLong()
            }
            else -> throw DynamoException(target, "MEM_LOAD_I16 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_U16 -> when (target) {
            is DynamoLinearArena -> {
                val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                val lo = target.readU8(off) and 0xFF
                val hi = target.readU8(off + 1) and 0xFF
                (lo or (hi shl 8)).toLong()
            }
            is ByteArray -> {
                val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                checkByteRange(target, off, 2)
                val lo = target[off].toInt() and 0xFF
                val hi = target[off + 1].toInt() and 0xFF
                (lo or (hi shl 8)).toLong()
            }
            else -> throw DynamoException(target, "MEM_LOAD_U16 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        NativeFrameLayout.MEM_KIND_F32 -> when (target) {
            is DynamoLinearArena -> Float.fromBits(target.readI32(computeArenaByteOffset(baseOff, idxOrOff, immLong))).toDouble().toRawBits()
            is ByteArray -> Float.fromBits(readI32FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong))).toDouble().toRawBits()
            else -> throw DynamoException(target, "MEM_LOAD_F32 unsupported target: ${target?.let { it::class.simpleName }}")
        }
        else -> throw DynamoException(null, "Unknown memKind: $memKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineMemStore(
    ctxPtr: COpaquePointer?,
    memKind: Int,
    baseReg: Int,
    idxReg: Int,
    valReg: Int,
    immLong: Long
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val (target, baseOff) = resolveMemoryTarget(ctx, slots, meta, baseReg)
    val idxOrOff = readMemInt64(ctx, slots, meta, idxReg)
    when (memKind) {
        NativeFrameLayout.MEM_KIND_F64 -> {
            val value = readMemF64(ctx, slots, meta, valReg)
            when (target) {
                is DynamoLinearArena -> target.writeF64(computeArenaByteOffset(baseOff, idxOrOff, immLong), value)
                is DoubleArray -> target[computeArrayIndex(baseOff, idxOrOff, immLong, 8)] = value
                is ByteArray -> writeI64ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong), value.toRawBits())
                else -> throw DynamoException(target, "MEM_STORE_F64 unsupported target: ${target?.let { it::class.simpleName }}")
            }
        }
        NativeFrameLayout.MEM_KIND_I32 -> {
            val value = readMemInt64(ctx, slots, meta, valReg).toInt()
            when (target) {
                is DynamoLinearArena -> target.writeI32(computeArenaByteOffset(baseOff, idxOrOff, immLong), value)
                is IntArray -> target[computeArrayIndex(baseOff, idxOrOff, immLong, 4)] = value
                is ByteArray -> writeI32ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong), value)
                else -> throw DynamoException(target, "MEM_STORE_I32 unsupported target: ${target?.let { it::class.simpleName }}")
            }
        }
        NativeFrameLayout.MEM_KIND_I64 -> {
            val value = readMemInt64(ctx, slots, meta, valReg)
            when (target) {
                is DynamoLinearArena -> target.writeI64(computeArenaByteOffset(baseOff, idxOrOff, immLong), value)
                is LongArray -> target[computeArrayIndex(baseOff, idxOrOff, immLong, 8)] = value
                is ByteArray -> writeI64ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong), value)
                else -> throw DynamoException(target, "MEM_STORE_I64 unsupported target: ${target?.let { it::class.simpleName }}")
            }
        }
        NativeFrameLayout.MEM_KIND_U8 -> {
            val value = readMemInt64(ctx, slots, meta, valReg).toInt()
            when (target) {
                is DynamoLinearArena -> target.writeU8(computeArenaByteOffset(baseOff, idxOrOff, immLong), value)
                is ByteArray -> {
                    val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                    checkByteRange(target, off, 1)
                    target[off] = (value and 0xFF).toByte()
                }
                else -> throw DynamoException(target, "MEM_STORE_U8 unsupported target: ${target?.let { it::class.simpleName }}")
            }
        }
        NativeFrameLayout.MEM_KIND_I16 -> {
            val value = readMemInt64(ctx, slots, meta, valReg).toInt()
            when (target) {
                is DynamoLinearArena -> {
                    val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                    target.writeU8(off, value and 0xFF)
                    target.writeU8(off + 1, (value ushr 8) and 0xFF)
                }
                is ByteArray -> {
                    val off = computeArenaByteOffset(baseOff, idxOrOff, immLong)
                    checkByteRange(target, off, 2)
                    target[off] = (value and 0xFF).toByte()
                    target[off + 1] = ((value ushr 8) and 0xFF).toByte()
                }
                else -> throw DynamoException(target, "MEM_STORE_I16 unsupported target: ${target?.let { it::class.simpleName }}")
            }
        }
        NativeFrameLayout.MEM_KIND_F32 -> {
            val bits = readMemF64(ctx, slots, meta, valReg).toFloat().toRawBits()
            when (target) {
                is DynamoLinearArena -> target.writeI32(computeArenaByteOffset(baseOff, idxOrOff, immLong), bits)
                is ByteArray -> writeI32ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, immLong), bits)
                else -> throw DynamoException(target, "MEM_STORE_F32 unsupported target: ${target?.let { it::class.simpleName }}")
            }
        }
        else -> throw DynamoException(null, "Unknown memKind: $memKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineMemCopy(
    ctxPtr: COpaquePointer?,
    dstBaseReg: Int,
    srcBaseReg: Int,
    dstOffReg: Int,
    srcOffReg: Int,
    lenReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val len = readMemInt64(ctx, slots, meta, lenReg).toIntChecked("MEM_COPY length")
    if (dstBaseReg < 0 && srcBaseReg < 0) {
        val arena = ctx.activeArena
            ?: throw DynamoException(null, "MEM_COPY without arena base requires active DynamoLinearArena")
        val dstOff = readMemInt64(ctx, slots, meta, dstOffReg).toIntChecked("MEM_COPY dstOffset")
        val srcOff = readMemInt64(ctx, slots, meta, srcOffReg).toIntChecked("MEM_COPY srcOffset")
        arena.copyRange(dstOff, srcOff, len)
        return@runGuarded
    }
    val (dstTarget, dstBase) = resolveMemoryTarget(ctx, slots, meta, dstBaseReg)
    val (srcTarget, srcBase) = resolveMemoryTarget(ctx, slots, meta, srcBaseReg)
    val dstOff = (dstBase + readMemInt64(ctx, slots, meta, dstOffReg)).toIntChecked("MEM_COPY dstOffset")
    val srcOff = (srcBase + readMemInt64(ctx, slots, meta, srcOffReg)).toIntChecked("MEM_COPY srcOffset")
    when {
        dstTarget is DynamoLinearArena && srcTarget === dstTarget ->
            dstTarget.copyRange(dstOff, srcOff, len)
        dstTarget is ByteArray && srcTarget === dstTarget -> {
            checkByteRange(dstTarget, dstOff, len)
            checkByteRange(srcTarget, srcOff, len)
            srcTarget.copyInto(dstTarget, destinationOffset = dstOff, startIndex = srcOff, endIndex = srcOff + len)
        }
        dstTarget is DynamoLinearArena && srcTarget is DynamoLinearArena -> {
            for (i in 0 until len) {
                dstTarget.writeU8(dstOff + i, srcTarget.readU8(srcOff + i))
            }
        }
        dstTarget is DynamoLinearArena && srcTarget is ByteArray -> {
            checkByteRange(srcTarget, srcOff, len)
            for (i in 0 until len) {
                dstTarget.writeU8(dstOff + i, srcTarget[srcOff + i].toInt() and 0xFF)
            }
        }
        dstTarget is ByteArray && srcTarget is DynamoLinearArena -> {
            checkByteRange(dstTarget, dstOff, len)
            for (i in 0 until len) {
                dstTarget[dstOff + i] = srcTarget.readU8(srcOff + i).toByte()
            }
        }
        dstTarget is ByteArray && srcTarget is ByteArray -> {
            checkByteRange(dstTarget, dstOff, len)
            checkByteRange(srcTarget, srcOff, len)
            srcTarget.copyInto(dstTarget, destinationOffset = dstOff, startIndex = srcOff, endIndex = srcOff + len)
        }
        else -> throw DynamoException(dstTarget, "MEM_COPY unsupported target combination")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineMemFill(
    ctxPtr: COpaquePointer?,
    baseReg: Int,
    offReg: Int,
    lenReg: Int,
    encodedFill: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val (target, baseOff) = resolveMemoryTarget(ctx, slots, meta, baseReg)
    val off = (baseOff + readMemInt64(ctx, slots, meta, offReg)).toIntChecked("MEM_FILL offset")
    val len = readMemInt64(ctx, slots, meta, lenReg).toIntChecked("MEM_FILL length")
    val fillByte = if (encodedFill >= 0) {
        readMemInt64(ctx, slots, meta, encodedFill).toInt().toByte()
    } else {
        (-(encodedFill + 1)).toByte()
    }
    when (target) {
        is DynamoLinearArena -> target.fillBytes(off, len, fillByte)
        is ByteArray -> {
            checkByteRange(target, off, len)
            if (len > 0) target.fill(fillByte, off, off + len)
        }
        else -> throw DynamoException(target, "MEM_FILL unsupported target: ${target?.let { it::class.simpleName }}")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineMemLen(
    ctxPtr: COpaquePointer?,
    baseReg: Int,
    immLong: Long
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val (target, _) = resolveMemoryTarget(ctx, slots, meta, baseReg)
    val rawBytes: Long = when (target) {
        is DynamoLinearArena -> target.byteLength.toLong()
        is ByteArray -> target.size.toLong()
        is DoubleArray -> target.size.toLong() * 8L
        is IntArray -> target.size.toLong() * 4L
        is LongArray -> target.size.toLong() * 8L
        else -> throw DynamoException(target, "MEM_LEN unsupported target: ${target?.let { it::class.simpleName }}")
    }
    val scale = DynamoMemoryFlags.byteScale(immLong)
    if (scale > 1) rawBytes / scale else rawBytes
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineHostSyscall(
    ctxPtr: COpaquePointer?,
    symbolIdx: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val target = meta.function.constantPool.symbols[symbolIdx]
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.hostSyscall(target, callArgs)
    if (dstReg >= 0) {
        ctx.writeBoxed(slots, meta, dstReg, res)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineHostSyscallArena(
    ctxPtr: COpaquePointer?,
    symbolIdx: Int,
    packedReqSlots: Int,
    packedRespSlots: Int,
    capId: Int,
    opId: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val target = meta.function.constantPool.symbols[symbolIdx]
    val activeArena = ctx.activeArena
        ?: throw DynamoException(null, "HOST_SYSCALL arena mode requires an active DynamoLinearArena for '$target'")
    val reqOffSlot = packedReqSlots ushr 16
    val reqLenSlot = packedReqSlots and 0xFFFF
    val respOffSlot = packedRespSlots ushr 16
    val respCapSlot = packedRespSlots and 0xFFFF
    val reqOff = slots[NativeFrameLayout.HEADER_SLOT_COUNT + reqOffSlot].toInt()
    val reqLen = slots[NativeFrameLayout.HEADER_SLOT_COUNT + reqLenSlot].toInt()
    val respOff = slots[NativeFrameLayout.HEADER_SLOT_COUNT + respOffSlot].toInt()
    val respCap = slots[NativeFrameLayout.HEADER_SLOT_COUNT + respCapSlot].toInt()
    ctx.hooks.hostSyscallArena(
        target = target,
        capId = capId,
        opId = opId,
        arena = activeArena,
        reqOffset = reqOff,
        reqLength = reqLen,
        respOffset = respOff,
        respCapacity = respCap
    ).toLong()
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoopFuelExhausted(ctxPtr: COpaquePointer?) =
    runGuarded(ctxPtr) { ctx, slots, _ ->
        ctx.hooks.onLoopBackEdge()
        if (slots[NativeFrameLayout.SLOT_LOOP_FUEL] <= 0L) {
            throw DynamoExecutionLimitException("loop_fuel")
        }
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineMemGrow(
    ctxPtr: COpaquePointer?,
    baseReg: Int,
    deltaReg: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val (target, _) = resolveMemoryTarget(ctx, slots, meta, baseReg)
    val deltaPages = readMemInt64(ctx, slots, meta, deltaReg).toInt()
    val arena = target as? DynamoLinearArena
        ?: throw DynamoException(target, "MEM_GROW requires DynamoLinearArena")
    val prevPages = arena.byteLength / 65536
    if (deltaPages == 0) return@runGuardedLong prevPages.toLong()
    val prevBytes = arena.growBounded(deltaPages * 65536, Int.MAX_VALUE)
    if (prevBytes < 0) return@runGuardedLong -1L
    if (arena === ctx.activeArena) {
        slots[NativeFrameLayout.SLOT_ARENA_BASE_PTR] = arena.nativeAddressOrZero()
        slots[NativeFrameLayout.SLOT_ARENA_BYTE_LEN] = arena.byteLength.toLong()
    }
    (prevBytes / 65536).toLong()
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCallIndirectTable(
    ctxPtr: COpaquePointer?,
    tableIdxReg: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val tableIdx = readMemInt64(ctx, slots, meta, tableIdxReg).toInt()
    val callArgs = ctx.readStagedArgs(slots, meta, argCount, firstArgIdx)
    val res = ctx.hooks.callDirect("__table_$tableIdx", callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, meta, dstReg, res)
}
