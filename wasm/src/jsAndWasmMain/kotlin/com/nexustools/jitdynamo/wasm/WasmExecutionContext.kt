package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionLimitException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueCodec

internal object WasmContextRegistry {
    private val contexts = HashMap<Int, WasmExecutionContext>()
    private var nextId = 1

    val activeCount: Int
        get() = contexts.size

    fun allocate(ctx: WasmExecutionContext): Int {
        val id = nextId++
        contexts[id] = ctx
        return id
    }

    fun get(ctxId: Int): WasmExecutionContext =
        contexts[ctxId] ?: throw DynamoException(ctxId, "Disposed or unknown WasmExecutionContext id=$ctxId")

    fun getOrNull(ctxId: Int): WasmExecutionContext? = contexts[ctxId]

    fun unregister(ctxId: Int) {
        contexts.remove(ctxId)
    }
}

internal class WasmExecutionContext(
    val artifact: WasmModuleArtifact,
    val hooks: DynamoRuntimeHooks,
    val stats: DynamoExecutionStats,
    val linearMemory: WasmLinearMemory,
    val loopFuelLimit: Long = Long.MAX_VALUE
) {
    var ctxId: Int = -1
    var instanceHandle: WasmInstanceHandle? = null
    var compiledModule: WasmCompiledModule? = null
    var activeArena: DynamoLinearArena? = null
    var pendingThrowable: Throwable? = null
    private var pendingLimit: DynamoExecutionLimitException? = null
    private var frameDepth = 0

    private val handleTable = ArrayList<Any?>().apply { add(null) }
    private val argStaging = ArrayList<Any?>()
    private val receiverStack = ArrayList<Any?>()
    private val capturesStack = ArrayList<Array<Any?>>()
    private val icSlots: List<DynamoPolymorphicIC> = artifact.icDescriptors.map { DynamoPolymorphicIC(it.slotName) }
    private val allFunctions = artifact.module.allFunctions()
    private val opcodeByOrdinal = DynamoOpcode.entries

    private var regexCache: Array<Array<Any?>?>? = null
    private var templateCache: Array<Array<Any?>?>? = null
    private var precompiledCache: Array<Array<Any?>?>? = null

    fun intern(value: Any?): Int {
        if (value == null || value === Unit) return 0
        handleTable.add(value)
        return handleTable.lastIndex
    }

    fun getHandle(handle: Int): Any? =
        if (handle <= 0 || handle >= handleTable.size) null else handleTable[handle]

    fun pushFrame(receiver: Any?, captures: Array<Any?>) {
        val inst = instanceHandle
        if (frameDepth == 0 && artifact.usesFuelGlobal && inst != null) {
            pendingLimit = null
            WasmPlatformBridge.callExportVoidI64(inst, "__set_fuel", loopFuelLimit)
        }
        frameDepth++
        receiverStack.add(receiver)
        capturesStack.add(captures)
    }

    fun popFrame() {
        if (frameDepth > 0) frameDepth--
        if (receiverStack.isNotEmpty()) receiverStack.removeAt(receiverStack.lastIndex)
        if (capturesStack.isNotEmpty()) capturesStack.removeAt(capturesStack.lastIndex)
    }

    /**
     * Returns and clears the loop-fuel exhaustion recorded by the `fuel_exhausted` import right before
     * the guest executed `unreachable`, or `null` when a trap was caused by anything else.
     */
    fun takePendingLimit(): DynamoExecutionLimitException? {
        val limit = pendingLimit
        pendingLimit = null
        return limit
    }

    fun fuelExhausted() {
        stats.recordExceptionThrown()
        pendingLimit = DynamoExecutionLimitException(
            "loop_fuel",
            "WASM loop fuel exhausted (limit=$loopFuelLimit) in module '${artifact.module.name}'"
        )
        val inst = instanceHandle
        if (artifact.usesExcGlobals && inst != null) {
            WasmPlatformBridge.callExportVoidI32I32(inst, "__set_exc_state", 1, 0)
        }
    }

    fun hostSyscall(symIdx: Int, capId: Int, opId: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.hostSyscall(artifact.symbolPool[symIdx], args))
    }

    fun hostSyscallArena(
        symIdx: Int,
        capId: Int,
        opId: Int,
        reqOff: Int,
        reqLen: Int,
        respOff: Int,
        respCap: Int
    ): Int = guarded(0) {
        val target = artifact.symbolPool[symIdx]
        val arena = activeArena
            ?: throw DynamoException(target, "No active DynamoLinearArena for arena host syscall '$target'")
        linearMemory.syncToArena(arena)
        try {
            hooks.hostSyscallArena(target, capId, opId, arena, reqOff, reqLen, respOff, respCap)
        } finally {
            linearMemory.syncFromArena(arena)
            syncArenaState(arena.byteLength, 0)
        }
    }

    fun clear() {
        handleTable.clear()
        handleTable.add(null)
        argStaging.clear()
        receiverStack.clear()
        capturesStack.clear()
        activeArena = null
        pendingThrowable = null
        instanceHandle = null
        compiledModule = null
        regexCache = null
        templateCache = null
        precompiledCache = null
    }

    fun syncArenaState(byteLength: Int, arenaHandle: Int) {
        val inst = instanceHandle ?: return
        if (artifact.usesLinearMemory) {
            WasmPlatformBridge.callExportVoidI32I32(inst, "__set_arena_state", byteLength, arenaHandle)
        }
    }

    fun checkAndRethrowPendingException() {
        val inst = instanceHandle
        val pending = pendingThrowable
        if (artifact.usesExcGlobals && inst != null) {
            val flag = WasmPlatformBridge.callExportI32Void0(inst, "__get_exc_flag")
            if (flag != 0) {
                val excHandle = WasmPlatformBridge.callExportI32Void0(inst, "__get_exc_handle")
                WasmPlatformBridge.callExportVoidI32I32(inst, "__set_exc_state", 0, 0)
                pendingThrowable = null
                val throwable = pending ?: hooks.toThrowable(getHandle(excHandle))
                throw throwable
            }
            pendingThrowable = null
            return
        }
        if (pending != null) {
            pendingThrowable = null
            throw pending
        }
    }

    private fun signalThrowable(t: Throwable): Int {
        if (isFatalError(t)) throw t
        stats.recordExceptionThrown()
        pendingThrowable = t
        val wrapped = hooks.wrapException(t)
        val excHandle = intern(wrapped)
        val inst = instanceHandle
        if (artifact.usesExcGlobals && inst != null) {
            WasmPlatformBridge.callExportVoidI32I32(inst, "__set_exc_state", 1, excHandle)
        }
        return excHandle
    }

    private fun isFatalError(t: Throwable): Boolean {
        if (t is Error && t !is AssertionError) return true
        val name = t::class.simpleName
        return name == "CancellationException" ||
            name == "JobCancellationException" ||
            name == "TimeoutCancellationException"
    }

    private inline fun <T> guarded(defaultVal: T, block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        signalThrowable(t)
        defaultVal
    }

    fun constStr(idx: Int): Int = intern(artifact.stringPool[idx])

    fun constBytes(idx: Int): Int = intern(artifact.byteBlobPool[idx].copyOf())

    fun loadRegex(fnIdx: Int, constIdx: Int): Int {
        val perModule = regexCache ?: arrayOfNulls<Array<Any?>>(allFunctions.size).also { regexCache = it }
        val desc = allFunctions[fnIdx].constantPool.regexDescriptors
        val fnCache = perModule[fnIdx] ?: arrayOfNulls<Any?>(desc.size).also { perModule[fnIdx] = it }
        val resolved = fnCache[constIdx] ?: hooks.resolvePrecompiledRegex(desc[constIdx]).also { fnCache[constIdx] = it }
        return intern(resolved)
    }

    fun loadTemplate(fnIdx: Int, constIdx: Int): Int {
        val perModule = templateCache ?: arrayOfNulls<Array<Any?>>(allFunctions.size).also { templateCache = it }
        val desc = allFunctions[fnIdx].constantPool.formatTemplates
        val fnCache = perModule[fnIdx] ?: arrayOfNulls<Any?>(desc.size).also { perModule[fnIdx] = it }
        val resolved = fnCache[constIdx] ?: hooks.resolveFormatTemplate(desc[constIdx]).also { fnCache[constIdx] = it }
        return intern(resolved)
    }

    fun loadPrecompiled(fnIdx: Int, constIdx: Int): Int {
        val perModule = precompiledCache ?: arrayOfNulls<Array<Any?>>(allFunctions.size).also { precompiledCache = it }
        val desc = allFunctions[fnIdx].constantPool.precompiledArtifacts
        val fnCache = perModule[fnIdx] ?: arrayOfNulls<Any?>(desc.size).also { perModule[fnIdx] = it }
        val resolved = fnCache[constIdx] ?: hooks.resolvePrecompiledArtifact(desc[constIdx]).also { fnCache[constIdx] = it }
        return intern(resolved)
    }

    fun loadThis(): Int = intern(receiverStack.lastOrNull())

    fun loadCapture(captureIdx: Int): Int {
        val caps = capturesStack.lastOrNull() ?: return 0
        return intern(if (captureIdx in caps.indices) caps[captureIdx] else null)
    }

    fun boxBool(v: Int): Int = intern(v != 0)

    fun boxI32(v: Int, tag: Int): Int = intern(
        when (tag) {
            WasmIrCompiler.BOX_TAG_I8 -> v.toByte()
            WasmIrCompiler.BOX_TAG_U8 -> v and 0xFF
            WasmIrCompiler.BOX_TAG_I16 -> v.toShort()
            else -> v
        }
    )

    fun boxI64(v: Long): Int = intern(v)

    fun boxF32(v: Float): Int = intern(v)

    fun boxF64(v: Double): Int = intern(v)

    fun unboxI32(handle: Int): Int = DynamoValueCodec.toInt(getHandle(handle))

    fun unboxI64(handle: Int): Long = DynamoValueCodec.toLong(getHandle(handle))

    fun unboxF64(handle: Int): Double = DynamoValueCodec.toDouble(getHandle(handle))

    fun toBool(handle: Int): Int = guarded(0) {
        if (hooks.isTruthy(getHandle(handle))) 1 else 0
    }

    fun dynBinary(opcodeOrd: Int, lhs: Int, rhs: Int): Int = guarded(0) {
        intern(hooks.dynamicBinary(opcodeByOrdinal[opcodeOrd], getHandle(lhs), getHandle(rhs)))
    }

    fun dynCompare(opcodeOrd: Int, lhs: Int, rhs: Int): Int = guarded(0) {
        intern(hooks.dynamicCompare(opcodeByOrdinal[opcodeOrd], getHandle(lhs), getHandle(rhs)))
    }

    fun dynUnary(opcodeOrd: Int, v: Int): Int = guarded(0) {
        intern(hooks.dynamicUnary(opcodeByOrdinal[opcodeOrd], getHandle(v)))
    }

    fun dynConcat(lhs: Int, rhs: Int): Int = guarded(0) {
        intern(hooks.dynamicConcat(getHandle(lhs), getHandle(rhs)))
    }

    fun dynTypeOf(v: Int): Int = guarded(0) {
        intern(hooks.typeOf(getHandle(v)))
    }

    fun dynInstanceOf(v: Int, target: Int, symIdx: Int): Int = guarded(0) {
        val typeName = if (symIdx >= 0) artifact.symbolPool[symIdx] else null
        if (hooks.instanceOf(getHandle(v), getHandle(target), typeName)) 1 else 0
    }

    fun cast(v: Int, typeIdx: Int): Int = guarded(0) {
        intern(hooks.cast(getHandle(v), artifact.typePool[typeIdx]))
    }

    fun guardType(v: Int, typeIdx: Int): Int = guarded(0) {
        if (hooks.matchesGuardType(getHandle(v), artifact.typePool[typeIdx])) 1 else 0
    }

    fun newObject(symIdx: Int): Int = guarded(0) {
        val className = if (symIdx >= 0) artifact.symbolPool[symIdx] else null
        intern(hooks.newObject(className))
    }

    fun getField(obj: Int, symIdx: Int): Int = guarded(0) {
        intern(hooks.getProperty(getHandle(obj), artifact.symbolPool[symIdx]))
    }

    fun setField(obj: Int, symIdx: Int, valHandle: Int) {
        guarded(Unit) {
            hooks.setProperty(getHandle(obj), artifact.symbolPool[symIdx], getHandle(valHandle))
        }
    }

    fun getPropIc(obj: Int, icId: Int): Int = guarded(0) {
        val ic = icSlots[icId]
        val prev = ic.hitCount
        val res = ic.getProperty(getHandle(obj), hooks)
        if (ic.hitCount > prev) stats.recordIcHit() else stats.recordIcMiss()
        intern(res)
    }

    fun setPropIc(obj: Int, icId: Int, valHandle: Int) {
        guarded(Unit) {
            val ic = icSlots[icId]
            val prev = ic.hitCount
            ic.setProperty(getHandle(obj), getHandle(valHandle), hooks)
            if (ic.hitCount > prev) stats.recordIcHit() else stats.recordIcMiss()
        }
    }

    fun getIndex(obj: Int, idx: Int): Int = guarded(0) {
        intern(hooks.getIndex(getHandle(obj), getHandle(idx)))
    }

    fun setIndex(obj: Int, idx: Int, valHandle: Int) {
        guarded(Unit) {
            hooks.setIndex(getHandle(obj), getHandle(idx), getHandle(valHandle))
        }
    }

    fun deleteProp(obj: Int, symIdx: Int): Int = guarded(0) {
        if (hooks.deleteProperty(getHandle(obj), artifact.symbolPool[symIdx])) 1 else 0
    }

    fun deleteIndex(obj: Int, idx: Int): Int = guarded(0) {
        if (hooks.deleteIndex(getHandle(obj), getHandle(idx))) 1 else 0
    }

    fun getStatic(symIdx: Int): Int = guarded(0) {
        intern(hooks.getStatic(artifact.symbolPool[symIdx]))
    }

    fun setStatic(symIdx: Int, valHandle: Int) {
        guarded(Unit) {
            hooks.setStatic(artifact.symbolPool[symIdx], getHandle(valHandle))
        }
    }

    fun allocCell(initHandle: Int): Int = intern(hooks.allocCell(getHandle(initHandle)))

    fun loadCell(cellHandle: Int): Int = intern(hooks.loadCell(getHandle(cellHandle)))

    fun storeCell(cellHandle: Int, valHandle: Int) {
        hooks.storeCell(getHandle(cellHandle), getHandle(valHandle))
    }

    fun loadEnv(fnIdx: Int, symIdx: Int): Int = guarded(0) {
        val name = artifact.symbolPool[symIdx]
        val fn = allFunctions[fnIdx]
        val capIdx = fn.captureNames.indexOf(name)
        val caps = capturesStack.lastOrNull()
        val value = if (capIdx >= 0 && caps != null && capIdx < caps.size) {
            val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
            if (isByRef) hooks.loadCell(caps[capIdx]) else caps[capIdx]
        } else {
            hooks.loadEnv(name)
        }
        intern(value)
    }

    fun storeEnv(fnIdx: Int, symIdx: Int, valHandle: Int) {
        guarded(Unit) {
            val name = artifact.symbolPool[symIdx]
            val value = getHandle(valHandle)
            val fn = allFunctions[fnIdx]
            val capIdx = fn.captureNames.indexOf(name)
            val caps = capturesStack.lastOrNull()
            if (capIdx >= 0 && caps != null && capIdx < caps.size) {
                val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                if (isByRef) {
                    hooks.storeCell(caps[capIdx], value)
                } else {
                    caps[capIdx] = value
                }
            } else {
                hooks.storeEnv(name, value)
            }
        }
    }

    fun defineEnv(symIdx: Int, valHandle: Int) {
        hooks.defineEnv(artifact.symbolPool[symIdx], getHandle(valHandle))
    }

    fun argReset() {
        argStaging.clear()
    }

    fun argPush(handle: Int) {
        argStaging.add(getHandle(handle))
    }

    private fun takeStagedArgs(): Array<Any?> {
        if (argStaging.isEmpty()) return emptyArray()
        val out = argStaging.toTypedArray()
        argStaging.clear()
        return out
    }

    fun strConcatN(): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.concatStrings(args))
    }

    fun newArray(): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.newArray(args))
    }

    fun newInstance(symIdx: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.newInstance(artifact.symbolPool[symIdx], args))
    }

    fun construct(calleeHandle: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.construct(getHandle(calleeHandle), args))
    }

    fun callDirect(symIdx: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        val fnName = artifact.symbolPool[symIdx]
        val localFn = compiledModule?.getFunction(fnName)
        val res = if (localFn != null) {
            localFn.invoke(args, null)
        } else {
            val arena = activeArena
            if (arena != null && artifact.usesLinearMemory) {
                linearMemory.syncToArena(arena)
            }
            try {
                hooks.callDirect(fnName, args)
            } finally {
                if (arena != null && artifact.usesLinearMemory) {
                    linearMemory.syncFromArena(arena)
                    syncArenaState(arena.byteLength, 0)
                }
            }
        }
        intern(res)
    }

    fun callVirtual(receiverHandle: Int, symIdx: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.callMethod(getHandle(receiverHandle), artifact.symbolPool[symIdx], args))
    }

    fun callMethodIc(receiverHandle: Int, icId: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        val ic = icSlots[icId]
        val receiver = getHandle(receiverHandle)
        val methodName = ic.name
        val res = if (receiver is DynamoShapeObject &&
            ic.state != DynamoPolymorphicIC.State.MEGAMORPHIC
        ) {
            val cachedSlot = ic.lookupSlot(receiver.dynamoShapeId)
            if (cachedSlot >= 0) {
                ic.recordHit()
                stats.recordIcHit()
                val member = receiver.readDynamoSlot(cachedSlot)
                if (member != null) {
                    hooks.callDynamic(member, receiver, args)
                } else {
                    hooks.callMethod(receiver, methodName, args)
                }
            } else {
                ic.recordMiss()
                stats.recordIcMiss()
                val resolved = receiver.resolveDynamoSlot(methodName)
                if (resolved >= 0) {
                    ic.recordShape(receiver.dynamoShapeId, resolved)
                    val member = receiver.readDynamoSlot(resolved)
                    if (member != null) {
                        hooks.callDynamic(member, receiver, args)
                    } else {
                        hooks.callMethod(receiver, methodName, args)
                    }
                } else {
                    hooks.callMethod(receiver, methodName, args)
                }
            }
        } else {
            ic.recordMiss()
            stats.recordIcMiss()
            hooks.callMethod(receiver, methodName, args)
        }
        intern(res)
    }

    fun callDynamic(calleeHandle: Int, receiverHandle: Int): Int = guarded(0) {
        val args = takeStagedArgs()
        intern(hooks.callDynamic(getHandle(calleeHandle), getHandle(receiverHandle), args))
    }

    fun makeClosure(fnIdx: Int, symIdx: Int): Int = guarded(0) {
        val captures = takeStagedArgs()
        val targetId = artifact.symbolPool[symIdx]
        val ownerFn = allFunctions[fnIdx]
        val targetDecl = ownerFn.nestedFunctions.firstOrNull { it.id == targetId || it.name == targetId }
            ?: allFunctions.firstOrNull { it.id == targetId || it.name == targetId }
            ?: throw DynamoException(targetId, "Closure target '$targetId' not found")
        val compiledTarget = compiledModule?.getFunction(targetDecl.id) as? WasmCompiledFunction
            ?: throw DynamoException(targetId, "Compiled WASM target '${targetDecl.id}' not found")
        val executor: (Array<Any?>) -> Any? = { callArgs ->
            compiledTarget.invokeWithCaptures(callArgs, null, captures)
        }
        intern(hooks.createClosure(targetDecl, captures, executor))
    }

    fun throwPayload(payloadHandle: Int) {
        val payload = getHandle(payloadHandle)
        val throwable = hooks.toThrowable(payload)
        if (isFatalError(throwable)) throw throwable
        stats.recordExceptionThrown()
        pendingThrowable = throwable
        val inst = instanceHandle
        if (artifact.usesExcGlobals && inst != null) {
            WasmPlatformBridge.callExportVoidI32I32(inst, "__set_exc_state", 1, payloadHandle)
        }
    }

    fun throwOob(offset: Int, width: Int, len: Int) {
        signalThrowable(
            IndexOutOfBoundsException("Arena access out of bounds: offset=$offset, width=$width, byteLength=$len")
        )
    }

    fun throwDivZero() {
        signalThrowable(ArithmeticException("/ by zero"))
    }

    fun matchesException(excHandle: Int, symIdx: Int): Int = guarded(0) {
        val fqn = if (symIdx >= 0) artifact.symbolPool[symIdx] else null
        if (hooks.matchesExceptionType(getHandle(excHandle), fqn)) 1 else 0
    }

    fun awaitValue(handle: Int): Int = guarded(0) {
        intern(hooks.awaitValue(getHandle(handle)))
    }

    private fun computeArrayIndex(idxOrOff: Long, immLong: Long, elemBytes: Int): Int {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val idx = when (scale) {
            0, elemBytes -> idxOrOff
            1 -> idxOrOff / elemBytes
            else -> (idxOrOff * scale) / elemBytes
        }
        if (idx < 0L || idx > Int.MAX_VALUE.toLong()) {
            throw IndexOutOfBoundsException("Array index out of bounds: $idx")
        }
        return idx.toInt()
    }

    private fun computeByteOffset(idxOrOff: Long, immLong: Long): Int {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val effectiveScale = if (scale > 0) scale.toLong() else 1L
        val off = idxOrOff * effectiveScale
        if (off < 0L || off > Int.MAX_VALUE.toLong()) {
            throw IndexOutOfBoundsException("Memory byte offset out of bounds: $off")
        }
        return off.toInt()
    }

    private fun syncActiveArenaToHostIfSame(target: Any?) {
        val active = activeArena
        if (active != null && target === active) {
            linearMemory.syncToArena(active)
        }
    }

    private fun syncHostToActiveArenaIfSame(target: Any?) {
        val active = activeArena
        if (active != null && target === active) {
            linearMemory.syncFromArena(active)
        }
    }

    fun memLoadF64(handle: Int, idxOrOff: Long, immLong: Long): Double = guarded(0.0) {
        val target = getHandle(handle)
        syncActiveArenaToHostIfSame(target)
        when (target) {
            is DynamoLinearArena -> target.readF64(computeByteOffset(idxOrOff, immLong))
            is DoubleArray -> target[computeArrayIndex(idxOrOff, immLong, 8)]
            is ByteArray -> {
                val off = computeByteOffset(idxOrOff, immLong)
                Double.fromBits(readI64FromBytes(target, off))
            }
            else -> throw DynamoException(target, "MEM_LOAD_F64 unsupported target: ${target?.let { it::class.simpleName }}")
        }
    }

    fun memStoreF64(handle: Int, idxOrOff: Long, value: Double, immLong: Long) {
        guarded(Unit) {
            val target = getHandle(handle)
            syncActiveArenaToHostIfSame(target)
            when (target) {
                is DynamoLinearArena -> target.writeF64(computeByteOffset(idxOrOff, immLong), value)
                is DoubleArray -> target[computeArrayIndex(idxOrOff, immLong, 8)] = value
                is ByteArray -> writeI64ToBytes(target, computeByteOffset(idxOrOff, immLong), value.toRawBits())
                else -> throw DynamoException(target, "MEM_STORE_F64 unsupported target: ${target?.let { it::class.simpleName }}")
            }
            syncHostToActiveArenaIfSame(target)
        }
    }

    fun memLoadI32(handle: Int, idxOrOff: Long, immLong: Long): Int = guarded(0) {
        val target = getHandle(handle)
        syncActiveArenaToHostIfSame(target)
        when (target) {
            is DynamoLinearArena -> target.readI32(computeByteOffset(idxOrOff, immLong))
            is IntArray -> target[computeArrayIndex(idxOrOff, immLong, 4)]
            is ByteArray -> readI32FromBytes(target, computeByteOffset(idxOrOff, immLong))
            else -> throw DynamoException(target, "MEM_LOAD_I32 unsupported target: ${target?.let { it::class.simpleName }}")
        }
    }

    fun memStoreI32(handle: Int, idxOrOff: Long, value: Int, immLong: Long) {
        guarded(Unit) {
            val target = getHandle(handle)
            syncActiveArenaToHostIfSame(target)
            when (target) {
                is DynamoLinearArena -> target.writeI32(computeByteOffset(idxOrOff, immLong), value)
                is IntArray -> target[computeArrayIndex(idxOrOff, immLong, 4)] = value
                is ByteArray -> writeI32ToBytes(target, computeByteOffset(idxOrOff, immLong), value)
                else -> throw DynamoException(target, "MEM_STORE_I32 unsupported target: ${target?.let { it::class.simpleName }}")
            }
            syncHostToActiveArenaIfSame(target)
        }
    }

    fun memLoadI64(handle: Int, idxOrOff: Long, immLong: Long): Long = guarded(0L) {
        val target = getHandle(handle)
        syncActiveArenaToHostIfSame(target)
        when (target) {
            is DynamoLinearArena -> target.readI64(computeByteOffset(idxOrOff, immLong))
            is LongArray -> target[computeArrayIndex(idxOrOff, immLong, 8)]
            is ByteArray -> readI64FromBytes(target, computeByteOffset(idxOrOff, immLong))
            else -> throw DynamoException(target, "MEM_LOAD_I64 unsupported target: ${target?.let { it::class.simpleName }}")
        }
    }

    fun memStoreI64(handle: Int, idxOrOff: Long, value: Long, immLong: Long) {
        guarded(Unit) {
            val target = getHandle(handle)
            syncActiveArenaToHostIfSame(target)
            when (target) {
                is DynamoLinearArena -> target.writeI64(computeByteOffset(idxOrOff, immLong), value)
                is LongArray -> target[computeArrayIndex(idxOrOff, immLong, 8)] = value
                is ByteArray -> writeI64ToBytes(target, computeByteOffset(idxOrOff, immLong), value)
                else -> throw DynamoException(target, "MEM_STORE_I64 unsupported target: ${target?.let { it::class.simpleName }}")
            }
            syncHostToActiveArenaIfSame(target)
        }
    }

    fun memLoadU8(handle: Int, idxOrOff: Long, immLong: Long): Int = guarded(0) {
        val target = getHandle(handle)
        syncActiveArenaToHostIfSame(target)
        when (target) {
            is DynamoLinearArena -> target.readU8(computeByteOffset(idxOrOff, immLong))
            is ByteArray -> target[computeByteOffset(idxOrOff, immLong)].toInt() and 0xFF
            else -> throw DynamoException(target, "MEM_LOAD_U8 unsupported target: ${target?.let { it::class.simpleName }}")
        }
    }

    fun memStoreU8(handle: Int, idxOrOff: Long, value: Int, immLong: Long) {
        guarded(Unit) {
            val target = getHandle(handle)
            syncActiveArenaToHostIfSame(target)
            when (target) {
                is DynamoLinearArena -> target.writeU8(computeByteOffset(idxOrOff, immLong), value)
                is ByteArray -> target[computeByteOffset(idxOrOff, immLong)] = (value and 0xFF).toByte()
                else -> throw DynamoException(target, "MEM_STORE_U8 unsupported target: ${target?.let { it::class.simpleName }}")
            }
            syncHostToActiveArenaIfSame(target)
        }
    }

    fun memCopy(dstHandle: Int, dstOff: Long, srcHandle: Int, srcOff: Long, len: Long) {
        guarded(Unit) {
            val dOff = dstOff.toInt()
            val sOff = srcOff.toInt()
            val n = len.toInt()
            val dst = getHandle(dstHandle)
            val src = getHandle(srcHandle)
            syncActiveArenaToHostIfSame(src)
            if (dst !== src) syncActiveArenaToHostIfSame(dst)
            when {
                dst is DynamoLinearArena && src === dst -> dst.copyRange(dOff, sOff, n)
                dst is ByteArray && src is ByteArray -> src.copyInto(dst, dOff, sOff, sOff + n)
                dst is DynamoLinearArena && src is ByteArray -> {
                    for (i in 0 until n) dst.writeU8(dOff + i, src[sOff + i].toInt() and 0xFF)
                }
                dst is ByteArray && src is DynamoLinearArena -> {
                    for (i in 0 until n) dst[dOff + i] = src.readU8(sOff + i).toByte()
                }
                dst is DynamoLinearArena && src is DynamoLinearArena -> {
                    for (i in 0 until n) dst.writeU8(dOff + i, src.readU8(sOff + i))
                }
                else -> throw DynamoException(dst, "MEM_COPY unsupported target combination")
            }
            syncHostToActiveArenaIfSame(dst)
        }
    }

    fun memFill(handle: Int, off: Long, len: Long, fillByte: Int) {
        guarded(Unit) {
            val o = off.toInt()
            val n = len.toInt()
            val b = (fillByte and 0xFF).toByte()
            val target = getHandle(handle)
            syncActiveArenaToHostIfSame(target)
            when (target) {
                is DynamoLinearArena -> target.fillBytes(o, n, b)
                is ByteArray -> if (n > 0) target.fill(b, o, o + n)
                else -> throw DynamoException(target, "MEM_FILL unsupported target: ${target?.let { it::class.simpleName }}")
            }
            syncHostToActiveArenaIfSame(target)
        }
    }

    fun memLen(handle: Int, immLong: Long): Long = guarded(0L) {
        val raw = when (val target = getHandle(handle)) {
            is DynamoLinearArena -> target.byteLength.toLong()
            is ByteArray -> target.size.toLong()
            is DoubleArray -> target.size.toLong() * 8L
            is IntArray -> target.size.toLong() * 4L
            is LongArray -> target.size.toLong() * 8L
            else -> throw DynamoException(target, "MEM_LEN unsupported target: ${target?.let { it::class.simpleName }}")
        }
        val scale = DynamoMemoryFlags.byteScale(immLong)
        if (scale > 1) raw / scale else raw
    }

    private fun readI32FromBytes(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun writeI32ToBytes(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun readI64FromBytes(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24) or
            ((b[off + 4].toLong() and 0xFFL) shl 32) or
            ((b[off + 5].toLong() and 0xFFL) shl 40) or
            ((b[off + 6].toLong() and 0xFFL) shl 48) or
            ((b[off + 7].toLong() and 0xFFL) shl 56)

    private fun writeI64ToBytes(b: ByteArray, off: Int, v: Long) {
        b[off] = (v and 0xFFL).toByte()
        b[off + 1] = ((v ushr 8) and 0xFFL).toByte()
        b[off + 2] = ((v ushr 16) and 0xFFL).toByte()
        b[off + 3] = ((v ushr 24) and 0xFFL).toByte()
        b[off + 4] = ((v ushr 32) and 0xFFL).toByte()
        b[off + 5] = ((v ushr 40) and 0xFFL).toByte()
        b[off + 6] = ((v ushr 48) and 0xFFL).toByte()
        b[off + 7] = ((v ushr 56) and 0xFFL).toByte()
    }
}
