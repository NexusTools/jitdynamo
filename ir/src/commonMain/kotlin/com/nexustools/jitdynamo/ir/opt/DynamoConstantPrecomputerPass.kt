package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFma
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.ErfApproximation
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.math.truncate
import kotlin.math.withSign

private sealed class PrecompVal {
    data class BoolVal(val value: Boolean) : PrecompVal()
    data class I32Val(val value: Int) : PrecompVal()
    data class I64Val(val value: Long) : PrecompVal()
    data class F64Val(val value: Double) : PrecompVal() {
        override fun equals(other: Any?): Boolean =
            other is F64Val && value.toRawBits() == other.value.toRawBits()
        override fun hashCode(): Int = value.toRawBits().hashCode()
    }
    data class StrVal(val value: String) : PrecompVal()
    data object NullVal : PrecompVal()
    data class BytesVal(val value: ByteArray) : PrecompVal() {
        override fun equals(other: Any?): Boolean =
            other is BytesVal && value.contentEquals(other.value)
        override fun hashCode(): Int = value.contentHashCode()
    }
}

/**
 * Compile-time function evaluation (CTFE) and constant precomputation pass:
 * evaluates pure module functions and [DynamoPureIntrinsicRegistry] calls on constant arguments,
 * folds/coarsens `STR_CONCAT_N` and `DYN_CONCAT` chains, promotes byte-sink `CONST_STR` to `CONST_BYTES`,
 * and simplifies constant branches/switches.
 */
class DynamoConstantPrecomputerPass(
    private val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    private val maxCtfeSteps: Int = 10_000,
    private val maxCtfeDepth: Int = 32
) {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module, null).first

    internal fun runModuleTracked(
        module: DynamoModule,
        analysisCache: FunctionAnalysisCache? = null
    ): Pair<DynamoModule, Int> {
        val allFns = module.allFunctions()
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
        fun resolveCallee(sym: String): DynamoFunctionDecl? = byId[sym] ?: byUniqueName[sym]

        var totalFolded = 0
        val updated = module.rewriteAllFunctions { fn ->
            val (nextFn, folded) = runTracked(fn, ::resolveCallee, analysisCache)
            totalFolded += folded
            nextFn
        }
        return updated to totalFolded
    }

    fun run(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl? = { null }
    ): DynamoFunctionDecl = runTracked(fn, resolveCallee, null).first

    private fun runTracked(
        fn: DynamoFunctionDecl,
        resolveCallee: (String) -> DynamoFunctionDecl?,
        analysisCache: FunctionAnalysisCache?
    ): Pair<DynamoFunctionDecl, Int> {
        if (fn.blocks.isEmpty()) return fn to 0

        val poolSession = DynamoConstantPoolSession(fn.constantPool)
        val regTypes = fn.registerTypes.toMutableList()
        var changed = false
        var foldedCount = 0

        val blockCount = fn.blocks.size
        val dom = analysisCache?.domTree(fn) ?: DynamoCfgDomTree(fn)
        val preds = Array(blockCount) { ArrayList<Int>() }
        for (b in fn.blocks.indices) {
            fn.blocks[b].forEachAllSuccessorId { s ->
                if (s in 0 until blockCount) preds[s].add(b)
            }
        }
        val tryHandlers = HashSet<Int>()
        for (r in fn.tryRegions) {
            if (r.catchBlock >= 0) tryHandlers.add(r.catchBlock)
            if (r.finallyBlock >= 0) tryHandlers.add(r.finallyBlock)
        }

        val origRegCount = fn.registerCount
        val defCounts = analysisCache?.defUse(fn)?.defCounts ?: IntArray(origRegCount).also { counts ->
            for (b in fn.blocks) {
                for (instr in b.instructions) {
                    if (instr.dst in 0 until origRegCount) counts[instr.dst]++
                }
            }
            for (r in fn.tryRegions) {
                if (r.catchReg in 0 until origRegCount) counts[r.catchReg]++
            }
        }
        val singleDefConst = arrayOfNulls<PrecompVal>(origRegCount)
        val regVersion = IntArray(origRegCount)
        val copySrc = IntArray(origRegCount) { -1 }
        val copySrcVer = IntArray(origRegCount)
        val copyStamp = IntArray(origRegCount)
        var blockStamp = 0

        val outConstMaps = arrayOfNulls<Map<Int, PrecompVal>>(blockCount)
        val outBlocks = arrayOfNulls<DynamoBasicBlock>(blockCount)

        for (bIdx in dom.rpo) {
            val block = fn.blocks[bIdx]
            blockStamp++
            val constMap = HashMap<Int, PrecompVal>()
            val blockPreds = preds[bIdx]
            if (bIdx != 0 && bIdx !in tryHandlers && blockPreds.isNotEmpty()) {
                var allReady = true
                for (pi in 0 until blockPreds.size) {
                    if (outConstMaps[blockPreds[pi]] == null) {
                        allReady = false
                        break
                    }
                }
                if (allReady) {
                    val first = outConstMaps[blockPreds[0]]!!
                    if (first.isNotEmpty()) {
                        for ((reg, value) in first) {
                            var same = true
                            for (pi in 1 until blockPreds.size) {
                                if (outConstMaps[blockPreds[pi]]?.get(reg) != value) {
                                    same = false
                                    break
                                }
                            }
                            if (same) constMap[reg] = value
                        }
                    }
                }
            }

            fun getConst(reg: Int): PrecompVal? =
                if (reg in 0 until origRegCount && defCounts[reg] <= 1) singleDefConst[reg] else constMap[reg]

            fun setConst(reg: Int, value: PrecompVal) {
                if (reg in 0 until origRegCount && defCounts[reg] <= 1) {
                    singleDefConst[reg] = value
                } else {
                    constMap[reg] = value
                }
            }

            fun clearConst(reg: Int) {
                if (reg in 0 until origRegCount && defCounts[reg] <= 1) {
                    singleDefConst[reg] = null
                } else {
                    constMap.remove(reg)
                }
            }

            // Track local DYN_CONCAT chains and same-type MOVE aliases inside the block.
            val dynConcatOrigin = HashMap<Int, Pair<Int, Int>>()
            var copyCount = 0
            val outInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

            fun resolveCopyReg(reg: Int): Int {
                if (reg < 0) return reg
                var cur = reg
                var steps = 0
                while (cur in copySrc.indices &&
                    copyStamp[cur] == blockStamp &&
                    copySrc[cur] >= 0 &&
                    copySrcVer[cur] == regVersion[copySrc[cur]] &&
                    steps < 16
                ) {
                    val next = copySrc[cur]
                    if (next == cur) break
                    cur = next
                    steps++
                }
                return cur
            }

            fun invalidateCopyReg(reg: Int) {
                if (reg in regVersion.indices) {
                    regVersion[reg]++
                    if (copyStamp[reg] == blockStamp && copySrc[reg] >= 0) {
                        copySrc[reg] = -1
                        copyCount--
                    }
                }
            }

            fun recordCopy(dst: Int, src: Int) {
                if (dst !in copySrc.indices || src < 0) return
                val root = resolveCopyReg(src)
                if (root !in regVersion.indices || root == dst) return
                if (copyStamp[dst] != blockStamp || copySrc[dst] < 0) copyCount++
                copyStamp[dst] = blockStamp
                copySrc[dst] = root
                copySrcVer[dst] = regVersion[root]
            }

            fun rewriteInputs(ins: DynamoInstruction): DynamoInstruction {
                if (copyCount == 0) return ins
                val newSrcA = resolveCopyReg(ins.srcA)
                val newSrcB = resolveCopyReg(ins.srcB)
                val newSrcC = resolveCopyReg(ins.srcC)
                var argsChanged = false
                val newArgs = if (ins.argRegs.isEmpty()) {
                    ins.argRegs
                } else {
                    IntArray(ins.argRegs.size) { i ->
                        val r = resolveCopyReg(ins.argRegs[i])
                        if (r != ins.argRegs[i]) argsChanged = true
                        r
                    }
                }
                return if (newSrcA == ins.srcA && newSrcB == ins.srcB && newSrcC == ins.srcC && !argsChanged) {
                    ins
                } else {
                    changed = true
                    ins.copy(srcA = newSrcA, srcB = newSrcB, srcC = newSrcC, argRegs = newArgs)
                }
            }

            for (rawInstr in block.instructions) {
                var instr = rewriteInputs(rawInstr)
                var extraEmitted = false

                if (instr.opcode == DynamoOpcode.MOVE && instr.dst >= 0) {
                    if (instr.dst == instr.srcA) {
                        instr = DynamoInstruction(DynamoOpcode.NOP, line = instr.line)
                        changed = true
                        foldedCount++
                    } else {
                        val srcConst = getConst(instr.srcA)
                        val dstType = regTypes.getOrNull(instr.dst)
                        if (srcConst != null && dstType != null &&
                            srcConst !is PrecompVal.BytesVal &&
                            dstType == regTypes.getOrNull(instr.srcA)
                        ) {
                            val mat = rawToConstInstr(instr.dst, toRawValue(srcConst), instr.line, poolSession, dstType)
                            if (mat != null) {
                                instr = mat
                                changed = true
                                foldedCount++
                            }
                        }
                    }
                }

                when (instr.opcode) {
                    DynamoOpcode.STR_CONCAT_N -> {
                        val allConsts = instr.argRegs.map { getConst(it) }
                        if (allConsts.all { it != null && toConcatString(it) != null }) {
                            val combined = buildString {
                                for (c in allConsts) append(toConcatString(c!!))
                            }
                            instr = poolSession.constStr(instr.dst, combined, instr.line)
                            changed = true
                            foldedCount++
                        } else {
                            // Coarsen adjacent constant segments inside STR_CONCAT_N.
                            val coarsenedArgs = ArrayList<Int>(instr.argRegs.size)
                            var idx = 0
                            var didCoarsen = false
                            while (idx < instr.argRegs.size) {
                                val firstStr = getConst(instr.argRegs[idx])?.let(::toConcatString)
                                if (firstStr != null) {
                                    var end = idx + 1
                                    val sb = StringBuilder(firstStr)
                                    while (end < instr.argRegs.size) {
                                        val nextStr = getConst(instr.argRegs[end])?.let(::toConcatString) ?: break
                                        sb.append(nextStr)
                                        end++
                                    }
                                    if (end - idx >= 2) {
                                        val mergedReg = regTypes.size
                                        regTypes.add(DynamoType.Str)
                                        val mergedStr = sb.toString()
                                        outInstrs.add(poolSession.constStr(mergedReg, mergedStr, instr.line))
                                        setConst(mergedReg, PrecompVal.StrVal(mergedStr))
                                        coarsenedArgs.add(mergedReg)
                                        didCoarsen = true
                                    } else {
                                        coarsenedArgs.add(instr.argRegs[idx])
                                    }
                                    idx = end
                                } else {
                                    coarsenedArgs.add(instr.argRegs[idx])
                                    idx++
                                }
                            }
                            if (didCoarsen) {
                                instr = if (coarsenedArgs.size == 1 && instr.dst >= 0) {
                                    DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = coarsenedArgs[0], line = instr.line)
                                } else {
                                    instr.copy(argRegs = coarsenedArgs.toIntArray())
                                }
                                changed = true
                            }
                        }
                    }
                    DynamoOpcode.DYN_CONCAT -> {
                        val sa = getConst(instr.srcA)?.let(::toConcatString)
                        val sb = getConst(instr.srcB)?.let(::toConcatString)
                        if (sa != null && sb != null && instr.dst >= 0) {
                            instr = poolSession.constStr(instr.dst, sa + sb, instr.line)
                            changed = true
                            foldedCount++
                        } else if (sb != null && instr.dst >= 0) {
                            // Reassociate (x + "a") + "b" -> x + "ab"
                            val prev = dynConcatOrigin[instr.srcA]
                            if (prev != null) {
                                val prevRight = getConst(prev.second)?.let(::toConcatString)
                                if (prevRight != null) {
                                    val mergedReg = regTypes.size
                                    regTypes.add(DynamoType.Str)
                                    val combined = prevRight + sb
                                    outInstrs.add(poolSession.constStr(mergedReg, combined, instr.line))
                                    setConst(mergedReg, PrecompVal.StrVal(combined))
                                    instr = DynamoInstruction(
                                        DynamoOpcode.DYN_CONCAT,
                                        dst = instr.dst,
                                        srcA = prev.first,
                                        srcB = mergedReg,
                                        line = instr.line
                                    )
                                    changed = true
                                    extraEmitted = true
                                }
                            }
                        }
                    }
                    DynamoOpcode.CALL_DIRECT -> {
                        val sym = fn.constantPool.symbols.getOrNull(instr.symbolIndex) ?: ""
                        val argConsts = instr.argRegs.map { getConst(it) }
                        if (argConsts.all { it != null }) {
                            val rawArgs = argConsts.map { toRawValue(it!!) }
                            val intrinsicRes = if (intrinsicRegistry.isPure(sym)) {
                                intrinsicRegistry.evaluate(sym, rawArgs)
                            } else {
                                DynamoConstantEvalResult.Leave
                            }
                            val evaluated: DynamoConstantEvalResult = if (intrinsicRes is DynamoConstantEvalResult.Value) {
                                intrinsicRes
                            } else {
                                val callee = resolveCallee(sym)
                                if (callee != null && callee.effects.isPure && callee.effects.isNoThrow) {
                                    evaluatePureFunction(callee, rawArgs, resolveCallee)
                                } else {
                                    DynamoConstantEvalResult.Leave
                                }
                            }
                            if (evaluated is DynamoConstantEvalResult.Value && instr.dst >= 0) {
                                val folded = rawToConstInstr(instr.dst, evaluated.value, instr.line, poolSession, regTypes[instr.dst])
                                if (folded != null) {
                                    instr = folded
                                    changed = true
                                    foldedCount++
                                }
                            }
                        }
                    }
                    DynamoOpcode.BRANCH_IF_TRUE -> {
                        val truth = truthinessOf(getConst(instr.srcA))
                        if (truth != null) {
                            instr = DynamoInstruction(
                                DynamoOpcode.JUMP,
                                targetBlock = if (truth) instr.targetBlock else instr.falseBlock,
                                line = instr.line
                            )
                            changed = true
                        }
                    }
                    DynamoOpcode.BRANCH_IF_FALSE -> {
                        val truth = truthinessOf(getConst(instr.srcA))
                        if (truth != null) {
                            instr = DynamoInstruction(
                                DynamoOpcode.JUMP,
                                targetBlock = if (!truth) instr.targetBlock else instr.falseBlock,
                                line = instr.line
                            )
                            changed = true
                        }
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        val c = getConst(instr.srcA)
                        val key = when (c) {
                            is PrecompVal.I32Val -> c.value.toLong()
                            is PrecompVal.I64Val -> c.value
                            else -> null
                        }
                        if (key != null) {
                            var chosen = instr.targetBlock
                            for (i in instr.switchKeys.indices) {
                                if (instr.switchKeys[i] == key) {
                                    chosen = instr.switchTargets[i]
                                    break
                                }
                            }
                            instr = DynamoInstruction(DynamoOpcode.JUMP, targetBlock = chosen, line = instr.line)
                            changed = true
                        }
                    }
                    else -> {
                        val folded = foldLocalTypedInstr(instr, ::getConst, poolSession, regTypes, regTypes.getOrNull(instr.dst))
                        if (folded != null) {
                            instr = folded
                            changed = true
                            if (folded.opcode != DynamoOpcode.MOVE) {
                                foldedCount++
                            }
                        }
                    }
                }

                if (!extraEmitted && instr.opcode == DynamoOpcode.DYN_CONCAT && instr.dst >= 0) {
                    dynConcatOrigin[instr.dst] = instr.srcA to instr.srcB
                } else if (instr.dst >= 0) {
                    dynConcatOrigin.remove(instr.dst)
                }

                outInstrs.add(instr)

                if (instr.dst >= 0) {
                    clearConst(instr.dst)
                    invalidateCopyReg(instr.dst)
                    val dstType = regTypes.getOrNull(instr.dst)
                    when (instr.opcode) {
                        DynamoOpcode.CONST_BOOL -> setConst(instr.dst, PrecompVal.BoolVal(instr.immBool))
                        DynamoOpcode.CONST_I32 -> {
                            val v = (if (instr.constIndex >= 0) poolSession.getIntOrNull(instr.constIndex) ?: instr.immLong else instr.immLong).toInt()
                            setConst(instr.dst, normalizePrecompForType(PrecompVal.I32Val(v), dstType))
                        }
                        DynamoOpcode.CONST_I64 -> {
                            val v = if (instr.constIndex >= 0) poolSession.getIntOrNull(instr.constIndex) ?: instr.immLong else instr.immLong
                            setConst(instr.dst, normalizePrecompForType(PrecompVal.I64Val(v), dstType))
                        }
                        DynamoOpcode.CONST_F64 -> {
                            val v = if (instr.constIndex >= 0) poolSession.getDoubleOrNull(instr.constIndex) ?: instr.immDouble else instr.immDouble
                            setConst(instr.dst, normalizePrecompForType(PrecompVal.F64Val(v), dstType))
                        }
                        DynamoOpcode.CONST_STR -> {
                            val s = poolSession.getStringOrNull(instr.constIndex)
                            if (s != null) setConst(instr.dst, PrecompVal.StrVal(s))
                        }
                        DynamoOpcode.CONST_NULL -> setConst(instr.dst, PrecompVal.NullVal)
                        DynamoOpcode.CONST_BYTES -> {
                            val b = poolSession.getBytesOrNull(instr.constIndex)
                            if (b != null) setConst(instr.dst, PrecompVal.BytesVal(b))
                        }
                        DynamoOpcode.MOVE -> {
                            getConst(instr.srcA)?.let { setConst(instr.dst, normalizePrecompForType(it, dstType)) }
                            if (instr.srcA >= 0 && instr.srcA != instr.dst && dstType != null && dstType == regTypes.getOrNull(instr.srcA)) {
                                recordCopy(instr.dst, instr.srcA)
                            }
                        }
                        else -> Unit
                    }
                }
            }

            outConstMaps[bIdx] = if (constMap.isEmpty()) emptyMap() else constMap
            outBlocks[bIdx] = block.copy(instructions = outInstrs)
        }

        var resultBlocks = outBlocks.mapIndexed { idx, b -> b ?: fn.blocks[idx] }
        val byteSinkResult = promoteByteSinkStrings(resultBlocks, regTypes.size, poolSession, resolveCallee)
        if (byteSinkResult != null) {
            resultBlocks = byteSinkResult
            changed = true
        }

        return if (!changed) {
            fn to 0
        } else {
            fn.copy(
                blocks = resultBlocks,
                registerCount = regTypes.size,
                registerTypes = regTypes,
                constantPool = poolSession.build()
            ) to foldedCount
        }
    }

    private fun promoteByteSinkStrings(
        blocks: List<DynamoBasicBlock>,
        regCount: Int,
        poolSession: DynamoConstantPoolSession,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): List<DynamoBasicBlock>? {
        val defCounts = IntArray(regCount)
        val constStrBlocks = ArrayList<Pair<Int, Int>>()

        for (b in blocks.indices) {
            val instrs = blocks[b].instructions
            for (i in instrs.indices) {
                val ins = instrs[i]
                if (ins.dst in 0 until regCount) {
                    defCounts[ins.dst]++
                    if (ins.opcode == DynamoOpcode.CONST_STR) {
                        constStrBlocks.add(b to i)
                    }
                }
            }
        }
        if (constStrBlocks.isEmpty()) return null

        val candidateRegs = HashSet<Int>()
        for ((b, i) in constStrBlocks) {
            val reg = blocks[b].instructions[i].dst
            if (defCounts[reg] == 1) candidateRegs.add(reg)
        }
        if (candidateRegs.isEmpty()) return null

        val currentPool = poolSession.build()

        val hasByteSinkUse = HashSet<Int>()
        for (block in blocks) {
            for (ins in block.instructions) {
                for (usedReg in ins.readRegisters()) {
                    if (usedReg !in candidateRegs) continue
                    val isSink = isByteSinkUse(ins, usedReg, currentPool, resolveCallee)
                    if (isSink) {
                        hasByteSinkUse.add(usedReg)
                    } else {
                        candidateRegs.remove(usedReg)
                    }
                }
            }
        }
        candidateRegs.retainAll(hasByteSinkUse)
        if (candidateRegs.isEmpty()) return null

        return blocks.map { block ->
            var blockChanged = false
            val newInstrs = block.instructions.map { ins ->
                if (ins.opcode == DynamoOpcode.CONST_STR && ins.dst in candidateRegs) {
                    val str = currentPool.strings.getOrNull(ins.constIndex)
                    if (str != null) {
                        blockChanged = true
                        poolSession.constBytes(ins.dst, str.encodeToByteArray(), ins.line)
                    } else {
                        ins
                    }
                } else {
                    ins
                }
            }
            if (blockChanged) block.copy(instructions = newInstrs) else block
        }
    }

    private fun isByteSinkUse(
        instr: DynamoInstruction,
        reg: Int,
        pool: com.nexustools.jitdynamo.ir.DynamoConstantPool,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): Boolean = when (instr.opcode) {
        DynamoOpcode.CALL_DIRECT -> {
            val sym = pool.symbols.getOrNull(instr.symbolIndex) ?: ""
            val callee = resolveCallee(sym)
            var ok = true
            for (idx in instr.argRegs.indices) {
                if (instr.argRegs[idx] == reg) {
                    val pType = callee?.params?.getOrNull(idx)?.type
                    val byParamType = pType != null && isBytesType(pType)
                    val byBuiltinName = sym.startsWith("bytes.") || sym == "utf8.decode" || sym == "io.writeBytes"
                    if (!byParamType && !byBuiltinName) {
                        ok = false
                        break
                    }
                }
            }
            ok
        }
        DynamoOpcode.UNBOX, DynamoOpcode.DYN_CAST, DynamoOpcode.GUARD_TYPE -> {
            val t = instr.typeArg
            instr.srcA == reg && t != null && isBytesType(t)
        }
        else -> false
    }

    private fun isBytesType(type: DynamoType): Boolean = when (type) {
        is DynamoType.Ref -> type.fqn == "ByteArray" || type.fqn == "kotlin.ByteArray" || type.fqn == "bytes"
        is DynamoType.ArrayOf -> type.elementType == DynamoType.I32
        else -> false
    }

    private fun evaluatePureFunction(
        fn: DynamoFunctionDecl,
        args: List<Any?>,
        resolveCallee: (String) -> DynamoFunctionDecl?
    ): DynamoConstantEvalResult {
        var remainingSteps = maxCtfeSteps

        fun exec(target: DynamoFunctionDecl, callArgs: List<Any?>, depth: Int): DynamoConstantEvalResult {
            if (depth > maxCtfeDepth || target.blocks.isEmpty()) return DynamoConstantEvalResult.Leave
            val regs = arrayOfNulls<Any?>(target.registerCount)
            val pool = target.constantPool
            var blockId = 0
            var ip = 0

            while (remainingSteps-- > 0) {
                val block = target.blocks.getOrNull(blockId) ?: return DynamoConstantEvalResult.Leave
                val instr = block.instructions.getOrNull(ip) ?: return DynamoConstantEvalResult.Leave
                when (instr.opcode) {
                    DynamoOpcode.NOP -> ip++
                    DynamoOpcode.MOVE -> {
                        regs[instr.dst] = regs[instr.srcA]
                        ip++
                    }
                    DynamoOpcode.CONST_I32 -> {
                        val v = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                        regs[instr.dst] = v
                        ip++
                    }
                    DynamoOpcode.CONST_I64 -> {
                        val v = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                        regs[instr.dst] = v
                        ip++
                    }
                    DynamoOpcode.CONST_F64 -> {
                        val v = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                        regs[instr.dst] = v
                        ip++
                    }
                    DynamoOpcode.CONST_BOOL -> {
                        regs[instr.dst] = instr.immBool
                        ip++
                    }
                    DynamoOpcode.CONST_STR -> {
                        regs[instr.dst] = pool.strings[instr.constIndex]
                        ip++
                    }
                    DynamoOpcode.CONST_NULL -> {
                        regs[instr.dst] = null
                        ip++
                    }
                    DynamoOpcode.CONST_BYTES -> {
                        regs[instr.dst] = pool.byteBlobs[instr.constIndex]
                        ip++
                    }
                    DynamoOpcode.LOAD_PARAM -> {
                        val pIdx = instr.immLong.toInt()
                        regs[instr.dst] = callArgs.getOrNull(pIdx)
                        ip++
                    }
                    DynamoOpcode.ADD_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a + b
                        ip++
                    }
                    DynamoOpcode.SUB_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a - b
                        ip++
                    }
                    DynamoOpcode.MUL_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a * b
                        ip++
                    }
                    DynamoOpcode.DIV_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        if (b == 0L) return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a / b
                        ip++
                    }
                    DynamoOpcode.REM_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        if (b == 0L) return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a % b
                        ip++
                    }
                    DynamoOpcode.NEG_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = -a
                        ip++
                    }
                    DynamoOpcode.AND_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a and b
                        ip++
                    }
                    DynamoOpcode.OR_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a or b
                        ip++
                    }
                    DynamoOpcode.XOR_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a xor b
                        ip++
                    }
                    DynamoOpcode.SHL_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a shl b.toInt()
                        ip++
                    }
                    DynamoOpcode.SHR_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a shr b.toInt()
                        ip++
                    }
                    DynamoOpcode.USHR_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a ushr b.toInt()
                        ip++
                    }
                    DynamoOpcode.CMP_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = evalCmpLong(a, b, instr.predicate)
                        ip++
                    }
                    DynamoOpcode.ADD_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a + b
                        ip++
                    }
                    DynamoOpcode.SUB_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a - b
                        ip++
                    }
                    DynamoOpcode.MUL_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a * b
                        ip++
                    }
                    DynamoOpcode.DIV_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a / b
                        ip++
                    }
                    DynamoOpcode.REM_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a % b
                        ip++
                    }
                    DynamoOpcode.NEG_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = -a
                        ip++
                    }
                    DynamoOpcode.CMP_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = evalCmpDouble(a, b, instr.predicate)
                        ip++
                    }
                    DynamoOpcode.CONV_I64_F64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toDouble()
                        ip++
                    }
                    DynamoOpcode.CONV_F64_I64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toLong()
                        ip++
                    }
                    DynamoOpcode.CONV_I32_I64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toInt().toLong()
                        ip++
                    }
                    DynamoOpcode.CONV_I64_I32 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toInt()
                        ip++
                    }
                    DynamoOpcode.ADD_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a + b
                        ip++
                    }
                    DynamoOpcode.SUB_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a - b
                        ip++
                    }
                    DynamoOpcode.MUL_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a * b
                        ip++
                    }
                    DynamoOpcode.DIV_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        if (b == 0) return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a / b
                        ip++
                    }
                    DynamoOpcode.REM_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        if (b == 0) return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a % b
                        ip++
                    }
                    DynamoOpcode.NEG_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = -a
                        ip++
                    }
                    DynamoOpcode.AND_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a and b
                        ip++
                    }
                    DynamoOpcode.OR_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a or b
                        ip++
                    }
                    DynamoOpcode.XOR_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a xor b
                        ip++
                    }
                    DynamoOpcode.SHL_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a shl b
                        ip++
                    }
                    DynamoOpcode.SHR_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a shr b
                        ip++
                    }
                    DynamoOpcode.USHR_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a ushr b
                        ip++
                    }
                    DynamoOpcode.CMP_I32 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        val b = asLong(regs[instr.srcB])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = evalCmpLong(a.toLong(), b.toLong(), instr.predicate)
                        ip++
                    }
                    DynamoOpcode.CONV_I32_F64 -> {
                        val a = asLong(regs[instr.srcA])?.toInt() ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toDouble()
                        ip++
                    }
                    DynamoOpcode.CONV_F64_I32 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toInt()
                        ip++
                    }
                    DynamoOpcode.F64_TO_BITS_I64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.toRawBits()
                        ip++
                    }
                    DynamoOpcode.I64_BITS_TO_F64 -> {
                        val a = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = Double.fromBits(a)
                        ip++
                    }
                    DynamoOpcode.SELECT_I32 -> {
                        val cond = rawTruthiness(regs[instr.srcC]) ?: return DynamoConstantEvalResult.Leave
                        val chosen = asLong(if (cond) regs[instr.srcA] else regs[instr.srcB])?.toInt()
                            ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = chosen
                        ip++
                    }
                    DynamoOpcode.SELECT_I64 -> {
                        val cond = rawTruthiness(regs[instr.srcC]) ?: return DynamoConstantEvalResult.Leave
                        val chosen = asLong(if (cond) regs[instr.srcA] else regs[instr.srcB])
                            ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = chosen
                        ip++
                    }
                    DynamoOpcode.SELECT_F64 -> {
                        val cond = rawTruthiness(regs[instr.srcC]) ?: return DynamoConstantEvalResult.Leave
                        val chosen = asDouble(if (cond) regs[instr.srcA] else regs[instr.srcB])
                            ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = chosen
                        ip++
                    }
                    DynamoOpcode.SQRT_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = sqrt(a)
                        ip++
                    }
                    DynamoOpcode.ABS_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = abs(a)
                        ip++
                    }
                    DynamoOpcode.MIN_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = min(a, b)
                        ip++
                    }
                    DynamoOpcode.MAX_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = max(a, b)
                        ip++
                    }
                    DynamoOpcode.FLOOR_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = floor(a)
                        ip++
                    }
                    DynamoOpcode.CEIL_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = ceil(a)
                        ip++
                    }
                    DynamoOpcode.TRUNC_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = truncate(a)
                        ip++
                    }
                    DynamoOpcode.COPYSIGN_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.withSign(b)
                        ip++
                    }
                    DynamoOpcode.FMA_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        val c = asDouble(regs[instr.srcC]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = DynamoFma.fma(a, b, c)
                        ip++
                    }
                    DynamoOpcode.EXP_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = exp(a)
                        ip++
                    }
                    DynamoOpcode.EXPM1_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = expm1(a)
                        ip++
                    }
                    DynamoOpcode.LOG_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = ln(a)
                        ip++
                    }
                    DynamoOpcode.LOG1P_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = ln1p(a)
                        ip++
                    }
                    DynamoOpcode.POW_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = a.pow(b)
                        ip++
                    }
                    DynamoOpcode.SIN_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = sin(a)
                        ip++
                    }
                    DynamoOpcode.COS_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = cos(a)
                        ip++
                    }
                    DynamoOpcode.TANH_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = tanh(a)
                        ip++
                    }
                    DynamoOpcode.SINH_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = sinh(a)
                        ip++
                    }
                    DynamoOpcode.COSH_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = cosh(a)
                        ip++
                    }
                    DynamoOpcode.ATAN2_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = atan2(a, b)
                        ip++
                    }
                    DynamoOpcode.ERF_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = ErfApproximation.erf(a)
                        ip++
                    }
                    DynamoOpcode.HYPOT_F64 -> {
                        val a = asDouble(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        val b = asDouble(regs[instr.srcB]) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = hypot(a, b)
                        ip++
                    }
                    DynamoOpcode.BOX -> {
                        regs[instr.dst] = regs[instr.srcA]
                        ip++
                    }
                    DynamoOpcode.UNBOX -> {
                        val t = instr.typeArg ?: target.registerTypes[instr.dst]
                        val coerced = coerceScalar(regs[instr.srcA], t) ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = coerced
                        ip++
                    }
                    DynamoOpcode.STR_CONCAT_N -> {
                        val sb = StringBuilder()
                        for (r in instr.argRegs) {
                            val s = scalarToString(regs[r], target.registerTypes.getOrNull(r))
                                ?: return DynamoConstantEvalResult.Leave
                            sb.append(s)
                        }
                        regs[instr.dst] = sb.toString()
                        ip++
                    }
                    DynamoOpcode.DYN_CONCAT -> {
                        val sa = scalarToString(regs[instr.srcA], target.registerTypes.getOrNull(instr.srcA))
                            ?: return DynamoConstantEvalResult.Leave
                        val sb = scalarToString(regs[instr.srcB], target.registerTypes.getOrNull(instr.srcB))
                            ?: return DynamoConstantEvalResult.Leave
                        regs[instr.dst] = sa + sb
                        ip++
                    }
                    DynamoOpcode.CALL_DIRECT -> {
                        val sym = pool.symbols.getOrNull(instr.symbolIndex) ?: return DynamoConstantEvalResult.Leave
                        val subArgs = instr.argRegs.map { regs[it] }
                        val intrinsicRes = if (intrinsicRegistry.isPure(sym)) {
                            intrinsicRegistry.evaluate(sym, subArgs)
                        } else {
                            DynamoConstantEvalResult.Leave
                        }
                        val subRes = if (intrinsicRes is DynamoConstantEvalResult.Value) {
                            intrinsicRes
                        } else {
                            val subFn = resolveCallee(sym)
                            if (subFn != null && subFn.effects.isPure && subFn.effects.isNoThrow) {
                                exec(subFn, subArgs, depth + 1)
                            } else {
                                DynamoConstantEvalResult.Leave
                            }
                        }
                        if (subRes !is DynamoConstantEvalResult.Value) return DynamoConstantEvalResult.Leave
                        if (instr.dst >= 0) regs[instr.dst] = subRes.value
                        ip++
                    }
                    DynamoOpcode.JUMP -> {
                        blockId = instr.targetBlock
                        ip = 0
                    }
                    DynamoOpcode.BRANCH_IF_TRUE -> {
                        val cond = rawTruthiness(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        blockId = if (cond) instr.targetBlock else instr.falseBlock
                        ip = 0
                    }
                    DynamoOpcode.BRANCH_IF_FALSE -> {
                        val cond = rawTruthiness(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        blockId = if (!cond) instr.targetBlock else instr.falseBlock
                        ip = 0
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        val key = asLong(regs[instr.srcA]) ?: return DynamoConstantEvalResult.Leave
                        var chosen = instr.targetBlock
                        for (i in instr.switchKeys.indices) {
                            if (instr.switchKeys[i] == key) {
                                chosen = instr.switchTargets[i]
                                break
                            }
                        }
                        blockId = chosen
                        ip = 0
                    }
                    DynamoOpcode.RETURN -> return DynamoConstantEvalResult.Value(regs[instr.srcA])
                    DynamoOpcode.RETURN_VOID -> return DynamoConstantEvalResult.Value(null)
                    else -> return DynamoConstantEvalResult.Leave
                }
            }
            return DynamoConstantEvalResult.Leave
        }

        return exec(fn, args, 0)
    }

    private fun normalizeLongForType(v: Long, regType: DynamoType?): Long = when (regType) {
        DynamoType.Bool -> if (v != 0L) 1L else 0L
        DynamoType.I8 -> v.toByte().toLong()
        DynamoType.U8 -> v and 0xFFL
        DynamoType.I16 -> v.toShort().toLong()
        DynamoType.I32 -> v.toInt().toLong()
        else -> v
    }

    private fun normalizePrecompForType(v: PrecompVal, regType: DynamoType?): PrecompVal = when (regType) {
        DynamoType.Bool -> asLong(v)?.let { PrecompVal.BoolVal(it != 0L) } ?: v
        DynamoType.I8 -> asLong(v)?.let { PrecompVal.I64Val(it.toByte().toLong()) } ?: v
        DynamoType.U8 -> asLong(v)?.let { PrecompVal.I64Val(it and 0xFFL) } ?: v
        DynamoType.I16 -> asLong(v)?.let { PrecompVal.I64Val(it.toShort().toLong()) } ?: v
        DynamoType.I32 -> asLong(v)?.let { PrecompVal.I32Val(it.toInt()) } ?: v
        DynamoType.F32 -> asDouble(v)?.let { PrecompVal.F64Val(it.toFloat().toDouble()) } ?: v
        else -> v
    }

    private fun foldLocalTypedInstr(
        instr: DynamoInstruction,
        getConst: (Int) -> PrecompVal?,
        pool: DynamoConstantPoolSession,
        regTypes: List<DynamoType>,
        dstType: DynamoType? = null
    ): DynamoInstruction? {
        if (instr.dst < 0) return null
        val a = getConst(instr.srcA)
        val b = getConst(instr.srcB)
        val c = getConst(instr.srcC)
        val aLong = asLong(a)
        val bLong = asLong(b)
        val aDouble = asDouble(a)
        val bDouble = asDouble(b)
        val cDouble = asDouble(c)

        fun foldInt(v: Int): DynamoInstruction = when (dstType) {
            DynamoType.Bool -> pool.constBool(instr.dst, v != 0, instr.line)
            DynamoType.I64 -> pool.constI64(instr.dst, v.toLong(), instr.line)
            else -> pool.constI32(instr.dst, v, instr.line)
        }

        fun foldLong(v: Long): DynamoInstruction = when (dstType) {
            DynamoType.Bool -> pool.constBool(instr.dst, v != 0L, instr.line)
            DynamoType.I32 -> pool.constI32(instr.dst, v.toInt(), instr.line)
            else -> pool.constI64(instr.dst, normalizeLongForType(v, dstType), instr.line)
        }

        fun foldDouble(v: Double): DynamoInstruction =
            pool.constF64(instr.dst, if (dstType == DynamoType.F32) v.toFloat().toDouble() else v, instr.line)

        fun moveIfCompatible(srcReg: Int): DynamoInstruction? =
            if (srcReg >= 0 && regTypes.getOrNull(srcReg) == dstType) {
                DynamoInstruction(DynamoOpcode.MOVE, dst = instr.dst, srcA = srcReg, line = instr.line)
            } else {
                null
            }

        return when (instr.opcode) {
            DynamoOpcode.NEG_I64 -> if (aLong != null) foldLong(-aLong) else null
            DynamoOpcode.NEG_F64 -> if (aDouble != null) foldDouble(-aDouble) else null
            DynamoOpcode.CONV_I64_F64 -> if (aLong != null) foldDouble(aLong.toDouble()) else null
            DynamoOpcode.CONV_F64_I64 -> if (aDouble != null) foldLong(aDouble.toLong()) else null
            DynamoOpcode.CONV_I32_I64 -> if (aLong != null) foldLong(aLong.toInt().toLong()) else null
            DynamoOpcode.CONV_I64_I32 -> if (aLong != null) pool.constI32(instr.dst, aLong.toInt(), instr.line) else null
            DynamoOpcode.ADD_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong + bLong)
                bLong == 0L -> moveIfCompatible(instr.srcA)
                aLong == 0L -> moveIfCompatible(instr.srcB)
                else -> null
            }
            DynamoOpcode.SUB_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong - bLong)
                bLong == 0L -> moveIfCompatible(instr.srcA)
                instr.srcA == instr.srcB && instr.srcA >= 0 -> foldLong(0L)
                else -> null
            }
            DynamoOpcode.MUL_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong * bLong)
                aLong == 0L || bLong == 0L -> foldLong(0L)
                bLong == 1L -> moveIfCompatible(instr.srcA)
                aLong == 1L -> moveIfCompatible(instr.srcB)
                else -> null
            }
            DynamoOpcode.DIV_I64 -> when {
                aLong != null && bLong != null && bLong != 0L -> foldLong(aLong / bLong)
                bLong == 1L -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.REM_I64 -> when {
                aLong != null && bLong != null && bLong != 0L -> foldLong(aLong % bLong)
                bLong == 1L || bLong == -1L -> foldLong(0L)
                else -> null
            }
            DynamoOpcode.AND_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong and bLong)
                aLong == 0L || bLong == 0L -> foldLong(0L)
                bLong == -1L -> moveIfCompatible(instr.srcA)
                aLong == -1L -> moveIfCompatible(instr.srcB)
                instr.srcA == instr.srcB && instr.srcA >= 0 -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.OR_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong or bLong)
                aLong == -1L || bLong == -1L -> foldLong(-1L)
                bLong == 0L -> moveIfCompatible(instr.srcA)
                aLong == 0L -> moveIfCompatible(instr.srcB)
                instr.srcA == instr.srcB && instr.srcA >= 0 -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.XOR_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong xor bLong)
                bLong == 0L -> moveIfCompatible(instr.srcA)
                aLong == 0L -> moveIfCompatible(instr.srcB)
                instr.srcA == instr.srcB && instr.srcA >= 0 -> foldLong(0L)
                else -> null
            }
            DynamoOpcode.SHL_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong shl bLong.toInt())
                bLong != null && (bLong and 63L) == 0L -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.SHR_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong shr bLong.toInt())
                bLong != null && (bLong and 63L) == 0L -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.USHR_I64 -> when {
                aLong != null && bLong != null -> foldLong(aLong ushr bLong.toInt())
                bLong != null && (bLong and 63L) == 0L -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.CMP_I64 -> if (aLong != null && bLong != null) pool.constBool(instr.dst, evalCmpLong(aLong, bLong, instr.predicate), instr.line) else null
            DynamoOpcode.ADD_F64 -> if (aDouble != null && bDouble != null) foldDouble(aDouble + bDouble) else null
            DynamoOpcode.SUB_F64 -> if (aDouble != null && bDouble != null) foldDouble(aDouble - bDouble) else null
            DynamoOpcode.MUL_F64 -> when {
                aDouble != null && bDouble != null -> foldDouble(aDouble * bDouble)
                bDouble == 1.0 -> moveIfCompatible(instr.srcA)
                aDouble == 1.0 -> moveIfCompatible(instr.srcB)
                else -> null
            }
            DynamoOpcode.DIV_F64 -> when {
                aDouble != null && bDouble != null -> foldDouble(aDouble / bDouble)
                bDouble == 1.0 -> moveIfCompatible(instr.srcA)
                else -> null
            }
            DynamoOpcode.REM_F64 -> if (aDouble != null && bDouble != null) foldDouble(aDouble % bDouble) else null
            DynamoOpcode.CMP_F64 -> if (aDouble != null && bDouble != null) pool.constBool(instr.dst, evalCmpDouble(aDouble, bDouble, instr.predicate), instr.line) else null
            DynamoOpcode.NEG_I32 -> if (aLong != null) foldInt(-aLong.toInt()) else null
            DynamoOpcode.CONV_I32_F64 -> if (aLong != null) foldDouble(aLong.toInt().toDouble()) else null
            DynamoOpcode.CONV_F64_I32 -> if (aDouble != null) foldInt(aDouble.toInt()) else null
            DynamoOpcode.F64_TO_BITS_I64 -> if (aDouble != null) foldLong(aDouble.toRawBits()) else null
            DynamoOpcode.I64_BITS_TO_F64 -> if (aLong != null) foldDouble(Double.fromBits(aLong)) else null
            DynamoOpcode.ADD_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai + bi)
                    bi == 0 -> moveIfCompatible(instr.srcA)
                    ai == 0 -> moveIfCompatible(instr.srcB)
                    else -> null
                }
            }
            DynamoOpcode.SUB_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai - bi)
                    bi == 0 -> moveIfCompatible(instr.srcA)
                    instr.srcA == instr.srcB && instr.srcA >= 0 -> foldInt(0)
                    else -> null
                }
            }
            DynamoOpcode.MUL_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai * bi)
                    ai == 0 || bi == 0 -> foldInt(0)
                    bi == 1 -> moveIfCompatible(instr.srcA)
                    ai == 1 -> moveIfCompatible(instr.srcB)
                    else -> null
                }
            }
            DynamoOpcode.DIV_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null && bi != 0 -> foldInt(ai / bi)
                    bi == 1 -> moveIfCompatible(instr.srcA)
                    else -> null
                }
            }
            DynamoOpcode.REM_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null && bi != 0 -> foldInt(ai % bi)
                    bi == 1 || bi == -1 -> foldInt(0)
                    else -> null
                }
            }
            DynamoOpcode.AND_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai and bi)
                    ai == 0 || bi == 0 -> foldInt(0)
                    bi == -1 -> moveIfCompatible(instr.srcA)
                    ai == -1 -> moveIfCompatible(instr.srcB)
                    instr.srcA == instr.srcB && instr.srcA >= 0 -> moveIfCompatible(instr.srcA)
                    else -> null
                }
            }
            DynamoOpcode.OR_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai or bi)
                    ai == -1 || bi == -1 -> foldInt(-1)
                    bi == 0 -> moveIfCompatible(instr.srcA)
                    ai == 0 -> moveIfCompatible(instr.srcB)
                    instr.srcA == instr.srcB && instr.srcA >= 0 -> moveIfCompatible(instr.srcA)
                    else -> null
                }
            }
            DynamoOpcode.XOR_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai xor bi)
                    bi == 0 -> moveIfCompatible(instr.srcA)
                    ai == 0 -> moveIfCompatible(instr.srcB)
                    instr.srcA == instr.srcB && instr.srcA >= 0 -> foldInt(0)
                    else -> null
                }
            }
            DynamoOpcode.SHL_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai shl bi)
                    bi != null && (bi and 31) == 0 -> moveIfCompatible(instr.srcA)
                    else -> null
                }
            }
            DynamoOpcode.SHR_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai shr bi)
                    bi != null && (bi and 31) == 0 -> moveIfCompatible(instr.srcA)
                    else -> null
                }
            }
            DynamoOpcode.USHR_I32 -> {
                val ai = aLong?.toInt()
                val bi = bLong?.toInt()
                when {
                    ai != null && bi != null -> foldInt(ai ushr bi)
                    bi != null && (bi and 31) == 0 -> moveIfCompatible(instr.srcA)
                    else -> null
                }
            }
            DynamoOpcode.CMP_I32 -> if (aLong != null && bLong != null) pool.constBool(instr.dst, evalCmpLong(aLong.toInt().toLong(), bLong.toInt().toLong(), instr.predicate), instr.line) else null
            DynamoOpcode.SELECT_I32, DynamoOpcode.SELECT_I64, DynamoOpcode.SELECT_F64 -> {
                val truth = truthinessOf(c)
                if (truth != null) {
                    val chosenReg = if (truth) instr.srcA else instr.srcB
                    val chosenConst = if (truth) a else b
                    if (chosenConst != null) {
                        rawToConstInstr(instr.dst, toRawValue(chosenConst), instr.line, pool, dstType ?: DynamoType.Dynamic)
                    } else {
                        moveIfCompatible(chosenReg)
                    }
                } else if (instr.srcA == instr.srcB && instr.srcA >= 0) {
                    moveIfCompatible(instr.srcA)
                } else {
                    null
                }
            }
            DynamoOpcode.SQRT_F64 -> if (aDouble != null) foldDouble(sqrt(aDouble)) else null
            DynamoOpcode.ABS_F64 -> if (aDouble != null) foldDouble(abs(aDouble)) else null
            DynamoOpcode.MIN_F64 -> if (aDouble != null && bDouble != null) foldDouble(min(aDouble, bDouble)) else null
            DynamoOpcode.MAX_F64 -> if (aDouble != null && bDouble != null) foldDouble(max(aDouble, bDouble)) else null
            DynamoOpcode.FLOOR_F64 -> if (aDouble != null) foldDouble(floor(aDouble)) else null
            DynamoOpcode.CEIL_F64 -> if (aDouble != null) foldDouble(ceil(aDouble)) else null
            DynamoOpcode.TRUNC_F64 -> if (aDouble != null) foldDouble(truncate(aDouble)) else null
            DynamoOpcode.COPYSIGN_F64 -> if (aDouble != null && bDouble != null) foldDouble(aDouble.withSign(bDouble)) else null
            DynamoOpcode.FMA_F64 -> if (aDouble != null && bDouble != null && cDouble != null) foldDouble(DynamoFma.fma(aDouble, bDouble, cDouble)) else null
            DynamoOpcode.EXP_F64 -> if (aDouble != null) foldDouble(exp(aDouble)) else null
            DynamoOpcode.EXPM1_F64 -> if (aDouble != null) foldDouble(expm1(aDouble)) else null
            DynamoOpcode.LOG_F64 -> if (aDouble != null) foldDouble(ln(aDouble)) else null
            DynamoOpcode.LOG1P_F64 -> if (aDouble != null) foldDouble(ln1p(aDouble)) else null
            DynamoOpcode.POW_F64 -> if (aDouble != null && bDouble != null) foldDouble(aDouble.pow(bDouble)) else null
            DynamoOpcode.SIN_F64 -> if (aDouble != null) foldDouble(sin(aDouble)) else null
            DynamoOpcode.COS_F64 -> if (aDouble != null) foldDouble(cos(aDouble)) else null
            DynamoOpcode.TANH_F64 -> if (aDouble != null) foldDouble(tanh(aDouble)) else null
            DynamoOpcode.SINH_F64 -> if (aDouble != null) foldDouble(sinh(aDouble)) else null
            DynamoOpcode.COSH_F64 -> if (aDouble != null) foldDouble(cosh(aDouble)) else null
            DynamoOpcode.ATAN2_F64 -> if (aDouble != null && bDouble != null) foldDouble(atan2(aDouble, bDouble)) else null
            DynamoOpcode.ERF_F64 -> if (aDouble != null) foldDouble(ErfApproximation.erf(aDouble)) else null
            DynamoOpcode.HYPOT_F64 -> if (aDouble != null && bDouble != null) foldDouble(hypot(aDouble, bDouble)) else null
            else -> null
        }
    }

    private fun rawToConstInstr(
        dst: Int,
        value: Any?,
        line: Int,
        pool: DynamoConstantPoolSession,
        regType: DynamoType
    ): DynamoInstruction? = when {
        value == null -> pool.constNull(dst, line)
        value is Boolean -> pool.constBool(dst, value, line)
        DynamoPlatformNumbers.isFloatingPoint(value) -> pool.constF64(dst, (value as Number).toDouble(), line)
        value is Int -> when (regType) {
            DynamoType.I64 -> pool.constI64(dst, value.toLong(), line)
            DynamoType.F64, DynamoType.F32 -> pool.constF64(dst, value.toDouble(), line)
            else -> pool.constI32(dst, value, line)
        }
        value is Long -> if (regType == DynamoType.I32) pool.constI32(dst, value.toInt(), line) else pool.constI64(dst, value, line)
        value is String -> pool.constStr(dst, value, line)
        value is ByteArray -> pool.constBytes(dst, value, line)
        else -> null
    }

    private fun toRawValue(v: PrecompVal): Any? = when (v) {
        is PrecompVal.BoolVal -> v.value
        is PrecompVal.I32Val -> v.value
        is PrecompVal.I64Val -> v.value
        is PrecompVal.F64Val -> v.value
        is PrecompVal.StrVal -> v.value
        is PrecompVal.NullVal -> null
        is PrecompVal.BytesVal -> v.value
    }

    private fun toConcatString(v: PrecompVal): String? = when (v) {
        is PrecompVal.StrVal -> v.value
        is PrecompVal.I32Val -> v.value.toString()
        is PrecompVal.I64Val -> v.value.toString()
        is PrecompVal.F64Val -> DynamoPlatformNumbers.formatF64Canonical(v.value)
        is PrecompVal.BoolVal -> v.value.toString()
        is PrecompVal.NullVal -> "null"
        is PrecompVal.BytesVal -> null
    }

    private fun scalarToString(v: Any?, declaredType: DynamoType? = null): String? = when {
        v == null -> "null"
        v is String || v is Boolean -> v.toString()
        (declaredType == DynamoType.F64 || declaredType == DynamoType.F32) && v is Number ->
            DynamoPlatformNumbers.formatF64Canonical(v.toDouble())
        v is Double -> if (DynamoPlatformNumbers.isFloatingPoint(v)) DynamoPlatformNumbers.formatF64Canonical(v) else v.toString()
        v is Float -> DynamoPlatformNumbers.formatF64Canonical(v.toDouble())
        v is Int || v is Long -> v.toString()
        else -> null
    }

    private fun coerceScalar(v: Any?, t: DynamoType): Any? = when (t) {
        DynamoType.Bool -> rawTruthiness(v)
        DynamoType.I32 -> asLong(v)?.toInt()
        DynamoType.I64 -> asLong(v)
        DynamoType.F64 -> asDouble(v)
        DynamoType.Str -> if (v == null) null else scalarToString(v)
        DynamoType.Dynamic -> v
        is DynamoType.Nullable -> if (v == null) null else coerceScalar(v, t.inner)
        else -> null
    }

    private fun truthinessOf(v: PrecompVal?): Boolean? = when (v) {
        is PrecompVal.BoolVal -> v.value
        is PrecompVal.I32Val -> v.value != 0
        is PrecompVal.I64Val -> v.value != 0L
        is PrecompVal.F64Val -> v.value != 0.0 && !v.value.isNaN()
        is PrecompVal.StrVal -> v.value.isNotEmpty()
        is PrecompVal.NullVal -> false
        is PrecompVal.BytesVal -> true
        null -> null
    }

    private fun rawTruthiness(v: Any?): Boolean? = when {
        v == null -> false
        v is Boolean -> v
        DynamoPlatformNumbers.isFloatingPoint(v) -> {
            val d = (v as Number).toDouble()
            d != 0.0 && !d.isNaN()
        }
        v is Int -> v != 0
        v is Long -> v != 0L
        v is String -> v.isNotEmpty()
        v is ByteArray -> true
        else -> null
    }

    private fun asLong(v: PrecompVal?): Long? = when (v) {
        is PrecompVal.I32Val -> v.value.toLong()
        is PrecompVal.I64Val -> v.value
        is PrecompVal.BoolVal -> if (v.value) 1L else 0L
        else -> null
    }

    private fun asLong(v: Any?): Long? = when {
        v is Long -> v
        DynamoPlatformNumbers.isIntegral32OrSmaller(v) -> (v as Number).toLong()
        v is Boolean -> if (v) 1L else 0L
        else -> null
    }

    private fun asDouble(v: PrecompVal?): Double? = when (v) {
        is PrecompVal.F64Val -> v.value
        is PrecompVal.I32Val -> v.value.toDouble()
        is PrecompVal.I64Val -> v.value.toDouble()
        else -> null
    }

    private fun asDouble(v: Any?): Double? = when (v) {
        is Double -> v
        is Float -> v.toDouble()
        is Long -> v.toDouble()
        is Int -> v.toDouble()
        else -> null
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
}
