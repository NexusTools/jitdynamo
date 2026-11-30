package com.nexustools.jitdynamo.ir

import com.nexustools.jitdynamo.ir.opt.DynamoCfgSimplifierPass
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline

/**
 * Multi-pass IR optimizer performing constant folding, algebraic identities, copy propagation,
 * constant branch folding, unreachable block elimination with ID compaction, and pure DCE,
 * as well as level-selectable full 12-pass optimization via [DynamoOptimizationPipeline] (defaulting to [DynamoOptimizationLevel.O3]).
 */
class DynamoIrOptimizer(
    val maxPasses: Int = 8
) {
    private sealed class ConstVal {
        data class IntVal(val value: Long, val isI32: Boolean = false) : ConstVal()
        data class DoubleVal(val value: Double) : ConstVal()
        data class BoolVal(val value: Boolean) : ConstVal()
    }

    private val legacyCfgCompactor = DynamoCfgSimplifierPass(
        threadJumps = false,
        mergeLinearBlocks = false,
        foldIdenticalBranches = true,
        pruneEmptyTryRegions = false
    )

    fun optimizeModule(
        module: DynamoModule,
        level: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
        customPasses: List<DynamoIrOptimizationPass> = emptyList()
    ): DynamoModule =
        DynamoOptimizationPipeline(
            level = level,
            customPasses = customPasses,
            maxRoundsOverride = maxPasses
        ).optimizeModule(module)

    fun optimizeFunction(
        fn: DynamoFunctionDecl,
        level: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
        customPasses: List<DynamoIrOptimizationPass> = emptyList()
    ): DynamoFunctionDecl =
        DynamoOptimizationPipeline(
            level = level,
            customPasses = customPasses,
            maxRoundsOverride = maxPasses
        ).optimizeFunction(fn)

    fun optimizeModule(module: DynamoModule): DynamoModule {
        fun rewriteClass(cls: DynamoClassDecl): DynamoClassDecl = cls.copy(
            constructors = cls.constructors.map { it.copy(function = optimizeFunction(it.function)) },
            methods = cls.methods.map { it.copy(function = optimizeFunction(it.function)) },
            staticMethods = cls.staticMethods.map { it.copy(function = optimizeFunction(it.function)) },
            nestedClasses = cls.nestedClasses.map(::rewriteClass)
        )
        fun rewriteEnum(en: DynamoEnumDecl): DynamoEnumDecl = en.copy(
            methods = en.methods.map { it.copy(function = optimizeFunction(it.function)) },
            staticMethods = en.staticMethods.map { it.copy(function = optimizeFunction(it.function)) }
        )
        fun rewriteNamespace(ns: DynamoNamespaceDecl): DynamoNamespaceDecl = ns.copy(
            functions = ns.functions.map { optimizeFunction(it) },
            classes = ns.classes.map(::rewriteClass),
            enums = ns.enums.map(::rewriteEnum),
            namespaces = ns.namespaces.map(::rewriteNamespace)
        )
        return module.copy(
            functions = module.functions.map { optimizeFunction(it) },
            topLevelInit = module.topLevelInit?.let { optimizeFunction(it) },
            classes = module.classes.map(::rewriteClass),
            enums = module.enums.map(::rewriteEnum),
            namespaces = module.namespaces.map(::rewriteNamespace)
        )
    }

    fun optimizeFunction(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        if (fn.blocks.isEmpty()) return fn

        val intPool = fn.constantPool.ints.toMutableList()
        val intMap = HashMap<Long, Int>().apply {
            intPool.forEachIndexed { idx, v -> if (!containsKey(v)) put(v, idx) }
        }
        val doublePool = fn.constantPool.doubles.toMutableList()
        val doubleMap = HashMap<Long, Int>().apply {
            doublePool.forEachIndexed { idx, v ->
                val bits = v.toRawBits()
                if (!containsKey(bits)) put(bits, idx)
            }
        }

        fun internInt(value: Long): Int = intMap.getOrPut(value) {
            val idx = intPool.size
            intPool.add(value)
            idx
        }

        fun internDouble(value: Double): Int = doubleMap.getOrPut(value.toRawBits()) {
            val idx = doublePool.size
            doublePool.add(value)
            idx
        }

        var current = fn.copy(
            nestedFunctions = fn.nestedFunctions.map { optimizeFunction(it) }
        )

        for (pass in 0 until maxPasses) {
            val folded = runLocalFoldAndCopyProp(current, ::internInt, ::internDouble)
            val dced = runDeadCodeElimination(folded)
            val compacted = legacyCfgCompactor.run(dced)
            if (compacted == current) {
                break
            }
            current = compacted
        }

        return current.copy(
            constantPool = DynamoConstantPool(
                ints = intPool.toLongArray(),
                doubles = doublePool.toDoubleArray(),
                strings = fn.constantPool.strings,
                symbols = fn.constantPool.symbols,
                byteBlobs = fn.constantPool.byteBlobs,
                regexDescriptors = fn.constantPool.regexDescriptors,
                formatTemplates = fn.constantPool.formatTemplates,
                precompiledArtifacts = fn.constantPool.precompiledArtifacts
            )
        )
    }

    private fun runLocalFoldAndCopyProp(
        fn: DynamoFunctionDecl,
        internInt: (Long) -> Int,
        internDouble: (Double) -> Int
    ): DynamoFunctionDecl {
        val blockCount = fn.blocks.size
        val preds = Array(blockCount) { ArrayList<Int>() }
        for (bIdx in fn.blocks.indices) {
            for (succ in fn.blocks[bIdx].successorIds()) {
                if (succ in fn.blocks.indices) {
                    preds[succ].add(bIdx)
                }
            }
        }
        val tryHandlerBlocks = HashSet<Int>()
        for (region in fn.tryRegions) {
            if (region.catchBlock >= 0) tryHandlerBlocks.add(region.catchBlock)
            if (region.finallyBlock >= 0) tryHandlerBlocks.add(region.finallyBlock)
        }

        // Compute Reverse Postorder over reachable CFG blocks so DAG predecessors come first.
        val rpoOrder = ArrayList<Int>(blockCount)
        val visited = BooleanArray(blockCount)
        fun dfs(b: Int) {
            if (b !in fn.blocks.indices || visited[b]) return
            visited[b] = true
            for (succ in fn.blocks[b].successorIds()) {
                dfs(succ)
            }
            rpoOrder.add(b)
        }
        dfs(0)
        rpoOrder.reverse()
        for (b in fn.blocks.indices) {
            if (!visited[b]) rpoOrder.add(b)
        }

        val outConstMaps = arrayOfNulls<Map<Int, ConstVal>>(blockCount)
        val outBlocks = arrayOfNulls<DynamoBasicBlock>(blockCount)

        for (bIdx in rpoOrder) {
            val block = fn.blocks[bIdx]
            val constMap = HashMap<Int, ConstVal>()
            val inheritedConstRegs = HashSet<Int>()
            val blockPreds = preds[bIdx]
            if (bIdx != 0 &&
                bIdx !in tryHandlerBlocks &&
                blockPreds.isNotEmpty() &&
                blockPreds.all { outConstMaps[it] != null }
            ) {
                val firstPred = outConstMaps[blockPreds[0]]!!
                for ((reg, value) in firstPred) {
                    if (blockPreds.all { predIdx -> outConstMaps[predIdx]?.get(reg) == value }) {
                        constMap[reg] = value
                        inheritedConstRegs.add(reg)
                    }
                }
            }

            val copyMap = HashMap<Int, Int>()

            fun resolveReg(reg: Int): Int {
                if (reg < 0) return reg
                var cur = reg
                val seen = HashSet<Int>()
                while (cur in copyMap && seen.add(cur)) {
                    cur = copyMap.getValue(cur)
                }
                return cur
            }

            fun invalidate(reg: Int) {
                if (reg < 0) return
                constMap.remove(reg)
                copyMap.remove(reg)
                inheritedConstRegs.remove(reg)
                val toRemove = ArrayList<Int>()
                for ((k, v) in copyMap) {
                    if (v == reg) toRemove.add(k)
                }
                for (k in toRemove) copyMap.remove(k)
            }

            val outInstructions = ArrayList<DynamoInstruction>(block.instructions.size)

            for (rawInstr in block.instructions) {
                val rewritten = rewriteReadRegs(rawInstr, ::resolveReg)
                var instr = simplifyInstruction(
                    rewritten,
                    constMap,
                    internInt,
                    internDouble
                )

                if (instr.opcode == DynamoOpcode.MOVE && instr.dst == instr.srcA && instr.dst >= 0) {
                    instr = DynamoInstruction(DynamoOpcode.NOP, line = instr.line)
                }

                // If MOVE reads a known constant, materialize constant directly so source can die.
                if (instr.opcode == DynamoOpcode.MOVE) {
                    val srcConst = constMap[instr.srcA]
                    if (srcConst != null) {
                        instr = constValToInstruction(instr.dst, srcConst, instr.line, internInt, internDouble)
                    }
                }

                // Rematerialize any cross-block inherited constant read before its first local use
                // so predecessor blocks don't have to keep pure constant computations alive.
                for (readReg in instr.readRegisters()) {
                    if (readReg in inheritedConstRegs) {
                        val cVal = constMap[readReg]
                        if (cVal != null) {
                            outInstructions.add(
                                constValToInstruction(readReg, cVal, instr.line, internInt, internDouble)
                            )
                        }
                        inheritedConstRegs.remove(readReg)
                    }
                }

                outInstructions.add(instr)

                // Update block-local dataflow facts after reading inputs and writing dst.
                if (instr.dst >= 0) {
                    invalidate(instr.dst)
                    when (instr.opcode) {
                        DynamoOpcode.CONST_I32 -> {
                            val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt().toLong()
                            constMap[instr.dst] = ConstVal.IntVal(v, isI32 = true)
                        }
                        DynamoOpcode.CONST_I64 -> {
                            val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                            constMap[instr.dst] = ConstVal.IntVal(v, isI32 = false)
                        }
                        DynamoOpcode.CONST_F64 -> {
                            val v = if (instr.constIndex >= 0) fn.constantPool.doubles.getOrNull(instr.constIndex) ?: instr.immDouble else instr.immDouble
                            constMap[instr.dst] = ConstVal.DoubleVal(v)
                        }
                        DynamoOpcode.CONST_BOOL -> {
                            constMap[instr.dst] = ConstVal.BoolVal(instr.immBool)
                        }
                        DynamoOpcode.MOVE -> {
                            if (instr.srcA >= 0 && instr.srcA != instr.dst) {
                                copyMap[instr.dst] = resolveReg(instr.srcA)
                                constMap[instr.srcA]?.let { constMap[instr.dst] = it }
                            }
                        }
                        else -> Unit
                    }
                }
            }

            outConstMaps[bIdx] = constMap
            outBlocks[bIdx] = block.copy(instructions = outInstructions)
        }

        return fn.copy(blocks = outBlocks.mapIndexed { idx, b -> b ?: fn.blocks[idx] })
    }

    private fun rewriteReadRegs(instr: DynamoInstruction, resolve: (Int) -> Int): DynamoInstruction {
        val newSrcA = resolve(instr.srcA)
        val newSrcB = resolve(instr.srcB)
        val newSrcC = resolve(instr.srcC)
        var argsChanged = false
        val newArgs = if (instr.argRegs.isEmpty()) {
            instr.argRegs
        } else {
            IntArray(instr.argRegs.size) { i ->
                val resolved = resolve(instr.argRegs[i])
                if (resolved != instr.argRegs[i]) argsChanged = true
                resolved
            }
        }
        return if (newSrcA == instr.srcA && newSrcB == instr.srcB && newSrcC == instr.srcC && !argsChanged) {
            instr
        } else {
            instr.copy(srcA = newSrcA, srcB = newSrcB, srcC = newSrcC, argRegs = newArgs)
        }
    }

    private fun simplifyInstruction(
        instr: DynamoInstruction,
        constMap: Map<Int, ConstVal>,
        internInt: (Long) -> Int,
        internDouble: (Double) -> Int
    ): DynamoInstruction {
        val aConst = constMap[instr.srcA]
        val bConst = constMap[instr.srcB]

        when (instr.opcode) {
            DynamoOpcode.NEG_I64 -> if (aConst is ConstVal.IntVal) {
                return constI64(instr.dst, -aConst.value, instr.line, internInt)
            }
            DynamoOpcode.NEG_F64 -> if (aConst is ConstVal.DoubleVal) {
                return constF64(instr.dst, -aConst.value, instr.line, internDouble)
            }
            DynamoOpcode.CONV_I64_F64 -> if (aConst is ConstVal.IntVal) {
                return constF64(instr.dst, aConst.value.toDouble(), instr.line, internDouble)
            }
            DynamoOpcode.CONV_F64_I64 -> if (aConst is ConstVal.DoubleVal) {
                return constI64(instr.dst, aConst.value.toLong(), instr.line, internInt)
            }
            DynamoOpcode.CONV_I32_I64 -> if (aConst is ConstVal.IntVal) {
                return constI64(instr.dst, aConst.value.toInt().toLong(), instr.line, internInt)
            }
            DynamoOpcode.CONV_I64_I32 -> if (aConst is ConstVal.IntVal) {
                return constI32(instr.dst, aConst.value.toInt(), instr.line, internInt)
            }

            DynamoOpcode.ADD_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value + bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (aConst is ConstVal.IntVal && aConst.value == 0L) return moveInstr(instr.dst, instr.srcB, instr.line)
            }
            DynamoOpcode.SUB_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value - bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (instr.srcA == instr.srcB && instr.srcA >= 0) return constI64(instr.dst, 0L, instr.line, internInt)
            }
            DynamoOpcode.MUL_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value * bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == 1L) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (aConst is ConstVal.IntVal && aConst.value == 1L) return moveInstr(instr.dst, instr.srcB, instr.line)
                if ((bConst is ConstVal.IntVal && bConst.value == 0L) || (aConst is ConstVal.IntVal && aConst.value == 0L)) {
                    return constI64(instr.dst, 0L, instr.line, internInt)
                }
            }
            DynamoOpcode.DIV_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal && bConst.value != 0L) {
                    return constI64(instr.dst, aConst.value / bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == 1L) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.REM_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal && bConst.value != 0L) {
                    return constI64(instr.dst, aConst.value % bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && (bConst.value == 1L || bConst.value == -1L)) {
                    return constI64(instr.dst, 0L, instr.line, internInt)
                }
            }
            DynamoOpcode.AND_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value and bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == -1L) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (aConst is ConstVal.IntVal && aConst.value == -1L) return moveInstr(instr.dst, instr.srcB, instr.line)
                if ((bConst is ConstVal.IntVal && bConst.value == 0L) || (aConst is ConstVal.IntVal && aConst.value == 0L)) {
                    return constI64(instr.dst, 0L, instr.line, internInt)
                }
                if (instr.srcA == instr.srcB && instr.srcA >= 0) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.OR_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value or bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (aConst is ConstVal.IntVal && aConst.value == 0L) return moveInstr(instr.dst, instr.srcB, instr.line)
                if ((bConst is ConstVal.IntVal && bConst.value == -1L) || (aConst is ConstVal.IntVal && aConst.value == -1L)) {
                    return constI64(instr.dst, -1L, instr.line, internInt)
                }
                if (instr.srcA == instr.srcB && instr.srcA >= 0) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.XOR_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value xor bConst.value, instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && bConst.value == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (aConst is ConstVal.IntVal && aConst.value == 0L) return moveInstr(instr.dst, instr.srcB, instr.line)
                if (instr.srcA == instr.srcB && instr.srcA >= 0) return constI64(instr.dst, 0L, instr.line, internInt)
            }
            DynamoOpcode.SHL_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value shl bConst.value.toInt(), instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && (bConst.value and 63L) == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.SHR_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value shr bConst.value.toInt(), instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && (bConst.value and 63L) == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.USHR_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constI64(instr.dst, aConst.value ushr bConst.value.toInt(), instr.line, internInt)
                }
                if (bConst is ConstVal.IntVal && (bConst.value and 63L) == 0L) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.CMP_I64 -> {
                if (aConst is ConstVal.IntVal && bConst is ConstVal.IntVal) {
                    return constBool(instr.dst, evalCmpLong(aConst.value, bConst.value, instr.predicate), instr.line)
                }
            }

            DynamoOpcode.ADD_F64 -> {
                if (aConst is ConstVal.DoubleVal && bConst is ConstVal.DoubleVal) {
                    return constF64(instr.dst, aConst.value + bConst.value, instr.line, internDouble)
                }
            }
            DynamoOpcode.SUB_F64 -> {
                if (aConst is ConstVal.DoubleVal && bConst is ConstVal.DoubleVal) {
                    return constF64(instr.dst, aConst.value - bConst.value, instr.line, internDouble)
                }
            }
            DynamoOpcode.MUL_F64 -> {
                if (aConst is ConstVal.DoubleVal && bConst is ConstVal.DoubleVal) {
                    return constF64(instr.dst, aConst.value * bConst.value, instr.line, internDouble)
                }
                if (bConst is ConstVal.DoubleVal && bConst.value == 1.0) return moveInstr(instr.dst, instr.srcA, instr.line)
                if (aConst is ConstVal.DoubleVal && aConst.value == 1.0) return moveInstr(instr.dst, instr.srcB, instr.line)
            }
            DynamoOpcode.DIV_F64 -> {
                if (aConst is ConstVal.DoubleVal && bConst is ConstVal.DoubleVal) {
                    return constF64(instr.dst, aConst.value / bConst.value, instr.line, internDouble)
                }
                if (bConst is ConstVal.DoubleVal && bConst.value == 1.0) return moveInstr(instr.dst, instr.srcA, instr.line)
            }
            DynamoOpcode.REM_F64 -> {
                if (aConst is ConstVal.DoubleVal && bConst is ConstVal.DoubleVal) {
                    return constF64(instr.dst, aConst.value % bConst.value, instr.line, internDouble)
                }
            }
            DynamoOpcode.CMP_F64 -> {
                if (aConst is ConstVal.DoubleVal && bConst is ConstVal.DoubleVal) {
                    return constBool(instr.dst, evalCmpDouble(aConst.value, bConst.value, instr.predicate), instr.line)
                }
            }

            DynamoOpcode.BRANCH_IF_TRUE -> {
                if (instr.targetBlock == instr.falseBlock) {
                    return DynamoInstruction(DynamoOpcode.JUMP, targetBlock = instr.targetBlock, line = instr.line)
                }
                val truth = truthinessOf(aConst)
                if (truth != null) {
                    val chosen = if (truth) instr.targetBlock else instr.falseBlock
                    return DynamoInstruction(DynamoOpcode.JUMP, targetBlock = chosen, line = instr.line)
                }
            }
            DynamoOpcode.BRANCH_IF_FALSE -> {
                if (instr.targetBlock == instr.falseBlock) {
                    return DynamoInstruction(DynamoOpcode.JUMP, targetBlock = instr.targetBlock, line = instr.line)
                }
                val truth = truthinessOf(aConst)
                if (truth != null) {
                    val chosen = if (!truth) instr.targetBlock else instr.falseBlock
                    return DynamoInstruction(DynamoOpcode.JUMP, targetBlock = chosen, line = instr.line)
                }
            }
            DynamoOpcode.SWITCH_TABLE -> {
                if (aConst is ConstVal.IntVal) {
                    var chosen = instr.targetBlock
                    for (i in instr.switchKeys.indices) {
                        if (instr.switchKeys[i] == aConst.value) {
                            chosen = instr.switchTargets[i]
                            break
                        }
                    }
                    return DynamoInstruction(DynamoOpcode.JUMP, targetBlock = chosen, line = instr.line)
                }
            }
            else -> Unit
        }
        return instr
    }

    private fun runDeadCodeElimination(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        val liveOutSets = DynamoLivenessAnalyzer().computeBlockLiveOut(fn)
        val newBlocks = fn.blocks.mapIndexed { blockIdx, block ->
            val live = liveOutSets[blockIdx].toHashSet()
            val keptReversed = ArrayList<DynamoInstruction>(block.instructions.size)

            for (i in block.instructions.lastIndex downTo 0) {
                val instr = block.instructions[i]
                if (instr.opcode == DynamoOpcode.NOP && i < block.instructions.lastIndex) {
                    continue
                }
                val isDeadPure = instr.opcode.isPure() &&
                    !instr.opcode.isTerminator() &&
                    instr.dst >= 0 &&
                    instr.dst !in live
                if (isDeadPure) {
                    continue
                }
                keptReversed.add(instr)
                if (instr.dst >= 0) {
                    live.remove(instr.dst)
                }
                for (r in instr.readRegisters()) {
                    live.add(r)
                }
            }

            keptReversed.reverse()
            block.copy(instructions = keptReversed)
        }
        return fn.copy(blocks = newBlocks)
    }

    private fun constValToInstruction(
        dst: Int,
        value: ConstVal,
        line: Int,
        internInt: (Long) -> Int,
        internDouble: (Double) -> Int
    ): DynamoInstruction = when (value) {
        is ConstVal.IntVal -> if (value.isI32) {
            constI32(dst, value.value.toInt(), line, internInt)
        } else {
            constI64(dst, value.value, line, internInt)
        }
        is ConstVal.DoubleVal -> constF64(dst, value.value, line, internDouble)
        is ConstVal.BoolVal -> constBool(dst, value.value, line)
    }

    private fun moveInstr(dst: Int, src: Int, line: Int): DynamoInstruction =
        DynamoInstruction(DynamoOpcode.MOVE, dst = dst, srcA = src, line = line)

    private fun constI32(dst: Int, value: Int, line: Int, internInt: (Long) -> Int): DynamoInstruction =
        DynamoInstruction(
            DynamoOpcode.CONST_I32,
            dst = dst,
            constIndex = internInt(value.toLong()),
            immLong = value.toLong(),
            line = line
        )

    private fun constI64(dst: Int, value: Long, line: Int, internInt: (Long) -> Int): DynamoInstruction =
        DynamoInstruction(
            DynamoOpcode.CONST_I64,
            dst = dst,
            constIndex = internInt(value),
            immLong = value,
            line = line
        )

    private fun constF64(dst: Int, value: Double, line: Int, internDouble: (Double) -> Int): DynamoInstruction =
        DynamoInstruction(
            DynamoOpcode.CONST_F64,
            dst = dst,
            constIndex = internDouble(value),
            immDouble = value,
            line = line
        )

    private fun constBool(dst: Int, value: Boolean, line: Int): DynamoInstruction =
        DynamoInstruction(DynamoOpcode.CONST_BOOL, dst = dst, immBool = value, line = line)

    private fun truthinessOf(value: ConstVal?): Boolean? = when (value) {
        is ConstVal.BoolVal -> value.value
        is ConstVal.IntVal -> value.value != 0L
        is ConstVal.DoubleVal -> value.value != 0.0 && !value.value.isNaN()
        null -> null
    }

    private fun evalCmpLong(a: Long, b: Long, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun evalCmpDouble(a: Double, b: Double, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }
}
