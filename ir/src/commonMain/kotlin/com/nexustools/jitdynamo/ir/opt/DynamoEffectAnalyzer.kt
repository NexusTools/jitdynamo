package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType

internal data class LocalFunctionSummary(
    val directCallees: List<String>,
    val isLeaf: Boolean,
    val isTailRecursive: Boolean,
    val localPure: Boolean,
    val localReadOnly: Boolean,
    val localNoThrow: Boolean,
    val localNoAlloc: Boolean,
    val localMayMutateGlobals: Boolean,
    val localMayEscapeArgs: Boolean,
    val hasSelfCall: Boolean,
    val instructionCount: Int
)

internal class EffectSummaryCache {
    private val entries = HashMap<String, Pair<DynamoFunctionDecl, LocalFunctionSummary>>()

    internal fun get(fn: DynamoFunctionDecl): LocalFunctionSummary? {
        val entry = entries[fn.id] ?: return null
        return if (entry.first === fn) entry.second else null
    }

    internal fun put(fn: DynamoFunctionDecl, summary: LocalFunctionSummary) {
        entries[fn.id] = fn to summary
    }
}

/**
 * Bottom-up Tarjan SCC call-graph effect analyzer classifying every [DynamoFunctionDecl] in a
 * [DynamoModule] with accurate [DynamoFunctionEffects].
 */
class DynamoEffectAnalyzer(
    private val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT
) {
    fun analyzeModule(module: DynamoModule): DynamoModule =
        analyzeModule(module, summaryCache = null)

    internal fun analyzeModule(module: DynamoModule, summaryCache: EffectSummaryCache?): DynamoModule {
        val effectsById = analyzeFunctions(module.allFunctions(), summaryCache)
        return module.rewriteAllFunctions { fn ->
            val computed = effectsById[fn.id] ?: return@rewriteAllFunctions fn
            if (fn.effects == computed) fn else fn.copy(effects = computed)
        }
    }

    fun analyzeFunctions(functions: List<DynamoFunctionDecl>): Map<String, DynamoFunctionEffects> =
        analyzeFunctions(functions, summaryCache = null)

    internal fun analyzeFunctions(
        functions: List<DynamoFunctionDecl>,
        summaryCache: EffectSummaryCache?
    ): Map<String, DynamoFunctionEffects> {
        if (functions.isEmpty()) return emptyMap()

        val byId = LinkedHashMap<String, DynamoFunctionDecl>(functions.size)
        val nameCounts = HashMap<String, Int>()
        val byUniqueName = HashMap<String, DynamoFunctionDecl>()
        for (fn in functions) {
            byId[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in functions) {
            if (nameCounts[fn.name] == 1) {
                byUniqueName[fn.name] = fn
            }
        }

        fun resolveCallee(symbol: String): DynamoFunctionDecl? =
            byId[symbol] ?: byUniqueName[symbol]

        val localSummaries = LinkedHashMap<String, LocalFunctionSummary>(functions.size)
        for (fn in functions) {
            val cached = summaryCache?.get(fn)
            if (cached != null) {
                localSummaries[fn.id] = cached
            } else {
                val computed = computeLocalSummary(fn, ::resolveCallee)
                localSummaries[fn.id] = computed
                summaryCache?.put(fn, computed)
            }
        }

        val sccs = computeTarjanSccs(functions, localSummaries)
        val result = LinkedHashMap<String, DynamoFunctionEffects>(functions.size)

        for (scc in sccs) {
            val sccIds = scc.toHashSet()
            // Start optimistically within the SCC and iterate to fixed point.
            for (fnId in scc) {
                val fn = byId.getValue(fnId)
                val local = localSummaries.getValue(fnId)
                result[fnId] = DynamoFunctionEffects(
                    isPure = local.localPure,
                    isReadOnly = local.localReadOnly,
                    isNoThrow = local.localNoThrow,
                    isNoAlloc = local.localNoAlloc,
                    isLeaf = local.isLeaf,
                    isTailRecursive = local.isTailRecursive,
                    isInlineCandidate = computeInlineCandidate(fn, local, scc.size > 1),
                    isNeverInline = fn.effects.isNeverInline,
                    mayMutateGlobals = local.localMayMutateGlobals,
                    mayEscapeArgs = local.localMayEscapeArgs
                )
            }

            var changed = true
            while (changed) {
                changed = false
                for (fnId in scc) {
                    val fn = byId.getValue(fnId)
                    val local = localSummaries.getValue(fnId)
                    var isPure = local.localPure
                    var isReadOnly = local.localReadOnly
                    var isNoThrow = local.localNoThrow
                    var isNoAlloc = local.localNoAlloc
                    var mayMutateGlobals = local.localMayMutateGlobals
                    var mayEscapeArgs = local.localMayEscapeArgs

                    for (calleeSym in local.directCallees) {
                        val callee = resolveCallee(calleeSym)
                        if (callee != null) {
                            val ce = result.getValue(callee.id)
                            if (!ce.isPure) isPure = false
                            if (!ce.isReadOnly) isReadOnly = false
                            if (!ce.isNoThrow) isNoThrow = false
                            if (!ce.isNoAlloc) isNoAlloc = false
                            if (ce.mayMutateGlobals) mayMutateGlobals = true
                            if (ce.mayEscapeArgs) mayEscapeArgs = true
                        } else if (intrinsicRegistry.isPure(calleeSym)) {
                            // Registered pure intrinsic: preserves purity/read-only/no-throw/no-global-mutation.
                        } else {
                            isPure = false
                            isReadOnly = false
                            isNoThrow = false
                            isNoAlloc = false
                            mayMutateGlobals = true
                            mayEscapeArgs = true
                        }
                    }

                    if (mayMutateGlobals) {
                        isReadOnly = false
                        isPure = false
                    }
                    if (!isReadOnly) {
                        isPure = false
                    }

                    val updated = result.getValue(fnId).copy(
                        isPure = isPure,
                        isReadOnly = isReadOnly,
                        isNoThrow = isNoThrow,
                        isNoAlloc = isNoAlloc,
                        isInlineCandidate = computeInlineCandidate(fn, local, sccIds.size > 1),
                        mayMutateGlobals = mayMutateGlobals,
                        mayEscapeArgs = mayEscapeArgs
                    )
                    if (updated != result[fnId]) {
                        result[fnId] = updated
                        changed = true
                    }
                }
            }
        }

        return result
    }

    private fun computeInlineCandidate(
        fn: DynamoFunctionDecl,
        local: LocalFunctionSummary,
        inCycle: Boolean
    ): Boolean = !fn.effects.isNeverInline &&
        !fn.isAsync &&
        !fn.isGenerator &&
        !inCycle &&
        !local.hasSelfCall &&
        fn.blocks.isNotEmpty() &&
        local.instructionCount <= 35

    private fun computeLocalSummary(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): LocalFunctionSummary {
        val directCallees = ArrayList<String>()
        var isLeaf = true
        var isTailRecursive = false
        var hasSelfCall = false
        var localPure = !fn.isAsync && !fn.isGenerator && fn.blocks.isNotEmpty()
        var localReadOnly = localPure
        var localNoThrow = !fn.isAsync && !fn.isGenerator
        var localNoAlloc = true
        var localMayMutateGlobals = false
        var localMayEscapeArgs = false
        var instructionCount = 0

        // Identify strictly local non-escaping ALLOC_CELL registers so local cells do not spoil purity.
        val localCellRegs = findNonEscapingAllocCells(fn)

        // Track integer constant registers locally per block so constant non-zero divisors stay no-throw.
        val paramDerivedRegs = HashSet<Int>()

        for (bIdx in fn.blocks.indices) {
            val block = fn.blocks[bIdx]
            val localConstLongs = HashMap<Int, Long>()
            val inTryRegion = fn.tryRegions.any { bIdx in it.tryStartBlock..it.tryEndBlock }

            for (i in block.instructions.indices) {
                val instr = block.instructions[i]
                instructionCount++

                if (instr.dst >= 0) {
                    localConstLongs.remove(instr.dst)
                }

                when (instr.opcode) {
                    DynamoOpcode.CONST_I32 -> {
                        val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt().toLong()
                        if (instr.dst >= 0) localConstLongs[instr.dst] = v
                    }
                    DynamoOpcode.CONST_I64 -> {
                        val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                        if (instr.dst >= 0) localConstLongs[instr.dst] = v
                    }
                    DynamoOpcode.LOAD_PARAM, DynamoOpcode.LOAD_THIS -> {
                        if (instr.dst >= 0) {
                            val type = fn.registerTypes[instr.dst]
                            if (!type.isPrimitiveNumeric() && type != DynamoType.Str) {
                                paramDerivedRegs.add(instr.dst)
                            }
                        }
                    }
                    DynamoOpcode.MOVE -> {
                        if (instr.srcA in paramDerivedRegs && instr.dst >= 0) {
                            paramDerivedRegs.add(instr.dst)
                        }
                        localConstLongs[instr.srcA]?.let { if (instr.dst >= 0) localConstLongs[instr.dst] = it }
                    }
                    DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64 -> {
                        val divisor = localConstLongs[instr.srcB]
                        if (divisor == null || divisor == 0L) {
                            localNoThrow = false
                        }
                    }
                    DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32 -> {
                        val divisor = localConstLongs[instr.srcB]
                        if (divisor == null || divisor.toInt() == 0) {
                            localNoThrow = false
                        }
                    }
                    DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_LOAD_I32,
                    DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_LOAD_U8,
                    DynamoOpcode.MEM_LEN -> {
                        if (!DynamoMemoryFlags.isReadOnly(instr.immLong)) {
                            localPure = false
                            localNoThrow = false
                        }
                    }
                    DynamoOpcode.MEM_STORE_F64, DynamoOpcode.MEM_STORE_I32,
                    DynamoOpcode.MEM_STORE_I64, DynamoOpcode.MEM_STORE_U8,
                    DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL -> {
                        localPure = false
                        localReadOnly = false
                        localNoThrow = false
                        localMayMutateGlobals = true
                    }
                    DynamoOpcode.THROW, DynamoOpcode.GUARD_TYPE, DynamoOpcode.UNBOX,
                    DynamoOpcode.DYN_CAST, DynamoOpcode.DYN_INSTANCEOF -> {
                        localNoThrow = false
                    }
                    DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL, DynamoOpcode.DYN_DIV,
                    DynamoOpcode.DYN_MOD, DynamoOpcode.DYN_POW, DynamoOpcode.DYN_CONCAT,
                    DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR, DynamoOpcode.DYN_BIT_XOR,
                    DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR,
                    DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
                    DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
                    DynamoOpcode.DYN_SPACESHIP, DynamoOpcode.DYN_NEG, DynamoOpcode.DYN_POS,
                    DynamoOpcode.DYN_BIT_NOT, DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL,
                    DynamoOpcode.DYN_TYPEOF -> {
                        localNoThrow = false
                        if (instr.opcode == DynamoOpcode.DYN_ADD || instr.opcode == DynamoOpcode.DYN_CONCAT) {
                            localNoAlloc = false
                        }
                    }
                    DynamoOpcode.STR_CONCAT_N -> {
                        localNoAlloc = false
                    }
                    DynamoOpcode.BOX -> {
                        localNoAlloc = false
                        if (instr.typeArg == DynamoType.Str) {
                            localNoThrow = false
                        }
                    }
                    DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_ARRAY -> {
                        localNoAlloc = false
                        if (instr.opcode == DynamoOpcode.NEW_ARRAY && instr.argRegs.any { it in paramDerivedRegs }) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.NEW_INSTANCE, DynamoOpcode.CONSTRUCT -> {
                        isLeaf = false
                        localNoAlloc = false
                        localNoThrow = false
                        localPure = false
                        localReadOnly = false
                        localMayMutateGlobals = true
                        if (instr.argRegs.any { it in paramDerivedRegs } || instr.srcA in paramDerivedRegs) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.GET_FIELD, DynamoOpcode.GET_PROP_IC, DynamoOpcode.GET_INDEX -> {
                        localPure = false
                        localNoThrow = false
                    }
                    DynamoOpcode.GET_STATIC, DynamoOpcode.LOAD_ENV -> {
                        localPure = false
                        if (instr.opcode == DynamoOpcode.LOAD_ENV) {
                            localNoThrow = false
                        }
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC, DynamoOpcode.SET_INDEX,
                    DynamoOpcode.DELETE_PROP, DynamoOpcode.DELETE_INDEX -> {
                        localPure = false
                        localReadOnly = false
                        localNoThrow = false
                        localMayMutateGlobals = true
                        if (instr.srcB in paramDerivedRegs || instr.srcC in paramDerivedRegs) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.SET_STATIC, DynamoOpcode.STORE_ENV, DynamoOpcode.DEFINE_ENV -> {
                        localPure = false
                        localReadOnly = false
                        localMayMutateGlobals = true
                        if (instr.srcA in paramDerivedRegs) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.ALLOC_CELL -> {
                        if (instr.dst !in localCellRegs) {
                            localNoAlloc = false
                            if (instr.srcA in paramDerivedRegs) {
                                localMayEscapeArgs = true
                            }
                        }
                    }
                    DynamoOpcode.LOAD_CELL -> {
                        if (instr.srcA !in localCellRegs) {
                            localPure = false
                            localNoThrow = false
                        }
                    }
                    DynamoOpcode.STORE_CELL -> {
                        if (instr.srcA !in localCellRegs) {
                            localPure = false
                            localReadOnly = false
                            localNoThrow = false
                            localMayMutateGlobals = true
                            if (instr.srcB in paramDerivedRegs) {
                                localMayEscapeArgs = true
                            }
                        }
                    }
                    DynamoOpcode.MAKE_CLOSURE -> {
                        localNoAlloc = false
                        if (instr.argRegs.any { it in paramDerivedRegs }) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.CALL_DIRECT -> {
                        isLeaf = false
                        val calleeSym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: ""
                        val callee = resolveCallee(calleeSym)
                        if (callee != null) {
                            directCallees.add(callee.id)
                            if (callee.id == fn.id) {
                                hasSelfCall = true
                                if (!inTryRegion && isFollowedByReturn(block.instructions, i, instr.dst)) {
                                    isTailRecursive = true
                                }
                            }
                        } else {
                            directCallees.add(calleeSym)
                            if (!intrinsicRegistry.isPure(calleeSym) && instr.argRegs.any { it in paramDerivedRegs }) {
                                localMayEscapeArgs = true
                            }
                        }
                    }
                    DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC, DynamoOpcode.CALL_DYNAMIC -> {
                        isLeaf = false
                        localPure = false
                        localReadOnly = false
                        localNoThrow = false
                        localNoAlloc = false
                        localMayMutateGlobals = true
                        if (instr.srcA in paramDerivedRegs || instr.srcB in paramDerivedRegs ||
                            instr.argRegs.any { it in paramDerivedRegs }
                        ) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.HOST_SYSCALL -> {
                        isLeaf = false
                        localPure = false
                        localReadOnly = false
                        localNoThrow = false
                        localNoAlloc = false
                        localMayMutateGlobals = true
                        localMayEscapeArgs = true
                    }
                    DynamoOpcode.YIELD, DynamoOpcode.AWAIT -> {
                        isLeaf = false
                        localPure = false
                        localReadOnly = false
                        localNoThrow = false
                        localMayMutateGlobals = true
                        if (instr.srcA in paramDerivedRegs) {
                            localMayEscapeArgs = true
                        }
                    }
                    DynamoOpcode.RETURN -> {
                        if (instr.srcA in paramDerivedRegs) {
                            localMayEscapeArgs = true
                        }
                    }
                    else -> Unit
                }
            }
        }

        return LocalFunctionSummary(
            directCallees = directCallees,
            isLeaf = isLeaf,
            isTailRecursive = isTailRecursive,
            localPure = localPure,
            localReadOnly = localReadOnly,
            localNoThrow = localNoThrow,
            localNoAlloc = localNoAlloc,
            localMayMutateGlobals = localMayMutateGlobals,
            localMayEscapeArgs = localMayEscapeArgs,
            hasSelfCall = hasSelfCall,
            instructionCount = instructionCount
        )
    }

    private fun isFollowedByReturn(
        instructions: List<com.nexustools.jitdynamo.ir.DynamoInstruction>,
        callIndex: Int,
        callDst: Int
    ): Boolean {
        var trackedReg = callDst
        for (j in (callIndex + 1) until instructions.size) {
            val next = instructions[j]
            when (next.opcode) {
                DynamoOpcode.NOP -> Unit
                DynamoOpcode.MOVE -> {
                    if (next.srcA == trackedReg && next.dst >= 0) {
                        trackedReg = next.dst
                    } else {
                        return false
                    }
                }
                DynamoOpcode.RETURN -> return trackedReg >= 0 && next.srcA == trackedReg
                DynamoOpcode.RETURN_VOID -> return callDst < 0
                else -> return false
            }
        }
        return false
    }

    private fun findNonEscapingAllocCells(fn: DynamoFunctionDecl): Set<Int> {
        var hasAllocCell = false
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.opcode == DynamoOpcode.ALLOC_CELL) {
                    hasAllocCell = true
                    break
                }
            }
            if (hasAllocCell) break
        }
        if (!hasAllocCell) return emptySet()

        val regCount = fn.registerCount
        val allocCounts = IntArray(regCount)
        val writeCounts = IntArray(regCount)
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                val dst = instr.dst
                if (dst in 0 until regCount) {
                    writeCounts[dst]++
                    if (instr.opcode == DynamoOpcode.ALLOC_CELL) {
                        allocCounts[dst]++
                    }
                }
            }
        }
        val candidates = HashSet<Int>()
        for (reg in 0 until regCount) {
            if (allocCounts[reg] == 1 && writeCounts[reg] == 1) {
                candidates.add(reg)
            }
        }
        if (candidates.isEmpty()) return emptySet()

        for (block in fn.blocks) {
            for (instr in block.instructions) {
                when (instr.opcode) {
                    DynamoOpcode.LOAD_CELL -> {
                        // Safe use of cell in srcA.
                    }
                    DynamoOpcode.STORE_CELL -> {
                        if (instr.srcB in candidates) candidates.remove(instr.srcB)
                    }
                    else -> {
                        instr.forEachReadReg { r ->
                            candidates.remove(r)
                        }
                    }
                }
            }
        }
        return candidates
    }

    private fun computeTarjanSccs(
        functions: List<DynamoFunctionDecl>,
        summaries: Map<String, LocalFunctionSummary>
    ): List<List<String>> {
        val ids = functions.map { it.id }
        val idSet = ids.toHashSet()
        var nextIndex = 0
        val index = HashMap<String, Int>()
        val lowlink = HashMap<String, Int>()
        val onStack = HashSet<String>()
        val stack = ArrayDeque<String>()
        val sccs = ArrayList<List<String>>()

        fun strongConnect(v: String) {
            index[v] = nextIndex
            lowlink[v] = nextIndex
            nextIndex++
            stack.addLast(v)
            onStack.add(v)

            val callees = summaries[v]?.directCallees.orEmpty()
            for (w in callees) {
                if (w !in idSet) continue
                if (w !in index) {
                    strongConnect(w)
                    lowlink[v] = minOf(lowlink.getValue(v), lowlink.getValue(w))
                } else if (w in onStack) {
                    lowlink[v] = minOf(lowlink.getValue(v), index.getValue(w))
                }
            }

            if (lowlink[v] == index[v]) {
                val component = ArrayList<String>()
                while (true) {
                    val w = stack.removeLast()
                    onStack.remove(w)
                    component.add(w)
                    if (w == v) break
                }
                sccs.add(component)
            }
        }

        for (id in ids) {
            if (id !in index) {
                strongConnect(id)
            }
        }
        return sccs
    }
}
