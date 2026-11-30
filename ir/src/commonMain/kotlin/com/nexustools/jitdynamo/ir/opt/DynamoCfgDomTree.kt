package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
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
        for (b in fn.blocks.indices) {
            val block = fn.blocks[b]
            val succList = succs[b]
            for (s in block.allSuccessorIds()) {
                if (s in 0 until blockCount && s !in succList) {
                    succList.add(s)
                    preds[s].add(b)
                }
            }
            for (region in fn.tryRegions) {
                if (b in region.tryStartBlock..region.tryEndBlock) {
                    if (region.catchBlock in 0 until blockCount && region.catchBlock !in succList) {
                        succList.add(region.catchBlock)
                        preds[region.catchBlock].add(b)
                    }
                    if (region.finallyBlock in 0 until blockCount && region.finallyBlock !in succList) {
                        succList.add(region.finallyBlock)
                        preds[region.finallyBlock].add(b)
                    }
                }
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
        val byHeader = LinkedHashMap<Int, Pair<HashSet<Int>, ArrayList<Int>>>()
        for (u in rpo) {
            for (h in fn.blocks[u].allSuccessorIds()) {
                if (h in 0 until blockCount && dominates(h, u)) {
                    val entry = byHeader.getOrPut(h) { hashSetOf(h) to ArrayList() }
                    entry.second.add(u)
                    val body = entry.first
                    if (u != h && body.add(u)) {
                        val stack = ArrayDeque<Int>()
                        stack.addLast(u)
                        while (stack.isNotEmpty()) {
                            val x = stack.removeLast()
                            for (p in preds[x]) {
                                if (reachable[p] && body.add(p)) {
                                    stack.addLast(p)
                                }
                            }
                        }
                    }
                }
            }
        }
        return byHeader.entries.map { (header, pair) ->
            NaturalLoopInfo(header = header, body = pair.first, backEdgeSources = pair.second)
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

internal fun com.nexustools.jitdynamo.ir.DynamoBasicBlock.allSuccessorIds(): List<Int> {
    val term = terminatorOrNull() ?: return emptyList()
    val base = term.successorBlocks()
    if (term.opcode == DynamoOpcode.GUARD_TYPE && base.isEmpty()) {
        return buildList {
            if (term.targetBlock >= 0) add(term.targetBlock)
            if (term.falseBlock >= 0 && term.falseBlock != term.targetBlock) add(term.falseBlock)
        }
    }
    return base
}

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
    DynamoOpcode.JUMP,
    DynamoOpcode.BRANCH_IF_TRUE,
    DynamoOpcode.BRANCH_IF_FALSE,
    DynamoOpcode.SWITCH_TABLE,
    DynamoOpcode.RETURN,
    DynamoOpcode.RETURN_VOID,
    DynamoOpcode.CATCH_EXCEPTION -> false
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

internal fun DynamoFunctionDecl.mapFunctionsRecursively(
    transform: (DynamoFunctionDecl) -> DynamoFunctionDecl
): DynamoFunctionDecl {
    val updatedNested = if (nestedFunctions.isEmpty()) {
        nestedFunctions
    } else {
        nestedFunctions.map { it.mapFunctionsRecursively(transform) }
    }
    val withNested = if (updatedNested == nestedFunctions) this else copy(nestedFunctions = updatedNested)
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
    fun rewriteClass(cls: DynamoClassDecl): DynamoClassDecl = cls.copy(
        constructors = cls.constructors.map { it.copy(function = it.function.mapFunctionsRecursively(transform)) },
        methods = cls.methods.map { it.copy(function = it.function.mapFunctionsRecursively(transform)) },
        staticMethods = cls.staticMethods.map { it.copy(function = it.function.mapFunctionsRecursively(transform)) },
        nestedClasses = cls.nestedClasses.map(::rewriteClass)
    )

    fun rewriteEnum(en: DynamoEnumDecl): DynamoEnumDecl = en.copy(
        methods = en.methods.map { it.copy(function = it.function.mapFunctionsRecursively(transform)) },
        staticMethods = en.staticMethods.map { it.copy(function = it.function.mapFunctionsRecursively(transform)) }
    )

    fun rewriteNamespace(ns: DynamoNamespaceDecl): DynamoNamespaceDecl = ns.copy(
        functions = ns.functions.map { it.mapFunctionsRecursively(transform) },
        classes = ns.classes.map(::rewriteClass),
        enums = ns.enums.map(::rewriteEnum),
        namespaces = ns.namespaces.map(::rewriteNamespace)
    )

    return copy(
        topLevelInit = topLevelInit?.mapFunctionsRecursively(transform),
        functions = functions.map { it.mapFunctionsRecursively(transform) },
        classes = classes.map(::rewriteClass),
        enums = enums.map(::rewriteEnum),
        namespaces = namespaces.map(::rewriteNamespace)
    )
}
