package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion

/**
 * Reconstructs structured Java control flow (`if/else`, `while`, `switch`, `try/catch/finally`)
 * from reducible [DynamoFunctionDecl] CFGs, returning `null` for irreducible CFGs or generators
 * so [JavaSourceEmitter] can fall back to a `__bb` state machine.
 */
class JavaCfgStructurer {
    sealed class CfgNode {
        data class Seq(val nodes: List<CfgNode>) : CfgNode()
        data class BlockStmts(val blockId: Int) : CfgNode()
        data class If(
            val condBlockId: Int,
            val condInstr: DynamoInstruction,
            val invert: Boolean,
            val thenNode: CfgNode,
            val elseNode: CfgNode?
        ) : CfgNode()
        data class While(
            val headerBlockId: Int,
            val condInstr: DynamoInstruction,
            val invert: Boolean,
            val inlineCondCheck: Boolean,
            val bodyNode: CfgNode
        ) : CfgNode()
        data class Loop(
            val headerBlockId: Int,
            val bodyNode: CfgNode,
            val hasBreakExit: Boolean
        ) : CfgNode()
        data class SwitchArm(val keys: List<Long>, val node: CfgNode)
        data class Switch(
            val switchBlockId: Int,
            val instr: DynamoInstruction,
            val arms: List<SwitchArm>,
            val defaultNode: CfgNode?
        ) : CfgNode()
        data class CatchClause(
            val catchTypeFqn: String?,
            val catchReg: Int,
            val catchBlock: Int,
            val body: CfgNode
        )
        data class Try(
            val tryStartBlock: Int,
            val tryEndBlock: Int,
            val tryBody: CfgNode,
            val catches: List<CatchClause>,
            val finallyBlock: Int,
            val finallyBody: CfgNode?
        ) : CfgNode()
        data class Return(val blockId: Int, val instr: DynamoInstruction) : CfgNode()
        data class Throw(val blockId: Int, val instr: DynamoInstruction) : CfgNode()
        data object Break : CfgNode()
        data object Continue : CfgNode()
    }

    private data class TryGroup(
        val startBlock: Int,
        val endBlock: Int,
        val regions: List<DynamoTryRegion>,
        val finallyBlock: Int
    )

    private data class NaturalLoop(
        val header: Int,
        val body: Set<Int>
    )

    fun tryStructure(fn: DynamoFunctionDecl): CfgNode? {
        if (fn.blocks.isEmpty()) return null
        if (fn.isGenerator || fn.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.YIELD } }) {
            return null
        }

        val blockCount = fn.blocks.size
        val normalSuccs = Array(blockCount) { ArrayList<Int>() }
        val normalPreds = Array(blockCount) { ArrayList<Int>() }
        for (b in 0 until blockCount) {
            for (s in blockSuccessors(fn.blocks[b])) {
                if (s in 0 until blockCount && s !in normalSuccs[b]) {
                    normalSuccs[b].add(s)
                    normalPreds[s].add(b)
                }
            }
        }

        val tryGroups = buildAndValidateTryGroups(fn, blockCount, normalPreds) ?: return null
        val tryGroupByStart = HashMap<Int, MutableList<TryGroup>>()
        for (g in tryGroups) {
            tryGroupByStart.getOrPut(g.startBlock) { ArrayList() }.add(g)
        }
        // Sort outer-most try group first (largest span first) when multiple start at same block
        for (list in tryGroupByStart.values) {
            list.sortByDescending { it.endBlock - it.startBlock }
        }

        // Combined CFG edges for reachability, dominators, and reducibility check
        val combinedSuccs = Array(blockCount) { b -> ArrayList(normalSuccs[b]) }
        val combinedPreds = Array(blockCount) { b -> ArrayList(normalPreds[b]) }
        for (g in tryGroups) {
            for (r in g.regions) {
                if (r.catchBlock in 0 until blockCount && r.catchBlock !in combinedSuccs[g.startBlock]) {
                    combinedSuccs[g.startBlock].add(r.catchBlock)
                    combinedPreds[r.catchBlock].add(g.startBlock)
                }
            }
            if (g.finallyBlock in 0 until blockCount && g.finallyBlock !in combinedSuccs[g.startBlock]) {
                combinedSuccs[g.startBlock].add(g.finallyBlock)
                combinedPreds[g.finallyBlock].add(g.startBlock)
            }
        }

        val domInfo = computeDomAndLoops(blockCount, combinedSuccs, combinedPreds, normalSuccs, normalPreds)
            ?: return null

        val loopByHeader = domInfo.loops.associateBy { it.header }
        val backEdgeSet = domInfo.backEdges

        val readRegsByBlock = Array(blockCount) { b ->
            val set = HashSet<Int>()
            for (ins in fn.blocks[b].instructions) {
                set.addAll(ins.readRegisters())
            }
            set
        }

        fun forwardReachable(start: Int, stopSet: Set<Int>, scopeLoops: Set<Int>): Set<Int> {
            val visited = HashSet<Int>()
            val queue = ArrayDeque<Int>()
            if (start !in stopSet && start in 0 until blockCount) {
                visited.add(start)
                queue.addLast(start)
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (s in normalSuccs[cur]) {
                    if ((cur to s) in backEdgeSet) continue
                    if (s in stopSet) continue
                    if (s in scopeLoops) continue
                    if (visited.add(s)) {
                        queue.addLast(s)
                    }
                }
            }
            return visited
        }

        fun findMergeBlock(targets: List<Int>, stopSet: Set<Int>, scopeLoops: Set<Int>): Int? {
            if (targets.size < 2) return null
            val reachSets = targets.map { t ->
                if (t in stopSet) setOf(t) else forwardReachable(t, stopSet, scopeLoops) + stopSet.filter { it == t }.toSet()
            }
            // Also include immediate exits into stopSet? No, we want a merge block NOT in stopSet.
            var common: Set<Int>? = null
            for (rs in reachSets) {
                val filtered = rs.filterTo(HashSet()) { it !in stopSet }
                common = if (common == null) filtered else common.intersect(filtered)
            }
            val candidates = common ?: return null
            if (candidates.isEmpty()) return null
            return candidates.minByOrNull { domInfo.rpoIndex[it] }
        }

        val visitedNonLoopBlocks = HashSet<Int>()
        val enteredTryGroups = HashSet<TryGroup>()

        fun canInlineHeaderCondition(headerBlock: Int, condReg: Int): Boolean {
            val instrs = fn.blocks[headerBlock].instructions
            val nonNops = instrs.dropLast(1).filter { it.opcode != DynamoOpcode.NOP }
            if (nonNops.isEmpty()) return true
            if (nonNops.size != 1) return false
            val single = nonNops[0]
            if (single.dst != condReg) return false
            if (single.opcode != DynamoOpcode.CMP_I64 && single.opcode != DynamoOpcode.CMP_F64) return false
            for (b in 0 until blockCount) {
                if (b != headerBlock && condReg in readRegsByBlock[b]) {
                    return false
                }
            }
            return true
        }

        fun structureFrom(
            startBlock: Int,
            stopSet: Set<Int>,
            currentLoopHeader: Int?,
            currentLoopExit: Int?,
            activeLoops: Set<Int>,
            activeTryRange: IntRange?
        ): CfgNode? {
            val seq = ArrayList<CfgNode>()
            var cur = startBlock

            while (cur in 0 until blockCount) {
                if (cur == currentLoopHeader) {
                    seq.add(CfgNode.Continue)
                    break
                }
                if (cur == currentLoopExit) {
                    seq.add(CfgNode.Break)
                    break
                }
                if (cur in stopSet) {
                    break
                }
                if (activeTryRange != null && cur !in activeTryRange) {
                    break
                }

                // Check if cur starts an unentered try group
                val startingGroups = tryGroupByStart[cur]?.filter {
                    it !in enteredTryGroups && (activeTryRange == null || (it.startBlock in activeTryRange && it.endBlock in activeTryRange))
                }
                if (!startingGroups.isNullOrEmpty()) {
                    val tg = startingGroups.first()
                    enteredTryGroups.add(tg)
                    val tryStop = HashSet(stopSet)
                    if (tg.finallyBlock >= 0) tryStop.add(tg.finallyBlock)
                    for (r in tg.regions) {
                        if (r.catchBlock >= 0) tryStop.add(r.catchBlock)
                    }
                    // Determine normal post-try target from exits of tryStart..tryEnd and catch blocks
                    val exitTargets = LinkedHashSet<Int>()
                    for (b in tg.startBlock..tg.endBlock) {
                        for (s in normalSuccs[b]) {
                            if (s !in tg.startBlock..tg.endBlock && s != tg.finallyBlock && tg.regions.none { it.catchBlock == s }) {
                                exitTargets.add(s)
                            }
                        }
                    }
                    val finallyFollow = if (tg.finallyBlock >= 0) {
                        val fTerm = fn.blocks[tg.finallyBlock].terminatorOrNull()
                        if (fTerm?.opcode == DynamoOpcode.JUMP) fTerm.targetBlock else null
                    } else null
                    if (finallyFollow != null) {
                        exitTargets.add(finallyFollow)
                    }
                    // Also check catch blocks' exits
                    for (r in tg.regions) {
                        val cReach = forwardReachable(r.catchBlock, tryStop + exitTargets, activeLoops)
                        for (cb in cReach) {
                            for (s in normalSuccs[cb]) {
                                if (s != tg.finallyBlock && s !in cReach && s !in tg.startBlock..tg.endBlock) {
                                    exitTargets.add(s)
                                }
                            }
                        }
                    }
                    val afterTry = when {
                        exitTargets.isEmpty() -> null
                        exitTargets.size == 1 -> exitTargets.first()
                        else -> {
                            val list = exitTargets.toList()
                            findMergeBlock(list, stopSet, activeLoops)
                                ?: exitTargets.minByOrNull { domInfo.rpoIndex[it] }
                        }
                    }
                    if (afterTry != null) {
                        tryStop.add(afterTry)
                    }

                    val tryBody = structureFrom(
                        startBlock = tg.startBlock,
                        stopSet = tryStop,
                        currentLoopHeader = currentLoopHeader,
                        currentLoopExit = currentLoopExit,
                        activeLoops = activeLoops,
                        activeTryRange = tg.startBlock..tg.endBlock
                    ) ?: return null

                    val cStop = HashSet(stopSet)
                    if (tg.finallyBlock >= 0) cStop.add(tg.finallyBlock)
                    if (afterTry != null) cStop.add(afterTry)
                    val catchClauses = ArrayList<CfgNode.CatchClause>(tg.regions.size)
                    for (r in tg.regions) {
                        val catchBody = structureFrom(
                            startBlock = r.catchBlock,
                            stopSet = cStop,
                            currentLoopHeader = currentLoopHeader,
                            currentLoopExit = currentLoopExit,
                            activeLoops = activeLoops,
                            activeTryRange = null
                        ) ?: return null
                        catchClauses.add(
                            CfgNode.CatchClause(
                                catchTypeFqn = r.catchTypeFqn,
                                catchReg = r.catchReg,
                                catchBlock = r.catchBlock,
                                body = catchBody
                            )
                        )
                    }

                    val finallyBody = if (tg.finallyBlock >= 0) {
                        val fStop = HashSet(stopSet)
                        if (afterTry != null) fStop.add(afterTry)
                        structureFrom(
                            startBlock = tg.finallyBlock,
                            stopSet = fStop,
                            currentLoopHeader = null,
                            currentLoopExit = null,
                            activeLoops = activeLoops,
                            activeTryRange = null
                        ) ?: return null
                    } else null

                    seq.add(
                        CfgNode.Try(
                            tryStartBlock = tg.startBlock,
                            tryEndBlock = tg.endBlock,
                            tryBody = tryBody,
                            catches = catchClauses,
                            finallyBlock = tg.finallyBlock,
                            finallyBody = finallyBody
                        )
                    )
                    if (afterTry == null || afterTry in stopSet) {
                        break
                    }
                    cur = afterTry
                    continue
                }

                // Check if cur is an unentered natural loop header
                val loop = loopByHeader[cur]
                if (loop != null && cur !in activeLoops) {
                    val exitTargets = LinkedHashSet<Int>()
                    for (b in loop.body) {
                        for (s in normalSuccs[b]) {
                            if (s !in loop.body) {
                                exitTargets.add(s)
                            }
                        }
                    }
                    if (exitTargets.size > 1) {
                        return null // Multi-exit loop: fall back to state machine cleanly
                    }
                    val loopExit = exitTargets.firstOrNull()
                    val headerTerm = fn.blocks[cur].terminatorOrNull() ?: return null
                    val nextActiveLoops = activeLoops + cur
                    val loopStop = HashSet(stopSet)
                    loopStop.add(cur)
                    if (loopExit != null) loopStop.add(loopExit)

                    val isHeaderWhileBranch = (headerTerm.opcode == DynamoOpcode.BRANCH_IF_TRUE ||
                        headerTerm.opcode == DynamoOpcode.BRANCH_IF_FALSE ||
                        headerTerm.opcode == DynamoOpcode.GUARD_TYPE) &&
                        loopExit != null &&
                        ((headerTerm.targetBlock == loopExit && headerTerm.falseBlock in loop.body) ||
                            (headerTerm.falseBlock == loopExit && headerTerm.targetBlock in loop.body))

                    if (isHeaderWhileBranch && visitedNonLoopBlocks.add(cur)) {
                        val invert = headerTerm.targetBlock == loopExit
                        val bodyStart = if (invert) headerTerm.falseBlock else headerTerm.targetBlock
                        val inlineCheck = canInlineHeaderCondition(cur, headerTerm.srcA)
                        val bodyNode = structureFrom(
                            startBlock = bodyStart,
                            stopSet = loopStop,
                            currentLoopHeader = cur,
                            currentLoopExit = loopExit,
                            activeLoops = nextActiveLoops,
                            activeTryRange = activeTryRange
                        ) ?: return null
                        seq.add(
                            CfgNode.While(
                                headerBlockId = cur,
                                condInstr = headerTerm,
                                invert = invert,
                                inlineCondCheck = inlineCheck,
                                bodyNode = bodyNode
                            )
                        )
                    } else {
                        val bodyNode = structureFrom(
                            startBlock = cur,
                            stopSet = if (loopExit != null) stopSet + loopExit else stopSet,
                            currentLoopHeader = cur,
                            currentLoopExit = loopExit,
                            activeLoops = nextActiveLoops,
                            activeTryRange = activeTryRange
                        ) ?: return null
                        seq.add(
                            CfgNode.Loop(
                                headerBlockId = cur,
                                bodyNode = bodyNode,
                                hasBreakExit = loopExit != null && containsBreak(bodyNode)
                            )
                        )
                    }

                    if (loopExit == null || loopExit in stopSet) {
                        break
                    }
                    cur = loopExit
                    continue
                }

                if (!visitedNonLoopBlocks.add(cur)) {
                    return null
                }

                val block = fn.blocks[cur]
                val term = block.terminatorOrNull() ?: return null
                val hasBodyStmts = block.instructions.size > 1 &&
                    block.instructions.dropLast(1).any { it.opcode != DynamoOpcode.NOP }
                if (hasBodyStmts) {
                    seq.add(CfgNode.BlockStmts(cur))
                }

                when (term.opcode) {
                    DynamoOpcode.JUMP -> {
                        cur = term.targetBlock
                    }
                    DynamoOpcode.RETURN, DynamoOpcode.RETURN_VOID -> {
                        seq.add(CfgNode.Return(cur, term))
                        break
                    }
                    DynamoOpcode.THROW -> {
                        seq.add(CfgNode.Throw(cur, term))
                        break
                    }
                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE, DynamoOpcode.GUARD_TYPE -> {
                        val t = term.targetBlock
                        val f = term.falseBlock
                        if (t < 0 || f < 0) {
                            return null
                        }
                        if (t == f) {
                            cur = t
                            continue
                        }
                        val merge = findMergeBlock(listOf(t, f), stopSet, activeLoops)
                        val branchStop = if (merge != null) stopSet + merge else stopSet

                        if (f == merge || (f in stopSet && f != currentLoopExit && f != currentLoopHeader)) {
                            val thenNode = structureFrom(
                                startBlock = t,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(CfgNode.If(cur, term, invert = false, thenNode = thenNode, elseNode = null))
                        } else if (t == merge || (t in stopSet && t != currentLoopExit && t != currentLoopHeader)) {
                            val thenNode = structureFrom(
                                startBlock = f,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(CfgNode.If(cur, term, invert = true, thenNode = thenNode, elseNode = null))
                        } else {
                            val thenNode = structureFrom(
                                startBlock = t,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            val elseNode = structureFrom(
                                startBlock = f,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(CfgNode.If(cur, term, invert = false, thenNode = thenNode, elseNode = elseNode))
                        }

                        if (merge == null || merge in stopSet) {
                            break
                        }
                        cur = merge
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        val keysByTarget = LinkedHashMap<Int, ArrayList<Long>>()
                        for (i in term.switchKeys.indices) {
                            val target = term.switchTargets[i]
                            if (target != term.targetBlock) {
                                keysByTarget.getOrPut(target) { ArrayList() }.add(term.switchKeys[i])
                            }
                        }
                        val allTargets = ArrayList<Int>(keysByTarget.keys.size + 1)
                        allTargets.addAll(keysByTarget.keys)
                        allTargets.add(term.targetBlock)

                        // Compute merge among targets that are not immediate returns/throws
                        val nonTermTargets = allTargets.distinct().filter { tgt ->
                            tgt !in stopSet && tgt != currentLoopHeader && tgt != currentLoopExit
                        }
                        val merge = if (nonTermTargets.size >= 2) {
                            findMergeBlock(nonTermTargets, stopSet, activeLoops)
                        } else {
                            null
                        }
                        val switchStop = if (merge != null) stopSet + merge else stopSet

                        val arms = ArrayList<CfgNode.SwitchArm>(keysByTarget.size)
                        for ((target, keys) in keysByTarget) {
                            val armNode = if (target == merge) {
                                CfgNode.Seq(emptyList())
                            } else {
                                structureFrom(
                                    startBlock = target,
                                    stopSet = switchStop,
                                    currentLoopHeader = currentLoopHeader,
                                    currentLoopExit = currentLoopExit,
                                    activeLoops = activeLoops,
                                    activeTryRange = activeTryRange
                                ) ?: return null
                            }
                            arms.add(CfgNode.SwitchArm(keys, armNode))
                        }
                        val defNode = if (term.targetBlock == merge || term.targetBlock in stopSet) {
                            null
                        } else {
                            structureFrom(
                                startBlock = term.targetBlock,
                                stopSet = switchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                        }
                        seq.add(CfgNode.Switch(cur, term, arms, defNode))

                        if (merge == null || merge in stopSet) {
                            break
                        }
                        cur = merge
                    }
                    else -> return null
                }
            }

            return if (seq.size == 1) seq[0] else CfgNode.Seq(seq)
        }

        return structureFrom(
            startBlock = 0,
            stopSet = emptySet(),
            currentLoopHeader = null,
            currentLoopExit = null,
            activeLoops = emptySet(),
            activeTryRange = null
        )
    }

    private fun buildAndValidateTryGroups(
        fn: DynamoFunctionDecl,
        blockCount: Int,
        normalPreds: Array<ArrayList<Int>>
    ): List<TryGroup>? {
        if (fn.tryRegions.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<Pair<Int, Int>, ArrayList<DynamoTryRegion>>()
        for (r in fn.tryRegions) {
            if (r.tryStartBlock !in 0 until blockCount || r.tryEndBlock !in r.tryStartBlock until blockCount) return null
            if (r.catchBlock !in 0 until blockCount) return null
            if (r.finallyBlock != -1 && r.finallyBlock !in 0 until blockCount) return null
            grouped.getOrPut(r.tryStartBlock to r.tryEndBlock) { ArrayList() }.add(r)
        }

        val groups = ArrayList<TryGroup>(grouped.size)
        for ((span, regions) in grouped) {
            val finallySet = regions.map { it.finallyBlock }.distinct()
            if (finallySet.size > 1) return null
            val fBlk = finallySet.first()
            for (r in regions) {
                if (r.catchBlock in span.first..span.second) return null
                if (normalPreds[r.catchBlock].isNotEmpty()) return null
            }
            if (fBlk >= 0 && fBlk in span.first..span.second) return null
            for (b in (span.first + 1)..span.second) {
                for (p in normalPreds[b]) {
                    if (p !in span.first..span.second) return null
                }
            }
            groups.add(TryGroup(span.first, span.second, regions, fBlk))
        }

        // Check proper nesting between distinct groups
        for (i in groups.indices) {
            for (j in i + 1 until groups.size) {
                val a = groups[i]
                val b = groups[j]
                val disjoint = a.endBlock < b.startBlock || b.endBlock < a.startBlock
                val aInB = a.startBlock >= b.startBlock && a.endBlock <= b.endBlock
                val bInA = b.startBlock >= a.startBlock && b.endBlock <= a.endBlock
                if (!disjoint && !aInB && !bInA) return null
            }
        }
        return groups
    }

    private data class DomAndLoopInfo(
        val rpoIndex: IntArray,
        val loops: List<NaturalLoop>,
        val backEdges: Set<Pair<Int, Int>>
    )

    private fun computeDomAndLoops(
        blockCount: Int,
        succs: Array<ArrayList<Int>>,
        preds: Array<ArrayList<Int>>,
        normalSuccs: Array<ArrayList<Int>>,
        normalPreds: Array<ArrayList<Int>>
    ): DomAndLoopInfo? {
        val state = IntArray(blockCount) // 0=unvisited, 1=visiting, 2=done
        val postorder = ArrayList<Int>(blockCount)
        val retreatingEdges = ArrayList<Pair<Int, Int>>()

        fun dfs(u: Int) {
            state[u] = 1
            for (v in succs[u]) {
                when (state[v]) {
                    0 -> dfs(v)
                    1 -> retreatingEdges.add(u to v)
                }
            }
            state[u] = 2
            postorder.add(u)
        }
        dfs(0)

        postorder.reverse()
        val rpo = postorder.toIntArray()
        val rpoIndex = IntArray(blockCount) { Int.MAX_VALUE }
        for (i in rpo.indices) {
            rpoIndex[rpo[i]] = i
        }

        val idom = IntArray(blockCount) { -1 }
        idom[0] = 0
        fun intersect(aInit: Int, bInit: Int): Int {
            var f1 = aInit
            var f2 = bInit
            while (f1 != f2) {
                while (rpoIndex[f1] > rpoIndex[f2]) {
                    f1 = idom[f1]
                    if (f1 < 0) return 0
                }
                while (rpoIndex[f2] > rpoIndex[f1]) {
                    f2 = idom[f2]
                    if (f2 < 0) return 0
                }
            }
            return f1
        }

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

        fun dominates(dom: Int, node: Int): Boolean {
            if (state[dom] == 0 || state[node] == 0) return false
            var cur = node
            while (cur != dom) {
                if (cur == 0 || idom[cur] < 0) return false
                cur = idom[cur]
            }
            return true
        }

        // Reducibility check: every retreating edge must be a back edge (target dominates source)
        for ((u, v) in retreatingEdges) {
            if (!dominates(v, u)) return null
        }

        // Collect natural loops over normal CFG back edges
        val byHeader = LinkedHashMap<Int, HashSet<Int>>()
        val backEdgeSet = HashSet<Pair<Int, Int>>()
        for (u in rpo) {
            for (h in normalSuccs[u]) {
                if (dominates(h, u)) {
                    backEdgeSet.add(u to h)
                    val body = byHeader.getOrPut(h) { hashSetOf(h) }
                    if (u != h && body.add(u)) {
                        val stack = ArrayDeque<Int>()
                        stack.addLast(u)
                        while (stack.isNotEmpty()) {
                            val x = stack.removeLast()
                            for (p in normalPreds[x]) {
                                if (state[p] != 0 && body.add(p)) {
                                    stack.addLast(p)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Single-entry loop check: no normal edge from outside body enters non-header node of body
        for ((header, body) in byHeader) {
            for (b in body) {
                if (b == header) continue
                for (p in normalPreds[b]) {
                    if (state[p] != 0 && p !in body) {
                        return null
                    }
                }
            }
        }

        val loops = byHeader.entries.map { (h, b) -> NaturalLoop(h, b) }.sortedBy { it.body.size }
        return DomAndLoopInfo(rpoIndex, loops, backEdgeSet)
    }

    private fun containsBreak(node: CfgNode): Boolean = when (node) {
        CfgNode.Break -> true
        CfgNode.Continue, is CfgNode.BlockStmts, is CfgNode.Return, is CfgNode.Throw -> false
        is CfgNode.Seq -> node.nodes.any { containsBreak(it) }
        is CfgNode.If -> containsBreak(node.thenNode) || (node.elseNode != null && containsBreak(node.elseNode))
        is CfgNode.While, is CfgNode.Loop -> false // inner loops consume their own breaks
        is CfgNode.Switch -> node.arms.any { containsBreak(it.node) } || (node.defaultNode != null && containsBreak(node.defaultNode))
        is CfgNode.Try -> containsBreak(node.tryBody) ||
            node.catches.any { containsBreak(it.body) } ||
            (node.finallyBody != null && containsBreak(node.finallyBody))
    }

    private fun blockSuccessors(block: DynamoBasicBlock): List<Int> {
        val term = block.terminatorOrNull() ?: return emptyList()
        return term.successorBlocks()
    }
}
