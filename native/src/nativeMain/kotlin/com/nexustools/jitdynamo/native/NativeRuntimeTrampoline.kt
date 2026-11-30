package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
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

/**
 * Owns the pinned native `DynamoNativeCallTable` populated with Kotlin/Native `staticCFunction`
 * C-ABI trampolines that recover [NativeExecutionContext] and active frame slots from `framePtr`
 * (`R12`/`X19`) and dispatch dynamic, inline-cached, object, call, closure, environment,
 * precompiled-artifact, type-guard, finally-unwind, and back-edge handle-reset operations.
 */
@OptIn(ExperimentalForeignApi::class)
class NativeRuntimeTrampoline : AutoCloseable {
    private val arena = Arena()
    private val callTable: CArrayPointer<LongVar> = arena.allocArray(NativeFrameLayout.CALL_TABLE_ENTRY_COUNT)
    private var closed: Boolean = false

    val callTablePtr: COpaquePointer
        get() {
            check(!closed) { "NativeRuntimeTrampoline has been closed" }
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
    }

    override fun close() {
        if (closed) return
        closed = true
        arena.clear()
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun recoverFrameAndContext(ctxPtr: COpaquePointer?): Pair<NativeExecutionContext, CArrayPointer<LongVar>> {
    val ptr = ctxPtr ?: throw IllegalStateException("Null frame pointer passed to native trampoline")
    val slots = ptr.reinterpret<LongVar>()
    val stableRefAddr = slots[NativeFrameLayout.SLOT_CONTEXT_REF]
    val refPtr = stableRefAddr.toCPointer<COpaque>()
        ?: throw IllegalStateException("Missing NativeExecutionContext StableRef in native frame")
    return refPtr.asStableRef<NativeExecutionContext>().get() to slots
}

@OptIn(ExperimentalForeignApi::class)
private inline fun runGuarded(
    ctxPtr: COpaquePointer?,
    block: (NativeExecutionContext, CArrayPointer<LongVar>, NativeFunctionRuntimeMeta) -> Unit
) {
    val (ctx, slots) = recoverFrameAndContext(ctxPtr)
    val meta = ctx.activeMeta(slots)
    try {
        block(ctx, slots, meta)
    } catch (t: Throwable) {
        ctx.handleTrampolineThrowable(slots, t)
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun runGuardedLong(
    ctxPtr: COpaquePointer?,
    block: (NativeExecutionContext, CArrayPointer<LongVar>, NativeFunctionRuntimeMeta) -> Long
): Long {
    val (ctx, slots) = recoverFrameAndContext(ctxPtr)
    val meta = ctx.activeMeta(slots)
    return try {
        block(ctx, slots, meta)
    } catch (t: Throwable) {
        ctx.handleTrampolineThrowable(slots, t)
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
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val op = DynamoOpcode.entries[opcodeOrdinal]
    val left = ctx.readBoxed(slots, regA)
    val right = ctx.readBoxed(slots, regB)
    val res = if (op == DynamoOpcode.DYN_CONCAT) {
        ctx.hooks.dynamicConcat(left, right)
    } else {
        ctx.hooks.dynamicBinary(op, left, right)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineDynCompare(
    ctxPtr: COpaquePointer?,
    opcodeOrdinal: Int,
    regA: Int,
    regB: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val op = DynamoOpcode.entries[opcodeOrdinal]
    val res = ctx.hooks.dynamicCompare(op, ctx.readBoxed(slots, regA), ctx.readBoxed(slots, regB))
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineDynUnary(
    ctxPtr: COpaquePointer?,
    opcodeOrdinal: Int,
    regA: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val op = DynamoOpcode.entries[opcodeOrdinal]
    val value = ctx.readBoxed(slots, regA)
    val res: Any? = when (op) {
        DynamoOpcode.DYN_TO_BOOL -> ctx.hooks.isTruthy(value)
        DynamoOpcode.DYN_TYPEOF -> ctx.hooks.typeOf(value)
        else -> ctx.hooks.dynamicUnary(op, value)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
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
    val res = ic.getProperty(ctx.readBoxed(slots, objReg), ctx.hooks)
    ctx.stats.icHits += (ic.hitCount - prevHits)
    ctx.stats.icMisses += (ic.missCount - prevMisses)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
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
    ic.setProperty(ctx.readBoxed(slots, objReg), ctx.readBoxed(slots, valReg), ctx.hooks)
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
    val callArgs = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val targetFn = ctx.findDirectFunction(fnName)
    val res = if (targetFn != null) {
        targetFn.invoke(callArgs, null)
    } else {
        ctx.hooks.callDirect(fnName, callArgs)
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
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
    val receiverObj = ctx.readBoxed(slots, recvReg)
    val callArgs = ctx.readStagedArgs(slots, argCount, firstArgIdx)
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
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCallDynamic(
    ctxPtr: COpaquePointer?,
    calleeReg: Int,
    recvReg: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val callee = ctx.readBoxed(slots, calleeReg)
    val receiver = if (recvReg >= 0) ctx.readBoxed(slots, recvReg) else null
    val callArgs = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val res = ctx.hooks.callDynamic(callee, receiver, callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstruct(
    ctxPtr: COpaquePointer?,
    calleeReg: Int,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val callee = ctx.readBoxed(slots, calleeReg)
    val callArgs = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val res = ctx.hooks.construct(callee, callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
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
    val callArgs = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val res = ctx.hooks.newInstance(className, callArgs)
    val hierarchy = meta.classHierarchy
    if (hierarchy != null && res is DynamoShapeObject && res.dynamoShapeId > 0) {
        hierarchy.resolveTypeId(className)?.let { typeId ->
            hierarchy.recordShapeMatchesType(res.dynamoShapeId, typeId)
        }
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineIndexOp(
    ctxPtr: COpaquePointer?,
    opKind: Int,
    targetReg: Int,
    idxReg: Int,
    valReg: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val target = ctx.readBoxed(slots, targetReg)
    val idx = ctx.readBoxed(slots, idxReg)
    when (opKind) {
        NativeFrameLayout.INDEX_OP_GET -> {
            val res = ctx.hooks.getIndex(target, idx)
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
        }
        NativeFrameLayout.INDEX_OP_SET -> {
            ctx.hooks.setIndex(target, idx, ctx.readBoxed(slots, valReg))
        }
        NativeFrameLayout.INDEX_OP_DELETE -> {
            val res = ctx.hooks.deleteIndex(target, idx)
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
        }
        else -> throw IllegalArgumentException("Unknown index opKind: $opKind")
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
        ctx.hooks.setStatic(name, ctx.readBoxed(slots, valReg))
    } else {
        val res = ctx.hooks.getStatic(name)
        if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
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
            val closureDecl = ctx.findClosureFunction(slots, fnId)
            val captures = ctx.readStagedArgs(slots, auxReg, 0)
            val executor = ctx.createClosureExecutor(closureDecl, captures)
            val closureObj = ctx.hooks.createClosure(closureDecl, captures, executor)
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, closureObj)
        }
        NativeFrameLayout.CELL_OP_ALLOC -> {
            val initVal = if (idxOrReg >= 0) ctx.readBoxed(slots, idxOrReg) else null
            val cell = ctx.hooks.allocCell(initVal)
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, cell)
        }
        NativeFrameLayout.CELL_OP_LOAD -> {
            val value = ctx.hooks.loadCell(ctx.readBoxed(slots, idxOrReg))
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, value)
        }
        NativeFrameLayout.CELL_OP_STORE -> {
            ctx.hooks.storeCell(ctx.readBoxed(slots, idxOrReg), ctx.readBoxed(slots, auxReg))
        }
        else -> throw IllegalArgumentException("Unknown closure/cell opKind: $opKind")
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
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
        }
        NativeFrameLayout.ENV_OP_STORE -> {
            val value = ctx.readBoxed(slots, valReg)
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
            ctx.hooks.defineEnv(name, ctx.readBoxed(slots, valReg))
        }
        else -> throw IllegalArgumentException("Unknown env opKind: $opKind")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstStr(ctxPtr: COpaquePointer?, strIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, dstReg, meta.function.constantPool.strings[strIdx])
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstBytes(ctxPtr: COpaquePointer?, blobIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, dstReg, meta.function.constantPool.byteBlobs[blobIdx].copyOf())
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoadPrecompiledRegex(ctxPtr: COpaquePointer?, constIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, dstReg, meta.resolveRegex(constIdx, ctx.hooks))
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoadFormatTemplate(ctxPtr: COpaquePointer?, constIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, dstReg, meta.resolveFormatTemplate(constIdx, ctx.hooks))
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineLoadPrecompiledObject(ctxPtr: COpaquePointer?, constIdx: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, meta ->
        ctx.writeBoxed(slots, dstReg, meta.resolvePrecompiledArtifact(constIdx, ctx.hooks))
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineStrConcatN(
    ctxPtr: COpaquePointer?,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val parts = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val res = ctx.hooks.concatStrings(parts)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineConstNull(ctxPtr: COpaquePointer?, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, _ ->
        ctx.writeBoxed(slots, dstReg, null)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineThrow(ctxPtr: COpaquePointer?, errReg: Int) {
    val (ctx, slots) = recoverFrameAndContext(ctxPtr)
    try {
        val payload = ctx.readBoxed(slots, errReg)
        ctx.dispatchGuestThrow(slots, payload)
    } catch (t: Throwable) {
        ctx.handleTrampolineThrowable(slots, t)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineReadCatch(ctxPtr: COpaquePointer?, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, _ ->
        val payload = ctx.pendingExceptionPayload
        ctx.clearCaughtExceptionState()
        if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, payload)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineBox(
    ctxPtr: COpaquePointer?,
    kind: Int,
    valRegOrBits: Long,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, meta ->
    val boxed = boxFromKind(ctx, slots, meta, kind, valRegOrBits)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, boxed)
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
    NativeFrameLayout.BOX_KIND_NONE -> ctx.readBoxed(slots, valRegOrBits.toInt())
    else -> {
        val typeIdx = kind - NativeFrameLayout.BOX_KIND_TYPE_POOL_BASE
        val targetType = meta.typePool[typeIdx]
        if (targetType == DynamoType.Void) {
            Unit
        } else {
            DynamoValueCodec.coerceToType(ctx.readBoxed(slots, valRegOrBits.toInt()), targetType)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineUnbox(
    ctxPtr: COpaquePointer?,
    kind: Int,
    srcReg: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val raw = ctx.readBoxed(slots, srcReg)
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
    runGuardedLong(ctxPtr) { ctx, slots, _ ->
        if (ctx.hooks.isTruthy(ctx.readBoxed(slots, srcReg))) 1L else 0L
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
    val value = ctx.readBoxed(slots, objReg)
    val typeName = if (symbolIdx >= 0) meta.function.constantPool.symbols[symbolIdx] else null
    val fastResult = checkClassHierarchyMatch(meta, value, knownTypeId, typeName)
    val res = if (fastResult != null) {
        fastResult
    } else {
        val target = if (targetReg >= 0) ctx.readBoxed(slots, targetReg) else null
        val hookResult = ctx.hooks.instanceOf(value, target, typeName)
        if (hookResult && knownTypeId >= 0 && value is DynamoShapeObject && value.dynamoShapeId > 0) {
            meta.classHierarchy?.recordShapeMatchesType(value.dynamoShapeId, knownTypeId)
        }
        hookResult
    }
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineGuardType(
    ctxPtr: COpaquePointer?,
    srcReg: Int,
    typeIdx: Int,
    knownTypeId: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, meta ->
    val targetType = meta.typePool[typeIdx]
    val value = ctx.readBoxed(slots, srcReg)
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
    val res = ctx.hooks.cast(ctx.readBoxed(slots, srcReg), targetType)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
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
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, obj)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineNewArray(
    ctxPtr: COpaquePointer?,
    argCount: Int,
    firstArgIdx: Int,
    dstReg: Int
) = runGuarded(ctxPtr) { ctx, slots, _ ->
    val elements = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val arr = ctx.hooks.newArray(elements)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, arr)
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
    val obj = ctx.readBoxed(slots, objReg)
    when (opKind) {
        NativeFrameLayout.FIELD_OP_GET -> {
            val res = ctx.hooks.getProperty(obj, name)
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
        }
        NativeFrameLayout.FIELD_OP_SET -> {
            ctx.hooks.setProperty(obj, name, ctx.readBoxed(slots, valReg))
        }
        NativeFrameLayout.FIELD_OP_DELETE -> {
            val res = ctx.hooks.deleteProperty(obj, name)
            if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
        }
        else -> throw IllegalArgumentException("Unknown field opKind: $opKind")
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
    val receiver = ctx.readBoxed(slots, recvReg)
    val callArgs = ctx.readStagedArgs(slots, argCount, firstArgIdx)
    val res = ctx.hooks.callMethod(receiver, methodName, callArgs)
    if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineAwait(ctxPtr: COpaquePointer?, srcReg: Int, dstReg: Int) =
    runGuarded(ctxPtr) { ctx, slots, _ ->
        val res = ctx.hooks.awaitValue(ctx.readBoxed(slots, srcReg))
        if (dstReg >= 0) ctx.writeBoxed(slots, dstReg, res)
    }

private fun trampolineRemF64(aBits: Long, bBits: Long): Long {
    val a = Double.fromBits(aBits)
    val b = Double.fromBits(bBits)
    return (a % b).toRawBits()
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineThrowDivZero(ctxPtr: COpaquePointer?) {
    val (ctx, slots) = recoverFrameAndContext(ctxPtr)
    ctx.handleTrampolineThrowable(slots, ArithmeticException("/ by zero"))
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineResetBackEdgeHandles(ctxPtr: COpaquePointer?, targetBlockId: Int) {
    val (ctx, slots) = recoverFrameAndContext(ctxPtr)
    ctx.resetBackEdgeHandles(slots, targetBlockId)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineCleanupDirectReturn(ctxPtr: COpaquePointer?, watermark: Int) {
    val (ctx, _) = recoverFrameAndContext(ctxPtr)
    ctx.cleanupDirectReturn(watermark)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineFinallyBranch(ctxPtr: COpaquePointer?, fromBlock: Int, nextBlock: Int): Long =
    runGuardedLong(ctxPtr) { ctx, slots, _ ->
        ctx.finallyBranch(slots, fromBlock, nextBlock)
    }

@OptIn(ExperimentalForeignApi::class)
private fun trampolineFinallyReturn(
    ctxPtr: COpaquePointer?,
    fromBlock: Int,
    rawRetVal: Long,
    retKind: Long,
    isVoid: Int
): Long = runGuardedLong(ctxPtr) { ctx, slots, _ ->
    ctx.finallyReturn(slots, fromBlock, rawRetVal, retKind, isVoid != 0)
}

@OptIn(ExperimentalForeignApi::class)
private fun trampolineUnwindFrame(ctxPtr: COpaquePointer?, blockId: Int, pcOffset: Int) {
    val (ctx, slots) = recoverFrameAndContext(ctxPtr)
    ctx.unwindCallerFrame(slots, blockId, pcOffset)
}
