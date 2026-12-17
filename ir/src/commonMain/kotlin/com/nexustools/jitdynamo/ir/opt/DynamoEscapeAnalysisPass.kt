package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType

private sealed class LocalScalarTarget {
    data class Cell(val scalarReg: Int) : LocalScalarTarget()
    data class Obj(val fieldRegs: MutableMap<String, Int>) : LocalScalarTarget()
    data class Arr(val elemRegs: IntArray, val initSize: Int) : LocalScalarTarget()
}

/**
 * Intra-procedural escape analysis and scalar replacement of aggregates (SRA):
 * - Scalarizes non-escaping `ALLOC_CELL` allocations (`LOAD_CELL`/`STORE_CELL` -> virtual register `MOVE`s).
 * - Scalarizes non-escaping `NEW_OBJECT` field accesses (`GET_FIELD`/`SET_FIELD`/`GET_PROP_IC`/`SET_PROP_IC`).
 * - Scalarizes non-escaping `NEW_ARRAY` constant-index accesses (`GET_INDEX`/`SET_INDEX` within bounded size).
 */
class DynamoEscapeAnalysisPass(
    private val maxScalarArrayLength: Int = 64
) {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache? = null
    ): Pair<DynamoModule, Int> {
        var totalScalarized = 0
        val updated = module.rewriteAllFunctions { fn ->
            val (nextFn, count) = runTracked(fn, analysisCache)
            totalScalarized += count
            nextFn
        }
        return updated to totalScalarized
    }

    fun run(fn: DynamoFunctionDecl): DynamoFunctionDecl = runTracked(fn, null).first

    private fun runTracked(
        fn: DynamoFunctionDecl,
        analysisCache: FunctionAnalysisCache?
    ): Pair<DynamoFunctionDecl, Int> {
        if (fn.blocks.isEmpty()) return fn to 0

        val defCounts = IntArray(fn.registerCount)
        val defInstrs = arrayOfNulls<DynamoInstruction>(fn.registerCount)
        val defBlocks = IntArray(fn.registerCount) { -1 }
        val defIndices = IntArray(fn.registerCount) { -1 }
        val singleConstInts = HashMap<Int, Long>()

        for (blockIdx in fn.blocks.indices) {
            val block = fn.blocks[blockIdx]
            for (instrIdx in block.instructions.indices) {
                val instr = block.instructions[instrIdx]
                if (instr.dst in 0 until fn.registerCount) {
                    defCounts[instr.dst]++
                    defInstrs[instr.dst] = instr
                    defBlocks[instr.dst] = blockIdx
                    defIndices[instr.dst] = instrIdx
                    when (instr.opcode) {
                        DynamoOpcode.CONST_I32 -> {
                            val v = (if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt().toLong()
                            singleConstInts[instr.dst] = v
                        }
                        DynamoOpcode.CONST_I64 -> {
                            val v = if (instr.constIndex >= 0) fn.constantPool.ints.getOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                            singleConstInts[instr.dst] = v
                        }
                        else -> singleConstInts.remove(instr.dst)
                    }
                }
            }
        }
        for (r in fn.tryRegions) {
            if (r.catchReg in 0 until fn.registerCount) {
                defCounts[r.catchReg]++
                singleConstInts.remove(r.catchReg)
            }
        }
        // Only trust constant integers with a single definition across the whole function.
        singleConstInts.keys.retainAll { reg -> defCounts[reg] == 1 }

        // Candidate registers: single-def ALLOC_CELL, NEW_OBJECT, or NEW_ARRAY.
        val cellCandidates = HashSet<Int>()
        val objCandidates = HashSet<Int>()
        val arrCandidates = HashSet<Int>()
        val objFields = HashMap<Int, LinkedHashSet<String>>()
        val arrMaxIndex = HashMap<Int, Int>()

        for (r in 0 until fn.registerCount) {
            if (defCounts[r] != 1) continue
            val def = defInstrs[r] ?: continue
            when (def.opcode) {
                DynamoOpcode.ALLOC_CELL -> cellCandidates.add(r)
                DynamoOpcode.NEW_OBJECT -> objCandidates.add(r)
                DynamoOpcode.NEW_ARRAY -> if (def.argRegs.size <= maxScalarArrayLength) {
                    arrCandidates.add(r)
                    arrMaxIndex[r] = def.argRegs.size - 1
                }
                else -> Unit
            }
        }

        if (cellCandidates.isEmpty() && objCandidates.isEmpty() && arrCandidates.isEmpty()) {
            return fn to 0
        }

        val objReadSites = HashMap<Int, ArrayList<Triple<String, Int, Int>>>()
        val objWriteSites = HashMap<Int, HashMap<String, HashMap<Int, Int>>>()

        // Verify non-escape across every instruction in the function.
        for (blockIdx in fn.blocks.indices) {
            val block = fn.blocks[blockIdx]
            for (instrIdx in block.instructions.indices) {
                val instr = block.instructions[instrIdx]
                when (instr.opcode) {
                    DynamoOpcode.LOAD_CELL -> {
                        objCandidates.remove(instr.srcA)
                        arrCandidates.remove(instr.srcA)
                    }
                    DynamoOpcode.STORE_CELL -> {
                        cellCandidates.remove(instr.srcB)
                        objCandidates.remove(instr.srcA)
                        objCandidates.remove(instr.srcB)
                        arrCandidates.remove(instr.srcA)
                        arrCandidates.remove(instr.srcB)
                    }
                    DynamoOpcode.GET_FIELD, DynamoOpcode.GET_PROP_IC -> {
                        cellCandidates.remove(instr.srcA)
                        arrCandidates.remove(instr.srcA)
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym == null || sym == "__proto__") {
                            objCandidates.remove(instr.srcA)
                        } else if (instr.srcA in objCandidates) {
                            objFields.getOrPut(instr.srcA) { LinkedHashSet() }.add(sym)
                            objReadSites.getOrPut(instr.srcA) { ArrayList() }.add(Triple(sym, blockIdx, instrIdx))
                        }
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC -> {
                        cellCandidates.remove(instr.srcA)
                        cellCandidates.remove(instr.srcB)
                        objCandidates.remove(instr.srcB)
                        arrCandidates.remove(instr.srcA)
                        arrCandidates.remove(instr.srcB)
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        if (sym == null || sym == "__proto__") {
                            objCandidates.remove(instr.srcA)
                        } else if (instr.srcA in objCandidates) {
                            objFields.getOrPut(instr.srcA) { LinkedHashSet() }.add(sym)
                            val blockMap = objWriteSites
                                .getOrPut(instr.srcA) { HashMap() }
                                .getOrPut(sym) { HashMap() }
                            val prev = blockMap[blockIdx]
                            if (prev == null || instrIdx < prev) {
                                blockMap[blockIdx] = instrIdx
                            }
                        }
                    }
                    DynamoOpcode.GET_INDEX -> {
                        cellCandidates.remove(instr.srcA)
                        cellCandidates.remove(instr.srcB)
                        objCandidates.remove(instr.srcA)
                        objCandidates.remove(instr.srcB)
                        arrCandidates.remove(instr.srcB)
                        if (instr.srcA in arrCandidates) {
                            val idx = singleConstInts[instr.srcB]
                            if (idx == null || idx < 0L || idx >= maxScalarArrayLength) {
                                arrCandidates.remove(instr.srcA)
                            } else {
                                val prevMax = arrMaxIndex[instr.srcA] ?: -1
                                if (idx.toInt() > prevMax) arrMaxIndex[instr.srcA] = idx.toInt()
                            }
                        }
                    }
                    DynamoOpcode.SET_INDEX -> {
                        cellCandidates.remove(instr.srcA)
                        cellCandidates.remove(instr.srcB)
                        cellCandidates.remove(instr.srcC)
                        objCandidates.remove(instr.srcA)
                        objCandidates.remove(instr.srcB)
                        objCandidates.remove(instr.srcC)
                        arrCandidates.remove(instr.srcB)
                        arrCandidates.remove(instr.srcC)
                        if (instr.srcA in arrCandidates) {
                            val idx = singleConstInts[instr.srcB]
                            if (idx == null || idx < 0L || idx >= maxScalarArrayLength) {
                                arrCandidates.remove(instr.srcA)
                            } else {
                                val prevMax = arrMaxIndex[instr.srcA] ?: -1
                                if (idx.toInt() > prevMax) arrMaxIndex[instr.srcA] = idx.toInt()
                            }
                        }
                    }
                    else -> {
                        instr.forEachReadReg { r ->
                            cellCandidates.remove(r)
                            objCandidates.remove(r)
                            arrCandidates.remove(r)
                        }
                    }
                }
            }
        }

        // Only scalarize NEW_OBJECT instances when every property read is strictly dominated by a write
        // to that same property on this object (preserving prototype lookups such as `{}.toString`).
        if (objCandidates.isNotEmpty()) {
            val domTree = analysisCache?.domTree(fn) ?: DynamoCfgDomTree(fn)
            val iter = objCandidates.iterator()
            while (iter.hasNext()) {
                val objReg = iter.next()
                val reads = objReadSites[objReg] ?: continue
                val writesByField = objWriteSites[objReg]
                val defBlock = defBlocks[objReg]
                var allReadsDominated = true
                for ((sym, readBlock, readIdx) in reads) {
                    val fieldWrites = writesByField?.get(sym)
                    if (fieldWrites == null) {
                        allReadsDominated = false
                        break
                    }
                    val sameBlockWrite = fieldWrites[readBlock]
                    var covered = sameBlockWrite != null && sameBlockWrite < readIdx &&
                        (readBlock != defBlock || sameBlockWrite > defIndices[objReg])
                    if (!covered) {
                        for ((writeBlock, _) in fieldWrites) {
                            if (writeBlock != readBlock &&
                                domTree.dominates(defBlock, writeBlock) &&
                                domTree.dominates(writeBlock, readBlock)
                            ) {
                                covered = true
                                break
                            }
                        }
                    }
                    if (!covered) {
                        allReadsDominated = false
                        break
                    }
                }
                if (!allReadsDominated) {
                    iter.remove()
                }
            }
        }

        if (cellCandidates.isEmpty() && objCandidates.isEmpty() && arrCandidates.isEmpty()) {
            return fn to 0
        }
        val scalarizedCount = cellCandidates.size + objCandidates.size + arrCandidates.size

        val regTypes = fn.registerTypes.toMutableList()
        fun allocReg(type: DynamoType = DynamoType.Dynamic): Int {
            val id = regTypes.size
            regTypes.add(type)
            return id
        }

        val targets = HashMap<Int, LocalScalarTarget>()
        for (cellReg in cellCandidates) {
            val initReg = defInstrs[cellReg]?.srcA ?: -1
            val type = if (initReg in regTypes.indices) regTypes[initReg] else DynamoType.Dynamic
            targets[cellReg] = LocalScalarTarget.Cell(allocReg(type))
        }
        for (objReg in objCandidates) {
            val map = LinkedHashMap<String, Int>()
            for (fieldName in objFields[objReg].orEmpty()) {
                map[fieldName] = allocReg(DynamoType.Dynamic)
            }
            targets[objReg] = LocalScalarTarget.Obj(map)
        }
        for (arrReg in arrCandidates) {
            val size = (arrMaxIndex[arrReg] ?: -1) + 1
            val elemRegs = IntArray(size.coerceAtLeast(0)) { allocReg(DynamoType.Dynamic) }
            val initLen = defInstrs[arrReg]?.argRegs?.size ?: 0
            targets[arrReg] = LocalScalarTarget.Arr(elemRegs, initLen)
        }

        val newBlocks = fn.blocks.map { block ->
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)
            for (instr in block.instructions) {
                when (instr.opcode) {
                    DynamoOpcode.ALLOC_CELL -> {
                        val target = targets[instr.dst] as? LocalScalarTarget.Cell
                        if (target != null) {
                            if (instr.srcA >= 0) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = target.scalarReg, srcA = instr.srcA, line = instr.line))
                            } else {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.CONST_NULL, dst = target.scalarReg, line = instr.line))
                            }
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.LOAD_CELL -> {
                        val target = targets[instr.srcA] as? LocalScalarTarget.Cell
                        if (target != null) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = target.scalarReg, line = instr.line))
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.STORE_CELL -> {
                        val target = targets[instr.srcA] as? LocalScalarTarget.Cell
                        if (target != null) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = target.scalarReg, srcA = instr.srcB, line = instr.line))
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.NEW_OBJECT -> {
                        val target = targets[instr.dst] as? LocalScalarTarget.Obj
                        if (target != null) {
                            if (target.fieldRegs.isEmpty()) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.NOP, line = instr.line))
                            } else {
                                for (fReg in target.fieldRegs.values) {
                                    outInstrs.add(DynamoInstruction(DynamoOpcode.CONST_NULL, dst = fReg, line = instr.line))
                                }
                            }
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.GET_FIELD, DynamoOpcode.GET_PROP_IC -> {
                        val target = targets[instr.srcA] as? LocalScalarTarget.Obj
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        val fReg = if (target != null && sym != null) target.fieldRegs[sym] else null
                        if (fReg != null) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = fReg, line = instr.line))
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC -> {
                        val target = targets[instr.srcA] as? LocalScalarTarget.Obj
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                        val fReg = if (target != null && sym != null) target.fieldRegs[sym] else null
                        if (fReg != null) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = fReg, srcA = instr.srcB, line = instr.line))
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.NEW_ARRAY -> {
                        val target = targets[instr.dst] as? LocalScalarTarget.Arr
                        if (target != null) {
                            if (target.elemRegs.isEmpty()) {
                                outInstrs.add(DynamoInstruction(DynamoOpcode.NOP, line = instr.line))
                            } else {
                                for (i in target.elemRegs.indices) {
                                    if (i < instr.argRegs.size) {
                                        outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = target.elemRegs[i], srcA = instr.argRegs[i], line = instr.line))
                                    } else {
                                        outInstrs.add(DynamoInstruction(DynamoOpcode.CONST_NULL, dst = target.elemRegs[i], line = instr.line))
                                    }
                                }
                            }
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.GET_INDEX -> {
                        val target = targets[instr.srcA] as? LocalScalarTarget.Arr
                        val idx = singleConstInts[instr.srcB]?.toInt()
                        if (target != null && idx != null && idx in target.elemRegs.indices) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = target.elemRegs[idx], line = instr.line))
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    DynamoOpcode.SET_INDEX -> {
                        val target = targets[instr.srcA] as? LocalScalarTarget.Arr
                        val idx = singleConstInts[instr.srcB]?.toInt()
                        if (target != null && idx != null && idx in target.elemRegs.indices) {
                            outInstrs.add(DynamoInstruction(DynamoOpcode.MOVE, dst = target.elemRegs[idx], srcA = instr.srcC, line = instr.line))
                        } else {
                            outInstrs.add(instr)
                        }
                    }
                    else -> outInstrs.add(instr)
                }
            }
            block.copy(instructions = outInstrs)
        }

        return fn.copy(
            blocks = newBlocks,
            registerCount = regTypes.size,
            registerTypes = regTypes
        ) to scalarizedCount
    }
}
