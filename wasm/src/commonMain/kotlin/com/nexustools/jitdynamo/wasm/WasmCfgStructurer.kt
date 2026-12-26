package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoCfgStructurer
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.spi.DynamoException

/**
 * Control-flow structurer for WebAssembly compilation. Uses [DynamoCfgStructurer] for standard
 * reducible CFGs, extends reducible structuring with labeled multi-exit loops, and falls back
 * to a universal `br_table` state-machine dispatcher for irreducible CFGs or complex `try/finally`
 * edges so every non-generator [DynamoFunctionDecl] compiles to valid WebAssembly.
 */
class WasmCfgStructurer {
    sealed class WasmCfgNode {
        data class Seq(val nodes: List<WasmCfgNode>) : WasmCfgNode()
        data class BlockStmts(val blockId: Int) : WasmCfgNode()
        data class If(
            val condBlockId: Int,
            val condInstr: DynamoInstruction,
            val invert: Boolean,
            val thenNode: WasmCfgNode,
            val elseNode: WasmCfgNode?
        ) : WasmCfgNode()
        data class While(
            val headerBlockId: Int,
            val condInstr: DynamoInstruction,
            val invert: Boolean,
            val inlineCondCheck: Boolean,
            val bodyNode: WasmCfgNode
        ) : WasmCfgNode()
        data class Loop(
            val headerBlockId: Int,
            val bodyNode: WasmCfgNode,
            val hasBreakExit: Boolean
        ) : WasmCfgNode()
        data class MultiExitArm(
            val exitId: Int,
            val targetBlock: Int,
            val epilogueNode: WasmCfgNode
        )
        data class MultiExitLoop(
            val headerBlockId: Int,
            val bodyNode: WasmCfgNode,
            val exits: List<MultiExitArm>
        ) : WasmCfgNode()
        data class ExitBranch(val exitId: Int) : WasmCfgNode()
        data class SwitchArm(val keys: List<Long>, val node: WasmCfgNode)
        data class Switch(
            val switchBlockId: Int,
            val instr: DynamoInstruction,
            val arms: List<SwitchArm>,
            val defaultNode: WasmCfgNode?
        ) : WasmCfgNode()
        data class CatchClause(
            val catchTypeFqn: String?,
            val catchReg: Int,
            val catchBlock: Int,
            val body: WasmCfgNode
        )
        data class Try(
            val tryStartBlock: Int,
            val tryEndBlock: Int,
            val tryBody: WasmCfgNode,
            val catches: List<CatchClause>,
            val finallyBlock: Int,
            val finallyBody: WasmCfgNode?
        ) : WasmCfgNode()
        data class Return(val blockId: Int, val instr: DynamoInstruction) : WasmCfgNode()
        data class Throw(val blockId: Int, val instr: DynamoInstruction) : WasmCfgNode()
        data object Break : WasmCfgNode()
        data object Continue : WasmCfgNode()
        data class Dispatcher(
            val entryBlockId: Int,
            val blockCount: Int,
            val enclosingTryRegionsByBlock: List<List<DynamoTryRegion>>
        ) : WasmCfgNode()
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

    private data class DomAndLoopInfo(
        val rpoIndex: IntArray,
        val loops: List<NaturalLoop>,
        val backEdges: Set<Pair<Int, Int>>
    )

    private data class ActiveMultiExit(
        val exitIdByBlock: Map<Int, Int>
    )

    /**
     * Structures [fn] for WebAssembly emission. When [forceCooperativeDispatcher] is `true` the
     * universal `br_table` block dispatcher is always used so cooperative `HOST_SYSCALL`
     * continuation blocks can be resumed directly by block id.
     */
    fun structure(fn: DynamoFunctionDecl, forceCooperativeDispatcher: Boolean = false): WasmCfgNode {
        if (fn.blocks.isEmpty()) {
            throw DynamoException(fn, "Function '${fn.name}' has no basic blocks")
        }
        if (fn.isGenerator || fn.blocks.any { b -> b.instructions.any { it.opcode == DynamoOpcode.YIELD } }) {
            throw DynamoException(fn, "Generators (YIELD) are not supported in WasmIrCompiler (function '${fn.name}')")
        }
        if (forceCooperativeDispatcher) {
            return buildDispatcher(fn)
        }

        val irStructured = DynamoCfgStructurer().tryStructure(fn)
        if (irStructured != null) {
            val converted = convertCfgNode(irStructured)
            if (!hasTryFinallyEarlyControlTransfer(converted)) {
                return converted
            }
        }

        val multiExitStructured = tryStructureWithMultiExitLoops(fn)
        if (multiExitStructured != null && !hasTryFinallyEarlyControlTransfer(multiExitStructured)) {
            return multiExitStructured
        }

        return buildDispatcher(fn)
    }

    private fun buildDispatcher(fn: DynamoFunctionDecl): WasmCfgNode.Dispatcher {
        val blockCount = fn.blocks.size
        val regionsByBlock = List(blockCount) { blockId ->
            fn.tryRegions
                .filter { blockId in it.tryStartBlock..it.tryEndBlock }
                .sortedBy { it.tryEndBlock - it.tryStartBlock }
        }
        return WasmCfgNode.Dispatcher(
            entryBlockId = 0,
            blockCount = blockCount,
            enclosingTryRegionsByBlock = regionsByBlock
        )
    }

    private fun convertCfgNode(node: DynamoCfgStructurer.CfgNode): WasmCfgNode = when (node) {
        is DynamoCfgStructurer.CfgNode.Seq -> WasmCfgNode.Seq(node.nodes.map(::convertCfgNode))
        is DynamoCfgStructurer.CfgNode.BlockStmts -> WasmCfgNode.BlockStmts(node.blockId)
        is DynamoCfgStructurer.CfgNode.If -> WasmCfgNode.If(
            condBlockId = node.condBlockId,
            condInstr = node.condInstr,
            invert = node.invert,
            thenNode = convertCfgNode(node.thenNode),
            elseNode = node.elseNode?.let(::convertCfgNode)
        )
        is DynamoCfgStructurer.CfgNode.While -> WasmCfgNode.While(
            headerBlockId = node.headerBlockId,
            condInstr = node.condInstr,
            invert = node.invert,
            inlineCondCheck = node.inlineCondCheck,
            bodyNode = convertCfgNode(node.bodyNode)
        )
        is DynamoCfgStructurer.CfgNode.Loop -> WasmCfgNode.Loop(
            headerBlockId = node.headerBlockId,
            bodyNode = convertCfgNode(node.bodyNode),
            hasBreakExit = node.hasBreakExit
        )
        is DynamoCfgStructurer.CfgNode.Switch -> WasmCfgNode.Switch(
            switchBlockId = node.switchBlockId,
            instr = node.instr,
            arms = node.arms.map { WasmCfgNode.SwitchArm(it.keys, convertCfgNode(it.node)) },
            defaultNode = node.defaultNode?.let(::convertCfgNode)
        )
        is DynamoCfgStructurer.CfgNode.Try -> WasmCfgNode.Try(
            tryStartBlock = node.tryStartBlock,
            tryEndBlock = node.tryEndBlock,
            tryBody = convertCfgNode(node.tryBody),
            catches = node.catches.map {
                WasmCfgNode.CatchClause(
                    catchTypeFqn = it.catchTypeFqn,
                    catchReg = it.catchReg,
                    catchBlock = it.catchBlock,
                    body = convertCfgNode(it.body)
                )
            },
            finallyBlock = node.finallyBlock,
            finallyBody = node.finallyBody?.let(::convertCfgNode)
        )
        is DynamoCfgStructurer.CfgNode.Return -> WasmCfgNode.Return(node.blockId, node.instr)
        is DynamoCfgStructurer.CfgNode.Throw -> WasmCfgNode.Throw(node.blockId, node.instr)
        DynamoCfgStructurer.CfgNode.Break -> WasmCfgNode.Break
        DynamoCfgStructurer.CfgNode.Continue -> WasmCfgNode.Continue
    }

    private fun hasTryFinallyEarlyControlTransfer(node: WasmCfgNode): Boolean = when (node) {
        is WasmCfgNode.Seq -> node.nodes.any(::hasTryFinallyEarlyControlTransfer)
        is WasmCfgNode.If -> hasTryFinallyEarlyControlTransfer(node.thenNode) ||
            (node.elseNode != null && hasTryFinallyEarlyControlTransfer(node.elseNode))
        is WasmCfgNode.While -> hasTryFinallyEarlyControlTransfer(node.bodyNode)
        is WasmCfgNode.Loop -> hasTryFinallyEarlyControlTransfer(node.bodyNode)
        is WasmCfgNode.MultiExitLoop -> hasTryFinallyEarlyControlTransfer(node.bodyNode) ||
            node.exits.any { hasTryFinallyEarlyControlTransfer(it.epilogueNode) }
        is WasmCfgNode.Switch -> node.arms.any { hasTryFinallyEarlyControlTransfer(it.node) } ||
            (node.defaultNode != null && hasTryFinallyEarlyControlTransfer(node.defaultNode))
        is WasmCfgNode.Try -> {
            if (node.finallyBody != null && (
                    containsControlTransfer(node.tryBody, allowBreakContinue = false) ||
                        node.catches.any { containsControlTransfer(it.body, allowBreakContinue = false) || containsThrow(it.body) }
                    )
            ) {
                true
            } else {
                hasTryFinallyEarlyControlTransfer(node.tryBody) ||
                    node.catches.any { hasTryFinallyEarlyControlTransfer(it.body) } ||
                    (node.finallyBody != null && hasTryFinallyEarlyControlTransfer(node.finallyBody))
            }
        }
        else -> false
    }

    private fun containsThrow(node: WasmCfgNode): Boolean = when (node) {
        is WasmCfgNode.Throw -> true
        is WasmCfgNode.Seq -> node.nodes.any(::containsThrow)
        is WasmCfgNode.If -> containsThrow(node.thenNode) || (node.elseNode != null && containsThrow(node.elseNode))
        is WasmCfgNode.While -> containsThrow(node.bodyNode)
        is WasmCfgNode.Loop -> containsThrow(node.bodyNode)
        is WasmCfgNode.MultiExitLoop -> containsThrow(node.bodyNode) || node.exits.any { containsThrow(it.epilogueNode) }
        is WasmCfgNode.Switch -> node.arms.any { containsThrow(it.node) } || (node.defaultNode != null && containsThrow(node.defaultNode))
        is WasmCfgNode.Try -> node.catches.any { containsThrow(it.body) } || (node.finallyBody != null && containsThrow(node.finallyBody))
        else -> false
    }

    private fun containsControlTransfer(node: WasmCfgNode, allowBreakContinue: Boolean): Boolean = when (node) {
        is WasmCfgNode.Return -> true
        WasmCfgNode.Break, WasmCfgNode.Continue, is WasmCfgNode.ExitBranch -> !allowBreakContinue
        is WasmCfgNode.Seq -> node.nodes.any { containsControlTransfer(it, allowBreakContinue) }
        is WasmCfgNode.If -> containsControlTransfer(node.thenNode, allowBreakContinue) ||
            (node.elseNode != null && containsControlTransfer(node.elseNode, allowBreakContinue))
        is WasmCfgNode.While -> containsControlTransfer(node.bodyNode, allowBreakContinue = true)
        is WasmCfgNode.Loop -> containsControlTransfer(node.bodyNode, allowBreakContinue = true)
        is WasmCfgNode.MultiExitLoop -> containsControlTransfer(node.bodyNode, allowBreakContinue = true) ||
            node.exits.any { containsControlTransfer(it.epilogueNode, allowBreakContinue) }
        is WasmCfgNode.Switch -> node.arms.any { containsControlTransfer(it.node, allowBreakContinue) } ||
            (node.defaultNode != null && containsControlTransfer(node.defaultNode, allowBreakContinue))
        is WasmCfgNode.Try -> containsControlTransfer(node.tryBody, allowBreakContinue) ||
            node.catches.any { containsControlTransfer(it.body, allowBreakContinue) } ||
            (node.finallyBody != null && containsControlTransfer(node.finallyBody, allowBreakContinue))
        else -> false
    }

    private fun tryStructureWithMultiExitLoops(fn: DynamoFunctionDecl): WasmCfgNode? {
        val blockCount = fn.blocks.size
        val normalSuccs = Array(blockCount) { ArrayList<Int>() }
        val normalPreds = Array(blockCount) { ArrayList<Int>() }
        for (b in 0 until blockCount) {
            fn.blocks[b].terminatorOrNull()?.forEachSuccessor { s ->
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
        for (list in tryGroupByStart.values) {
            list.sortByDescending { it.endBlock - it.startBlock }
        }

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
                ins.forEachReadReg { set.add(it) }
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
                if (t in stopSet) emptySet() else forwardReachable(t, stopSet, scopeLoops)
            }
            var common: Set<Int>? = null
            for (rs in reachSets) {
                val filtered = rs.filterTo(HashSet()) { it !in stopSet }
                common = if (common == null) filtered else common.intersect(filtered)
            }
            val candidates = common ?: emptySet()
            if (candidates.isNotEmpty()) {
                return candidates.minByOrNull { domInfo.rpoIndex[it] }
            }
            // Also find earliest block reachable from >= 2 targets (handles cases where one exit returns)
            val counts = HashMap<Int, Int>()
            for (rs in reachSets) {
                for (b in rs) {
                    if (b !in stopSet) {
                        counts[b] = (counts[b] ?: 0) + 1
                    }
                }
            }
            return counts.entries
                .filter { it.value >= 2 }
                .minByOrNull { domInfo.rpoIndex[it.key] }
                ?.key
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
            if (single.opcode != DynamoOpcode.CMP_I64 && single.opcode != DynamoOpcode.CMP_F64 &&
                single.opcode != DynamoOpcode.CMP_I32
            ) {
                return false
            }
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
            activeMultiExit: ActiveMultiExit?,
            activeLoops: Set<Int>,
            activeTryRange: IntRange?,
            allowStartAtLoopHeader: Boolean = false
        ): WasmCfgNode? {
            val seq = ArrayList<WasmCfgNode>()
            var cur = startBlock
            var isFirstBlock = true

            while (cur in 0 until blockCount) {
                val atStartHeader = isFirstBlock && allowStartAtLoopHeader
                isFirstBlock = false
                if (cur == currentLoopHeader && !atStartHeader) {
                    seq.add(WasmCfgNode.Continue)
                    break
                }
                if (cur == currentLoopExit) {
                    seq.add(WasmCfgNode.Break)
                    break
                }
                val multiExitId = activeMultiExit?.exitIdByBlock?.get(cur)
                if (multiExitId != null) {
                    seq.add(WasmCfgNode.ExitBranch(multiExitId))
                    break
                }
                if (cur in stopSet && !atStartHeader) {
                    break
                }
                if (activeTryRange != null && cur !in activeTryRange) {
                    break
                }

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
                        else -> findMergeBlock(exitTargets.toList(), stopSet, activeLoops)
                            ?: exitTargets.minByOrNull { domInfo.rpoIndex[it] }
                    }
                    if (afterTry != null) {
                        tryStop.add(afterTry)
                    }

                    val tryBody = structureFrom(
                        startBlock = tg.startBlock,
                        stopSet = tryStop,
                        currentLoopHeader = currentLoopHeader,
                        currentLoopExit = currentLoopExit,
                        activeMultiExit = activeMultiExit,
                        activeLoops = activeLoops,
                        activeTryRange = tg.startBlock..tg.endBlock
                    ) ?: return null

                    val cStop = HashSet(stopSet)
                    if (tg.finallyBlock >= 0) cStop.add(tg.finallyBlock)
                    if (afterTry != null) cStop.add(afterTry)
                    val catchClauses = ArrayList<WasmCfgNode.CatchClause>(tg.regions.size)
                    for (r in tg.regions) {
                        val catchBody = structureFrom(
                            startBlock = r.catchBlock,
                            stopSet = cStop,
                            currentLoopHeader = currentLoopHeader,
                            currentLoopExit = currentLoopExit,
                            activeMultiExit = activeMultiExit,
                            activeLoops = activeLoops,
                            activeTryRange = null
                        ) ?: return null
                        catchClauses.add(
                            WasmCfgNode.CatchClause(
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
                            activeMultiExit = null,
                            activeLoops = activeLoops,
                            activeTryRange = null
                        ) ?: return null
                    } else null

                    seq.add(
                        WasmCfgNode.Try(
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
                    val headerTerm = fn.blocks[cur].terminatorOrNull() ?: return null
                    val nextActiveLoops = activeLoops + cur

                    if (exitTargets.size <= 1) {
                        val loopExit = exitTargets.firstOrNull()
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
                                activeMultiExit = null,
                                activeLoops = nextActiveLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(
                                WasmCfgNode.While(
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
                                stopSet = loopStop,
                                currentLoopHeader = cur,
                                currentLoopExit = loopExit,
                                activeMultiExit = null,
                                activeLoops = nextActiveLoops,
                                activeTryRange = activeTryRange,
                                allowStartAtLoopHeader = true
                            ) ?: return null
                            seq.add(
                                WasmCfgNode.Loop(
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
                    } else {
                        // Multi-exit reducible loop: wrap in labeled outer exit blocks
                        val orderedExits = exitTargets.sortedBy { domInfo.rpoIndex[it] }
                        val exitIdMap = LinkedHashMap<Int, Int>(orderedExits.size)
                        for ((idx, target) in orderedExits.withIndex()) {
                            exitIdMap[target] = idx
                        }
                        val loopStop = HashSet(stopSet)
                        loopStop.add(cur)
                        loopStop.addAll(orderedExits)

                        val bodyNode = structureFrom(
                            startBlock = cur,
                            stopSet = loopStop,
                            currentLoopHeader = cur,
                            currentLoopExit = null,
                            activeMultiExit = ActiveMultiExit(exitIdMap),
                            activeLoops = nextActiveLoops,
                            activeTryRange = activeTryRange,
                            allowStartAtLoopHeader = true
                        ) ?: return null

                        val outerBranchStops = HashSet(stopSet)
                        if (currentLoopHeader != null) outerBranchStops.add(currentLoopHeader)
                        if (currentLoopExit != null) outerBranchStops.add(currentLoopExit)
                        activeMultiExit?.exitIdByBlock?.keys?.let { outerBranchStops.addAll(it) }

                        val nonOuterExits = orderedExits.filter { it !in outerBranchStops }
                        val afterLoop = if (nonOuterExits.size >= 2) {
                            findMergeBlock(nonOuterExits, outerBranchStops, activeLoops)
                        } else if (nonOuterExits.size == 1 && orderedExits.size > 1) {
                            // e.g. one exit breaks outer loop and the other continues after this loop
                            null
                        } else {
                            null
                        }

                        val epilogueStop = if (afterLoop != null) stopSet + afterLoop else stopSet
                        val arms = ArrayList<WasmCfgNode.MultiExitArm>(orderedExits.size)
                        for ((idx, target) in orderedExits.withIndex()) {
                            val epilogue = when {
                                target == currentLoopHeader -> WasmCfgNode.Continue
                                target == currentLoopExit -> WasmCfgNode.Break
                                activeMultiExit != null && target in activeMultiExit.exitIdByBlock ->
                                    WasmCfgNode.ExitBranch(activeMultiExit.exitIdByBlock.getValue(target))
                                target == afterLoop || target in stopSet -> WasmCfgNode.Seq(emptyList())
                                else -> structureFrom(
                                    startBlock = target,
                                    stopSet = epilogueStop,
                                    currentLoopHeader = currentLoopHeader,
                                    currentLoopExit = currentLoopExit,
                                    activeMultiExit = activeMultiExit,
                                    activeLoops = activeLoops,
                                    activeTryRange = activeTryRange
                                ) ?: return null
                            }
                            arms.add(WasmCfgNode.MultiExitArm(idx, target, epilogue))
                        }

                        seq.add(WasmCfgNode.MultiExitLoop(headerBlockId = cur, bodyNode = bodyNode, exits = arms))
                        if (afterLoop == null || afterLoop in stopSet) {
                            break
                        }
                        cur = afterLoop
                        continue
                    }
                }

                if (!visitedNonLoopBlocks.add(cur)) {
                    return null
                }

                val block = fn.blocks[cur]
                val term = block.terminatorOrNull() ?: return null
                val hasBodyStmts = block.instructions.size > 1 &&
                    block.instructions.dropLast(1).any { it.opcode != DynamoOpcode.NOP }
                if (hasBodyStmts) {
                    seq.add(WasmCfgNode.BlockStmts(cur))
                }

                when (term.opcode) {
                    DynamoOpcode.JUMP -> {
                        cur = term.targetBlock
                    }
                    DynamoOpcode.RETURN, DynamoOpcode.RETURN_VOID -> {
                        seq.add(WasmCfgNode.Return(cur, term))
                        break
                    }
                    DynamoOpcode.THROW -> {
                        seq.add(WasmCfgNode.Throw(cur, term))
                        break
                    }
                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE, DynamoOpcode.GUARD_TYPE -> {
                        val t = term.targetBlock
                        val f = term.falseBlock
                        if (t < 0 || f < 0) return null
                        if (t == f) {
                            cur = t
                            continue
                        }
                        val merge = findMergeBlock(listOf(t, f), stopSet, activeLoops)
                        val branchStop = if (merge != null) stopSet + merge else stopSet
                        val isStopNotLoopBoundary = { target: Int ->
                            target in stopSet && target != currentLoopExit && target != currentLoopHeader &&
                                (activeMultiExit == null || target !in activeMultiExit.exitIdByBlock)
                        }

                        if (f == merge || isStopNotLoopBoundary(f)) {
                            val thenNode = structureFrom(
                                startBlock = t,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeMultiExit = activeMultiExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(WasmCfgNode.If(cur, term, invert = false, thenNode = thenNode, elseNode = null))
                        } else if (t == merge || isStopNotLoopBoundary(t)) {
                            val thenNode = structureFrom(
                                startBlock = f,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeMultiExit = activeMultiExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(WasmCfgNode.If(cur, term, invert = true, thenNode = thenNode, elseNode = null))
                        } else {
                            val thenNode = structureFrom(
                                startBlock = t,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeMultiExit = activeMultiExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            val elseNode = structureFrom(
                                startBlock = f,
                                stopSet = branchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeMultiExit = activeMultiExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                            seq.add(WasmCfgNode.If(cur, term, invert = false, thenNode = thenNode, elseNode = elseNode))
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

                        val nonTermTargets = allTargets.distinct().filter { tgt ->
                            tgt !in stopSet && tgt != currentLoopHeader && tgt != currentLoopExit &&
                                (activeMultiExit == null || tgt !in activeMultiExit.exitIdByBlock)
                        }
                        val merge = if (nonTermTargets.size >= 2) {
                            findMergeBlock(nonTermTargets, stopSet, activeLoops)
                        } else {
                            null
                        }
                        val switchStop = if (merge != null) stopSet + merge else stopSet

                        val arms = ArrayList<WasmCfgNode.SwitchArm>(keysByTarget.size)
                        for ((target, keys) in keysByTarget) {
                            val armNode = if (target == merge) {
                                WasmCfgNode.Seq(emptyList())
                            } else {
                                structureFrom(
                                    startBlock = target,
                                    stopSet = switchStop,
                                    currentLoopHeader = currentLoopHeader,
                                    currentLoopExit = currentLoopExit,
                                    activeMultiExit = activeMultiExit,
                                    activeLoops = activeLoops,
                                    activeTryRange = activeTryRange
                                ) ?: return null
                            }
                            arms.add(WasmCfgNode.SwitchArm(keys, armNode))
                        }
                        val defNode = if (term.targetBlock == merge ||
                            (term.targetBlock in stopSet && term.targetBlock != currentLoopExit && term.targetBlock != currentLoopHeader &&
                                (activeMultiExit == null || term.targetBlock !in activeMultiExit.exitIdByBlock))
                        ) {
                            null
                        } else {
                            structureFrom(
                                startBlock = term.targetBlock,
                                stopSet = switchStop,
                                currentLoopHeader = currentLoopHeader,
                                currentLoopExit = currentLoopExit,
                                activeMultiExit = activeMultiExit,
                                activeLoops = activeLoops,
                                activeTryRange = activeTryRange
                            ) ?: return null
                        }
                        seq.add(WasmCfgNode.Switch(cur, term, arms, defNode))

                        if (merge == null || merge in stopSet) {
                            break
                        }
                        cur = merge
                    }
                    else -> return null
                }
            }

            return if (seq.size == 1) seq[0] else WasmCfgNode.Seq(seq)
        }

        return structureFrom(
            startBlock = 0,
            stopSet = emptySet(),
            currentLoopHeader = null,
            currentLoopExit = null,
            activeMultiExit = null,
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

    private fun computeDomAndLoops(
        blockCount: Int,
        succs: Array<ArrayList<Int>>,
        preds: Array<ArrayList<Int>>,
        normalSuccs: Array<ArrayList<Int>>,
        normalPreds: Array<ArrayList<Int>>
    ): DomAndLoopInfo? {
        val state = IntArray(blockCount)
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

        for ((u, v) in retreatingEdges) {
            if (!dominates(v, u)) return null
        }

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

    private fun containsBreak(node: WasmCfgNode): Boolean = when (node) {
        WasmCfgNode.Break -> true
        WasmCfgNode.Continue, is WasmCfgNode.ExitBranch, is WasmCfgNode.BlockStmts,
        is WasmCfgNode.Return, is WasmCfgNode.Throw, is WasmCfgNode.Dispatcher -> false
        is WasmCfgNode.Seq -> node.nodes.any(::containsBreak)
        is WasmCfgNode.If -> containsBreak(node.thenNode) || (node.elseNode != null && containsBreak(node.elseNode))
        is WasmCfgNode.While, is WasmCfgNode.Loop, is WasmCfgNode.MultiExitLoop -> false
        is WasmCfgNode.Switch -> node.arms.any { containsBreak(it.node) } ||
            (node.defaultNode != null && containsBreak(node.defaultNode))
        is WasmCfgNode.Try -> containsBreak(node.tryBody) ||
            node.catches.any { containsBreak(it.body) } ||
            (node.finallyBody != null && containsBreak(node.finallyBody))
    }
}
