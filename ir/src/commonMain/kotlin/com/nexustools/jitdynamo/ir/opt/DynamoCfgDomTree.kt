package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion

internal data class NaturalLoopInfo(
    val header: Int,
    val body: Set<Int>,
    val backEdgeSources: List<Int>
)

internal class DynamoCfgDomTree(fn: DynamoFunctionDecl) {
    val blockCount: Int = fn.blocks.size
    val preds: Array<ArrayList<Int>> = Array(blockCount) { ArrayList() }
    val succs: Array<ArrayList<Int>> = Array(blockCount) { ArrayList() }
    val reachable: BooleanArray = BooleanArray(blockCount)
    val rpo: IntArray
    val rpoIndex: IntArray = IntArray(blockCount) { -1 }
    val idom: IntArray = IntArray(blockCount) { -1 }
    val domChildren: Array<ArrayList<Int>> = Array(blockCount) { ArrayList() }

    init {
        val seenSucc = BooleanArray(blockCount)
        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            val succList = succs[b]
            block.forEachAllSuccessorId { s ->
                if (s in 0 until blockCount && !seenSucc[s]) {
                    seenSucc[s] = true
                    succList.add(s)
                    preds[s].add(b)
                }
            }
            for (region in fn.tryRegions) {
                if (b in region.tryStartBlock..region.tryEndBlock) {
                    val c = region.catchBlock
                    if (c in 0 until blockCount && !seenSucc[c]) {
                        seenSucc[c] = true
                        succList.add(c)
                        preds[c].add(b)
                    }
                    val f = region.finallyBlock
                    if (f in 0 until blockCount && !seenSucc[f]) {
                        seenSucc[f] = true
                        succList.add(f)
                        preds[f].add(b)
                    }
                }
            }
            for (i in succList.indices) {
                seenSucc[succList[i]] = false
            }
        }

        val postorder = ArrayList<Int>(blockCount)
        if (blockCount > 0) {
            val visited = BooleanArray(blockCount)
            val stackBlock = IntArray(blockCount)
            val stackEdge = IntArray(blockCount)
            var sp = 0
            visited[0] = true
            reachable[0] = true
            stackBlock[0] = 0
            stackEdge[0] = 0
            while (sp >= 0) {
                val b = stackBlock[sp]
                val edgeIdx = stackEdge[sp]
                val sList = succs[b]
                if (edgeIdx < sList.size) {
                    stackEdge[sp] = edgeIdx + 1
                    val next = sList[edgeIdx]
                    if (!visited[next]) {
                        visited[next] = true
                        reachable[next] = true
                        sp++
                        stackBlock[sp] = next
                        stackEdge[sp] = 0
                    }
                } else {
                    postorder.add(b)
                    sp--
                }
            }
        }
        postorder.reverse()
        rpo = postorder.toIntArray()
        for (i in rpo.indices) {
            rpoIndex[rpo[i]] = i
        }

        if (blockCount > 0) {
            idom[0] = 0
            var changed = true
            while (changed) {
                changed = false
                for (b in rpo) {
                    if (b == 0) continue
                    var newIdom = -1
                    for (p in preds[b]) {
                        if (idom[p] != -1) {
                            newIdom = if (newIdom == -1) p else intersect(p, newIdom)
                        }
                    }
                    if (newIdom != -1 && idom[b] != newIdom) {
                        idom[b] = newIdom
                        changed = true
                    }
                }
            }
            for (b in rpo) {
                if (b != 0 && idom[b] >= 0) {
                    domChildren[idom[b]].add(b)
                }
            }
        }
    }

    private fun intersect(b1Init: Int, b2Init: Int): Int {
        var f1 = b1Init
        var f2 = b2Init
        while (f1 != f2) {
            while (rpoIndex[f1] > rpoIndex[f2]) {
                f1 = idom[f1]
            }
            while (rpoIndex[f2] > rpoIndex[f1]) {
                f2 = idom[f2]
            }
        }
        return f1
    }

    fun dominates(dom: Int, node: Int): Boolean {
        if (dom < 0 || node < 0 || !reachable[dom] || !reachable[node]) return false
        var cur = node
        while (cur != dom) {
            if (cur == 0 || idom[cur] < 0) return false
            cur = idom[cur]
        }
        return true
    }

    fun computeNaturalLoops(fn: DynamoFunctionDecl): List<NaturalLoopInfo> {
        val words = (blockCount + 63) ushr 6
        if (words == 0) return emptyList()
        val byHeader = LinkedHashMap<Int, Pair<LongArray, ArrayList<Int>>>()
        for (u in rpo) {
            fn.blocks[u].forEachAllSuccessorId { h ->
                if (h in 0 until blockCount && dominates(h, u)) {
                    val entry = byHeader.getOrPut(h) {
                        val bits = LongArray(words)
                        bits[h ushr 6] = bits[h ushr 6] or (1L shl (h and 63))
                        bits to ArrayList()
                    }
                    entry.second.add(u)
                    val bodyBits = entry.first
                    val uMask = 1L shl (u and 63)
                    if (u != h && (bodyBits[u ushr 6] and uMask) == 0L) {
                        bodyBits[u ushr 6] = bodyBits[u ushr 6] or uMask
                        val stack = ArrayDeque<Int>()
                        stack.addLast(u)
                        while (stack.isNotEmpty()) {
                            val x = stack.removeLast()
                            for (p in preds[x]) {
                                if (reachable[p]) {
                                    val pWord = p ushr 6
                                    val pMask = 1L shl (p and 63)
                                    if ((bodyBits[pWord] and pMask) == 0L) {
                                        bodyBits[pWord] = bodyBits[pWord] or pMask
                                        stack.addLast(p)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return byHeader.entries.map { (header, pair) ->
            val bodySet = HashSet<Int>()
            val bits = pair.first
            for (w in bits.indices) {
                var word = bits[w]
                val base = w shl 6
                while (word != 0L) {
                    val bit = word.countTrailingZeroBits()
                    bodySet.add(base + bit)
                    word = word and (word - 1L)
                }
            }
            NaturalLoopInfo(header = header, body = bodySet, backEdgeSources = pair.second)
        }.sortedBy { it.body.size }
    }

    fun computeLoopNestingDepth(fn: DynamoFunctionDecl): IntArray {
        val depths = IntArray(blockCount)
        for (loop in computeNaturalLoops(fn)) {
            for (b in loop.body) {
                depths[b]++
            }
        }
        return depths
    }
}

internal inline fun com.nexustools.jitdynamo.ir.DynamoBasicBlock.forEachAllSuccessorId(action: (Int) -> Unit) {
    terminatorOrNull()?.forEachSuccessor(action)
}

internal fun com.nexustools.jitdynamo.ir.DynamoBasicBlock.allSuccessorIds(): List<Int> =
    terminatorOrNull()?.successorBlocks() ?: emptyList()

internal fun DynamoInstruction.remapBlockTargets(oldToNew: IntArray): DynamoInstruction = when (opcode) {
    DynamoOpcode.JUMP -> copy(targetBlock = oldToNew[targetBlock])
    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> copy(
        targetBlock = oldToNew[targetBlock],
        falseBlock = oldToNew[falseBlock]
    )
    DynamoOpcode.GUARD_TYPE -> if (targetBlock >= 0 || falseBlock >= 0) {
        copy(
            targetBlock = if (targetBlock >= 0) oldToNew[targetBlock] else -1,
            falseBlock = if (falseBlock >= 0) oldToNew[falseBlock] else -1
        )
    } else {
        this
    }
    DynamoOpcode.SWITCH_TABLE -> copy(
        targetBlock = oldToNew[targetBlock],
        switchTargets = IntArray(switchTargets.size) { i -> oldToNew[switchTargets[i]] }
    )
    else -> this
}

internal fun DynamoInstruction.canThrowException(): Boolean = when (opcode) {
    DynamoOpcode.NOP,
    DynamoOpcode.MOVE,
    DynamoOpcode.CONST_I32,
    DynamoOpcode.CONST_I64,
    DynamoOpcode.CONST_F64,
    DynamoOpcode.CONST_BOOL,
    DynamoOpcode.CONST_STR,
    DynamoOpcode.CONST_NULL,
    DynamoOpcode.CONST_BYTES,
    DynamoOpcode.LOAD_PARAM,
    DynamoOpcode.LOAD_THIS,
    DynamoOpcode.LOAD_PRECOMPILED_REGEX,
    DynamoOpcode.LOAD_FORMAT_TEMPLATE,
    DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
    DynamoOpcode.ADD_I64,
    DynamoOpcode.SUB_I64,
    DynamoOpcode.MUL_I64,
    DynamoOpcode.NEG_I64,
    DynamoOpcode.AND_I64,
    DynamoOpcode.OR_I64,
    DynamoOpcode.XOR_I64,
    DynamoOpcode.SHL_I64,
    DynamoOpcode.SHR_I64,
    DynamoOpcode.USHR_I64,
    DynamoOpcode.CMP_I64,
    DynamoOpcode.ADD_F64,
    DynamoOpcode.SUB_F64,
    DynamoOpcode.MUL_F64,
    DynamoOpcode.DIV_F64,
    DynamoOpcode.REM_F64,
    DynamoOpcode.NEG_F64,
    DynamoOpcode.CMP_F64,
    DynamoOpcode.CONV_I64_F64,
    DynamoOpcode.CONV_F64_I64,
    DynamoOpcode.CONV_I32_I64,
    DynamoOpcode.CONV_I64_I32,
    DynamoOpcode.ADD_I32,
    DynamoOpcode.SUB_I32,
    DynamoOpcode.MUL_I32,
    DynamoOpcode.NEG_I32,
    DynamoOpcode.AND_I32,
    DynamoOpcode.OR_I32,
    DynamoOpcode.XOR_I32,
    DynamoOpcode.SHL_I32,
    DynamoOpcode.SHR_I32,
    DynamoOpcode.USHR_I32,
    DynamoOpcode.CMP_I32,
    DynamoOpcode.CONV_I32_F64,
    DynamoOpcode.CONV_F64_I32,
    DynamoOpcode.F64_TO_BITS_I64,
    DynamoOpcode.I64_BITS_TO_F64,
    DynamoOpcode.SELECT_I32,
    DynamoOpcode.SELECT_I64,
    DynamoOpcode.SELECT_F64,
    DynamoOpcode.SQRT_F64,
    DynamoOpcode.ABS_F64,
    DynamoOpcode.MIN_F64,
    DynamoOpcode.MAX_F64,
    DynamoOpcode.FLOOR_F64,
    DynamoOpcode.CEIL_F64,
    DynamoOpcode.TRUNC_F64,
    DynamoOpcode.COPYSIGN_F64,
    DynamoOpcode.FMA_F64,
    DynamoOpcode.EXP_F64,
    DynamoOpcode.EXPM1_F64,
    DynamoOpcode.LOG_F64,
    DynamoOpcode.LOG1P_F64,
    DynamoOpcode.POW_F64,
    DynamoOpcode.SIN_F64,
    DynamoOpcode.COS_F64,
    DynamoOpcode.TANH_F64,
    DynamoOpcode.SINH_F64,
    DynamoOpcode.COSH_F64,
    DynamoOpcode.ATAN2_F64,
    DynamoOpcode.ERF_F64,
    DynamoOpcode.HYPOT_F64,
    DynamoOpcode.JUMP,
    DynamoOpcode.BRANCH_IF_TRUE,
    DynamoOpcode.BRANCH_IF_FALSE,
    DynamoOpcode.SWITCH_TABLE,
    DynamoOpcode.RETURN,
    DynamoOpcode.RETURN_VOID,
    DynamoOpcode.CATCH_EXCEPTION -> false
    DynamoOpcode.MEM_LOAD_F64,
    DynamoOpcode.MEM_LOAD_I32,
    DynamoOpcode.MEM_LOAD_I64,
    DynamoOpcode.MEM_LOAD_U8,
    DynamoOpcode.MEM_LEN -> !DynamoMemoryFlags.isReadOnly(immLong)
    else -> true
}

internal fun DynamoOpcode.isPureValueOp(): Boolean = isPure() || when (this) {
    DynamoOpcode.CONST_BYTES,
    DynamoOpcode.LOAD_PRECOMPILED_REGEX,
    DynamoOpcode.LOAD_FORMAT_TEMPLATE,
    DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
    DynamoOpcode.STR_CONCAT_N -> true
    else -> false
}

internal fun activeTryRegionSet(blockId: Int, tryRegions: List<DynamoTryRegion>): Set<Int> {
    if (tryRegions.isEmpty()) return emptySet()
    val set = HashSet<Int>()
    for (idx in tryRegions.indices) {
        val r = tryRegions[idx]
        if (blockId in r.tryStartBlock..r.tryEndBlock) {
            set.add(idx)
        }
    }
    return set
}

internal inline fun <T> mapListPreservingIdentity(
    list: List<T>,
    transform: (T) -> T
): List<T> {
    if (list.isEmpty()) return list
    var copy: ArrayList<T>? = null
    for (i in list.indices) {
        val orig = list[i]
        val mapped = transform(orig)
        if (mapped !== orig) {
            val out = copy ?: ArrayList<T>(list.size).also { arr ->
                for (j in 0 until i) arr.add(list[j])
                copy = arr
            }
            out.add(mapped)
        } else {
            copy?.add(orig)
        }
    }
    return copy ?: list
}

internal fun DynamoFunctionDecl.mapFunctionsRecursively(
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoFunctionDecl {
    val updatedNested = mapListPreservingIdentity(nestedFunctions) { it.mapFunctionsRecursively(transform) }
    val withNested = if (updatedNested === nestedFunctions) this else copy(nestedFunctions = updatedNested)
    return transform(withNested)
}

internal fun DynamoModule.collectAllClasses(): List<DynamoClassDecl> = buildList {
    fun visitClass(cls: DynamoClassDecl) {
        add(cls)
        for (nested in cls.nestedClasses) {
            visitClass(nested)
        }
    }
    fun visitNamespace(ns: DynamoNamespaceDecl) {
        for (cls in ns.classes) visitClass(cls)
        for (sub in ns.namespaces) visitNamespace(sub)
    }
    for (cls in classes) {
        visitClass(cls)
    }
    for (ns in namespaces) {
        visitNamespace(ns)
    }
}

internal fun DynamoModule.rewriteAllFunctions(
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoModule {
    fun rewriteClass(cls: DynamoClassDecl): DynamoClassDecl {
        val newCtors = mapListPreservingIdentity(cls.constructors) { ctor ->
            val nf = ctor.function.mapFunctionsRecursively(transform)
            if (nf === ctor.function) ctor else ctor.copy(function = nf)
        }
        val newMethods = mapListPreservingIdentity(cls.methods) { m ->
            val nf = m.function.mapFunctionsRecursively(transform)
            if (nf === m.function) m else m.copy(function = nf)
        }
        val newStaticMethods = mapListPreservingIdentity(cls.staticMethods) { m ->
            val nf = m.function.mapFunctionsRecursively(transform)
            if (nf === m.function) m else m.copy(function = nf)
        }
        val newNested = mapListPreservingIdentity(cls.nestedClasses, ::rewriteClass)
        return if (newCtors === cls.constructors &&
            newMethods === cls.methods &&
            newStaticMethods === cls.staticMethods &&
            newNested === cls.nestedClasses
        ) {
            cls
        } else {
            cls.copy(
                constructors = newCtors,
                methods = newMethods,
                staticMethods = newStaticMethods,
                nestedClasses = newNested
            )
        }
    }

    fun rewriteEnum(en: DynamoEnumDecl): DynamoEnumDecl {
        val newMethods = mapListPreservingIdentity(en.methods) { m ->
            val nf = m.function.mapFunctionsRecursively(transform)
            if (nf === m.function) m else m.copy(function = nf)
        }
        val newStaticMethods = mapListPreservingIdentity(en.staticMethods) { m ->
            val nf = m.function.mapFunctionsRecursively(transform)
            if (nf === m.function) m else m.copy(function = nf)
        }
        return if (newMethods === en.methods && newStaticMethods === en.staticMethods) {
            en
        } else {
            en.copy(methods = newMethods, staticMethods = newStaticMethods)
        }
    }

    fun rewriteNamespace(ns: DynamoNamespaceDecl): DynamoNamespaceDecl {
        val newFns = mapListPreservingIdentity(ns.functions) { it.mapFunctionsRecursively(transform) }
        val newClasses = mapListPreservingIdentity(ns.classes, ::rewriteClass)
        val newEnums = mapListPreservingIdentity(ns.enums, ::rewriteEnum)
        val newNamespaces = mapListPreservingIdentity(ns.namespaces, ::rewriteNamespace)
        return if (newFns === ns.functions &&
            newClasses === ns.classes &&
            newEnums === ns.enums &&
            newNamespaces === ns.namespaces
        ) {
            ns
        } else {
            ns.copy(
                functions = newFns,
                classes = newClasses,
                enums = newEnums,
                namespaces = newNamespaces
            )
        }
    }

    val newInit = topLevelInit?.let { it.mapFunctionsRecursively(transform) }
    val newFns = mapListPreservingIdentity(functions) { it.mapFunctionsRecursively(transform) }
    val newClasses = mapListPreservingIdentity(classes, ::rewriteClass)
    val newEnums = mapListPreservingIdentity(enums, ::rewriteEnum)
    val newNamespaces = mapListPreservingIdentity(namespaces, ::rewriteNamespace)
    return if (newInit === topLevelInit &&
        newFns === functions &&
        newClasses === classes &&
        newEnums === enums &&
        newNamespaces === namespaces
    ) {
        this
    } else {
        copy(
            topLevelInit = newInit,
            functions = newFns,
            classes = newClasses,
            enums = newEnums,
            namespaces = newNamespaces
        )
    }
}
