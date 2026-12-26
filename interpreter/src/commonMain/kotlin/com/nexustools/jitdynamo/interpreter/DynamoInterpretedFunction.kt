@file:OptIn(ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal class FlattenedSwitchTable(
    val sortedKeys: LongArray,
    val sortedTargetBlocks: IntArray
) {
    fun lookupTargetBlock(key: Long, defaultBlock: Int): Int {
        var lo = 0
        var hi = sortedKeys.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midKey = sortedKeys[mid]
            when {
                midKey < key -> lo = mid + 1
                midKey > key -> hi = mid - 1
                else -> return sortedTargetBlocks[mid]
            }
        }
        return defaultBlock
    }

    companion object {
        fun fromInstruction(instr: DynamoInstruction): FlattenedSwitchTable {
            val keys = instr.switchKeys
            val targets = instr.switchTargets
            if (keys.isEmpty()) {
                return FlattenedSwitchTable(DynamoInstruction.EMPTY_LONG_ARRAY, DynamoInstruction.EMPTY_INT_ARRAY)
            }
            val dedup = LinkedHashMap<Long, Int>(keys.size * 2)
            val limit = minOf(keys.size, targets.size)
            for (i in 0 until limit) {
                val k = keys[i]
                if (!dedup.containsKey(k)) {
                    dedup[k] = targets[i]
                }
            }
            val sortedEntries = dedup.entries.sortedBy { it.key }
            val sortedKeys = LongArray(sortedEntries.size)
            val sortedTargets = IntArray(sortedEntries.size)
            for (i in sortedEntries.indices) {
                sortedKeys[i] = sortedEntries[i].key
                sortedTargets[i] = sortedEntries[i].value
            }
            return FlattenedSwitchTable(sortedKeys, sortedTargets)
        }
    }
}

internal class FlattenedFunctionLayout(
    val flatInstructions: Array<DynamoInstruction>,
    val blockStartPcs: IntArray,
    val instrBlockIds: IntArray,
    val switchTables: Array<FlattenedSwitchTable?>?,
    val regKinds: ByteArray,
    val regSlots: IntArray,
    val intRegCount: Int,
    val fpRegCount: Int,
    val objRegCount: Int,
    val sortedTryRegions: List<DynamoTryRegion>,
    val hasFinallyRegions: Boolean,
    val nestedLookup: Map<String, DynamoFunctionDecl>
) {
    companion object {
        const val KIND_BOOL: Byte = 0
        const val KIND_I8: Byte = 1
        const val KIND_U8: Byte = 2
        const val KIND_I16: Byte = 3
        const val KIND_I32: Byte = 4
        const val KIND_I64: Byte = 5
        const val KIND_F32: Byte = 6
        const val KIND_F64: Byte = 7
        const val KIND_OBJ: Byte = 8

        private val EMPTY_INSTRUCTIONS = emptyArray<DynamoInstruction>()

        fun build(fn: DynamoFunctionDecl): FlattenedFunctionLayout {
            val blocks = fn.blocks
            var totalInstrs = 0
            for (i in blocks.indices) {
                totalInstrs += blocks[i].instructions.size
            }
            val flatInstructions: Array<DynamoInstruction?> = if (totalInstrs == 0) {
                emptyArray()
            } else {
                arrayOfNulls(totalInstrs)
            }
            val blockStartPcs = IntArray(blocks.size)
            val instrBlockIds = IntArray(totalInstrs)
            var hasSwitch = false
            var writePc = 0
            for (bIdx in blocks.indices) {
                val blockInstrs = blocks[bIdx].instructions
                blockStartPcs[bIdx] = writePc
                for (i in blockInstrs.indices) {
                    val instr = blockInstrs[i]
                    flatInstructions[writePc] = instr
                    instrBlockIds[writePc] = bIdx
                    if (instr.opcode == DynamoOpcode.SWITCH_TABLE) {
                        hasSwitch = true
                    }
                    writePc++
                }
            }
            @Suppress("UNCHECKED_CAST")
            val typedInstrs = flatInstructions as Array<DynamoInstruction>
            val switchTables = if (!hasSwitch) {
                null
            } else {
                Array<FlattenedSwitchTable?>(totalInstrs) { pc ->
                    val instr = typedInstrs[pc]
                    if (instr.opcode == DynamoOpcode.SWITCH_TABLE) {
                        FlattenedSwitchTable.fromInstruction(instr)
                    } else {
                        null
                    }
                }
            }

            val regCount = fn.registerCount
            val regKinds = ByteArray(regCount)
            val regSlots = IntArray(regCount)
            var intCount = 0
            var fpCount = 0
            var objCount = 0
            for (r in 0 until regCount) {
                val type = if (r < fn.registerTypes.size) fn.registerTypes[r] else DynamoType.Dynamic
                val kind = when (type) {
                    DynamoType.Bool -> KIND_BOOL
                    DynamoType.I8 -> KIND_I8
                    DynamoType.U8 -> KIND_U8
                    DynamoType.I16 -> KIND_I16
                    DynamoType.I32 -> KIND_I32
                    DynamoType.I64 -> KIND_I64
                    DynamoType.F32 -> KIND_F32
                    DynamoType.F64 -> KIND_F64
                    else -> KIND_OBJ
                }
                regKinds[r] = kind
                regSlots[r] = when {
                    kind <= KIND_I64 -> intCount++
                    kind <= KIND_F64 -> fpCount++
                    else -> objCount++
                }
            }

            val sortedTry = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
            val hasFinally = fn.tryRegions.any { it.finallyBlock >= 0 }
            val nested = if (fn.nestedFunctions.isEmpty()) {
                emptyMap()
            } else {
                buildMap(fn.nestedFunctions.size * 2) {
                    for (n in fn.nestedFunctions) {
                        put(n.id, n)
                        put(n.name, n)
                    }
                }
            }

            return FlattenedFunctionLayout(
                flatInstructions = typedInstrs,
                blockStartPcs = blockStartPcs,
                instrBlockIds = instrBlockIds,
                switchTables = switchTables,
                regKinds = regKinds,
                regSlots = regSlots,
                intRegCount = intCount,
                fpRegCount = fpCount,
                objRegCount = objCount,
                sortedTryRegions = sortedTry,
                hasFinallyRegions = hasFinally,
                nestedLookup = nested
            )
        }
    }
}

/**
 * Tier 0 interpreted handle for a [DynamoFunctionDecl], retaining pre-flattened CFG state,
 * per-site [DynamoPolymorphicIC] slots, lock-free pooled execution frames, per-function constant-pool
 * caches, and atomic invocation/loop-back-edge hotness counters.
 */
class DynamoInterpretedFunction internal constructor(
    override val declaration: DynamoFunctionDecl,
    private val interpreter: DynamoInterpreter,
    private val functionLookup: Map<String, DynamoInterpretedFunction>,
    internal val sourceDeclaration: DynamoFunctionDecl = declaration
) : DynamoCompiledFunction {
    private class PoolNode(
        val frame: DynamoExecutionFrame,
        val next: PoolNode?,
        val size: Int
    )

    override val tier: DynamoExecutionTier = DynamoExecutionTier.INTERPRETER

    private val invocationCountRef = AtomicLong(0L)
    private val backEdgeCountRef = AtomicLong(0L)
    private val promotionNotifiedRef = AtomicBoolean(false)

    override val invocationCount: Long
        get() = invocationCountRef.load()

    override val backEdgeCount: Long
        get() = backEdgeCountRef.load()

    internal val isPromotionNotified: Boolean
        get() = promotionNotifiedRef.load()

    override val icSlots: List<DynamoPolymorphicIC> =
        declaration.icSlotNames.map { DynamoPolymorphicIC(it) }

    internal val layout: FlattenedFunctionLayout = FlattenedFunctionLayout.build(declaration)

    private val regexCacheRef = AtomicReference<Array<Any?>?>(null)
    private val formatTemplateCacheRef = AtomicReference<Array<Any?>?>(null)
    private val precompiledArtifactCacheRef = AtomicReference<Array<Any?>?>(null)
    private val directCallTargetsRef = AtomicReference<Array<DynamoInterpretedFunction?>?>(null)
    private val framePoolRef = AtomicReference<PoolNode?>(null)

    internal val captureSlotBySymbolIndex: IntArray = run {
        val symbols = declaration.constantPool.symbols
        val captureNames = declaration.captureNames
        if (symbols.isEmpty() || captureNames.isEmpty()) {
            IntArray(0)
        } else {
            val nameToIdx = HashMap<String, Int>(captureNames.size * 2)
            for (i in captureNames.indices) {
                val name = captureNames[i]
                if (!nameToIdx.containsKey(name)) {
                    nameToIdx[name] = i
                }
            }
            IntArray(symbols.size) { symIdx -> nameToIdx[symbols[symIdx]] ?: -1 }
        }
    }

    internal val pooledFrameCount: Int
        get() = framePoolRef.load()?.size ?: 0

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? =
        invokeWithCaptures(args, receiver, emptyArray())

    fun invokeWithCaptures(args: Array<Any?>, receiver: Any?, captures: Array<Any?>): Any? {
        val nextCount = invocationCountRef.fetchAndAdd(1L) + 1L
        interpreter.stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
        checkInvocationPromotion(nextCount)
        return interpreter.executeCompiled(this, args, receiver, captures, functionLookup)
    }

    internal fun directCallTargets(): Array<DynamoInterpretedFunction?>? {
        val flat = layout.flatInstructions
        if (flat.isEmpty() || functionLookup.isEmpty()) return null
        directCallTargetsRef.load()?.let { return it }
        val symbols = declaration.constantPool.symbols
        var hasDirect = false
        for (i in flat.indices) {
            if (flat[i].opcode == DynamoOpcode.CALL_DIRECT) {
                hasDirect = true
                break
            }
        }
        if (!hasDirect) {
            directCallTargetsRef.compareAndSet(null, EMPTY_CALL_TARGETS)
            return EMPTY_CALL_TARGETS
        }
        val resolved = Array<DynamoInterpretedFunction?>(flat.size) { pc ->
            val instr = flat[pc]
            if (instr.opcode == DynamoOpcode.CALL_DIRECT && instr.symbolIndex in symbols.indices) {
                functionLookup[symbols[instr.symbolIndex]]
            } else {
                null
            }
        }
        directCallTargetsRef.compareAndSet(null, resolved)
        return directCallTargetsRef.load()
    }

    internal fun rentFrame(
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): DynamoExecutionFrame {
        while (true) {
            val head = framePoolRef.load() ?: break
            if (framePoolRef.compareAndSet(head, head.next)) {
                head.frame.resetForCall(args, receiver, captures)
                return head.frame
            }
        }
        return DynamoExecutionFrame(
            fn = declaration,
            args = args,
            receiver = receiver,
            captures = captures,
            hooks = interpreter.hooks,
            stats = interpreter.stats,
            icSlots = icSlots,
            interpreter = interpreter,
            functionLookup = functionLookup,
            interpretedFunction = this,
            layout = layout
        )
    }

    internal fun returnFrame(frame: DynamoExecutionFrame) {
        val currentHead = framePoolRef.load()
        if ((currentHead?.size ?: 0) >= MAX_POOLED_FRAMES) return
        frame.clearReferences()
        while (true) {
            val head = framePoolRef.load()
            val curSize = head?.size ?: 0
            if (curSize >= MAX_POOLED_FRAMES) return
            val node = PoolNode(frame, head, curSize + 1)
            if (framePoolRef.compareAndSet(head, node)) return
        }
    }

    internal fun clearCaches() {
        framePoolRef.store(null)
        regexCacheRef.store(null)
        formatTemplateCacheRef.store(null)
        precompiledArtifactCacheRef.store(null)
        directCallTargetsRef.store(null)
    }

    internal fun resolveRegex(constIndex: Int, hooks: DynamoRuntimeHooks): Any =
        resolveConstantCached(
            cacheRef = regexCacheRef,
            totalDescriptors = declaration.constantPool.regexDescriptors.size,
            constIndex = constIndex
        ) {
            hooks.resolvePrecompiledRegex(declaration.constantPool.regexDescriptors[constIndex])
        }

    internal fun resolveFormatTemplate(constIndex: Int, hooks: DynamoRuntimeHooks): Any =
        resolveConstantCached(
            cacheRef = formatTemplateCacheRef,
            totalDescriptors = declaration.constantPool.formatTemplates.size,
            constIndex = constIndex
        ) {
            hooks.resolveFormatTemplate(declaration.constantPool.formatTemplates[constIndex])
        }

    internal fun resolvePrecompiledArtifact(constIndex: Int, hooks: DynamoRuntimeHooks): Any =
        resolveConstantCached(
            cacheRef = precompiledArtifactCacheRef,
            totalDescriptors = declaration.constantPool.precompiledArtifacts.size,
            constIndex = constIndex
        ) {
            hooks.resolvePrecompiledArtifact(declaration.constantPool.precompiledArtifacts[constIndex])
        }

    private inline fun resolveConstantCached(
        cacheRef: AtomicReference<Array<Any?>?>,
        totalDescriptors: Int,
        constIndex: Int,
        compute: () -> Any
    ): Any {
        val existingArr = cacheRef.load()
        if (existingArr != null) {
            existingArr[constIndex]?.let { return it }
        }
        val computed = compute()
        while (true) {
            val current = cacheRef.load()
            if (current != null && current[constIndex] != null) {
                return current[constIndex]!!
            }
            val next = if (current == null) arrayOfNulls<Any?>(totalDescriptors) else current.copyOf()
            next[constIndex] = computed
            if (cacheRef.compareAndSet(current, next)) {
                return computed
            }
        }
    }

    internal fun recordBackEdge() {
        val nextCount = backEdgeCountRef.fetchAndAdd(1L) + 1L
        interpreter.stats.recordLoopBackEdge()
        val threshold = interpreter.tieringPolicy.loopBackEdgeThreshold
        if (threshold >= 0 && nextCount >= threshold && promotionNotifiedRef.compareAndSet(false, true)) {
            interpreter.notifyPromotion(declaration)
        }
    }

    internal fun recordBackEdges(delta: Long) {
        if (delta <= 0L) return
        val nextCount = backEdgeCountRef.fetchAndAdd(delta) + delta
        interpreter.stats.recordLoopBackEdges(delta)
        val threshold = interpreter.tieringPolicy.loopBackEdgeThreshold
        if (threshold >= 0 && nextCount >= threshold && promotionNotifiedRef.compareAndSet(false, true)) {
            interpreter.notifyPromotion(declaration)
        }
    }

    private fun checkInvocationPromotion(currentInvocationCount: Long) {
        val threshold = interpreter.tieringPolicy.invocationThreshold
        if (threshold >= 0 && currentInvocationCount >= threshold && promotionNotifiedRef.compareAndSet(false, true)) {
            interpreter.notifyPromotion(declaration)
        }
    }

    companion object {
        private const val MAX_POOLED_FRAMES = 8
        private val EMPTY_CALL_TARGETS = emptyArray<DynamoInterpretedFunction?>()
    }
}
