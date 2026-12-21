package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility

private sealed class IpsccpValue {
    data object Top : IpsccpValue()
    data object Overdefined : IpsccpValue()
    data class Const(val literal: IpsccpLiteral) : IpsccpValue()
}

private sealed class IpsccpLiteral {
    data class BoolLit(val value: Boolean) : IpsccpLiteral()
    data class I32Lit(val value: Int) : IpsccpLiteral()
    data class I64Lit(val value: Long) : IpsccpLiteral()
    data class F64Lit(val value: Double) : IpsccpLiteral() {
        override fun equals(other: Any?): Boolean =
            other is F64Lit && value.toRawBits() == other.value.toRawBits()
        override fun hashCode(): Int = value.toRawBits().hashCode()
    }
    data class StrLit(val value: String) : IpsccpLiteral()
    data object NullLit : IpsccpLiteral()
    data class BytesLit(val value: ByteArray) : IpsccpLiteral() {
        override fun equals(other: Any?): Boolean =
            other is BytesLit && value.contentEquals(other.value)
        override fun hashCode(): Int = value.contentHashCode()
    }
    data class RefTagLit(val fqn: String) : IpsccpLiteral()
}

private data class BlockWorkItem(val fnId: String, val blockId: Int)

private class FnRegLayout(
    val regCount: Int,
    val defCount: IntArray,
    val regToCompact: IntArray,
    val multiDefCount: Int,
    val singleDefLattice: Array<IpsccpValue>,
    val localScratch: Array<IpsccpValue>,
    val multiScratch: Array<IpsccpValue>
) {
    fun read(reg: Int, multiState: Array<IpsccpValue>): IpsccpValue {
        if (reg !in 0 until regCount) return IpsccpValue.Overdefined
        val cIdx = regToCompact[reg]
        return when {
            cIdx >= 0 -> multiState[cIdx]
            defCount[reg] <= 1 -> singleDefLattice[reg]
            else -> localScratch[reg]
        }
    }

    fun readOrNull(reg: Int, multiState: Array<IpsccpValue>): IpsccpValue? {
        if (reg !in 0 until regCount) return null
        val cIdx = regToCompact[reg]
        return when {
            cIdx >= 0 -> multiState[cIdx]
            defCount[reg] <= 1 -> singleDefLattice[reg]
            else -> localScratch[reg]
        }
    }

    fun writeMonotonic(reg: Int, value: IpsccpValue, multiState: Array<IpsccpValue>): Boolean {
        if (reg !in 0 until regCount) return false
        val cIdx = regToCompact[reg]
        if (cIdx >= 0) {
            multiState[cIdx] = value
            return false
        }
        if (defCount[reg] <= 1) {
            val prev = singleDefLattice[reg]
            val merged = meetLattice(prev, value)
            if (prev != merged) {
                singleDefLattice[reg] = merged
                return true
            }
            return false
        }
        localScratch[reg] = value
        return false
    }

    fun writeRewrite(reg: Int, value: IpsccpValue, multiState: Array<IpsccpValue>) {
        if (reg !in 0 until regCount) return
        val cIdx = regToCompact[reg]
        if (cIdx >= 0) {
            multiState[cIdx] = value
        } else if (defCount[reg] <= 1) {
            singleDefLattice[reg] = value
        } else {
            localScratch[reg] = value
        }
    }
}

private fun meetLattice(a: IpsccpValue, b: IpsccpValue): IpsccpValue {
    if (a === b) return a
    if (a === IpsccpValue.Top) return b
    if (b === IpsccpValue.Top) return a
    if (a === IpsccpValue.Overdefined || b === IpsccpValue.Overdefined) return IpsccpValue.Overdefined
    return if (a is IpsccpValue.Const && b is IpsccpValue.Const && a.literal == b.literal) a else IpsccpValue.Overdefined
}

private class IpsccpSolution(
    val fnExecutable: Map<String, BooleanArray>,
    val fnPreds: Map<String, Array<ArrayList<Int>>>,
    val fnLayouts: Map<String, FnRegLayout>,
    val fnInState: Map<String, Array<Array<IpsccpValue>?>>,
    val fnOutState: Map<String, Array<Array<IpsccpValue>?>>,
    val paramLattice: Map<String, Array<IpsccpValue>>,
    val resolveCallee: (String) -> DynamoFunctionDecl?
)

internal class IpsccpRunResult(
    val module: DynamoModule,
    val knownConstants: Map<String, Map<Int, Any?>>,
    val constantsPrecomputed: Int
)

/**
 * Worklist-based Interprocedural Sparse Conditional Constant Propagation (IPSCCP) using an optimistic
 * lattice (`Top -> Const(v) -> Overdefined`) across branches, loop back-edges, and `CALL_DIRECT` boundaries.
 */
class DynamoIpsccpPass(
    private val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT
) {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleWithFacts(module).first

    fun collectKnownConstants(module: DynamoModule): Map<String, Map<Int, Any?>> {
        val solution = solveModule(module) ?: return emptyMap()
        return extractKnownConstants(module, solution)
    }

    internal fun runModuleWithFacts(module: DynamoModule): Pair<DynamoModule, Map<String, Map<Int, Any?>>> {
        val res = runModuleTracked(module)
        return res.module to res.knownConstants
    }

    internal fun runModuleTracked(module: DynamoModule): IpsccpRunResult {
        val solution = solveModule(module) ?: return IpsccpRunResult(module, emptyMap(), 0)
        var constantsPrecomputed = 0
        val rewritten = module.rewriteAllFunctions { fn ->
            val exec = solution.fnExecutable[fn.id] ?: return@rewriteAllFunctions fn
            val layout = solution.fnLayouts[fn.id] ?: return@rewriteAllFunctions fn
            val inStates = solution.fnInState[fn.id] ?: return@rewriteAllFunctions fn
            val outStates = solution.fnOutState[fn.id] ?: return@rewriteAllFunctions fn
            val fnParams = solution.paramLattice[fn.id] ?: return@rewriteAllFunctions fn
            val (nextFn, folded) = rewriteFunctionWithFactsTracked(fn, exec, layout, inStates, outStates, fnParams, solution.resolveCallee)
            constantsPrecomputed += folded
            nextFn
        }
        return IpsccpRunResult(rewritten, extractKnownConstants(rewritten, solution), constantsPrecomputed)
    }

    private fun buildFnRegLayout(fn: DynamoFunctionDecl): FnRegLayout {
        val regCount = fn.registerCount
        val defCount = IntArray(regCount)
        val defBlock = IntArray(regCount) { -1 }
        val upwardExposed = BooleanArray(regCount)

        for (bIdx in fn.blocks.indices) {
            val block = fn.blocks[bIdx]
            for (instr in block.instructions) {
                instr.forEachReadReg { r ->
                    if (r in 0 until regCount && defBlock[r] != bIdx) {
                        upwardExposed[r] = true
                    }
                }
                val d = instr.dst
                if (d in 0 until regCount) {
                    defCount[d]++
                    defBlock[d] = bIdx
                }
            }
        }
        for (region in fn.tryRegions) {
            val cr = region.catchReg
            if (cr in 0 until regCount) {
                defCount[cr] += 2
                upwardExposed[cr] = true
            }
        }

        val regToCompact = IntArray(regCount) { -1 }
        var multiDefCount = 0
        for (r in 0 until regCount) {
            if (defCount[r] > 1 && upwardExposed[r]) {
                regToCompact[r] = multiDefCount++
            }
        }

        return FnRegLayout(
            regCount = regCount,
            defCount = defCount,
            regToCompact = regToCompact,
            multiDefCount = multiDefCount,
            singleDefLattice = Array(regCount) { IpsccpValue.Top },
            localScratch = Array(regCount) { IpsccpValue.Top },
            multiScratch = if (multiDefCount > 0) Array(multiDefCount) { IpsccpValue.Top } else EMPTY_IPSCCP_ARRAY
        )
    }

    private fun extractKnownConstants(module: DynamoModule, solution: IpsccpSolution): Map<String, Map<Int, Any?>> {
        val result = LinkedHashMap<String, Map<Int, Any?>>()
        for (fn in module.allFunctions()) {
            val exec = solution.fnExecutable[fn.id] ?: continue
            val layout = solution.fnLayouts[fn.id] ?: continue
            val outStates = solution.fnOutState[fn.id] ?: continue
            val regMap = LinkedHashMap<Int, Any?>()
            for (r in 0 until layout.regCount) {
                val cIdx = layout.regToCompact[r]
                val v: IpsccpValue = if (cIdx >= 0) {
                    var acc: IpsccpValue = IpsccpValue.Top
                    for (b in fn.blocks.indices) {
                        if (!exec[b]) continue
                        val st = outStates[b] ?: continue
                        acc = meet(acc, st[cIdx])
                    }
                    acc
                } else if (layout.defCount[r] <= 1) {
                    layout.singleDefLattice[r]
                } else {
                    continue
                }
                val c = v as? IpsccpValue.Const ?: continue
                val raw = literalToRawOrSentinel(c.literal)
                if (raw !== NON_SCALAR) {
                    regMap[r] = raw
                }
            }
            if (regMap.isNotEmpty()) {
                result[fn.id] = regMap
            }
        }
        return result
    }

    private fun solveModule(module: DynamoModule): IpsccpSolution? {
        val allFns = module.allFunctions()
        if (allFns.isEmpty()) return null

        val byId = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val nameCounts = HashMap<String, Int>()
        val byUniqueName = HashMap<String, DynamoFunctionDecl>()
        for (fn in allFns) {
            byId[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in allFns) {
            if (nameCounts[fn.name] == 1) {
                byUniqueName[fn.name] = fn
            }
        }
        fun resolveCallee(symbol: String): DynamoFunctionDecl? = byId[symbol] ?: byUniqueName[symbol]

        // Collect functions that can be entered externally or via indirect/closure calls.
        val externalEntryIds = HashSet<String>()
        module.topLevelInit?.let { externalEntryIds.add(it.id) }
        for (exp in module.exports) {
            resolveCallee(exp)?.let { externalEntryIds.add(it.id) }
        }
        for (cls in module.collectAllClasses()) {
            for (ctor in cls.constructors) externalEntryIds.add(ctor.function.id)
            for (m in cls.methods) externalEntryIds.add(m.function.id)
            for (sm in cls.staticMethods) externalEntryIds.add(sm.function.id)
        }
        for (en in module.enums) {
            for (m in en.methods) externalEntryIds.add(m.function.id)
            for (sm in en.staticMethods) externalEntryIds.add(sm.function.id)
        }
        for (fn in allFns) {
            if (fn.isExported || fn.visibility == DynamoVisibility.PUBLIC || fn.isAsync || fn.isGenerator) {
                externalEntryIds.add(fn.id)
            }
            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    if (instr.opcode == DynamoOpcode.MAKE_CLOSURE) {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym != null) resolveCallee(sym)?.let { externalEntryIds.add(it.id) }
                    }
                }
            }
        }

        // Per-function state
        val fnExecutable = HashMap<String, BooleanArray>()
        val fnPreds = HashMap<String, Array<ArrayList<Int>>>()
        val fnLayouts = HashMap<String, FnRegLayout>()
        val fnInState = HashMap<String, Array<Array<IpsccpValue>?>>()
        val fnOutState = HashMap<String, Array<Array<IpsccpValue>?>>()
        val paramLattice = HashMap<String, Array<IpsccpValue>>()
        val returnLattice = HashMap<String, IpsccpValue>()
        val callSiteDependents = HashMap<String, MutableSet<BlockWorkItem>>()

        for (fn in allFns) {
            val blockCount = fn.blocks.size
            fnExecutable[fn.id] = BooleanArray(blockCount)
            val preds = Array(blockCount) { ArrayList<Int>() }
            for (b in fn.blocks.indices) {
                for (s in fn.blocks[b].allSuccessorIds()) {
                    if (s in 0 until blockCount && b !in preds[s]) {
                        preds[s].add(b)
                    }
                }
                for (r in fn.tryRegions) {
                    if (b in r.tryStartBlock..r.tryEndBlock) {
                        if (r.catchBlock in 0 until blockCount && b !in preds[r.catchBlock]) {
                            preds[r.catchBlock].add(b)
                        }
                        if (r.finallyBlock in 0 until blockCount && b !in preds[r.finallyBlock]) {
                            preds[r.finallyBlock].add(b)
                        }
                    }
                }
            }
            fnPreds[fn.id] = preds
            fnLayouts[fn.id] = buildFnRegLayout(fn)
            fnInState[fn.id] = arrayOfNulls(blockCount)
            fnOutState[fn.id] = arrayOfNulls(blockCount)
            val initVal = if (fn.id in externalEntryIds) IpsccpValue.Overdefined else IpsccpValue.Top
            paramLattice[fn.id] = Array(fn.params.size) { initVal }
            returnLattice[fn.id] = IpsccpValue.Top
        }

        val queue = ArrayDeque<BlockWorkItem>()
        val queued = HashSet<BlockWorkItem>()

        fun enqueue(fnId: String, blockId: Int) {
            val fn = byId[fnId] ?: return
            if (blockId !in fn.blocks.indices) return
            val exec = fnExecutable.getValue(fnId)
            exec[blockId] = true
            val item = BlockWorkItem(fnId, blockId)
            if (queued.add(item)) {
                queue.addLast(item)
            }
        }

        for (entryId in externalEntryIds) {
            val fn = byId[entryId] ?: continue
            if (fn.blocks.isNotEmpty()) {
                enqueue(entryId, 0)
            }
        }

        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            queued.remove(item)
            val fn = byId.getValue(item.fnId)
            val bIdx = item.blockId
            val block = fn.blocks[bIdx]
            val exec = fnExecutable.getValue(fn.id)
            val layout = fnLayouts.getValue(fn.id)
            val inStates = fnInState.getValue(fn.id)
            val outStates = fnOutState.getValue(fn.id)

            val multiState = layout.multiScratch
            val mCount = layout.multiDefCount
            if (mCount > 0) {
                val entryIn = inStates[bIdx]
                if (entryIn != null) {
                    entryIn.copyInto(multiState)
                } else {
                    multiState.fill(IpsccpValue.Top)
                }
            }

            // Catch block entry clobbers catchReg to Overdefined.
            for (region in fn.tryRegions) {
                if (region.catchBlock == bIdx && region.catchReg in 0 until layout.regCount) {
                    val cIdx = layout.regToCompact[region.catchReg]
                    if (cIdx >= 0) {
                        multiState[cIdx] = IpsccpValue.Overdefined
                    }
                }
            }

            val fnParams = paramLattice.getValue(fn.id)
            var mayThrowHere = false
            var singleDefChanged = false

            for (instr in block.instructions) {
                if (instr.canThrowException()) {
                    mayThrowHere = true
                }
                val dst = instr.dst
                val evaluated: IpsccpValue? = when (instr.opcode) {
                    DynamoOpcode.CONST_I32 -> {
                        val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt()
                        IpsccpValue.Const(IpsccpLiteral.I32Lit(v))
                    }
                    DynamoOpcode.CONST_I64 -> {
                        val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                        IpsccpValue.Const(IpsccpLiteral.I64Lit(v))
                    }
                    DynamoOpcode.CONST_F64 -> {
                        val v = if (instr.constIndex >= 0) fn.constantPool.doubles.getOrNull(instr.constIndex) ?: instr.immDouble else instr.immDouble
                        IpsccpValue.Const(IpsccpLiteral.F64Lit(v))
                    }
                    DynamoOpcode.CONST_BOOL -> IpsccpValue.Const(IpsccpLiteral.BoolLit(instr.immBool))
                    DynamoOpcode.CONST_STR -> {
                        val s = fn.constantPool.strings.getOrNull(instr.constIndex)
                        if (s != null) IpsccpValue.Const(IpsccpLiteral.StrLit(s)) else IpsccpValue.Overdefined
                    }
                    DynamoOpcode.CONST_NULL -> IpsccpValue.Const(IpsccpLiteral.NullLit)
                    DynamoOpcode.CONST_BYTES -> {
                        val b = fn.constantPool.byteBlobs.getOrNull(instr.constIndex)
                        if (b != null) IpsccpValue.Const(IpsccpLiteral.BytesLit(b)) else IpsccpValue.Overdefined
                    }
                    DynamoOpcode.LOAD_PARAM -> {
                        val pIdx = instr.immLong.toInt()
                        if (pIdx in fnParams.indices) fnParams[pIdx] else IpsccpValue.Overdefined
                    }
                    DynamoOpcode.MOVE -> {
                        layout.read(instr.srcA, multiState)
                    }
                    DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_INSTANCE -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym != null) IpsccpValue.Const(IpsccpLiteral.RefTagLit(sym)) else IpsccpValue.Overdefined
                    }
                    DynamoOpcode.ADD_I64, DynamoOpcode.SUB_I64, DynamoOpcode.MUL_I64,
                    DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64, DynamoOpcode.NEG_I64,
                    DynamoOpcode.AND_I64, DynamoOpcode.OR_I64, DynamoOpcode.XOR_I64,
                    DynamoOpcode.SHL_I64, DynamoOpcode.SHR_I64, DynamoOpcode.USHR_I64,
                    DynamoOpcode.CMP_I64, DynamoOpcode.ADD_F64, DynamoOpcode.SUB_F64,
                    DynamoOpcode.MUL_F64, DynamoOpcode.DIV_F64, DynamoOpcode.REM_F64,
                    DynamoOpcode.NEG_F64, DynamoOpcode.CMP_F64, DynamoOpcode.CONV_I64_F64,
                    DynamoOpcode.CONV_F64_I64, DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 ->
                        evalTypedOp(instr, layout, multiState)
                    DynamoOpcode.STR_CONCAT_N -> evalStrConcatN(instr, layout, multiState)
                    DynamoOpcode.DYN_CONCAT -> evalDynConcat(instr, layout, multiState)
                    DynamoOpcode.GUARD_TYPE -> {
                        layout.read(instr.srcA, multiState)
                    }
                    DynamoOpcode.CALL_DIRECT -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: ""
                        val callee = resolveCallee(sym)
                        if (callee != null) {
                            callSiteDependents.getOrPut(callee.id) { HashSet() }.add(item)
                            val cParams = paramLattice.getValue(callee.id)
                            var paramChanged = false
                            for (p in cParams.indices) {
                                val argVal = if (p < instr.argRegs.size) layout.read(instr.argRegs[p], multiState) else IpsccpValue.Const(IpsccpLiteral.NullLit)
                                val merged = meet(cParams[p], argVal)
                                if (merged != cParams[p]) {
                                    cParams[p] = merged
                                    paramChanged = true
                                }
                            }
                            if (callee.blocks.isNotEmpty() && (!fnExecutable.getValue(callee.id)[0] || paramChanged)) {
                                enqueue(callee.id, 0)
                            }
                            returnLattice.getValue(callee.id)
                        } else {
                            evalPureIntrinsic(sym, instr.argRegs, layout, multiState)
                        }
                    }
                    DynamoOpcode.RETURN -> {
                        val retVal = layout.read(instr.srcA, multiState)
                        val merged = meet(returnLattice.getValue(fn.id), retVal)
                        if (merged != returnLattice.getValue(fn.id)) {
                            returnLattice[fn.id] = merged
                            for (dep in callSiteDependents[fn.id].orEmpty()) {
                                enqueue(dep.fnId, dep.blockId)
                            }
                        }
                        null
                    }
                    DynamoOpcode.RETURN_VOID -> {
                        val merged = meet(returnLattice.getValue(fn.id), IpsccpValue.Const(IpsccpLiteral.NullLit))
                        if (merged != returnLattice.getValue(fn.id)) {
                            returnLattice[fn.id] = merged
                            for (dep in callSiteDependents[fn.id].orEmpty()) {
                                enqueue(dep.fnId, dep.blockId)
                            }
                        }
                        null
                    }
                    else -> if (dst >= 0) IpsccpValue.Overdefined else null
                }

                if (dst in 0 until layout.regCount && evaluated != null) {
                    val normalized = normalizeForRegister(evaluated, fn.registerTypes.getOrNull(dst))
                    if (layout.writeMonotonic(dst, normalized, multiState)) {
                        singleDefChanged = true
                    }
                }
            }

            val prevOut = outStates[bIdx]
            val multiChanged = prevOut == null || (mCount > 0 && !prevOut.contentEquals(multiState))
            if (multiChanged) {
                outStates[bIdx] = if (mCount > 0) multiState.copyOf() else EMPTY_IPSCCP_ARRAY
            }
            val outChanged = multiChanged || singleDefChanged

            // Enqueue executable successors using push-based monotonic inState merge
            val term = block.terminatorOrNull()
            if (term != null) {
                when (term.opcode) {
                    DynamoOpcode.JUMP -> propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                    DynamoOpcode.BRANCH_IF_TRUE -> {
                        val condVal = layout.readOrNull(term.srcA, multiState)
                        val truth = truthinessOf(condVal)
                        when (truth) {
                            true -> propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            false -> propagateEdge(fn.id, term.falseBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            null -> if (condVal !is IpsccpValue.Top) {
                                propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                                propagateEdge(fn.id, term.falseBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            }
                        }
                    }
                    DynamoOpcode.BRANCH_IF_FALSE -> {
                        val condVal = layout.readOrNull(term.srcA, multiState)
                        val truth = truthinessOf(condVal)
                        when (truth) {
                            false -> propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            true -> propagateEdge(fn.id, term.falseBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            null -> if (condVal !is IpsccpValue.Top) {
                                propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                                propagateEdge(fn.id, term.falseBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            }
                        }
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        val keyVal = layout.readOrNull(term.srcA, multiState)
                        val keyLong = when (val lit = (keyVal as? IpsccpValue.Const)?.literal) {
                            is IpsccpLiteral.I32Lit -> lit.value.toLong()
                            is IpsccpLiteral.I64Lit -> lit.value
                            else -> null
                        }
                        if (keyLong != null) {
                            var chosen = term.targetBlock
                            for (i in term.switchKeys.indices) {
                                if (term.switchKeys[i] == keyLong) {
                                    chosen = term.switchTargets[i]
                                    break
                                }
                            }
                            propagateEdge(fn.id, chosen, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                        } else if (keyVal !is IpsccpValue.Top) {
                            propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            for (t in term.switchTargets) {
                                propagateEdge(fn.id, t, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            }
                        }
                    }
                    DynamoOpcode.GUARD_TYPE -> {
                        val guardVal = layout.readOrNull(term.srcA, multiState)
                        val matches = guardMatches(guardVal, term.typeArg)
                        when (matches) {
                            true -> propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            false -> propagateEdge(fn.id, term.falseBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            null -> if (guardVal !is IpsccpValue.Top) {
                                if (term.targetBlock >= 0) propagateEdge(fn.id, term.targetBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                                if (term.falseBlock >= 0) propagateEdge(fn.id, term.falseBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                            }
                        }
                    }
                    else -> Unit
                }
            }

            if (mayThrowHere) {
                for (region in fn.tryRegions) {
                    if (bIdx in region.tryStartBlock..region.tryEndBlock) {
                        propagateEdge(fn.id, region.catchBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                        if (region.finallyBlock >= 0) {
                            propagateEdge(fn.id, region.finallyBlock, multiState, singleDefChanged, exec, inStates, mCount, ::enqueue)
                        }
                    }
                }
            }
        }

        return IpsccpSolution(
            fnExecutable = fnExecutable,
            fnPreds = fnPreds,
            fnLayouts = fnLayouts,
            fnInState = fnInState,
            fnOutState = fnOutState,
            paramLattice = paramLattice,
            resolveCallee = ::resolveCallee
        )
    }

    private inline fun propagateEdge(
        fnId: String,
        targetBlock: Int,
        outMultiState: Array<IpsccpValue>,
        singleDefChanged: Boolean,
        exec: BooleanArray,
        inStates: Array<Array<IpsccpValue>?>,
        multiDefCount: Int,
        enqueue: (String, Int) -> Unit
    ) {
        if (targetBlock !in exec.indices) return
        if (!exec[targetBlock]) {
            if (multiDefCount > 0) {
                inStates[targetBlock] = outMultiState.copyOf()
            }
            enqueue(fnId, targetBlock)
            return
        }
        var inChanged = false
        if (multiDefCount > 0) {
            val targetIn = inStates[targetBlock]
            if (targetIn == null) {
                inStates[targetBlock] = outMultiState.copyOf()
                inChanged = true
            } else {
                for (cIdx in 0 until multiDefCount) {
                    val cur = targetIn[cIdx]
                    if (cur === IpsccpValue.Overdefined) continue
                    val inc = outMultiState[cIdx]
                    if (inc === IpsccpValue.Top || cur === inc) continue
                    val merged = meet(cur, inc)
                    if (merged !== cur && merged != cur) {
                        targetIn[cIdx] = merged
                        inChanged = true
                    }
                }
            }
        }
        if (inChanged || singleDefChanged) {
            enqueue(fnId, targetBlock)
        }
    }

    private fun rewriteFunctionWithFactsTracked(
        fn: DynamoFunctionDecl,
        exec: BooleanArray,
        layout: FnRegLayout,
        inStates: Array<Array<IpsccpValue>?>,
        outStates: Array<Array<IpsccpValue>?>,
        fnParams: Array<IpsccpValue>,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): Pair<DynamoFunctionDecl, Int> {
        if (fn.blocks.isEmpty() || !exec[0]) return fn to 0
        val poolSession = DynamoConstantPoolSession(fn.constantPool)
        var changed = false
        var constantsPrecomputed = 0

        val newBlocks = fn.blocks.mapIndexed { bIdx, block ->
            if (!exec[bIdx]) return@mapIndexed block

            val multiState = if (layout.multiDefCount > 0) {
                inStates[bIdx]?.copyOf() ?: Array<IpsccpValue>(layout.multiDefCount) { IpsccpValue.Top }
            } else {
                EMPTY_IPSCCP_ARRAY
            }
            for (region in fn.tryRegions) {
                if (region.catchBlock == bIdx && region.catchReg in 0 until layout.regCount) {
                    val cIdx = layout.regToCompact[region.catchReg]
                    if (cIdx >= 0) {
                        multiState[cIdx] = IpsccpValue.Overdefined
                    }
                }
            }

            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)
            for (instr in block.instructions) {
                val dst = instr.dst
                val evaluated: IpsccpValue? = when (instr.opcode) {
                    DynamoOpcode.CONST_I32 -> {
                        val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt()
                        IpsccpValue.Const(IpsccpLiteral.I32Lit(v))
                    }
                    DynamoOpcode.CONST_I64 -> {
                        val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                        IpsccpValue.Const(IpsccpLiteral.I64Lit(v))
                    }
                    DynamoOpcode.CONST_F64 -> {
                        val v = if (instr.constIndex >= 0) fn.constantPool.doubles.getOrNull(instr.constIndex) ?: instr.immDouble else instr.immDouble
                        IpsccpValue.Const(IpsccpLiteral.F64Lit(v))
                    }
                    DynamoOpcode.CONST_BOOL -> IpsccpValue.Const(IpsccpLiteral.BoolLit(instr.immBool))
                    DynamoOpcode.CONST_STR -> fn.constantPool.strings.getOrNull(instr.constIndex)?.let { IpsccpValue.Const(IpsccpLiteral.StrLit(it)) } ?: IpsccpValue.Overdefined
                    DynamoOpcode.CONST_NULL -> IpsccpValue.Const(IpsccpLiteral.NullLit)
                    DynamoOpcode.CONST_BYTES -> fn.constantPool.byteBlobs.getOrNull(instr.constIndex)?.let { IpsccpValue.Const(IpsccpLiteral.BytesLit(it)) } ?: IpsccpValue.Overdefined
                    DynamoOpcode.LOAD_PARAM -> {
                        val pIdx = instr.immLong.toInt()
                        if (pIdx in fnParams.indices) fnParams[pIdx] else IpsccpValue.Overdefined
                    }
                    DynamoOpcode.MOVE -> layout.read(instr.srcA, multiState)
                    DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_INSTANCE -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym != null) IpsccpValue.Const(IpsccpLiteral.RefTagLit(sym)) else IpsccpValue.Overdefined
                    }
                    DynamoOpcode.ADD_I64, DynamoOpcode.SUB_I64, DynamoOpcode.MUL_I64,
                    DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64, DynamoOpcode.NEG_I64,
                    DynamoOpcode.AND_I64, DynamoOpcode.OR_I64, DynamoOpcode.XOR_I64,
                    DynamoOpcode.SHL_I64, DynamoOpcode.SHR_I64, DynamoOpcode.USHR_I64,
                    DynamoOpcode.CMP_I64, DynamoOpcode.ADD_F64, DynamoOpcode.SUB_F64,
                    DynamoOpcode.MUL_F64, DynamoOpcode.DIV_F64, DynamoOpcode.REM_F64,
                    DynamoOpcode.NEG_F64, DynamoOpcode.CMP_F64, DynamoOpcode.CONV_I64_F64,
                    DynamoOpcode.CONV_F64_I64, DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 ->
                        evalTypedOp(instr, layout, multiState)
                    DynamoOpcode.STR_CONCAT_N -> evalStrConcatN(instr, layout, multiState)
                    DynamoOpcode.DYN_CONCAT -> evalDynConcat(instr, layout, multiState)
                    DynamoOpcode.GUARD_TYPE -> layout.read(instr.srcA, multiState)
                    DynamoOpcode.CALL_DIRECT -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: ""
                        val callee = resolveCallee(sym)
                        if (callee != null) {
                            // Use the solved return lattice only when callee is pure, otherwise keep call.
                            if (callee.effects.isPure) {
                                val cIdx = if (dst in 0 until layout.regCount) layout.regToCompact[dst] else -1
                                if (cIdx >= 0) {
                                    outStates[bIdx]?.getOrNull(cIdx) ?: IpsccpValue.Overdefined
                                } else if (dst in 0 until layout.regCount && layout.defCount[dst] <= 1) {
                                    layout.singleDefLattice[dst]
                                } else {
                                    IpsccpValue.Overdefined
                                }
                            } else {
                                IpsccpValue.Overdefined
                            }
                        } else {
                            evalPureIntrinsic(sym, instr.argRegs, layout, multiState)
                        }
                    }
                    else -> if (dst >= 0) IpsccpValue.Overdefined else null
                }

                // Rewrite conditional terminators with constant conditions.
                var emitted: DynamoInstruction? = null
                when (instr.opcode) {
                    DynamoOpcode.BRANCH_IF_TRUE -> {
                        val truth = truthinessOf(layout.readOrNull(instr.srcA, multiState))
                        if (truth != null) {
                            emitted = DynamoInstruction(
                                DynamoOpcode.JUMP,
                                targetBlock = if (truth) instr.targetBlock else instr.falseBlock,
                                line = instr.line
                            )
                        }
                    }
                    DynamoOpcode.BRANCH_IF_FALSE -> {
                        val truth = truthinessOf(layout.readOrNull(instr.srcA, multiState))
                        if (truth != null) {
                            emitted = DynamoInstruction(
                                DynamoOpcode.JUMP,
                                targetBlock = if (!truth) instr.targetBlock else instr.falseBlock,
                                line = instr.line
                            )
                        }
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        val lit = (layout.readOrNull(instr.srcA, multiState) as? IpsccpValue.Const)?.literal
                        val keyLong = when (lit) {
                            is IpsccpLiteral.I32Lit -> lit.value.toLong()
                            is IpsccpLiteral.I64Lit -> lit.value
                            else -> null
                        }
                        if (keyLong != null) {
                            var chosen = instr.targetBlock
                            for (i in instr.switchKeys.indices) {
                                if (instr.switchKeys[i] == keyLong) {
                                    chosen = instr.switchTargets[i]
                                    break
                                }
                            }
                            emitted = DynamoInstruction(DynamoOpcode.JUMP, targetBlock = chosen, line = instr.line)
                        }
                    }
                    DynamoOpcode.GUARD_TYPE -> {
                        val matches = guardMatches(layout.readOrNull(instr.srcA, multiState), instr.typeArg)
                        if (matches != null && instr.targetBlock >= 0 && instr.falseBlock >= 0) {
                            val chosen = if (matches) instr.targetBlock else instr.falseBlock
                            if (matches && instr.dst >= 0 && instr.dst != instr.srcA) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                            }
                            emitted = DynamoInstruction(DynamoOpcode.JUMP, targetBlock = chosen, line = instr.line)
                        } else if (matches == true && instr.targetBlock < 0 && instr.falseBlock < 0) {
                            emitted = if (instr.dst >= 0 && instr.dst != instr.srcA) {
                                DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line)
                            } else {
                                DynamoInstruction(DynamoOpcode.NOP, line = instr.line)
                            }
                        }
                    }
                    else -> Unit
                }

                val normalizedEval = if (dst >= 0 && evaluated != null) {
                    normalizeForRegister(evaluated, fn.registerTypes.getOrNull(dst))
                } else {
                    evaluated
                }

                if (emitted == null && dst >= 0 && normalizedEval is IpsccpValue.Const &&
                    !isAlreadyConstantOpcode(instr.opcode) &&
                    normalizedEval.literal !is IpsccpLiteral.RefTagLit
                ) {
                    val canReplace = instr.opcode.isPureValueOp() ||
                        instr.opcode == DynamoOpcode.LOAD_PARAM ||
                        (instr.opcode == DynamoOpcode.CALL_DIRECT && canReplacePureCall(fn.constantPool, instr, resolveCallee))
                    if (canReplace) {
                        val constInstr = literalToConstInstruction(dst, normalizedEval.literal, instr.line, poolSession, fn.registerTypes[dst])
                        if (constInstr != null) {
                            emitted = constInstr
                        }
                    }
                }

                val finalInstr = emitted ?: instr
                if (finalInstr != instr) {
                    changed = true
                    if (!isAlreadyConstantOpcode(instr.opcode) && instr.opcode != DynamoOpcode.NOP &&
                        (isAlreadyConstantOpcode(finalInstr.opcode) || finalInstr.opcode == DynamoOpcode.NOP)
                    ) {
                        constantsPrecomputed++
                    }
                }
                outInstrs.add(finalInstr)

                if (dst in 0 until layout.regCount && normalizedEval != null) {
                    layout.writeRewrite(dst, normalizedEval, multiState)
                }
            }
            block.copy(instructions = outInstrs)
        }

        return if (!changed) fn to 0 else fn.copy(blocks = newBlocks, constantPool = poolSession.build()) to constantsPrecomputed
    }

    private fun canReplacePureCall(
        pool: DynamoConstantPool,
        instr: DynamoInstruction,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): Boolean {
        val sym = pool.symbols.getOrNull(instr.symbolIndex) ?: return false
        val callee = resolveCallee(sym)
        return if (callee != null) {
            callee.effects.isPure && callee.effects.isNoThrow
        } else {
            intrinsicRegistry.isPure(sym)
        }
    }

    private fun isAlreadyConstantOpcode(op: DynamoOpcode): Boolean = when (op) {
        DynamoOpcode.CONST_I32,
        DynamoOpcode.CONST_I64,
        DynamoOpcode.CONST_F64,
        DynamoOpcode.CONST_BOOL,
        DynamoOpcode.CONST_STR,
        DynamoOpcode.CONST_NULL,
        DynamoOpcode.CONST_BYTES -> true
        else -> false
    }

    private fun literalToConstInstruction(
        dst: Int,
        lit: IpsccpLiteral,
        line: Int,
        pool: DynamoConstantPoolSession,
        regType: DynamoType
    ): DynamoInstruction? = when (lit) {
        is IpsccpLiteral.BoolLit -> pool.constBool(dst, lit.value, line)
        is IpsccpLiteral.I32Lit -> if (regType == DynamoType.I64) pool.constI64(dst, lit.value.toLong(), line) else pool.constI32(dst, lit.value, line)
        is IpsccpLiteral.I64Lit -> if (regType == DynamoType.I32) pool.constI32(dst, lit.value.toInt(), line) else pool.constI64(dst, lit.value, line)
        is IpsccpLiteral.F64Lit -> pool.constF64(dst, lit.value, line)
        is IpsccpLiteral.StrLit -> pool.constStr(dst, lit.value, line)
        is IpsccpLiteral.NullLit -> pool.constNull(dst, line)
        is IpsccpLiteral.BytesLit -> pool.constBytes(dst, lit.value, line)
        is IpsccpLiteral.RefTagLit -> null
    }

    private fun meet(a: IpsccpValue, b: IpsccpValue): IpsccpValue = meetLattice(a, b)

    private fun evalTypedOp(instr: DynamoInstruction, layout: FnRegLayout, multiState: Array<IpsccpValue>): IpsccpValue {
        val a = layout.readOrNull(instr.srcA, multiState)
        val b = layout.readOrNull(instr.srcB, multiState)
        if (a is IpsccpValue.Top || (instr.srcB >= 0 && b is IpsccpValue.Top)) {
            return IpsccpValue.Top
        }
        val la = (a as? IpsccpValue.Const)?.literal ?: return IpsccpValue.Overdefined
        val lb = if (instr.srcB >= 0) (b as? IpsccpValue.Const)?.literal ?: return IpsccpValue.Overdefined else null

        val aLong = asLongOrNull(la)
        val bLong = if (lb != null) asLongOrNull(lb) else null
        val aDouble = asDoubleOrNull(la)
        val bDouble = if (lb != null) asDoubleOrNull(lb) else null

        return when (instr.opcode) {
            DynamoOpcode.NEG_I64 -> if (aLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(-aLong)) else IpsccpValue.Overdefined
            DynamoOpcode.NEG_F64 -> if (aDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(-aDouble)) else IpsccpValue.Overdefined
            DynamoOpcode.CONV_I64_F64 -> if (aLong != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(aLong.toDouble())) else IpsccpValue.Overdefined
            DynamoOpcode.CONV_F64_I64 -> if (aDouble != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aDouble.toLong())) else IpsccpValue.Overdefined
            DynamoOpcode.CONV_I32_I64 -> if (aLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong.toInt().toLong())) else IpsccpValue.Overdefined
            DynamoOpcode.CONV_I64_I32 -> if (aLong != null) IpsccpValue.Const(IpsccpLiteral.I32Lit(aLong.toInt())) else IpsccpValue.Overdefined
            DynamoOpcode.ADD_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong + bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.SUB_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong - bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.MUL_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong * bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.DIV_I64 -> if (aLong != null && bLong != null && bLong != 0L) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong / bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.REM_I64 -> if (aLong != null && bLong != null && bLong != 0L) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong % bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.AND_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong and bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.OR_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong or bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.XOR_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong xor bLong)) else IpsccpValue.Overdefined
            DynamoOpcode.SHL_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong shl bLong.toInt())) else IpsccpValue.Overdefined
            DynamoOpcode.SHR_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong shr bLong.toInt())) else IpsccpValue.Overdefined
            DynamoOpcode.USHR_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(aLong ushr bLong.toInt())) else IpsccpValue.Overdefined
            DynamoOpcode.CMP_I64 -> if (aLong != null && bLong != null) IpsccpValue.Const(IpsccpLiteral.BoolLit(evalCmpLong(aLong, bLong, instr.predicate))) else IpsccpValue.Overdefined
            DynamoOpcode.ADD_F64 -> if (aDouble != null && bDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(aDouble + bDouble)) else IpsccpValue.Overdefined
            DynamoOpcode.SUB_F64 -> if (aDouble != null && bDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(aDouble - bDouble)) else IpsccpValue.Overdefined
            DynamoOpcode.MUL_F64 -> if (aDouble != null && bDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(aDouble * bDouble)) else IpsccpValue.Overdefined
            DynamoOpcode.DIV_F64 -> if (aDouble != null && bDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(aDouble / bDouble)) else IpsccpValue.Overdefined
            DynamoOpcode.REM_F64 -> if (aDouble != null && bDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(aDouble % bDouble)) else IpsccpValue.Overdefined
            DynamoOpcode.CMP_F64 -> if (aDouble != null && bDouble != null) IpsccpValue.Const(IpsccpLiteral.BoolLit(evalCmpDouble(aDouble, bDouble, instr.predicate))) else IpsccpValue.Overdefined
            else -> IpsccpValue.Overdefined
        }
    }

    private fun evalStrConcatN(instr: DynamoInstruction, layout: FnRegLayout, multiState: Array<IpsccpValue>): IpsccpValue {
        val sb = StringBuilder()
        for (reg in instr.argRegs) {
            when (val v = layout.readOrNull(reg, multiState)) {
                is IpsccpValue.Top -> return IpsccpValue.Top
                is IpsccpValue.Overdefined, null -> return IpsccpValue.Overdefined
                is IpsccpValue.Const -> {
                    val str = literalToStringOrNull(v.literal) ?: return IpsccpValue.Overdefined
                    sb.append(str)
                }
            }
        }
        return IpsccpValue.Const(IpsccpLiteral.StrLit(sb.toString()))
    }

    private fun evalDynConcat(instr: DynamoInstruction, layout: FnRegLayout, multiState: Array<IpsccpValue>): IpsccpValue {
        val a = layout.readOrNull(instr.srcA, multiState)
        val b = layout.readOrNull(instr.srcB, multiState)
        if (a is IpsccpValue.Top || b is IpsccpValue.Top) return IpsccpValue.Top
        val sa = (a as? IpsccpValue.Const)?.literal?.let(::literalToStringOrNull) ?: return IpsccpValue.Overdefined
        val sb = (b as? IpsccpValue.Const)?.literal?.let(::literalToStringOrNull) ?: return IpsccpValue.Overdefined
        return IpsccpValue.Const(IpsccpLiteral.StrLit(sa + sb))
    }

    private fun evalPureIntrinsic(
        name: String,
        argRegs: IntArray,
        layout: FnRegLayout,
        multiState: Array<IpsccpValue>
    ): IpsccpValue {
        if (!intrinsicRegistry.isPure(name)) return IpsccpValue.Overdefined
        val args = ArrayList<Any?>(argRegs.size)
        for (r in argRegs) {
            when (val v = layout.readOrNull(r, multiState)) {
                is IpsccpValue.Top -> return IpsccpValue.Top
                is IpsccpValue.Overdefined, null -> return IpsccpValue.Overdefined
                is IpsccpValue.Const -> {
                    val raw = literalToRawOrSentinel(v.literal)
                    if (raw === NON_SCALAR) return IpsccpValue.Overdefined
                    args.add(raw)
                }
            }
        }
        return when (val res = intrinsicRegistry.evaluate(name, args)) {
            is DynamoConstantEvalResult.Leave -> IpsccpValue.Overdefined
            is DynamoConstantEvalResult.Value -> rawToIpsccp(res.value)
        }
    }

    private fun rawToIpsccp(v: Any?): IpsccpValue = when {
        v == null -> IpsccpValue.Const(IpsccpLiteral.NullLit)
        v is Boolean -> IpsccpValue.Const(IpsccpLiteral.BoolLit(v))
        DynamoPlatformNumbers.isFloatingPoint(v) -> IpsccpValue.Const(IpsccpLiteral.F64Lit((v as Number).toDouble()))
        v is Int -> IpsccpValue.Const(IpsccpLiteral.I32Lit(v))
        v is Long -> IpsccpValue.Const(IpsccpLiteral.I64Lit(v))
        v is String -> IpsccpValue.Const(IpsccpLiteral.StrLit(v))
        v is ByteArray -> IpsccpValue.Const(IpsccpLiteral.BytesLit(v))
        else -> IpsccpValue.Overdefined
    }

    private fun literalToRawOrSentinel(lit: IpsccpLiteral): Any? = when (lit) {
        is IpsccpLiteral.BoolLit -> lit.value
        is IpsccpLiteral.I32Lit -> lit.value
        is IpsccpLiteral.I64Lit -> lit.value
        is IpsccpLiteral.F64Lit -> lit.value
        is IpsccpLiteral.StrLit -> lit.value
        is IpsccpLiteral.NullLit -> null
        is IpsccpLiteral.BytesLit -> lit.value
        is IpsccpLiteral.RefTagLit -> NON_SCALAR
    }

    private fun literalToStringOrNull(lit: IpsccpLiteral): String? = when (lit) {
        is IpsccpLiteral.StrLit -> lit.value
        is IpsccpLiteral.I32Lit -> lit.value.toString()
        is IpsccpLiteral.I64Lit -> lit.value.toString()
        is IpsccpLiteral.F64Lit -> lit.value.toString()
        is IpsccpLiteral.BoolLit -> lit.value.toString()
        is IpsccpLiteral.NullLit -> "null"
        is IpsccpLiteral.BytesLit, is IpsccpLiteral.RefTagLit -> null
    }

    private fun asLongOrNull(lit: IpsccpLiteral): Long? = when (lit) {
        is IpsccpLiteral.I32Lit -> lit.value.toLong()
        is IpsccpLiteral.I64Lit -> lit.value
        is IpsccpLiteral.BoolLit -> if (lit.value) 1L else 0L
        else -> null
    }

    private fun asDoubleOrNull(lit: IpsccpLiteral): Double? = when (lit) {
        is IpsccpLiteral.F64Lit -> lit.value
        is IpsccpLiteral.I32Lit -> lit.value.toDouble()
        is IpsccpLiteral.I64Lit -> lit.value.toDouble()
        else -> null
    }

    private fun truthinessOf(value: IpsccpValue?): Boolean? = when (val lit = (value as? IpsccpValue.Const)?.literal) {
        is IpsccpLiteral.BoolLit -> lit.value
        is IpsccpLiteral.I32Lit -> lit.value != 0
        is IpsccpLiteral.I64Lit -> lit.value != 0L
        is IpsccpLiteral.F64Lit -> lit.value != 0.0 && !lit.value.isNaN()
        is IpsccpLiteral.StrLit -> lit.value.isNotEmpty()
        is IpsccpLiteral.NullLit -> false
        is IpsccpLiteral.BytesLit -> true
        is IpsccpLiteral.RefTagLit -> true
        null -> null
    }

    private fun guardMatches(value: IpsccpValue?, typeArg: DynamoType?): Boolean? {
        if (typeArg == null || typeArg == DynamoType.Dynamic) return if (value is IpsccpValue.Const) true else null
        val lit = (value as? IpsccpValue.Const)?.literal ?: return null
        return when (typeArg) {
            is DynamoType.Nullable -> if (lit is IpsccpLiteral.NullLit) true else guardMatches(value, typeArg.inner)
            DynamoType.Bool -> lit is IpsccpLiteral.BoolLit
            DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> lit is IpsccpLiteral.I32Lit || lit is IpsccpLiteral.I64Lit
            DynamoType.I64 -> lit is IpsccpLiteral.I64Lit || lit is IpsccpLiteral.I32Lit
            DynamoType.F32, DynamoType.F64 -> lit is IpsccpLiteral.F64Lit
            DynamoType.Str -> lit is IpsccpLiteral.StrLit
            is DynamoType.Ref -> if (lit is IpsccpLiteral.RefTagLit && lit.fqn == typeArg.fqn) true else null
            is DynamoType.GenericRef -> if (lit is IpsccpLiteral.RefTagLit && lit.fqn == typeArg.fqn) true else null
            else -> null
        }
    }

    private fun normalizeForRegister(value: IpsccpValue, regType: DynamoType?): IpsccpValue {
        val lit = (value as? IpsccpValue.Const)?.literal ?: return value
        val nLong = asLongOrNull(lit)
        val nDouble = asDoubleOrNull(lit)
        return when (regType) {
            DynamoType.Bool -> if (nLong != null) IpsccpValue.Const(IpsccpLiteral.BoolLit(nLong != 0L)) else value
            DynamoType.I8 -> if (nLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(nLong.toByte().toLong())) else value
            DynamoType.U8 -> if (nLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(nLong and 0xFFL)) else value
            DynamoType.I16 -> if (nLong != null) IpsccpValue.Const(IpsccpLiteral.I64Lit(nLong.toShort().toLong())) else value
            DynamoType.I32 -> if (nLong != null) IpsccpValue.Const(IpsccpLiteral.I32Lit(nLong.toInt())) else value
            DynamoType.F32 -> if (nDouble != null) IpsccpValue.Const(IpsccpLiteral.F64Lit(nDouble.toFloat().toDouble())) else value
            else -> value
        }
    }

    private fun evalCmpLong(a: Long, b: Long, p: DynamoCmpPredicate): Boolean = when (p) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun evalCmpDouble(a: Double, b: Double, p: DynamoCmpPredicate): Boolean = when (p) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private companion object {
        private val NON_SCALAR = Any()
        private val EMPTY_IPSCCP_ARRAY = emptyArray<IpsccpValue>()
    }
}
