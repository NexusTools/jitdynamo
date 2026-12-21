package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType

private sealed class GvnExprKey {
    data class ConstIntKey(val opcode: DynamoOpcode, val value: Long) : GvnExprKey()
    data class ConstDoubleKey(val bits: Long) : GvnExprKey()
    data class ConstBoolKey(val value: Boolean) : GvnExprKey()
    data class ConstStrKey(val value: String) : GvnExprKey()
    data object ConstNullKey : GvnExprKey()
    data class ConstBytesKey(val constIndex: Int) : GvnExprKey()
    data class PoolLoadKey(val opcode: DynamoOpcode, val constIndex: Int) : GvnExprKey()
    data object LoadThisKey : GvnExprKey()
    data class UnaryKey(val opcode: DynamoOpcode, val vnA: Int) : GvnExprKey()
    data class BinaryKey(val opcode: DynamoOpcode, val vnA: Int, val vnB: Int, val pred: DynamoCmpPredicate = DynamoCmpPredicate.EQ) : GvnExprKey()
    data class GetStaticKey(val symbol: String, val epoch: Int) : GvnExprKey()
    data class GetFieldKey(val objVn: Int, val field: String, val epoch: Int) : GvnExprKey()
}

private data class GvnAvail(val reg: Int, val vn: Int, val regVnAtInsert: Int)

private data class TypedGvnKey(val key: GvnExprKey, val narrowDstType: DynamoType?)

private fun narrowGvnTag(type: DynamoType?): DynamoType? = when (type) {
    DynamoType.Bool,
    DynamoType.I8,
    DynamoType.U8,
    DynamoType.I16,
    DynamoType.I32,
    DynamoType.F32 -> type
    else -> null
}

/**
 * Dominator-tree scoped hash-consing Global Value Numbering (GVN) / Common Subexpression
 * Elimination (CSE) pass over pure operations, constant/regex/format loads, immutable/non-aliasing
 * `GET_STATIC`/`GET_FIELD` reads, plus integer power-of-2 strength reduction (`MUL_I64`, `DIV_I64`, `REM_I64`).
 */
class DynamoGvnCsePass {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache? = null
    ): Triple<DynamoModule, Int, Int> {
        val readonlyStatics = HashSet<String>()
        val readonlyFields = HashSet<String>()
        for (cls in module.collectAllClasses()) {
            for (sf in cls.staticFields) {
                if (DynamoModifier.READONLY in sf.modifiers || DynamoModifier.FINAL in sf.modifiers) {
                    readonlyStatics.add("${cls.qualifiedName}.${sf.name}")
                    readonlyStatics.add("${cls.name}.${sf.name}")
                    readonlyStatics.add(sf.name)
                }
            }
            for (f in cls.fields) {
                if (DynamoModifier.READONLY in f.modifiers || DynamoModifier.FINAL in f.modifiers) {
                    readonlyFields.add(f.name)
                }
            }
        }
        var totalGvn = 0
        var totalStrength = 0
        val updated = module.rewriteAllFunctions { fn ->
            val (nextFn, gvn, strength) = runTracked(fn, readonlyStatics, readonlyFields, analysisCache)
            totalGvn += gvn
            totalStrength += strength
            nextFn
        }
        return Triple(updated, totalGvn, totalStrength)
    }

    fun run(
        fn: DynamoFunctionDecl,
        readonlyStatics: Set<String> = emptySet(),
        readonlyFields: Set<String> = emptySet()
    ): DynamoFunctionDecl = runTracked(fn, readonlyStatics, readonlyFields, null).first

    private fun runTracked(
        fn: DynamoFunctionDecl,
        readonlyStatics: Set<String>,
        readonlyFields: Set<String>,
        analysisCache: FunctionAnalysisCache?
    ): Triple<DynamoFunctionDecl, Int, Int> {
        if (fn.blocks.isEmpty()) return Triple(fn, 0, 0)
        val (afterStrength, strengthCount) = applyStrengthReductionTracked(fn)
        val (afterGvn, gvnCount) = applyDominatorGvnCseTracked(afterStrength, readonlyStatics, readonlyFields, analysisCache)
        return Triple(afterGvn, gvnCount, strengthCount)
    }

    private fun applyStrengthReductionTracked(fn: DynamoFunctionDecl): Pair<DynamoFunctionDecl, Int> {
        val poolSession = DynamoConstantPoolSession(fn.constantPool)
        val regTypes = fn.registerTypes.toMutableList()
        var changed = false
        var reducedCount = 0

        fun allocI64(): Int {
            val r = regTypes.size
            regTypes.add(DynamoType.I64)
            return r
        }

        val newBlocks = fn.blocks.map { block ->
            val constLongs = HashMap<Int, Long>()
            val nonNegRegs = HashSet<Int>()
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

            for (instr in block.instructions) {
                var emitted = false
                if (instr.dst >= 0) {
                    when (instr.opcode) {
                        DynamoOpcode.MUL_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            val (xReg, pow2) = when {
                                cb != null && isPositivePowerOfTwo(cb) -> instr.srcA to cb
                                ca != null && isPositivePowerOfTwo(ca) -> instr.srcB to ca
                                else -> -1 to 0L
                            }
                            if (xReg >= 0) {
                                val shift = pow2.countTrailingZeroBits()
                                if (shift == 0) {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = xReg, line = instr.line))
                                } else {
                                    val kReg = allocI64()
                                    outInstrs.add(poolSession.constI64(kReg, shift.toLong(), instr.line))
                                    outInstrs.add(
                                        DynamoInstruction(
                                            DynamoOpcode.SHL_I64,
                                            dst = instr.dst,
                                            srcA = xReg,
                                            srcB = kReg,
                                            line = instr.line
                                        )
                                    )
                                }
                                emitted = true
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.DIV_I64 -> {
                            val cb = constLongs[instr.srcB]
                            if (cb != null && isPositivePowerOfTwo(cb)) {
                                val shift = cb.countTrailingZeroBits()
                                if (shift == 0) {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                } else if (instr.srcA in nonNegRegs) {
                                    val kReg = allocI64()
                                    outInstrs.add(poolSession.constI64(kReg, shift.toLong(), instr.line))
                                    outInstrs.add(
                                        DynamoInstruction(
                                            DynamoOpcode.SHR_I64,
                                            dst = instr.dst,
                                            srcA = instr.srcA,
                                            srcB = kReg,
                                            line = instr.line
                                        )
                                    )
                                } else {
                                    emitSignedPow2Div(instr.dst, instr.srcA, shift, instr.line, outInstrs, poolSession, ::allocI64)
                                }
                                emitted = true
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.REM_I64 -> {
                            val cb = constLongs[instr.srcB]
                            if (cb != null && isPositivePowerOfTwo(cb)) {
                                val shift = cb.countTrailingZeroBits()
                                if (shift == 0) {
                                    outInstrs.add(poolSession.constI64(instr.dst, 0L, instr.line))
                                } else if (instr.srcA in nonNegRegs) {
                                    val maskReg = allocI64()
                                    outInstrs.add(poolSession.constI64(maskReg, cb - 1L, instr.line))
                                    outInstrs.add(
                                        DynamoInstruction(
                                            DynamoOpcode.AND_I64,
                                            dst = instr.dst,
                                            srcA = instr.srcA,
                                            srcB = maskReg,
                                            line = instr.line
                                        )
                                    )
                                } else {
                                    val qReg = allocI64()
                                    emitSignedPow2Div(qReg, instr.srcA, shift, instr.line, outInstrs, poolSession, ::allocI64)
                                    val kReg = allocI64()
                                    val pReg = allocI64()
                                    outInstrs.add(poolSession.constI64(kReg, shift.toLong(), instr.line))
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.SHL_I64, dst = pReg, srcA = qReg, srcB = kReg, line = instr.line))
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.SUB_I64, dst = instr.dst, srcA = instr.srcA, srcB = pReg, line = instr.line))
                                }
                                emitted = true
                                changed = true
                                reducedCount++
                            }
                        }
                        else -> Unit
                    }
                }

                if (!emitted) {
                    outInstrs.add(instr)
                }

                if (instr.dst >= 0) {
                    constLongs.remove(instr.dst)
                    nonNegRegs.remove(instr.dst)
                    when (instr.opcode) {
                        DynamoOpcode.CONST_I32 -> {
                            val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt().toLong()
                            constLongs[instr.dst] = v
                            if (v >= 0L) nonNegRegs.add(instr.dst)
                        }
                        DynamoOpcode.CONST_I64 -> {
                            val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                            constLongs[instr.dst] = v
                            if (v >= 0L) nonNegRegs.add(instr.dst)
                        }
                        DynamoOpcode.MOVE -> {
                            constLongs[instr.srcA]?.let { constLongs[instr.dst] = it }
                            if (instr.srcA in nonNegRegs) nonNegRegs.add(instr.dst)
                        }
                        DynamoOpcode.AND_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            if ((ca != null && ca >= 0L) || (cb != null && cb >= 0L) ||
                                (instr.srcA in nonNegRegs && instr.srcB in nonNegRegs)
                            ) {
                                nonNegRegs.add(instr.dst)
                            }
                        }
                        DynamoOpcode.USHR_I64 -> {
                            val shift = constLongs[instr.srcB]
                            if ((shift != null && (shift and 63L) > 0L) || instr.srcA in nonNegRegs) {
                                nonNegRegs.add(instr.dst)
                            }
                        }
                        else -> Unit
                    }
                }
            }
            block.copy(instructions = outInstrs)
        }

        return if (!changed) {
            fn to 0
        } else {
            fn.copy(
                blocks = newBlocks,
                registerCount = regTypes.size,
                registerTypes = regTypes,
                constantPool = poolSession.build()
            ) to reducedCount
        }
    }

    private fun emitSignedPow2Div(
        dst: Int,
        xReg: Int,
        shift: Int,
        line: Int,
        outInstrs: MutableList<DynamoInstruction>,
        poolSession: DynamoConstantPoolSession,
        allocI64: () -> Int
    ) {
        val c63 = allocI64()
        val signMask = allocI64()
        val cBiasShift = allocI64()
        val bias = allocI64()
        val adjusted = allocI64()
        val cShift = allocI64()
        outInstrs.add(poolSession.constI64(c63, 63L, line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.SHR_I64, dst = signMask, srcA = xReg, srcB = c63, line = line))
        outInstrs.add(poolSession.constI64(cBiasShift, (64 - shift).toLong(), line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.USHR_I64, dst = bias, srcA = signMask, srcB = cBiasShift, line = line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.ADD_I64, dst = adjusted, srcA = xReg, srcB = bias, line = line))
        outInstrs.add(poolSession.constI64(cShift, shift.toLong(), line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.SHR_I64, dst = dst, srcA = adjusted, srcB = cShift, line = line))
    }

    private fun isPositivePowerOfTwo(v: Long): Boolean = v > 0L && (v and (v - 1L)) == 0L

    private fun applyDominatorGvnCseTracked(
        fn: DynamoFunctionDecl,
        readonlyStatics: Set<String>,
        readonlyFields: Set<String>,
        analysisCache: FunctionAnalysisCache?
    ): Pair<DynamoFunctionDecl, Int> {
        val dom = analysisCache?.domTree(fn) ?: DynamoCfgDomTree(fn)
        val outBlocks = fn.blocks.toMutableList()
        var nextVn = 1
        var changed = false
        var gvnMovesEmitted = 0

        // Precompute per-block writes and memory side effects for sound join-point invalidation.
        val blockWrittenRegs = Array(fn.blocks.size) { b ->
            val set = HashSet<Int>()
            for (ins in fn.blocks[b].instructions) {
                if (ins.dst >= 0) set.add(ins.dst)
            }
            for (r in fn.tryRegions) {
                if (r.catchBlock == b && r.catchReg >= 0) set.add(r.catchReg)
            }
            set
        }
        val blockClobbersStatic = BooleanArray(fn.blocks.size)
        val blockClobbersFields = BooleanArray(fn.blocks.size)
        for (b in fn.blocks.indices) {
            for (ins in fn.blocks[b].instructions) {
                when (ins.opcode) {
                    DynamoOpcode.SET_STATIC, DynamoOpcode.STORE_ENV, DynamoOpcode.DEFINE_ENV,
                    DynamoOpcode.CALL_DIRECT, DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC,
                    DynamoOpcode.CALL_DYNAMIC, DynamoOpcode.CONSTRUCT, DynamoOpcode.NEW_INSTANCE,
                    DynamoOpcode.AWAIT, DynamoOpcode.YIELD -> {
                        blockClobbersStatic[b] = true
                        blockClobbersFields[b] = true
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC, DynamoOpcode.DELETE_PROP -> {
                        blockClobbersFields[b] = true
                    }
                    else -> Unit
                }
            }
        }
        val catchOrFinallyRegionsByBlock = HashMap<Int, ArrayList<DynamoTryRegion>>()
        for (region in fn.tryRegions) {
            if (region.catchBlock in fn.blocks.indices) {
                catchOrFinallyRegionsByBlock.getOrPut(region.catchBlock) { ArrayList(1) }.add(region)
            }
            if (region.finallyBlock in fn.blocks.indices && region.finallyBlock != region.catchBlock) {
                catchOrFinallyRegionsByBlock.getOrPut(region.finallyBlock) { ArrayList(1) }.add(region)
            }
        }

        fun isExceptionalDomChild(parentBlock: Int, childBlock: Int): Boolean {
            val regions = catchOrFinallyRegionsByBlock[childBlock] ?: return false
            for (r in regions) {
                if (parentBlock in r.tryStartBlock..r.tryEndBlock) return true
                if (childBlock == r.finallyBlock && parentBlock == r.catchBlock && r.catchBlock >= 0) return true
            }
            return false
        }

        fun collectInterveningRegion(b: Int, idomB: Int): Set<Int> {
            val region = HashSet<Int>()
            val queue = ArrayDeque<Int>()
            for (p in dom.preds[b]) {
                if (p != idomB && dom.reachable[p] && region.add(p)) {
                    queue.addLast(p)
                }
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (p in dom.preds[cur]) {
                    if (p != idomB && dom.reachable[p] && region.add(p)) {
                        queue.addLast(p)
                    }
                }
            }
            return region
        }

        val regVn = IntArray(fn.registerCount) { nextVn++ }
        val exprMap = HashMap<TypedGvnKey, GvnAvail>()
        val fieldEpochs = HashMap<String, Int>()
        val vnUndoReg = ArrayList<Int>(256)
        val vnUndoVal = ArrayList<Int>(256)
        val exprUndoKey = ArrayList<TypedGvnKey>(256)
        val exprUndoVal = ArrayList<GvnAvail?>(256)
        val fieldUndoKey = ArrayList<String>(64)
        val fieldUndoVal = ArrayList<Int?>(64)

        fun setRegVn(r: Int, v: Int) {
            if (r !in regVn.indices) return
            val prev = regVn[r]
            if (prev != v) {
                vnUndoReg.add(r)
                vnUndoVal.add(prev)
                regVn[r] = v
            }
        }

        fun putExpr(k: TypedGvnKey, v: GvnAvail) {
            val prev = exprMap.put(k, v)
            exprUndoKey.add(k)
            exprUndoVal.add(prev)
        }

        fun bumpFieldEpoch(sym: String) {
            val prev = fieldEpochs[sym]
            fieldEpochs[sym] = (prev ?: 0) + 1
            fieldUndoKey.add(sym)
            fieldUndoVal.add(prev)
        }

        fun unwind(vnMark: Int, exprMark: Int, fieldMark: Int) {
            while (vnUndoReg.size > vnMark) {
                val r = vnUndoReg.removeAt(vnUndoReg.lastIndex)
                val v = vnUndoVal.removeAt(vnUndoVal.lastIndex)
                regVn[r] = v
            }
            while (exprUndoKey.size > exprMark) {
                val k = exprUndoKey.removeAt(exprUndoKey.lastIndex)
                val prev = exprUndoVal.removeAt(exprUndoVal.lastIndex)
                if (prev == null) exprMap.remove(k) else exprMap[k] = prev
            }
            while (fieldUndoKey.size > fieldMark) {
                val k = fieldUndoKey.removeAt(fieldUndoKey.lastIndex)
                val prev = fieldUndoVal.removeAt(fieldUndoVal.lastIndex)
                if (prev == null) fieldEpochs.remove(k) else fieldEpochs[k] = prev
            }
        }

        fun visit(
            b: Int,
            inStaticEpoch: Int,
            inWildcardFieldEpoch: Int
        ) {
            val vnMark = vnUndoReg.size
            val exprMark = exprUndoKey.size
            val fieldMark = fieldUndoKey.size
            var staticEpoch = inStaticEpoch
            var wildcardFieldEpoch = inWildcardFieldEpoch

            // At join points / loop headers or exception handler entries, invalidate any register/epoch clobbered along intervening or protected paths.
            var clobbered: HashSet<Int>? = null
            if (b != 0 && dom.preds[b].size > 1) {
                val idomB = dom.idom[b]
                val intervening = collectInterveningRegion(b, idomB)
                val isLoopHeader = dom.preds[b].any { dom.dominates(b, it) }
                val toCheck = if (isLoopHeader) intervening + b else intervening
                val set = HashSet<Int>()
                for (x in toCheck) {
                    set.addAll(blockWrittenRegs[x])
                    if (blockClobbersStatic[x]) staticEpoch++
                    if (blockClobbersFields[x]) wildcardFieldEpoch++
                }
                clobbered = set
            }
            val handlerRegions = catchOrFinallyRegionsByBlock[b]
            if (handlerRegions != null) {
                val set = clobbered ?: HashSet<Int>().also { clobbered = it }
                for (region in handlerRegions) {
                    val startB = region.tryStartBlock.coerceAtLeast(0)
                    val endB = region.tryEndBlock.coerceAtMost(fn.blocks.lastIndex)
                    for (x in startB..endB) {
                        set.addAll(blockWrittenRegs[x])
                        if (blockClobbersStatic[x]) staticEpoch++
                        if (blockClobbersFields[x]) wildcardFieldEpoch++
                    }
                    if (b == region.finallyBlock && region.catchBlock in fn.blocks.indices) {
                        val cx = region.catchBlock
                        set.addAll(blockWrittenRegs[cx])
                        if (blockClobbersStatic[cx]) staticEpoch++
                        if (blockClobbersFields[cx]) wildcardFieldEpoch++
                    }
                }
            }
            val allClobbered = clobbered
            if (allClobbered != null && allClobbered.isNotEmpty()) {
                for (r in allClobbered) {
                    if (r in regVn.indices) setRegVn(r, nextVn++)
                }
            }
            for (region in fn.tryRegions) {
                if (region.catchBlock == b && region.catchReg in regVn.indices) {
                    setRegVn(region.catchReg, nextVn++)
                }
            }

            // Visit exceptional dominator children against b's exact entry state (zero snapshot copies).
            val children = dom.domChildren[b]
            for (ci in 0 until children.size) {
                val child = children[ci]
                if (isExceptionalDomChild(b, child)) {
                    visit(child, staticEpoch, wildcardFieldEpoch)
                }
            }

            // Local block constants only CSE within the same block to avoid extending cheap immediate lifetimes across blocks.
            val localConstMap = HashMap<TypedGvnKey, GvnAvail>()

            val block = fn.blocks[b]
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)
            var blockChanged = false

            for (instr in block.instructions) {
                // Update memory epochs on writes/calls.
                when (instr.opcode) {
                    DynamoOpcode.SET_STATIC -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym == null || sym !in readonlyStatics) staticEpoch++
                    }
                    DynamoOpcode.STORE_ENV, DynamoOpcode.DEFINE_ENV,
                    DynamoOpcode.CALL_DIRECT, DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC,
                    DynamoOpcode.CALL_DYNAMIC, DynamoOpcode.CONSTRUCT, DynamoOpcode.NEW_INSTANCE,
                    DynamoOpcode.AWAIT, DynamoOpcode.YIELD -> {
                        staticEpoch++
                        wildcardFieldEpoch++
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC, DynamoOpcode.DELETE_PROP -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym != null) {
                            bumpFieldEpoch(sym)
                        } else {
                            wildcardFieldEpoch++
                        }
                    }
                    else -> Unit
                }

                if (instr.dst >= 0 && instr.opcode == DynamoOpcode.MOVE && instr.srcA in regVn.indices) {
                    outInstrs.add(instr)
                    val dstNarrow = narrowGvnTag(fn.registerTypes.getOrNull(instr.dst))
                    val srcType = fn.registerTypes.getOrNull(instr.srcA)
                    val next = if (dstNarrow == null || dstNarrow == srcType) {
                        regVn[instr.srcA]
                    } else {
                        nextVn++
                    }
                    setRegVn(instr.dst, next)
                    continue
                }

                val baseKey = buildExprKey(
                    fn = fn,
                    instr = instr,
                    regVn = regVn,
                    staticEpoch = staticEpoch,
                    fieldEpochs = fieldEpochs,
                    wildcardFieldEpoch = wildcardFieldEpoch,
                    readonlyStatics = readonlyStatics,
                    readonlyFields = readonlyFields
                )
                val typedKey = if (baseKey != null && instr.dst >= 0) {
                    TypedGvnKey(baseKey, narrowGvnTag(fn.registerTypes.getOrNull(instr.dst)))
                } else {
                    null
                }

                val isLocalOnlyConst = baseKey is GvnExprKey.ConstIntKey || baseKey is GvnExprKey.ConstDoubleKey || baseKey is GvnExprKey.ConstBoolKey

                if (typedKey != null && instr.dst >= 0) {
                    val avail = if (isLocalOnlyConst) localConstMap[typedKey] else exprMap[typedKey]
                    if (avail != null && avail.reg in regVn.indices && regVn[avail.reg] == avail.vn && regVn[avail.reg] == avail.regVnAtInsert) {
                        if (avail.reg == instr.dst) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.NOP, line = instr.line))
                        } else {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = avail.reg, line = instr.line))
                            gvnMovesEmitted++
                        }
                        setRegVn(instr.dst, avail.vn)
                        changed = true
                        blockChanged = true
                        continue
                    }
                }

                outInstrs.add(instr)
                if (instr.dst in regVn.indices) {
                    val freshVn = nextVn++
                    setRegVn(instr.dst, freshVn)
                    if (typedKey != null) {
                        val avail = GvnAvail(instr.dst, freshVn, freshVn)
                        if (isLocalOnlyConst) {
                            localConstMap[typedKey] = avail
                        } else {
                            putExpr(typedKey, avail)
                        }
                    }
                }
            }

            outBlocks[b] = if (blockChanged) block.copy(instructions = outInstrs) else block
            for (ci in 0 until children.size) {
                val child = children[ci]
                if (!isExceptionalDomChild(b, child)) {
                    visit(child, staticEpoch, wildcardFieldEpoch)
                }
            }
            unwind(vnMark, exprMark, fieldMark)
        }

        if (dom.reachable.isNotEmpty() && dom.reachable[0]) {
            visit(0, 0, 0)
        }

        return if (!changed) fn to 0 else fn.copy(blocks = outBlocks) to gvnMovesEmitted
    }

    private fun buildExprKey(
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        regVn: IntArray,
        staticEpoch: Int,
        fieldEpochs: Map<String, Int>,
        wildcardFieldEpoch: Int,
        readonlyStatics: Set<String>,
        readonlyFields: Set<String>
    ): GvnExprKey? = when (instr.opcode) {
        DynamoOpcode.CONST_I32 -> {
            val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt().toLong()
            GvnExprKey.ConstIntKey(DynamoOpcode.CONST_I32, v)
        }
        DynamoOpcode.CONST_I64 -> {
            val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
            GvnExprKey.ConstIntKey(DynamoOpcode.CONST_I64, v)
        }
        DynamoOpcode.CONST_F64 -> {
            val v = if (instr.constIndex >= 0) fn.constantPool.doubles.getOrNull(instr.constIndex) ?: instr.immDouble else instr.immDouble
            GvnExprKey.ConstDoubleKey(v.toRawBits())
        }
        DynamoOpcode.CONST_BOOL -> GvnExprKey.ConstBoolKey(instr.immBool)
        DynamoOpcode.CONST_STR -> {
            val s = fn.constantPool.strings.getOrNull(instr.constIndex) ?: return null
            GvnExprKey.ConstStrKey(s)
        }
        DynamoOpcode.CONST_NULL -> GvnExprKey.ConstNullKey
        DynamoOpcode.CONST_BYTES -> GvnExprKey.ConstBytesKey(instr.constIndex)
        DynamoOpcode.LOAD_PRECOMPILED_REGEX, DynamoOpcode.LOAD_FORMAT_TEMPLATE, DynamoOpcode.LOAD_PRECOMPILED_OBJECT ->
            GvnExprKey.PoolLoadKey(instr.opcode, instr.constIndex)
        DynamoOpcode.LOAD_THIS -> GvnExprKey.LoadThisKey
        DynamoOpcode.NEG_I64, DynamoOpcode.NEG_F64,
        DynamoOpcode.CONV_I64_F64, DynamoOpcode.CONV_F64_I64,
        DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            GvnExprKey.UnaryKey(instr.opcode, va)
        }
        DynamoOpcode.ADD_I64, DynamoOpcode.MUL_I64,
        DynamoOpcode.AND_I64, DynamoOpcode.OR_I64, DynamoOpcode.XOR_I64,
        DynamoOpcode.ADD_F64, DynamoOpcode.MUL_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            if (va <= vb) GvnExprKey.BinaryKey(instr.opcode, va, vb) else GvnExprKey.BinaryKey(instr.opcode, vb, va)
        }
        DynamoOpcode.SUB_I64, DynamoOpcode.SHL_I64, DynamoOpcode.SHR_I64, DynamoOpcode.USHR_I64,
        DynamoOpcode.SUB_F64, DynamoOpcode.DIV_F64, DynamoOpcode.REM_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            GvnExprKey.BinaryKey(instr.opcode, va, vb)
        }
        DynamoOpcode.CMP_I64, DynamoOpcode.CMP_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            if ((instr.predicate == DynamoCmpPredicate.EQ || instr.predicate == DynamoCmpPredicate.NE) && va > vb) {
                GvnExprKey.BinaryKey(instr.opcode, vb, va, instr.predicate)
            } else {
                GvnExprKey.BinaryKey(instr.opcode, va, vb, instr.predicate)
            }
        }
        DynamoOpcode.GET_STATIC -> {
            val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: return null
            val epoch = if (sym in readonlyStatics) -1 else staticEpoch
            GvnExprKey.GetStaticKey(sym, epoch)
        }
        DynamoOpcode.GET_FIELD -> {
            val objVn = regVn.getOrNull(instr.srcA) ?: return null
            val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: return null
            val epoch = if (sym in readonlyFields) -1 else wildcardFieldEpoch * 10007 + (fieldEpochs[sym] ?: 0)
            GvnExprKey.GetFieldKey(objVn, sym, epoch)
        }
        else -> null
    }
}
