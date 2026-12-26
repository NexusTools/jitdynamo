package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoLivenessAnalyzer
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility

/**
 * Enhanced Dead Code Elimination (DCE) pass:
 * - Eliminates dead `BOX`/`UNBOX`/`NEW_OBJECT`/`NEW_ARRAY`/`ALLOC_CELL`/pure `CALL_DIRECT` instructions.
 * - Eliminates dead `STORE_CELL`/`SET_FIELD`/`SET_PROP_IC`/`SET_INDEX` writes into unread local objects.
 * - Prunes unreachable unexported internal module functions not reachable from `topLevelInit`,
 *   exported/public functions, class/enum methods, `MAKE_CLOSURE` targets, or dynamic calls.
 * - Compacts virtual registers and constant pools (`ints`, `doubles`, `strings`, `symbols`).
 */
class DynamoModuleDcePass(
    private val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val compactRegisters: Boolean = true,
    val compactConstantPool: Boolean = true
) {
    private val livenessAnalyzer = DynamoLivenessAnalyzer()

    fun runModule(module: DynamoModule, pruneInternalFunctions: Boolean = true): DynamoModule =
        runModuleTracked(module, pruneInternalFunctions, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        pruneInternalFunctions: Boolean = true,
        analysisCache: FunctionAnalysisCache? = null
    ): Pair<DynamoModule, Int> {
        val allFns = module.allFunctions()
        val byId = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val byUniqueName = HashMap<String, DynamoFunctionDecl>()
        val nameCounts = HashMap<String, Int>()
        for (fn in allFns) {
            byId[fn.id] = fn
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for (fn in allFns) {
            if (nameCounts[fn.name] == 1) byUniqueName[fn.name] = fn
        }
        fun resolveCallee(sym: String): DynamoFunctionDecl? = byId[sym] ?: byUniqueName[sym]

        val dceModule = module.rewriteAllFunctions { fn ->
            runInternal(fn, ::resolveCallee, analysisCache)
        }

        if (!pruneInternalFunctions) return dceModule to 0

        val reachableIds = computeReachableModuleFunctionIds(dceModule)
        val prunedFunctions = dceModule.functions.filter { fn ->
            fn.isExported ||
                fn.visibility == DynamoVisibility.PUBLIC ||
                fn.id in dceModule.exports ||
                fn.name in dceModule.exports ||
                fn.id in reachableIds
        }
        val prunedCount = dceModule.functions.size - prunedFunctions.size
        return if (prunedCount == 0) {
            dceModule to 0
        } else {
            dceModule.copy(functions = prunedFunctions) to prunedCount
        }
    }

    fun run(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl? = { null }
    ): DynamoFunctionDecl = runInternal(fn, resolveCallee, null)

    private fun runInternal(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        analysisCache: FunctionAnalysisCache?
    ): DynamoFunctionDecl {
        if (fn.blocks.isEmpty()) return fn

        var current = fn
        var changed = true
        while (changed) {
            changed = false
            val withoutDeadWrites = eliminateDeadWritesToUnreadLocals(current, analysisCache)
            if (withoutDeadWrites !== current) {
                current = withoutDeadWrites
                changed = true
            }
            val (afterZeroUse, hasMultiDef) = eliminateZeroUseInstructions(current, resolveCallee)
            if (afterZeroUse !== current) {
                current = afterZeroUse
                changed = true
            }
            if (current.blocks.size > 1 && hasMultiDef) {
                val afterLiveness = eliminateDeadInstructions(current, resolveCallee)
                if (afterLiveness !== current) {
                    current = afterLiveness
                    changed = true
                }
            }
        }

        if (compactRegisters) {
            current = compactVirtualRegisters(current)
        }
        if (compactConstantPool) {
            current = compactPools(current)
        }
        return current
    }

    private fun eliminateZeroUseInstructions(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): Pair<DynamoFunctionDecl, Boolean> {
        val regCount = fn.registerCount
        if (regCount <= 0) return fn to false
        val useCount = IntArray(regCount)
        val defCount = IntArray(regCount)
        for (bIdx in 0 until fn.blocks.size) {
            val instrs = fn.blocks[bIdx].instructions
            for (i in 0 until instrs.size) {
                val instr = instrs[i]
                instr.forEachReadReg { r ->
                    if (r in 0 until regCount) useCount[r]++
                }
                val d = instr.dst
                if (d in 0 until regCount) defCount[d]++
            }
        }
        for (region in fn.tryRegions) {
            val cr = region.catchReg
            if (cr in 0 until regCount) defCount[cr] += 2
        }
        var hasMultiDef = false
        for (r in 0 until regCount) {
            if (defCount[r] > 1) {
                hasMultiDef = true
                break
            }
        }

        var current = fn
        var outerChanged = true
        while (outerChanged) {
            outerChanged = false
            val blocks = current.blocks
            var newBlocks: ArrayList<DynamoBasicBlock>? = null
            for (bIdx in 0 until blocks.size) {
                val block = blocks[bIdx]
                val instrs = block.instructions
                var keptReversed: ArrayList<DynamoInstruction>? = null
                for (i in instrs.size - 1 downTo 0) {
                    val instr = instrs[i]
                    val isNop = instr.opcode == DynamoOpcode.NOP && i < instrs.size - 1
                    val dst = instr.dst
                    val isRemovable = isNop || (
                        !instr.opcode.isTerminator() &&
                            (dst < 0 || (dst in 0 until regCount && useCount[dst] == 0)) &&
                            isDeadEliminableOp(current, instr, resolveCallee)
                        )
                    if (isRemovable) {
                        if (keptReversed == null) {
                            keptReversed = ArrayList(instrs.size - 1)
                            for (k in instrs.size - 1 downTo i + 1) {
                                keptReversed.add(instrs[k])
                            }
                        }
                        if (!isNop) {
                            instr.forEachReadReg { r ->
                                if (r in 0 until regCount && useCount[r] > 0) useCount[r]--
                            }
                        }
                        outerChanged = true
                    } else if (keptReversed != null) {
                        keptReversed.add(instr)
                    }
                }
                if (keptReversed != null) {
                    if (newBlocks == null) {
                        newBlocks = ArrayList(blocks.size)
                        for (k in 0 until bIdx) newBlocks.add(blocks[k])
                    }
                    keptReversed.reverse()
                    newBlocks.add(block.copy(instructions = keptReversed))
                } else if (newBlocks != null) {
                    newBlocks.add(block)
                }
            }
            if (newBlocks != null) {
                current = current.copy(blocks = newBlocks)
            }
        }
        return current to hasMultiDef
    }

    private fun eliminateDeadWritesToUnreadLocals(
        fn: DynamoFunctionDecl,
        analysisCache: FunctionAnalysisCache?
    ): DynamoFunctionDecl {
        val defCounts = analysisCache?.defUse(fn)?.defCounts
        val localDefCounts = defCounts ?: IntArray(fn.registerCount)
        val localAllocRegs = HashSet<Int>()
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.dst in 0 until fn.registerCount) {
                    if (defCounts == null) localDefCounts[instr.dst]++
                    if (instr.opcode == DynamoOpcode.ALLOC_CELL ||
                        instr.opcode == DynamoOpcode.NEW_OBJECT ||
                        instr.opcode == DynamoOpcode.NEW_ARRAY
                    ) {
                        localAllocRegs.add(instr.dst)
                    }
                }
            }
        }
        localAllocRegs.retainAll { reg -> localDefCounts[reg] == 1 }
        if (localAllocRegs.isEmpty()) return fn

        for (block in fn.blocks) {
            for (instr in block.instructions) {
                when (instr.opcode) {
                    DynamoOpcode.STORE_CELL, DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC -> {
                        localAllocRegs.remove(instr.srcB)
                    }
                    DynamoOpcode.SET_INDEX -> {
                        localAllocRegs.remove(instr.srcB)
                        localAllocRegs.remove(instr.srcC)
                    }
                    else -> {
                        instr.forEachReadReg { r -> localAllocRegs.remove(r) }
                    }
                }
            }
        }
        if (localAllocRegs.isEmpty()) return fn

        var changed = false
        val newBlocks = fn.blocks.map { block ->
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)
            for (i in block.instructions.indices) {
                val instr = block.instructions[i]
                val isDeadWrite = when (instr.opcode) {
                    DynamoOpcode.STORE_CELL, DynamoOpcode.SET_FIELD, DynamoOpcode.SET_PROP_IC, DynamoOpcode.SET_INDEX ->
                        instr.srcA in localAllocRegs
                    else -> false
                }
                if (isDeadWrite) {
                    changed = true
                } else {
                    outInstrs.add(instr)
                }
            }
            if (outInstrs.isEmpty()) {
                block
            } else {
                block.copy(instructions = outInstrs)
            }
        }
        return if (!changed) fn else fn.copy(blocks = newBlocks)
    }

    private fun eliminateDeadInstructions(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): DynamoFunctionDecl {
        val liveOutBits = livenessAnalyzer.computeBlockLivenessBitsets(fn).second
        val regCount = fn.registerCount
        var changed = false
        val newBlocks = fn.blocks.mapIndexed { bIdx, block ->
            val live = liveOutBits[bIdx].copyOf()
            val keptReversed = ArrayList<DynamoInstruction>(block.instructions.size)
            var blockChanged = false

            for (i in block.instructions.lastIndex downTo 0) {
                val instr = block.instructions[i]
                if (instr.opcode == DynamoOpcode.NOP && i < block.instructions.lastIndex) {
                    changed = true
                    blockChanged = true
                    continue
                }
                val dst = instr.dst
                val dstLive = dst in 0 until regCount &&
                    (live[dst ushr 6] and (1L shl (dst and 63))) != 0L
                val isRemovable = !instr.opcode.isTerminator() &&
                    (dst < 0 || !dstLive) &&
                    isDeadEliminableOp(fn, instr, resolveCallee)

                if (isRemovable) {
                    changed = true
                    blockChanged = true
                    continue
                }
                keptReversed.add(instr)
                if (dst in 0 until regCount) {
                    live[dst ushr 6] = live[dst ushr 6] and (1L shl (dst and 63)).inv()
                }
                instr.forEachReadReg { r ->
                    if (r in 0 until regCount) {
                        live[r ushr 6] = live[r ushr 6] or (1L shl (r and 63))
                    }
                }
            }
            if (!blockChanged) {
                block
            } else {
                keptReversed.reverse()
                block.copy(instructions = keptReversed)
            }
        }
        return if (!changed) fn else fn.copy(blocks = newBlocks)
    }

    private fun isDeadEliminableOp(
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): Boolean {
        if (instr.dst >= 0 && instr.opcode.isPureValueOp()) return true
        return when (instr.opcode) {
            DynamoOpcode.BOX,
            DynamoOpcode.UNBOX,
            DynamoOpcode.NEW_OBJECT,
            DynamoOpcode.NEW_ARRAY,
            DynamoOpcode.ALLOC_CELL -> instr.dst >= 0
            DynamoOpcode.MEM_LOAD_F64,
            DynamoOpcode.MEM_LOAD_I32,
            DynamoOpcode.MEM_LOAD_I64,
            DynamoOpcode.MEM_LOAD_U8,
            DynamoOpcode.MEM_LEN -> instr.dst >= 0 && DynamoMemoryFlags.isReadOnly(instr.immLong)
            DynamoOpcode.CALL_DIRECT -> {
                val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: return false
                val callee = resolveCallee(sym)
                if (callee != null) {
                    callee.effects.isPure && callee.effects.isNoThrow
                } else {
                    intrinsicRegistry.isPure(sym)
                }
            }
            else -> false
        }
    }

    private fun computeReachableModuleFunctionIds(module: DynamoModule): Set<String> {
        val allFns = module.allFunctions()
        val byId = LinkedHashMap<String, DynamoFunctionDecl>(allFns.size)
        val byName = HashMap<String, MutableList<DynamoFunctionDecl>>()
        for (fn in allFns) {
            byId[fn.id] = fn
            byName.getOrPut(fn.name) { ArrayList() }.add(fn)
        }

        val reachable = HashSet<String>()
        val queue = ArrayDeque<DynamoFunctionDecl>()

        fun mark(fn: DynamoFunctionDecl?) {
            if (fn != null && reachable.add(fn.id)) {
                queue.addLast(fn)
            }
        }

        fun markSymbol(sym: String) {
            byId[sym]?.let { mark(it) }
            byName[sym]?.forEach { mark(it) }
        }

        mark(module.topLevelInit)
        for (exp in module.exports) {
            markSymbol(exp)
        }
        for (fn in module.functions) {
            if (fn.isExported || fn.visibility == DynamoVisibility.PUBLIC) {
                mark(fn)
            }
        }
        for (cls in module.collectAllClasses()) {
            for (ctor in cls.constructors) mark(ctor.function)
            for (m in cls.methods) mark(m.function)
            for (sm in cls.staticMethods) mark(sm.function)
        }
        for (en in module.enums) {
            for (m in en.methods) mark(m.function)
            for (sm in en.staticMethods) mark(sm.function)
        }

        var hasDynamicCall = false
        while (queue.isNotEmpty()) {
            val fn = queue.removeFirst()
            for (nested in fn.nestedFunctions) {
                mark(nested)
            }
            for (block in fn.blocks) {
                for (instr in block.instructions) {
                    when (instr.opcode) {
                        DynamoOpcode.CALL_DIRECT, DynamoOpcode.MAKE_CLOSURE -> {
                            val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                            if (sym != null) markSymbol(sym)
                        }
                        DynamoOpcode.CALL_DYNAMIC, DynamoOpcode.CONSTRUCT -> {
                            hasDynamicCall = true
                        }
                        else -> Unit
                    }
                }
            }
        }

        if (hasDynamicCall) {
            // Dynamic calls may target any named module function reflectively.
            for (fn in module.functions) {
                reachable.add(fn.id)
            }
        }

        return reachable
    }

    private fun compactVirtualRegisters(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        val used = BooleanArray(fn.registerCount)
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.dst in used.indices) used[instr.dst] = true
                if (instr.srcA in used.indices) used[instr.srcA] = true
                if (instr.srcB in used.indices) used[instr.srcB] = true
                if (instr.srcC in used.indices) used[instr.srcC] = true
                for (r in instr.argRegs) {
                    if (r in used.indices) used[r] = true
                }
            }
        }
        for (region in fn.tryRegions) {
            if (region.catchReg in used.indices) used[region.catchReg] = true
        }

        if (used.all { it }) return fn

        val oldToNew = IntArray(fn.registerCount) { -1 }
        val newTypes = ArrayList<DynamoType>(fn.registerCount)
        for (r in 0 until fn.registerCount) {
            if (used[r]) {
                oldToNew[r] = newTypes.size
                newTypes.add(fn.registerTypes[r])
            }
        }

        fun mapReg(r: Int): Int = if (r in oldToNew.indices) oldToNew[r] else -1

        val newBlocks = fn.blocks.map { block ->
            val newInstrs = block.instructions.map { instr ->
                instr.copy(
                    dst = mapReg(instr.dst),
                    srcA = mapReg(instr.srcA),
                    srcB = mapReg(instr.srcB),
                    srcC = mapReg(instr.srcC),
                    argRegs = if (instr.argRegs.isEmpty()) instr.argRegs else IntArray(instr.argRegs.size) { i -> mapReg(instr.argRegs[i]) }
                )
            }
            block.copy(instructions = newInstrs)
        }
        val newTryRegions = fn.tryRegions.map { r ->
            r.copy(catchReg = if (r.catchReg >= 0) mapReg(r.catchReg) else -1)
        }

        return fn.copy(
            blocks = newBlocks,
            tryRegions = newTryRegions,
            registerCount = newTypes.size,
            registerTypes = newTypes
        )
    }

    private fun compactPools(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        val pool = fn.constantPool
        val usedInts = BooleanArray(pool.ints.size)
        val usedDoubles = BooleanArray(pool.doubles.size)
        val usedStrings = BooleanArray(pool.strings.size)
        val usedSymbols = BooleanArray(pool.symbols.size)
        val usedBytes = BooleanArray(pool.byteBlobs.size)
        val usedRegexes = BooleanArray(pool.regexDescriptors.size)
        val usedFormats = BooleanArray(pool.formatTemplates.size)
        val usedArtifacts = BooleanArray(pool.precompiledArtifacts.size)

        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.symbolIndex in usedSymbols.indices) {
                    usedSymbols[instr.symbolIndex] = true
                }
                when (instr.opcode) {
                    DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 -> {
                        if (instr.constIndex in usedInts.indices) usedInts[instr.constIndex] = true
                    }
                    DynamoOpcode.CONST_F64 -> {
                        if (instr.constIndex in usedDoubles.indices) usedDoubles[instr.constIndex] = true
                    }
                    DynamoOpcode.CONST_STR -> {
                        if (instr.constIndex in usedStrings.indices) usedStrings[instr.constIndex] = true
                    }
                    DynamoOpcode.CONST_BYTES -> {
                        if (instr.constIndex in usedBytes.indices) usedBytes[instr.constIndex] = true
                    }
                    DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                        if (instr.constIndex in usedRegexes.indices) usedRegexes[instr.constIndex] = true
                    }
                    DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                        if (instr.constIndex in usedFormats.indices) usedFormats[instr.constIndex] = true
                    }
                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                        if (instr.constIndex in usedArtifacts.indices) usedArtifacts[instr.constIndex] = true
                    }
                    else -> Unit
                }
            }
        }

        if (usedInts.all { it } &&
            usedDoubles.all { it } &&
            usedStrings.all { it } &&
            usedSymbols.all { it } &&
            usedBytes.all { it } &&
            usedRegexes.all { it } &&
            usedFormats.all { it } &&
            usedArtifacts.all { it }
        ) {
            return fn
        }

        val intMap = IntArray(pool.ints.size) { -1 }
        val newInts = ArrayList<Long>()
        for (i in pool.ints.indices) {
            if (usedInts[i]) {
                intMap[i] = newInts.size
                newInts.add(pool.ints[i])
            }
        }

        val doubleMap = IntArray(pool.doubles.size) { -1 }
        val newDoubles = ArrayList<Double>()
        for (i in pool.doubles.indices) {
            if (usedDoubles[i]) {
                doubleMap[i] = newDoubles.size
                newDoubles.add(pool.doubles[i])
            }
        }

        val stringMap = IntArray(pool.strings.size) { -1 }
        val newStrings = ArrayList<String>()
        for (i in pool.strings.indices) {
            if (usedStrings[i]) {
                stringMap[i] = newStrings.size
                newStrings.add(pool.strings[i])
            }
        }

        val symbolMap = IntArray(pool.symbols.size) { -1 }
        val newSymbols = ArrayList<String>()
        for (i in pool.symbols.indices) {
            if (usedSymbols[i]) {
                symbolMap[i] = newSymbols.size
                newSymbols.add(pool.symbols[i])
            }
        }

        val bytesMap = IntArray(pool.byteBlobs.size) { -1 }
        val newBytes = ArrayList<ByteArray>()
        for (i in pool.byteBlobs.indices) {
            if (usedBytes[i]) {
                bytesMap[i] = newBytes.size
                newBytes.add(pool.byteBlobs[i])
            }
        }

        val regexMap = IntArray(pool.regexDescriptors.size) { -1 }
        val newRegexes = ArrayList<DynamoRegexDescriptor>()
        for (i in pool.regexDescriptors.indices) {
            if (usedRegexes[i]) {
                regexMap[i] = newRegexes.size
                newRegexes.add(pool.regexDescriptors[i])
            }
        }

        val formatMap = IntArray(pool.formatTemplates.size) { -1 }
        val newFormats = ArrayList<DynamoFormatTemplateDescriptor>()
        for (i in pool.formatTemplates.indices) {
            if (usedFormats[i]) {
                formatMap[i] = newFormats.size
                newFormats.add(pool.formatTemplates[i])
            }
        }

        val artifactMap = IntArray(pool.precompiledArtifacts.size) { -1 }
        val newArtifacts = ArrayList<DynamoPrecompiledArtifactDescriptor>()
        for (i in pool.precompiledArtifacts.indices) {
            if (usedArtifacts[i]) {
                artifactMap[i] = newArtifacts.size
                newArtifacts.add(pool.precompiledArtifacts[i])
            }
        }

        val newBlocks = fn.blocks.map { block ->
            val newInstrs = block.instructions.map { instr ->
                val newConstIdx = when (instr.opcode) {
                    DynamoOpcode.CONST_I32, DynamoOpcode.CONST_I64 ->
                        if (instr.constIndex in intMap.indices) intMap[instr.constIndex] else instr.constIndex
                    DynamoOpcode.CONST_F64 ->
                        if (instr.constIndex in doubleMap.indices) doubleMap[instr.constIndex] else instr.constIndex
                    DynamoOpcode.CONST_STR ->
                        if (instr.constIndex in stringMap.indices) stringMap[instr.constIndex] else instr.constIndex
                    DynamoOpcode.CONST_BYTES ->
                        if (instr.constIndex in bytesMap.indices) bytesMap[instr.constIndex] else instr.constIndex
                    DynamoOpcode.LOAD_PRECOMPILED_REGEX ->
                        if (instr.constIndex in regexMap.indices) regexMap[instr.constIndex] else instr.constIndex
                    DynamoOpcode.LOAD_FORMAT_TEMPLATE ->
                        if (instr.constIndex in formatMap.indices) formatMap[instr.constIndex] else instr.constIndex
                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT ->
                        if (instr.constIndex in artifactMap.indices) artifactMap[instr.constIndex] else instr.constIndex
                    else -> instr.constIndex
                }
                val newSymIdx = if (instr.symbolIndex in symbolMap.indices) symbolMap[instr.symbolIndex] else instr.symbolIndex
                if (newConstIdx == instr.constIndex && newSymIdx == instr.symbolIndex) {
                    instr
                } else {
                    instr.copy(constIndex = newConstIdx, symbolIndex = newSymIdx)
                }
            }
            block.copy(instructions = newInstrs)
        }

        return fn.copy(
            blocks = newBlocks,
            constantPool = DynamoConstantPool(
                ints = newInts.toLongArray(),
                doubles = newDoubles.toDoubleArray(),
                strings = newStrings.toTypedArray(),
                symbols = newSymbols.toTypedArray(),
                byteBlobs = newBytes.toTypedArray(),
                regexDescriptors = newRegexes.toTypedArray(),
                formatTemplates = newFormats.toTypedArray(),
                precompiledArtifacts = newArtifacts.toTypedArray()
            )
        )
    }
}
