package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType

private data class BoxOrigin(val srcReg: Int, val boxedType: DynamoType, val srcRegVersion: Int)

/**
 * Forward type inference and specialization pass:
 * propagates static [DynamoType]s across operations/fields/calls, lowers numeric/boolean `DYN_*`
 * ops to unboxed typed opcodes, cancels redundant `BOX`/`UNBOX`/`DYN_TO_BOOL`/`DYN_CAST` sequences,
 * and eliminates statically proven `GUARD_TYPE` checks.
 */
class DynamoTypeSpecializerPass {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache? = null
    ): Pair<DynamoModule, Int> {
        val allClasses = module.collectAllClasses()
        val classMap = LinkedHashMap<String, DynamoClassDecl>()
        val methodOwnerMap = HashMap<String, String>()
        for (cls in allClasses) {
            classMap[cls.qualifiedName] = cls
            if (cls.name !in classMap) classMap[cls.name] = cls
            for (ctor in cls.constructors) methodOwnerMap[ctor.function.id] = cls.qualifiedName
            for (m in cls.methods) methodOwnerMap[m.function.id] = cls.qualifiedName
        }

        val allFns = module.allFunctions()
        val fnById = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val fnByUniqueName = HashMap<String, DynamoFunctionDecl>()
        val nameCounts = HashMap<String, Int>()
        for (fn in allFns) {
            fnById[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in allFns) {
            if (nameCounts[fn.name] == 1) fnByUniqueName[fn.name] = fn
        }
        fun resolveCallee(sym: String): DynamoFunctionDecl? = fnById[sym] ?: fnByUniqueName[sym]

        var totalSpecialized = 0
        val updated = module.rewriteAllFunctions { fn ->
            val (nextFn, count) = runTracked(fn, methodOwnerMap[fn.id], classMap, ::resolveCallee, analysisCache)
            totalSpecialized += count
            nextFn
        }
        return updated to totalSpecialized
    }

    fun collectInferredTypes(module: DynamoModule): Map<String, Map<Int, DynamoType>> {
        val allClasses = module.collectAllClasses()
        val classMap = LinkedHashMap<String, DynamoClassDecl>()
        val methodOwnerMap = HashMap<String, String>()
        for (cls in allClasses) {
            classMap[cls.qualifiedName] = cls
            if (cls.name !in classMap) classMap[cls.name] = cls
            for (ctor in cls.constructors) methodOwnerMap[ctor.function.id] = cls.qualifiedName
            for (m in cls.methods) methodOwnerMap[m.function.id] = cls.qualifiedName
        }
        val allFns = module.allFunctions()
        val fnById = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val fnByUniqueName = HashMap<String, DynamoFunctionDecl>()
        val nameCounts = HashMap<String, Int>()
        for (fn in allFns) {
            fnById[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in allFns) {
            if (nameCounts[fn.name] == 1) fnByUniqueName[fn.name] = fn
        }
        fun resolveCallee(sym: String): DynamoFunctionDecl? = fnById[sym] ?: fnByUniqueName[sym]

        val out = LinkedHashMap<String, Map<Int, DynamoType>>(allFns.size)
        for (fn in allFns) {
            val map = LinkedHashMap<Int, DynamoType>()
            for (r in fn.registerTypes.indices) {
                map[r] = fn.registerTypes[r]
            }
            val ownerFqn = methodOwnerMap[fn.id]
            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    if (instr.dst in 0 until fn.registerCount) {
                        val inferred = inferOutputType(instr, fn, ownerFqn, classMap, ::resolveCallee) { r ->
                            map[r] ?: fn.registerTypes.getOrElse(r) { DynamoType.Dynamic }
                        }
                        if (inferred != null && (map[instr.dst] == DynamoType.Dynamic || map[instr.dst] == inferred)) {
                            map[instr.dst] = inferred
                        }
                    }
                }
            }
            out[fn.id] = map
        }
        return out
    }

    fun run(
        fn: DynamoFunctionDecl,
        ownerClassFqn: String? = null,
        classMap: Map<String, DynamoClassDecl> = emptyMap(),
        resolveCallee: (String) -> DynamoFunctionDecl? = { null }
    ): DynamoFunctionDecl = runTracked(fn, ownerClassFqn, classMap, resolveCallee, null).first

    private fun runTracked(
        fn: DynamoFunctionDecl,
        ownerClassFqn: String?,
        classMap: Map<String, DynamoClassDecl>,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        analysisCache: FunctionAnalysisCache?
    ): Pair<DynamoFunctionDecl, Int> {
        if (fn.blocks.isEmpty()) return fn to 0

        var needsWork = false
        for (t in fn.registerTypes) {
            if (t == DynamoType.Dynamic) {
                needsWork = true
                break
            }
        }
        if (!needsWork) {
            outer@ for (block in fn.blocks) {
                for (instr in block.instructions) {
                    when (instr.opcode) {
                        DynamoOpcode.BOX,
                        DynamoOpcode.UNBOX,
                        DynamoOpcode.GUARD_TYPE,
                        DynamoOpcode.DYN_ADD,
                        DynamoOpcode.DYN_SUB,
                        DynamoOpcode.DYN_MUL,
                        DynamoOpcode.DYN_DIV,
                        DynamoOpcode.DYN_MOD,
                        DynamoOpcode.DYN_POW,
                        DynamoOpcode.DYN_BIT_AND,
                        DynamoOpcode.DYN_BIT_OR,
                        DynamoOpcode.DYN_BIT_XOR,
                        DynamoOpcode.DYN_SHL,
                        DynamoOpcode.DYN_SHR,
                        DynamoOpcode.DYN_USHR,
                        DynamoOpcode.DYN_CONCAT,
                        DynamoOpcode.DYN_EQ,
                        DynamoOpcode.DYN_NE,
                        DynamoOpcode.DYN_STRICT_EQ,
                        DynamoOpcode.DYN_STRICT_NE,
                        DynamoOpcode.DYN_LT,
                        DynamoOpcode.DYN_LE,
                        DynamoOpcode.DYN_GT,
                        DynamoOpcode.DYN_GE,
                        DynamoOpcode.DYN_SPACESHIP,
                        DynamoOpcode.DYN_NEG,
                        DynamoOpcode.DYN_POS,
                        DynamoOpcode.DYN_BIT_NOT,
                        DynamoOpcode.DYN_NOT,
                        DynamoOpcode.DYN_TO_BOOL,
                        DynamoOpcode.DYN_TYPEOF,
                        DynamoOpcode.DYN_INSTANCEOF,
                        DynamoOpcode.DYN_CAST -> {
                            needsWork = true
                            break@outer
                        }
                        else -> Unit
                    }
                }
            }
        }
        if (!needsWork) return fn to 0

        val poolSession = DynamoConstantPoolSession(fn.constantPool)
        val regTypes = fn.registerTypes.toMutableList()
        val dom = analysisCache?.domTree(fn) ?: DynamoCfgDomTree(fn)
        val preds = dom.preds

        // Count how many times each register is written so single-def Dynamic regs can be narrowed in place.
        val defCounts = analysisCache?.defUse(fn)?.defCounts ?: IntArray(fn.registerCount).also { counts ->
            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    if (instr.dst in 0 until fn.registerCount) {
                        counts[instr.dst]++
                    }
                }
            }
            for (r in fn.tryRegions) {
                if (r.catchReg in 0 until fn.registerCount) counts[r.catchReg]++
            }
        }

        val tryHandlers = HashSet<Int>()
        for (r in fn.tryRegions) {
            if (r.catchBlock >= 0) tryHandlers.add(r.catchBlock)
            if (r.finallyBlock >= 0) tryHandlers.add(r.finallyBlock)
        }

        val origRegCount = fn.registerCount
        val defBlock = IntArray(origRegCount) { -1 }
        val upwardExposed = BooleanArray(origRegCount)
        for (bIdx in 0 until fn.blocks.size) {
            val instrs = fn.blocks[bIdx].instructions
            for (i in 0 until instrs.size) {
                val instr = instrs[i]
                instr.forEachReadReg { r ->
                    if (r in 0 until origRegCount && defBlock[r] != bIdx) {
                        upwardExposed[r] = true
                    }
                }
                if (instr.dst in 0 until origRegCount) {
                    defBlock[instr.dst] = bIdx
                }
            }
        }
        for (r in fn.tryRegions) {
            if (r.catchReg in 0 until origRegCount) {
                upwardExposed[r.catchReg] = true
            }
        }
        val multiToCompact = IntArray(origRegCount) { -1 }
        val compactToReg = ArrayList<Int>()
        for (r in 0 until origRegCount) {
            if (defCounts[r] > 1 && upwardExposed[r]) {
                multiToCompact[r] = compactToReg.size
                compactToReg.add(r)
            }
        }
        val multiDefCount = compactToReg.size
        val singleDefTypes = Array<DynamoType>(origRegCount) { r -> fn.registerTypes[r] }
        val localTypes = Array<DynamoType>(origRegCount) { r -> fn.registerTypes[r] }
        val localTypeStamp = IntArray(origRegCount)
        val multiCurrent = if (multiDefCount > 0) Array<DynamoType>(multiDefCount) { DynamoType.Dynamic } else emptyArray()
        val outMultiTypes = arrayOfNulls<Array<DynamoType>>(fn.blocks.size)
        val regVersion = IntArray(origRegCount)
        val boxOrigins = HashMap<Int, BoxOrigin>()
        var blockStamp = 0
        val outBlocks = arrayOfNulls<DynamoBasicBlock>(fn.blocks.size)
        var changed = false
        var specializedOps = 0

        fun allocTemp(type: DynamoType): Int {
            val id = regTypes.size
            regTypes.add(type)
            return id
        }

        for (bIdx in dom.rpo) {
            val block = fn.blocks[bIdx]
            blockStamp++
            boxOrigins.clear()
            if (multiDefCount > 0) {
                val blockPreds = preds[bIdx]
                var allReady = bIdx != 0 && bIdx !in tryHandlers && blockPreds.isNotEmpty()
                if (allReady) {
                    for (pi in 0 until blockPreds.size) {
                        if (outMultiTypes[blockPreds[pi]] == null) {
                            allReady = false
                            break
                        }
                    }
                }
                if (allReady) {
                    for (cIdx in 0 until multiDefCount) {
                        var joined = outMultiTypes[blockPreds[0]]!![cIdx]
                        if (joined != DynamoType.Dynamic) {
                            for (pi in 1 until blockPreds.size) {
                                joined = joinTypes(joined, outMultiTypes[blockPreds[pi]]!![cIdx])
                                if (joined == DynamoType.Dynamic) break
                            }
                        }
                        multiCurrent[cIdx] = joined
                    }
                } else {
                    for (cIdx in 0 until multiDefCount) {
                        multiCurrent[cIdx] = fn.registerTypes[compactToReg[cIdx]]
                    }
                }
            }

            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

            fun knownTypeOf(reg: Int): DynamoType {
                if (reg !in 0 until origRegCount) return regTypes.getOrElse(reg) { DynamoType.Dynamic }
                val cIdx = multiToCompact[reg]
                if (cIdx >= 0) return multiCurrent[cIdx]
                if (defCounts[reg] <= 1) return singleDefTypes[reg]
                return if (localTypeStamp[reg] == blockStamp) localTypes[reg] else fn.registerTypes[reg]
            }

            fun setKnownType(reg: Int, t: DynamoType) {
                if (reg !in 0 until origRegCount) return
                val cIdx = multiToCompact[reg]
                when {
                    cIdx >= 0 -> multiCurrent[cIdx] = t
                    defCounts[reg] <= 1 -> singleDefTypes[reg] = t
                    else -> {
                        localTypeStamp[reg] = blockStamp
                        localTypes[reg] = t
                    }
                }
            }

            fun validBoxOrigin(reg: Int): BoxOrigin? {
                val origin = boxOrigins[reg] ?: return null
                return if (origin.srcReg in regVersion.indices && regVersion[origin.srcReg] == origin.srcRegVersion) {
                    origin
                } else {
                    boxOrigins.remove(reg)
                    null
                }
            }

            fun invalidateBoxOrigins(writtenReg: Int) {
                if (writtenReg in regVersion.indices) regVersion[writtenReg]++
                boxOrigins.remove(writtenReg)
            }

            fun writeSpecializedResult(
                dst: Int,
                specializedType: DynamoType,
                line: Int,
                emitOp: (targetReg: Int) -> DynamoInstruction
            ) {
                if (dst < 0) return
                val canNarrowInPlace = dst in 0 until fn.registerCount &&
                    defCounts[dst] == 1 &&
                    (regTypes[dst] == DynamoType.Dynamic || regTypes[dst] == specializedType)
                if (canNarrowInPlace) {
                    regTypes[dst] = specializedType
                    setKnownType(dst, specializedType)
                    outInstrs.add(emitOp(dst))
                } else {
                    val tmp = allocTemp(specializedType)
                    outInstrs.add(emitOp(tmp))
                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = dst, srcA = tmp, line = line))
                    setKnownType(dst, specializedType)
                }
                changed = true
            }

            for (instr in block.instructions) {
                var handled = false
                var inferredDstType: DynamoType? = null

                when (instr.opcode) {
                    DynamoOpcode.BOX -> {
                        val srcT = knownTypeOf(instr.srcA)
                        val boxedType = instr.typeArg ?: srcT
                        if (instr.dst >= 0) {
                            val srcVer = if (instr.srcA in regVersion.indices) regVersion[instr.srcA] else 0
                            boxOrigins[instr.dst] = BoxOrigin(instr.srcA, boxedType, srcVer)
                            inferredDstType = boxedType
                        }
                    }
                    DynamoOpcode.UNBOX -> {
                        val targetType = instr.typeArg ?: if (instr.dst >= 0) regTypes[instr.dst] else DynamoType.Dynamic
                        val origin = validBoxOrigin(instr.srcA)
                        val srcKnown = knownTypeOf(instr.srcA)
                        if (origin != null && origin.boxedType == targetType && instr.dst >= 0) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = origin.srcReg, line = instr.line))
                            inferredDstType = targetType
                            handled = true
                            changed = true
                        } else if (srcKnown == targetType && targetType != DynamoType.Dynamic && instr.dst >= 0) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                            inferredDstType = targetType
                            handled = true
                            changed = true
                        } else {
                            inferredDstType = targetType
                        }
                    }
                    DynamoOpcode.DYN_TO_BOOL -> {
                        val origin = validBoxOrigin(instr.srcA)
                        val srcKnown = knownTypeOf(instr.srcA)
                        if (origin != null && origin.boxedType == DynamoType.Bool && instr.dst >= 0) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = origin.srcReg, line = instr.line))
                            inferredDstType = DynamoType.Bool
                            handled = true
                            changed = true
                        } else if (srcKnown == DynamoType.Bool && instr.dst >= 0) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                            inferredDstType = DynamoType.Bool
                            handled = true
                            changed = true
                        } else {
                            inferredDstType = DynamoType.Bool
                        }
                    }
                    DynamoOpcode.DYN_CAST -> {
                        val targetType = instr.typeArg ?: if (instr.dst >= 0) regTypes[instr.dst] else DynamoType.Dynamic
                        val origin = validBoxOrigin(instr.srcA)
                        val srcKnown = knownTypeOf(instr.srcA)
                        if (origin != null && origin.boxedType == targetType && instr.dst >= 0) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = origin.srcReg, line = instr.line))
                            inferredDstType = targetType
                            handled = true
                            changed = true
                        } else if (srcKnown != DynamoType.Dynamic && isStaticallyAssignable(srcKnown, targetType) && instr.dst >= 0) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                            inferredDstType = srcKnown
                            handled = true
                            changed = true
                        } else {
                            inferredDstType = targetType
                        }
                    }
                    DynamoOpcode.GUARD_TYPE -> {
                        val targetType = instr.typeArg
                        val srcKnown = knownTypeOf(instr.srcA)
                        if (targetType == null || targetType == DynamoType.Dynamic || isStaticallyAssignable(srcKnown, targetType)) {
                            if (instr.targetBlock >= 0 && instr.falseBlock >= 0) {
                                if (instr.dst >= 0 && instr.dst != instr.srcA) {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                }
                                outInstrs.add(DynamoInstruction(DynamoOpcode.JUMP, targetBlock = instr.targetBlock, line = instr.line))
                            } else {
                                if (instr.dst >= 0 && instr.dst != instr.srcA) {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = instr.srcA, line = instr.line))
                                } else {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.NOP, line = instr.line))
                                }
                            }
                            inferredDstType = srcKnown
                            handled = true
                            changed = true
                        } else {
                            inferredDstType = targetType
                        }
                    }
                    DynamoOpcode.DYN_ADD, DynamoOpcode.DYN_SUB, DynamoOpcode.DYN_MUL,
                    DynamoOpcode.DYN_DIV, DynamoOpcode.DYN_MOD -> {
                        val ta = knownTypeOf(instr.srcA)
                        val tb = knownTypeOf(instr.srcB)
                        if (isArithmeticInteger(ta) && isArithmeticInteger(tb) && instr.dst >= 0) {
                            val targetOp = when (instr.opcode) {
                                DynamoOpcode.DYN_ADD -> DynamoOpcode.ADD_I64
                                DynamoOpcode.DYN_SUB -> DynamoOpcode.SUB_I64
                                DynamoOpcode.DYN_MUL -> DynamoOpcode.MUL_I64
                                DynamoOpcode.DYN_DIV -> DynamoOpcode.DIV_I64
                                else -> DynamoOpcode.REM_I64
                            }
                            val ra = ensureI64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            val rb = ensureI64Operand(instr.srcB, tb, instr.line, outInstrs, ::allocTemp)
                            writeSpecializedResult(instr.dst, DynamoType.I64, instr.line) { dstReg ->
                                DynamoInstruction(targetOp, dst = dstReg, srcA = ra, srcB = rb, line = instr.line)
                            }
                            inferredDstType = DynamoType.I64
                            handled = true
                        } else if (ta.isPrimitiveNumeric() && tb.isPrimitiveNumeric() &&
                            (ta == DynamoType.F64 || tb == DynamoType.F64) && instr.dst >= 0
                        ) {
                            val targetOp = when (instr.opcode) {
                                DynamoOpcode.DYN_ADD -> DynamoOpcode.ADD_F64
                                DynamoOpcode.DYN_SUB -> DynamoOpcode.SUB_F64
                                DynamoOpcode.DYN_MUL -> DynamoOpcode.MUL_F64
                                DynamoOpcode.DYN_DIV -> DynamoOpcode.DIV_F64
                                else -> DynamoOpcode.REM_F64
                            }
                            val ra = ensureF64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            val rb = ensureF64Operand(instr.srcB, tb, instr.line, outInstrs, ::allocTemp)
                            writeSpecializedResult(instr.dst, DynamoType.F64, instr.line) { dstReg ->
                                DynamoInstruction(targetOp, dst = dstReg, srcA = ra, srcB = rb, line = instr.line)
                            }
                            inferredDstType = DynamoType.F64
                            handled = true
                        }
                    }
                    DynamoOpcode.DYN_BIT_AND, DynamoOpcode.DYN_BIT_OR, DynamoOpcode.DYN_BIT_XOR,
                    DynamoOpcode.DYN_SHL, DynamoOpcode.DYN_SHR, DynamoOpcode.DYN_USHR -> {
                        val ta = knownTypeOf(instr.srcA)
                        val tb = knownTypeOf(instr.srcB)
                        if (isArithmeticInteger(ta) && isArithmeticInteger(tb) && instr.dst >= 0) {
                            val targetOp = when (instr.opcode) {
                                DynamoOpcode.DYN_BIT_AND -> DynamoOpcode.AND_I64
                                DynamoOpcode.DYN_BIT_OR -> DynamoOpcode.OR_I64
                                DynamoOpcode.DYN_BIT_XOR -> DynamoOpcode.XOR_I64
                                DynamoOpcode.DYN_SHL -> DynamoOpcode.SHL_I64
                                DynamoOpcode.DYN_SHR -> DynamoOpcode.SHR_I64
                                else -> DynamoOpcode.USHR_I64
                            }
                            val ra = ensureI64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            val rb = ensureI64Operand(instr.srcB, tb, instr.line, outInstrs, ::allocTemp)
                            writeSpecializedResult(instr.dst, DynamoType.I64, instr.line) { dstReg ->
                                DynamoInstruction(targetOp, dst = dstReg, srcA = ra, srcB = rb, line = instr.line)
                            }
                            inferredDstType = DynamoType.I64
                            handled = true
                        }
                    }
                    DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE,
                    DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
                    DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE,
                    DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE -> {
                        val ta = knownTypeOf(instr.srcA)
                        val tb = knownTypeOf(instr.srcB)
                        val pred = when (instr.opcode) {
                            DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> DynamoCmpPredicate.EQ
                            DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> DynamoCmpPredicate.NE
                            DynamoOpcode.DYN_LT -> DynamoCmpPredicate.LT
                            DynamoOpcode.DYN_LE -> DynamoCmpPredicate.LE
                            DynamoOpcode.DYN_GT -> DynamoCmpPredicate.GT
                            else -> DynamoCmpPredicate.GE
                        }
                        val boolOnlyEq = (instr.opcode == DynamoOpcode.DYN_EQ || instr.opcode == DynamoOpcode.DYN_NE ||
                            instr.opcode == DynamoOpcode.DYN_STRICT_EQ || instr.opcode == DynamoOpcode.DYN_STRICT_NE) &&
                            ta == DynamoType.Bool && tb == DynamoType.Bool
                        if ((boolOnlyEq || (isArithmeticInteger(ta) && isArithmeticInteger(tb))) && instr.dst >= 0) {
                            val ra = if (boolOnlyEq) instr.srcA else ensureI64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            val rb = if (boolOnlyEq) instr.srcB else ensureI64Operand(instr.srcB, tb, instr.line, outInstrs, ::allocTemp)
                            writeSpecializedResult(instr.dst, DynamoType.Bool, instr.line) { dstReg ->
                                DynamoInstruction(DynamoOpcode.CMP_I64, dst = dstReg, srcA = ra, srcB = rb, predicate = pred, line = instr.line)
                            }
                            inferredDstType = DynamoType.Bool
                            handled = true
                        } else if (ta.isPrimitiveNumeric() && tb.isPrimitiveNumeric() &&
                            (ta == DynamoType.F64 || tb == DynamoType.F64) && instr.dst >= 0
                        ) {
                            val ra = ensureF64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            val rb = ensureF64Operand(instr.srcB, tb, instr.line, outInstrs, ::allocTemp)
                            writeSpecializedResult(instr.dst, DynamoType.Bool, instr.line) { dstReg ->
                                DynamoInstruction(DynamoOpcode.CMP_F64, dst = dstReg, srcA = ra, srcB = rb, predicate = pred, line = instr.line)
                            }
                            inferredDstType = DynamoType.Bool
                            handled = true
                        } else {
                            inferredDstType = DynamoType.Bool
                        }
                    }
                    DynamoOpcode.DYN_NEG -> {
                        val ta = knownTypeOf(instr.srcA)
                        if (isArithmeticInteger(ta) && instr.dst >= 0) {
                            val ra = ensureI64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            writeSpecializedResult(instr.dst, DynamoType.I64, instr.line) { dstReg ->
                                DynamoInstruction(DynamoOpcode.NEG_I64, dst = dstReg, srcA = ra, line = instr.line)
                            }
                            inferredDstType = DynamoType.I64
                            handled = true
                        } else if (ta == DynamoType.F64 && instr.dst >= 0) {
                            writeSpecializedResult(instr.dst, DynamoType.F64, instr.line) { dstReg ->
                                DynamoInstruction(DynamoOpcode.NEG_F64, dst = dstReg, srcA = instr.srcA, line = instr.line)
                            }
                            inferredDstType = DynamoType.F64
                            handled = true
                        }
                    }
                    DynamoOpcode.DYN_NOT -> {
                        val ta = knownTypeOf(instr.srcA)
                        if (ta == DynamoType.Bool && instr.dst >= 0) {
                            val falseReg = allocTemp(DynamoType.Bool)
                            outInstrs.add(poolSession.constBool(falseReg, false, instr.line))
                            writeSpecializedResult(instr.dst, DynamoType.Bool, instr.line) { dstReg ->
                                DynamoInstruction(
                                    DynamoOpcode.CMP_I64,
                                    dst = dstReg,
                                    srcA = instr.srcA,
                                    srcB = falseReg,
                                    predicate = DynamoCmpPredicate.EQ,
                                    line = instr.line
                                )
                            }
                            inferredDstType = DynamoType.Bool
                            handled = true
                        } else if (isArithmeticInteger(ta) && instr.dst >= 0) {
                            val ra = ensureI64Operand(instr.srcA, ta, instr.line, outInstrs, ::allocTemp)
                            val zeroReg = allocTemp(DynamoType.I64)
                            outInstrs.add(poolSession.constI64(zeroReg, 0L, instr.line))
                            writeSpecializedResult(instr.dst, DynamoType.Bool, instr.line) { dstReg ->
                                DynamoInstruction(
                                    DynamoOpcode.CMP_I64,
                                    dst = dstReg,
                                    srcA = ra,
                                    srcB = zeroReg,
                                    predicate = DynamoCmpPredicate.EQ,
                                    line = instr.line
                                )
                            }
                            inferredDstType = DynamoType.Bool
                            handled = true
                        } else {
                            inferredDstType = DynamoType.Bool
                        }
                    }
                    else -> Unit
                }

                if (handled) {
                    specializedOps++
                } else {
                    outInstrs.add(instr)
                    inferredDstType = inferOutputType(instr, fn, ownerClassFqn, classMap, resolveCallee, ::knownTypeOf)
                }

                if (instr.dst >= 0) {
                    if (instr.opcode != DynamoOpcode.BOX) {
                        invalidateBoxOrigins(instr.dst)
                    }
                    if (instr.dst in 0 until origRegCount && inferredDstType != null) {
                        setKnownType(instr.dst, inferredDstType)
                        if (defCounts[instr.dst] == 1 && regTypes[instr.dst] == DynamoType.Dynamic && inferredDstType != DynamoType.Dynamic) {
                            regTypes[instr.dst] = inferredDstType
                            changed = true
                        }
                    }
                }
            }

            outMultiTypes[bIdx] = if (multiDefCount > 0) multiCurrent.copyOf() else emptyArray()
            outBlocks[bIdx] = block.copy(instructions = outInstrs)
        }

        val finalBlocks = outBlocks.mapIndexed { idx, b -> b ?: fn.blocks[idx] }
        return if (!changed) {
            fn to 0
        } else {
            fn.copy(
                blocks = finalBlocks,
                registerCount = regTypes.size,
                registerTypes = regTypes,
                constantPool = poolSession.build()
            ) to specializedOps
        }
    }

    private fun inferOutputType(
        instr: DynamoInstruction,
        fn: DynamoFunctionDecl,
        ownerClassFqn: String?,
        classMap: Map<String, DynamoClassDecl>,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        knownTypeOf: (Int) -> DynamoType
    ): DynamoType? {
        if (instr.dst < 0) return null
        return when (instr.opcode) {
            DynamoOpcode.MOVE -> knownTypeOf(instr.srcA)
            DynamoOpcode.CONST_I32, DynamoOpcode.CONV_I64_I32,
            DynamoOpcode.ADD_I32, DynamoOpcode.SUB_I32, DynamoOpcode.MUL_I32,
            DynamoOpcode.DIV_I32, DynamoOpcode.REM_I32, DynamoOpcode.NEG_I32,
            DynamoOpcode.AND_I32, DynamoOpcode.OR_I32, DynamoOpcode.XOR_I32,
            DynamoOpcode.SHL_I32, DynamoOpcode.SHR_I32, DynamoOpcode.USHR_I32,
            DynamoOpcode.CONV_F64_I32, DynamoOpcode.SELECT_I32,
            DynamoOpcode.MEM_LOAD_I32 -> DynamoType.I32
            DynamoOpcode.MEM_LOAD_U8 ->
                if (fn.registerTypes[instr.dst] == DynamoType.U8) DynamoType.U8 else DynamoType.I32
            DynamoOpcode.CONST_I64, DynamoOpcode.ADD_I64, DynamoOpcode.SUB_I64, DynamoOpcode.MUL_I64,
            DynamoOpcode.DIV_I64, DynamoOpcode.REM_I64, DynamoOpcode.NEG_I64, DynamoOpcode.AND_I64,
            DynamoOpcode.OR_I64, DynamoOpcode.XOR_I64, DynamoOpcode.SHL_I64, DynamoOpcode.SHR_I64,
            DynamoOpcode.USHR_I64, DynamoOpcode.CONV_F64_I64, DynamoOpcode.CONV_I32_I64,
            DynamoOpcode.F64_TO_BITS_I64, DynamoOpcode.SELECT_I64,
            DynamoOpcode.MEM_LOAD_I64 -> DynamoType.I64
            DynamoOpcode.MEM_LEN ->
                if (fn.registerTypes[instr.dst] == DynamoType.I32) DynamoType.I32 else DynamoType.I64
            DynamoOpcode.CONST_F64, DynamoOpcode.ADD_F64, DynamoOpcode.SUB_F64, DynamoOpcode.MUL_F64,
            DynamoOpcode.DIV_F64, DynamoOpcode.REM_F64, DynamoOpcode.NEG_F64, DynamoOpcode.CONV_I64_F64,
            DynamoOpcode.CONV_I32_F64, DynamoOpcode.I64_BITS_TO_F64, DynamoOpcode.SELECT_F64,
            DynamoOpcode.SQRT_F64, DynamoOpcode.ABS_F64, DynamoOpcode.MIN_F64, DynamoOpcode.MAX_F64,
            DynamoOpcode.FLOOR_F64, DynamoOpcode.CEIL_F64, DynamoOpcode.TRUNC_F64,
            DynamoOpcode.COPYSIGN_F64, DynamoOpcode.FMA_F64,
            DynamoOpcode.EXP_F64, DynamoOpcode.EXPM1_F64, DynamoOpcode.LOG_F64, DynamoOpcode.LOG1P_F64,
            DynamoOpcode.POW_F64, DynamoOpcode.SIN_F64, DynamoOpcode.COS_F64, DynamoOpcode.TANH_F64,
            DynamoOpcode.SINH_F64, DynamoOpcode.COSH_F64, DynamoOpcode.ATAN2_F64,
            DynamoOpcode.ERF_F64, DynamoOpcode.HYPOT_F64,
            DynamoOpcode.MEM_LOAD_F64 -> DynamoType.F64
            DynamoOpcode.CONST_BOOL, DynamoOpcode.CMP_I64, DynamoOpcode.CMP_I32, DynamoOpcode.CMP_F64,
            DynamoOpcode.DYN_NOT, DynamoOpcode.DYN_TO_BOOL, DynamoOpcode.DYN_INSTANCEOF,
            DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_EQ, DynamoOpcode.DYN_STRICT_NE,
            DynamoOpcode.DYN_LT, DynamoOpcode.DYN_LE, DynamoOpcode.DYN_GT, DynamoOpcode.DYN_GE,
            DynamoOpcode.DELETE_PROP, DynamoOpcode.DELETE_INDEX -> DynamoType.Bool
            DynamoOpcode.CONST_STR, DynamoOpcode.STR_CONCAT_N, DynamoOpcode.DYN_CONCAT, DynamoOpcode.DYN_TYPEOF -> DynamoType.Str
            DynamoOpcode.LOAD_PARAM -> {
                val idx = instr.immLong.toInt()
                fn.params.getOrNull(idx)?.type ?: fn.registerTypes[instr.dst]
            }
            DynamoOpcode.LOAD_THIS -> if (ownerClassFqn != null) DynamoType.Ref(ownerClassFqn) else fn.registerTypes[instr.dst]
            DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_INSTANCE -> {
                val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                if (sym != null) DynamoType.Ref(sym) else fn.registerTypes[instr.dst]
            }
            DynamoOpcode.CALL_DIRECT -> {
                val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: ""
                resolveCallee(sym)?.returnType ?: fn.registerTypes[instr.dst]
            }
            DynamoOpcode.GET_FIELD, DynamoOpcode.GET_PROP_IC -> {
                val recvType = knownTypeOf(instr.srcA)
                val propName = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                val refFqn = (recvType as? DynamoType.Ref)?.fqn
                if (refFqn != null && propName != null) {
                    resolveFieldType(refFqn, propName, classMap) ?: fn.registerTypes[instr.dst]
                } else {
                    fn.registerTypes[instr.dst]
                }
            }
            else -> fn.registerTypes[instr.dst]
        }
    }

    private fun resolveFieldType(
        classFqn: String,
        fieldName: String,
        classMap: Map<String, DynamoClassDecl>
    ): DynamoType? {
        var cur: DynamoClassDecl? = classMap[classFqn]
        val visited = HashSet<String>()
        while (cur != null && visited.add(cur.qualifiedName)) {
            cur.fields.firstOrNull { it.name == fieldName }?.let { return it.type }
            cur = cur.superClass?.let { classMap[it] }
        }
        return null
    }

    private fun ensureI64Operand(
        reg: Int,
        type: DynamoType,
        line: Int,
        outInstrs: MutableList<DynamoInstruction>,
        allocTemp: (DynamoType) -> Int
    ): Int {
        if (type == DynamoType.I64) return reg
        val tmp = allocTemp(DynamoType.I64)
        outInstrs.add(DynamoInstruction(DynamoOpcode.CONV_I32_I64, dst = tmp, srcA = reg, line = line))
        return tmp
    }

    private fun ensureF64Operand(
        reg: Int,
        type: DynamoType,
        line: Int,
        outInstrs: MutableList<DynamoInstruction>,
        allocTemp: (DynamoType) -> Int
    ): Int {
        if (type == DynamoType.F64) return reg
        val tmp = allocTemp(DynamoType.F64)
        outInstrs.add(DynamoInstruction(DynamoOpcode.CONV_I64_F64, dst = tmp, srcA = reg, line = line))
        return tmp
    }

    private fun isArithmeticInteger(t: DynamoType): Boolean = t == DynamoType.I32 || t == DynamoType.I64

    private fun isStaticallyAssignable(actual: DynamoType, target: DynamoType): Boolean = when {
        target == DynamoType.Dynamic -> true
        actual == target -> true
        target is DynamoType.Nullable -> actual == target.inner || actual == target
        else -> false
    }

    private fun joinTypes(a: DynamoType, b: DynamoType): DynamoType = when {
        a == b -> a
        a is DynamoType.Nullable && a.inner == b -> a
        b is DynamoType.Nullable && b.inner == a -> b
        else -> DynamoType.Dynamic
    }
}
