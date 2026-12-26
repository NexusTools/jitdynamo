package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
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
    data class TernaryKey(val opcode: DynamoOpcode, val vnA: Int, val vnB: Int, val vnC: Int) : GvnExprKey()
    data class MemLoadKey(val opcode: DynamoOpcode, val baseVn: Int, val idxVn: Int, val flags: Long, val epoch: Int) : GvnExprKey()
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

        fun allocI32(): Int {
            val r = regTypes.size
            regTypes.add(DynamoType.I32)
            return r
        }

        fun canElideToMove(dst: Int, src: Int): Boolean {
            if (src < 0) return false
            val dstType = regTypes.getOrNull(dst)
            return dstType != DynamoType.Dynamic || regTypes.getOrNull(src) == dstType
        }

        val newBlocks = fn.blocks.map { block ->
            val constLongs = HashMap<Int, Long>()
            val nonNegRegs = HashSet<Int>()
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

            for (instr in block.instructions) {
                var emitted = false
                if (instr.dst >= 0) {
                    when (instr.opcode) {
                        DynamoOpcode.ADD_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            when {
                                cb == 0L && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == 0L && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.SUB_I64 -> {
                            val cb = constLongs[instr.srcB]
                            when {
                                cb == 0L && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && instr.srcA >= 0 -> {
                                    outInstrs.add(poolSession.constI64(instr.dst, 0L, instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.MUL_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            if (ca == 0L || cb == 0L) {
                                outInstrs.add(poolSession.constI64(instr.dst, 0L, instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            } else if (cb == 1L && canElideToMove(instr.dst, instr.srcA)) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            } else if (ca == 1L && canElideToMove(instr.dst, instr.srcB)) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            } else {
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
                        DynamoOpcode.ADD_I32 -> {
                            val ca = constLongs[instr.srcA]?.toInt()
                            val cb = constLongs[instr.srcB]?.toInt()
                            when {
                                cb == 0 && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == 0 && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.SUB_I32 -> {
                            val cb = constLongs[instr.srcB]?.toInt()
                            when {
                                cb == 0 && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && instr.srcA >= 0 -> {
                                    outInstrs.add(poolSession.constI32(instr.dst, 0, instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.MUL_I32 -> {
                            val ca = constLongs[instr.srcA]?.toInt()
                            val cb = constLongs[instr.srcB]?.toInt()
                            if (ca == 0 || cb == 0) {
                                outInstrs.add(poolSession.constI32(instr.dst, 0, instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            } else if (cb == 1 && canElideToMove(instr.dst, instr.srcA)) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            } else if (ca == 1 && canElideToMove(instr.dst, instr.srcB)) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            } else {
                                val (xReg, pow2) = when {
                                    cb != null && cb > 0 && isPositivePowerOfTwo(cb.toLong()) -> instr.srcA to cb
                                    ca != null && ca > 0 && isPositivePowerOfTwo(ca.toLong()) -> instr.srcB to ca
                                    else -> -1 to 0
                                }
                                if (xReg >= 0) {
                                    val shift = pow2.countTrailingZeroBits()
                                    if (shift == 0 && canElideToMove(instr.dst, xReg)) {
                                        outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = xReg, line = instr.line))
                                        emitted = true
                                        changed = true
                                        reducedCount++
                                    } else if (shift > 0) {
                                        val kReg = allocI32()
                                        outInstrs.add(poolSession.constI32(kReg, shift, instr.line))
                                        outInstrs.add(
                                            DynamoInstruction(
                                                DynamoOpcode.SHL_I32,
                                                dst = instr.dst,
                                                srcA = xReg,
                                                srcB = kReg,
                                                line = instr.line
                                            )
                                        )
                                        emitted = true
                                        changed = true
                                        reducedCount++
                                    }
                                }
                            }
                        }
                        DynamoOpcode.DIV_I32 -> {
                            val cb = constLongs[instr.srcB]?.toInt()
                            if (cb != null && cb > 0 && isPositivePowerOfTwo(cb.toLong())) {
                                val shift = cb.countTrailingZeroBits()
                                if (shift == 0 && canElideToMove(instr.dst, instr.srcA)) {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                    changed = true
                                    reducedCount++
                                } else if (shift > 0) {
                                    if (instr.srcA in nonNegRegs) {
                                        val kReg = allocI32()
                                        outInstrs.add(poolSession.constI32(kReg, shift, instr.line))
                                        outInstrs.add(
                                            DynamoInstruction(
                                                DynamoOpcode.SHR_I32,
                                                dst = instr.dst,
                                                srcA = instr.srcA,
                                                srcB = kReg,
                                                line = instr.line
                                            )
                                        )
                                    } else {
                                        emitSignedPow2DivI32(instr.dst, instr.srcA, shift, instr.line, outInstrs, poolSession, ::allocI32)
                                    }
                                    emitted = true
                                    changed = true
                                    reducedCount++
                                }
                            }
                        }
                        DynamoOpcode.REM_I32 -> {
                            val cb = constLongs[instr.srcB]?.toInt()
                            if (cb != null && cb > 0 && isPositivePowerOfTwo(cb.toLong())) {
                                val shift = cb.countTrailingZeroBits()
                                if (shift == 0) {
                                    outInstrs.add(poolSession.constI32(instr.dst, 0, instr.line))
                                } else if (instr.srcA in nonNegRegs) {
                                    val maskReg = allocI32()
                                    outInstrs.add(poolSession.constI32(maskReg, cb - 1, instr.line))
                                    outInstrs.add(
                                        DynamoInstruction(
                                            DynamoOpcode.AND_I32,
                                            dst = instr.dst,
                                            srcA = instr.srcA,
                                            srcB = maskReg,
                                            line = instr.line
                                        )
                                    )
                                } else {
                                    val qReg = allocI32()
                                    emitSignedPow2DivI32(qReg, instr.srcA, shift, instr.line, outInstrs, poolSession, ::allocI32)
                                    val kReg = allocI32()
                                    val pReg = allocI32()
                                    outInstrs.add(poolSession.constI32(kReg, shift, instr.line))
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.SHL_I32, dst = pReg, srcA = qReg, srcB = kReg, line = instr.line))
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.SUB_I32, dst = instr.dst, srcA = instr.srcA, srcB = pReg, line = instr.line))
                                }
                                emitted = true
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.AND_I32 -> {
                            val ca = constLongs[instr.srcA]?.toInt()
                            val cb = constLongs[instr.srcB]?.toInt()
                            when {
                                ca == 0 || cb == 0 -> {
                                    outInstrs.add(poolSession.constI32(instr.dst, 0, instr.line))
                                    emitted = true
                                }
                                cb == -1 && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == -1 && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.OR_I32 -> {
                            val ca = constLongs[instr.srcA]?.toInt()
                            val cb = constLongs[instr.srcB]?.toInt()
                            when {
                                ca == -1 || cb == -1 -> {
                                    outInstrs.add(poolSession.constI32(instr.dst, -1, instr.line))
                                    emitted = true
                                }
                                cb == 0 && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == 0 && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.XOR_I32 -> {
                            val ca = constLongs[instr.srcA]?.toInt()
                            val cb = constLongs[instr.srcB]?.toInt()
                            when {
                                cb == 0 && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == 0 && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && instr.srcA >= 0 -> {
                                    outInstrs.add(poolSession.constI32(instr.dst, 0, instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.AND_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            when {
                                ca == 0L || cb == 0L -> {
                                    outInstrs.add(poolSession.constI64(instr.dst, 0L, instr.line))
                                    emitted = true
                                }
                                cb == -1L && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == -1L && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.OR_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            when {
                                ca == -1L || cb == -1L -> {
                                    outInstrs.add(poolSession.constI64(instr.dst, -1L, instr.line))
                                    emitted = true
                                }
                                cb == 0L && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == 0L && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.XOR_I64 -> {
                            val ca = constLongs[instr.srcA]
                            val cb = constLongs[instr.srcB]
                            when {
                                cb == 0L && canElideToMove(instr.dst, instr.srcA) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                    emitted = true
                                }
                                ca == 0L && canElideToMove(instr.dst, instr.srcB) -> {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcB, line = instr.line))
                                    emitted = true
                                }
                                instr.srcA == instr.srcB && instr.srcA >= 0 -> {
                                    outInstrs.add(poolSession.constI64(instr.dst, 0L, instr.line))
                                    emitted = true
                                }
                            }
                            if (emitted) {
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.SHL_I32, DynamoOpcode.SHR_I32, DynamoOpcode.USHR_I32 -> {
                            val cb = constLongs[instr.srcB]
                            if (cb != null && (cb.toInt() and 31) == 0 && canElideToMove(instr.dst, instr.srcA)) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                emitted = true
                                changed = true
                                reducedCount++
                            }
                        }
                        DynamoOpcode.SHL_I64, DynamoOpcode.SHR_I64, DynamoOpcode.USHR_I64 -> {
                            val cb = constLongs[instr.srcB]
                            if (cb != null && (cb and 63L) == 0L && canElideToMove(instr.dst, instr.srcA)) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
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
                        DynamoOpcode.AND_I32 -> {
                            val ca = constLongs[instr.srcA]?.toInt()
                            val cb = constLongs[instr.srcB]?.toInt()
                            if ((ca != null && ca >= 0) || (cb != null && cb >= 0) ||
                                (instr.srcA in nonNegRegs && instr.srcB in nonNegRegs)
                            ) {
                                nonNegRegs.add(instr.dst)
                            }
                        }
                        DynamoOpcode.USHR_I32 -> {
                            val shift = constLongs[instr.srcB]?.toInt()
                            if ((shift != null && (shift and 31) > 0) || instr.srcA in nonNegRegs) {
                                nonNegRegs.add(instr.dst)
                            }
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

    private fun emitSignedPow2DivI32(
        dst: Int,
        xReg: Int,
        shift: Int,
        line: Int,
        outInstrs: MutableList<DynamoInstruction>,
        poolSession: DynamoConstantPoolSession,
        allocI32: () -> Int
    ) {
        val c31 = allocI32()
        val signMask = allocI32()
        val cBiasShift = allocI32()
        val bias = allocI32()
        val adjusted = allocI32()
        val cShift = allocI32()
        outInstrs.add(poolSession.constI32(c31, 31, line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.SHR_I32, dst = signMask, srcA = xReg, srcB = c31, line = line))
        outInstrs.add(poolSession.constI32(cBiasShift, 32 - shift, line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.USHR_I32, dst = bias, srcA = signMask, srcB = cBiasShift, line = line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.ADD_I32, dst = adjusted, srcA = xReg, srcB = bias, line = line))
        outInstrs.add(poolSession.constI32(cShift, shift, line))
        outInstrs.add(DynamoInstruction(DynamoOpcode.SHR_I32, dst = dst, srcA = adjusted, srcB = cShift, line = line))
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
        val blockClobbersMem = BooleanArray(fn.blocks.size)
        for (b in fn.blocks.indices) {
            for (ins in fn.blocks[b].instructions) {
                when (ins.opcode) {
                    DynamoOpcode.SET_STATIC, DynamoOpcode.STORE_ENV, DynamoOpcode.DEFINE_ENV,
                    DynamoOpcode.CALL_DIRECT, DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC,
                    DynamoOpcode.CALL_DYNAMIC, DynamoOpcode.CONSTRUCT, DynamoOpcode.NEW_INSTANCE,
                    DynamoOpcode.HOST_SYSCALL, DynamoOpcode.AWAIT, DynamoOpcode.YIELD -> {
                        blockClobbersStatic[b] = true
                        blockClobbersFields[b] = true
                        blockClobbersMem[b] = true
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC, DynamoOpcode.DELETE_PROP -> {
                        blockClobbersFields[b] = true
                    }
                    DynamoOpcode.MEM_STORE_F64, DynamoOpcode.MEM_STORE_I32,
                    DynamoOpcode.MEM_STORE_I64, DynamoOpcode.MEM_STORE_U8,
                    DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL -> {
                        blockClobbersMem[b] = true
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

        val blockCount = fn.blocks.size
        val regCount = fn.registerCount
        fun isExceptionalDomChild(parentBlock: Int, childBlock: Int): Boolean {
            val regions = catchOrFinallyRegionsByBlock[childBlock] ?: return false
            for (r in regions) {
                if (parentBlock in r.tryStartBlock..r.tryEndBlock) return true
                if (childBlock == r.finallyBlock && parentBlock == r.catchBlock && r.catchBlock >= 0) return true
            }
            return false
        }
        val regVn = IntArray(regCount) { nextVn++ }
        val exprMap = HashMap<TypedGvnKey, GvnAvail>()
        val fieldEpochs = HashMap<String, Int>(4)
        val memRegionEpochs = HashMap<Long, Int>(4)

        // Scoped undo trails so dominator tree children mutate state in O(1) without cloning maps/arrays.
        var undoRegIdx = IntArray(maxOf(64, regCount * 2))
        var undoRegOld = IntArray(undoRegIdx.size)
        var undoRegSize = 0
        fun setRegVn(r: Int, newVn: Int) {
            if (undoRegSize == undoRegIdx.size) {
                val newCap = undoRegIdx.size * 2
                undoRegIdx = undoRegIdx.copyOf(newCap)
                undoRegOld = undoRegOld.copyOf(newCap)
            }
            undoRegIdx[undoRegSize] = r
            undoRegOld[undoRegSize] = regVn[r]
            undoRegSize++
            regVn[r] = newVn
        }
        fun unwindRegVn(mark: Int) {
            while (undoRegSize > mark) {
                undoRegSize--
                regVn[undoRegIdx[undoRegSize]] = undoRegOld[undoRegSize]
            }
        }

        val undoExprKeys = ArrayList<TypedGvnKey>(64)
        val undoExprOld = ArrayList<GvnAvail?>(64)
        fun putExpr(key: TypedGvnKey, avail: GvnAvail) {
            undoExprKeys.add(key)
            undoExprOld.add(exprMap.put(key, avail))
        }
        fun unwindExpr(mark: Int) {
            while (undoExprKeys.size > mark) {
                val idx = undoExprKeys.lastIndex
                val key = undoExprKeys.removeAt(idx)
                val prev = undoExprOld.removeAt(idx)
                if (prev == null) {
                    exprMap.remove(key)
                } else {
                    exprMap[key] = prev
                }
            }
        }

        val undoFieldKeys = ArrayList<String>(8)
        val undoFieldOld = ArrayList<Int>(8)
        fun bumpFieldEpoch(sym: String) {
            val prev = fieldEpochs[sym] ?: -1
            undoFieldKeys.add(sym)
            undoFieldOld.add(prev)
            fieldEpochs[sym] = (if (prev < 0) 0 else prev) + 1
        }
        fun unwindFieldEpochs(mark: Int) {
            while (undoFieldKeys.size > mark) {
                val idx = undoFieldKeys.lastIndex
                val key = undoFieldKeys.removeAt(idx)
                val prev = undoFieldOld.removeAt(idx)
                if (prev < 0) fieldEpochs.remove(key) else fieldEpochs[key] = prev
            }
        }

        val undoMemKeys = ArrayList<Long>(8)
        val undoMemOld = ArrayList<Int>(8)
        fun bumpMemRegionEpoch(region: Long) {
            val prev = memRegionEpochs[region] ?: -1
            undoMemKeys.add(region)
            undoMemOld.add(prev)
            memRegionEpochs[region] = (if (prev < 0) 0 else prev) + 1
        }
        fun unwindMemRegionEpochs(mark: Int) {
            while (undoMemKeys.size > mark) {
                val idx = undoMemKeys.lastIndex
                val key = undoMemKeys.removeAt(idx)
                val prev = undoMemOld.removeAt(idx)
                if (prev < 0) memRegionEpochs.remove(key) else memRegionEpochs[key] = prev
            }
        }

        // Reusable join-point region & clobbered-register scratch buffers (consumed before recursion).
        val interveningStamp = IntArray(blockCount)
        val interveningList = IntArray(blockCount)
        val interveningQueue = IntArray(blockCount)
        val clobberedStamp = IntArray(regCount)
        var stampCounter = 0

        fun visit(
            b: Int,
            inStaticEpoch: Int,
            inWildcardFieldEpoch: Int,
            inWildcardMemEpoch: Int
        ) {
            val regMark = undoRegSize
            val exprMark = undoExprKeys.size
            val fieldMark = undoFieldKeys.size
            val memMark = undoMemKeys.size

            var staticEpoch = inStaticEpoch
            var wildcardFieldEpoch = inWildcardFieldEpoch
            var wildcardMemEpoch = inWildcardMemEpoch

            // At join points / loop headers or exception handler entries, invalidate any register/epoch clobbered along intervening or protected paths.
            val clobberStamp = ++stampCounter
            if (b != 0 && dom.preds[b].size > 1) {
                val idomB = dom.idom[b]
                var interSize = 0
                var qHead = 0
                var qTail = 0
                for (p in dom.preds[b]) {
                    if (p != idomB && dom.reachable[p] && interveningStamp[p] != clobberStamp) {
                        interveningStamp[p] = clobberStamp
                        interveningList[interSize++] = p
                        interveningQueue[qTail++] = p
                    }
                }
                while (qHead < qTail) {
                    val cur = interveningQueue[qHead++]
                    for (p in dom.preds[cur]) {
                        if (p != idomB && dom.reachable[p] && interveningStamp[p] != clobberStamp) {
                            interveningStamp[p] = clobberStamp
                            interveningList[interSize++] = p
                            interveningQueue[qTail++] = p
                        }
                    }
                }
                if (interveningStamp[b] != clobberStamp && dom.preds[b].any { dom.dominates(b, it) }) {
                    interveningStamp[b] = clobberStamp
                    interveningList[interSize++] = b
                }
                for (i in 0 until interSize) {
                    val x = interveningList[i]
                    for (r in blockWrittenRegs[x]) {
                        if (r in regVn.indices && clobberedStamp[r] != clobberStamp) {
                            clobberedStamp[r] = clobberStamp
                            setRegVn(r, nextVn++)
                        }
                    }
                    if (blockClobbersStatic[x]) staticEpoch++
                    if (blockClobbersFields[x]) wildcardFieldEpoch++
                    if (blockClobbersMem[x]) wildcardMemEpoch++
                }
            }
            val handlerRegions = catchOrFinallyRegionsByBlock[b]
            if (handlerRegions != null) {
                for (region in handlerRegions) {
                    val startB = region.tryStartBlock.coerceAtLeast(0)
                    val endB = region.tryEndBlock.coerceAtMost(fn.blocks.lastIndex)
                    for (x in startB..endB) {
                        for (r in blockWrittenRegs[x]) {
                            if (r in regVn.indices && clobberedStamp[r] != clobberStamp) {
                                clobberedStamp[r] = clobberStamp
                                setRegVn(r, nextVn++)
                            }
                        }
                        if (blockClobbersStatic[x]) staticEpoch++
                        if (blockClobbersFields[x]) wildcardFieldEpoch++
                        if (blockClobbersMem[x]) wildcardMemEpoch++
                    }
                    if (b == region.finallyBlock && region.catchBlock in fn.blocks.indices) {
                        val cx = region.catchBlock
                        for (r in blockWrittenRegs[cx]) {
                            if (r in regVn.indices && clobberedStamp[r] != clobberStamp) {
                                clobberedStamp[r] = clobberStamp
                                setRegVn(r, nextVn++)
                            }
                        }
                        if (blockClobbersStatic[cx]) staticEpoch++
                        if (blockClobbersFields[cx]) wildcardFieldEpoch++
                        if (blockClobbersMem[cx]) wildcardMemEpoch++
                    }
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
                    visit(child, staticEpoch, wildcardFieldEpoch, wildcardMemEpoch)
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
                    DynamoOpcode.HOST_SYSCALL, DynamoOpcode.AWAIT, DynamoOpcode.YIELD -> {
                        staticEpoch++
                        wildcardFieldEpoch++
                        wildcardMemEpoch++
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC, DynamoOpcode.DELETE_PROP -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym != null) {
                            bumpFieldEpoch(sym)
                        } else {
                            wildcardFieldEpoch++
                        }
                    }
                    DynamoOpcode.MEM_STORE_F64, DynamoOpcode.MEM_STORE_I32,
                    DynamoOpcode.MEM_STORE_I64, DynamoOpcode.MEM_STORE_U8 -> {
                        val region = DynamoMemoryFlags.regionId(instr.immLong)
                        if (region != 0L) {
                            bumpMemRegionEpoch(region)
                        } else {
                            wildcardMemEpoch++
                        }
                    }
                    DynamoOpcode.MEM_COPY, DynamoOpcode.MEM_FILL -> {
                        wildcardMemEpoch++
                    }
                    else -> Unit
                }

                if (instr.dst >= 0 && instr.opcode == DynamoOpcode.MOVE && instr.srcA in regVn.indices) {
                    outInstrs.add(instr)
                    val dstNarrow = narrowGvnTag(fn.registerTypes.getOrNull(instr.dst))
                    val srcType = fn.registerTypes.getOrNull(instr.srcA)
                    val nextRegVn = if (dstNarrow == null || dstNarrow == srcType) {
                        regVn[instr.srcA]
                    } else {
                        nextVn++
                    }
                    setRegVn(instr.dst, nextRegVn)
                    continue
                }

                val baseKey = buildExprKey(
                    fn = fn,
                    instr = instr,
                    regVn = regVn,
                    staticEpoch = staticEpoch,
                    fieldEpochs = fieldEpochs,
                    wildcardFieldEpoch = wildcardFieldEpoch,
                    memRegionEpochs = memRegionEpochs,
                    wildcardMemEpoch = wildcardMemEpoch,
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
                    visit(child, staticEpoch, wildcardFieldEpoch, wildcardMemEpoch)
                }
            }
            unwindRegVn(regMark)
            unwindExpr(exprMark)
            unwindFieldEpochs(fieldMark)
            unwindMemRegionEpochs(memMark)
        }

        if (dom.reachable.isNotEmpty() && dom.reachable[0]) {
            visit(0, 0, 0, 0)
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
        memRegionEpochs: Map<Long, Int>,
        wildcardMemEpoch: Int,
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
        DynamoOpcode.CONV_I32_I64, DynamoOpcode.CONV_I64_I32,
        DynamoOpcode.NEG_I32, DynamoOpcode.CONV_I32_F64, DynamoOpcode.CONV_F64_I32,
        DynamoOpcode.F64_TO_BITS_I64, DynamoOpcode.I64_BITS_TO_F64,
        DynamoOpcode.SQRT_F64, DynamoOpcode.ABS_F64,
        DynamoOpcode.FLOOR_F64, DynamoOpcode.CEIL_F64, DynamoOpcode.TRUNC_F64,
        DynamoOpcode.EXP_F64, DynamoOpcode.EXPM1_F64, DynamoOpcode.LOG_F64, DynamoOpcode.LOG1P_F64,
        DynamoOpcode.SIN_F64, DynamoOpcode.COS_F64, DynamoOpcode.TANH_F64,
        DynamoOpcode.SINH_F64, DynamoOpcode.COSH_F64, DynamoOpcode.ERF_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            GvnExprKey.UnaryKey(instr.opcode, va)
        }
        DynamoOpcode.ADD_I64, DynamoOpcode.MUL_I64,
        DynamoOpcode.AND_I64, DynamoOpcode.OR_I64, DynamoOpcode.XOR_I64,
        DynamoOpcode.ADD_I32, DynamoOpcode.MUL_I32,
        DynamoOpcode.AND_I32, DynamoOpcode.OR_I32, DynamoOpcode.XOR_I32,
        DynamoOpcode.ADD_F64, DynamoOpcode.MUL_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            if (va <= vb) GvnExprKey.BinaryKey(instr.opcode, va, vb) else GvnExprKey.BinaryKey(instr.opcode, vb, va)
        }
        DynamoOpcode.SUB_I64, DynamoOpcode.SHL_I64, DynamoOpcode.SHR_I64, DynamoOpcode.USHR_I64,
        DynamoOpcode.SUB_I32, DynamoOpcode.SHL_I32, DynamoOpcode.SHR_I32, DynamoOpcode.USHR_I32,
        DynamoOpcode.SUB_F64, DynamoOpcode.DIV_F64, DynamoOpcode.REM_F64,
        DynamoOpcode.MIN_F64, DynamoOpcode.MAX_F64, DynamoOpcode.COPYSIGN_F64,
        DynamoOpcode.POW_F64, DynamoOpcode.ATAN2_F64, DynamoOpcode.HYPOT_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            GvnExprKey.BinaryKey(instr.opcode, va, vb)
        }
        DynamoOpcode.CMP_I64, DynamoOpcode.CMP_I32, DynamoOpcode.CMP_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            if ((instr.predicate == DynamoCmpPredicate.EQ || instr.predicate == DynamoCmpPredicate.NE) && va > vb) {
                GvnExprKey.BinaryKey(instr.opcode, vb, va, instr.predicate)
            } else {
                GvnExprKey.BinaryKey(instr.opcode, va, vb, instr.predicate)
            }
        }
        DynamoOpcode.SELECT_I32, DynamoOpcode.SELECT_I64, DynamoOpcode.SELECT_F64, DynamoOpcode.FMA_F64 -> {
            val va = regVn.getOrNull(instr.srcA) ?: return null
            val vb = regVn.getOrNull(instr.srcB) ?: return null
            val vc = regVn.getOrNull(instr.srcC) ?: return null
            GvnExprKey.TernaryKey(instr.opcode, va, vb, vc)
        }
        DynamoOpcode.MEM_LOAD_F64, DynamoOpcode.MEM_LOAD_I32,
        DynamoOpcode.MEM_LOAD_I64, DynamoOpcode.MEM_LOAD_U8 -> {
            if (!DynamoMemoryFlags.isReadOnly(instr.immLong)) {
                null
            } else {
                val baseVn = if (instr.srcA >= 0) regVn.getOrNull(instr.srcA) ?: return null else -1
                val idxVn = regVn.getOrNull(instr.srcB) ?: return null
                val region = DynamoMemoryFlags.regionId(instr.immLong)
                val regionEpoch = if (region == 0L) memRegionEpochs.values.sum() else (memRegionEpochs[region] ?: 0)
                val epoch = wildcardMemEpoch * 10007 + regionEpoch
                GvnExprKey.MemLoadKey(instr.opcode, baseVn, idxVn, instr.immLong, epoch)
            }
        }
        DynamoOpcode.MEM_LEN -> {
            if (!DynamoMemoryFlags.isReadOnly(instr.immLong)) {
                null
            } else {
                val baseVn = if (instr.srcA >= 0) regVn.getOrNull(instr.srcA) ?: return null else -1
                val region = DynamoMemoryFlags.regionId(instr.immLong)
                val regionEpoch = if (region == 0L) memRegionEpochs.values.sum() else (memRegionEpochs[region] ?: 0)
                val epoch = wildcardMemEpoch * 10007 + regionEpoch
                GvnExprKey.MemLoadKey(instr.opcode, baseVn, -1, instr.immLong, epoch)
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
