package com.nexustools.jitdynamo.ir.opt

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility

/**
 * Closed-world devirtualization pass promoting `CALL_VIRTUAL`, `CALL_METHOD_IC`, and
 * `GET_PROP_IC`/`SET_PROP_IC` on known `Ref(fqn)` receivers to direct `CALL_DIRECT` /
 * `GET_FIELD` / `SET_FIELD` when the class is `FINAL`, the target member is `PRIVATE`/`FINAL`,
 * or hierarchy analysis proves a unique concrete implementer.
 */
class DynamoDevirtualizerPass {
    fun runModule(module: DynamoModule): DynamoModule =
        runModuleTracked(module).first

    internal fun runModuleTracked(module: DynamoModule): Pair<DynamoModule, Int> {
        val allClasses = module.collectAllClasses()
        if (allClasses.isEmpty()) return module to 0

        val classByName = LinkedHashMap<String, DynamoClassDecl>()
        val subclasses = HashMap<String, MutableList<DynamoClassDecl>>()
        val methodOwnerMap = HashMap<String, String>()

        for (cls in allClasses) {
            classByName[cls.qualifiedName] = cls
            if (cls.name !in classByName) classByName[cls.name] = cls
            for (ctor in cls.constructors) methodOwnerMap[ctor.function.id] = cls.qualifiedName
            for (m in cls.methods) methodOwnerMap[m.function.id] = cls.qualifiedName
        }

        for (cls in allClasses) {
            cls.superClass?.let { sup ->
                val resolvedSup = classByName[sup]?.qualifiedName ?: sup
                subclasses.getOrPut(resolvedSup) { ArrayList() }.add(cls)
            }
            for (iface in cls.interfaces) {
                val resolvedIface = classByName[iface]?.qualifiedName ?: iface
                subclasses.getOrPut(resolvedIface) { ArrayList() }.add(cls)
            }
        }

        fun concreteDescendants(typeName: String): List<DynamoClassDecl> {
            val root = classByName[typeName] ?: return emptyList()
            val visited = HashSet<String>()
            val queue = ArrayDeque<DynamoClassDecl>()
            val result = ArrayList<DynamoClassDecl>()
            queue.addLast(root)
            visited.add(root.qualifiedName)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (DynamoModifier.ABSTRACT !in cur.modifiers && DynamoModifier.INTERFACE !in cur.modifiers) {
                    result.add(cur)
                }
                for (sub in subclasses[cur.qualifiedName].orEmpty()) {
                    if (visited.add(sub.qualifiedName)) {
                        queue.addLast(sub)
                    }
                }
            }
            return result
        }

        fun resolveMethod(cls: DynamoClassDecl, methodName: String, argCount: Int): Pair<DynamoClassDecl, DynamoMethodDecl>? {
            var cur: DynamoClassDecl? = cls
            val visited = HashSet<String>()
            while (cur != null && visited.add(cur.qualifiedName)) {
                val match = cur.methods.firstOrNull { it.name == methodName && it.function.params.size == argCount }
                    ?: cur.methods.firstOrNull { it.name == methodName }
                if (match != null) return cur to match
                cur = cur.superClass?.let { classByName[it] }
            }
            return null
        }

        fun resolveField(cls: DynamoClassDecl, fieldName: String): DynamoFieldDecl? {
            var cur: DynamoClassDecl? = cls
            val visited = HashSet<String>()
            while (cur != null && visited.add(cur.qualifiedName)) {
                cur.fields.firstOrNull { it.name == fieldName }?.let { return it }
                cur = cur.superClass?.let { classByName[it] }
            }
            return null
        }

        val devirtBridges = LinkedHashMap<String, DynamoFunctionDecl>()
        val existingIds = module.allFunctions().mapTo(HashSet()) { it.id }

        fun getOrCreateStaticBridge(ownerCls: DynamoClassDecl, targetFn: DynamoFunctionDecl): String {
            devirtBridges[targetFn.id]?.let { return it.id }
            var bridgeId = "${targetFn.id}\$devirt"
            while (bridgeId in existingIds) {
                bridgeId += "_"
            }
            existingIds.add(bridgeId)

            val selfParam = DynamoParamDecl("this\$devirt", DynamoType.Ref(ownerCls.qualifiedName))
            val newBlocks = targetFn.blocks.map { block ->
                val newInstrs = block.instructions.map { ins ->
                    when (ins.opcode) {
                        DynamoOpcode.LOAD_THIS -> DynamoInstruction(
                            DynamoOpcode.LOAD_PARAM,
                            dst = ins.dst,
                            immLong = 0L,
                            line = ins.line
                        )
                        DynamoOpcode.LOAD_PARAM -> ins.copy(immLong = ins.immLong + 1L)
                        else -> ins
                    }
                }
                block.copy(instructions = newInstrs)
            }
            val bridge = targetFn.copy(
                id = bridgeId,
                name = bridgeId,
                params = listOf(selfParam) + targetFn.params,
                blocks = newBlocks,
                isExported = false,
                visibility = DynamoVisibility.PRIVATE,
                effects = DynamoFunctionEffects(
                    isPure = targetFn.effects.isPure,
                    isReadOnly = targetFn.effects.isReadOnly,
                    isNoThrow = targetFn.effects.isNoThrow,
                    isNoAlloc = targetFn.effects.isNoAlloc,
                    isLeaf = targetFn.effects.isLeaf,
                    isTailRecursive = false,
                    isInlineCandidate = targetFn.effects.isInlineCandidate,
                    isNeverInline = targetFn.effects.isNeverInline,
                    mayMutateGlobals = targetFn.effects.mayMutateGlobals,
                    mayEscapeArgs = targetFn.effects.mayEscapeArgs
                )
            )
            devirtBridges[targetFn.id] = bridge
            return bridgeId
        }

        var devirtCount = 0

        fun transformFn(fn: DynamoFunctionDecl): DynamoFunctionDecl {
            if (fn.blocks.isEmpty()) return fn
            val poolSession = DynamoConstantPoolSession(fn.constantPool)
            val ownerFqn = methodOwnerMap[fn.id]
            var changed = false

            val newBlocks = fn.blocks.map { block ->
                // Lightweight block-local type tracking on top of registerTypes.
                val regTypes = Array<DynamoType>(fn.registerCount) { r -> fn.registerTypes[r] }
                val newInstrs = ArrayList<DynamoInstruction>(block.instructions.size)

                for (instr in block.instructions) {
                    var rewritten: DynamoInstruction? = null

                    when (instr.opcode) {
                        DynamoOpcode.CALL_VIRTUAL, DynamoOpcode.CALL_METHOD_IC -> {
                            val methodName = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                            val recvFqn = (regTypes.getOrNull(instr.srcA) as? DynamoType.Ref)?.fqn
                            val recvCls = recvFqn?.let { classByName[it] }
                            if (methodName != null && recvCls != null) {
                                val resolved = resolveMethod(recvCls, methodName, instr.argRegs.size)
                                val concrete = if (DynamoModifier.FINAL in recvCls.modifiers) {
                                    listOf(recvCls)
                                } else {
                                    concreteDescendants(recvCls.qualifiedName)
                                }
                                val isFinalOrPrivate = resolved != null && (
                                    DynamoModifier.FINAL in recvCls.modifiers ||
                                        DynamoModifier.FINAL in resolved.second.modifiers ||
                                        resolved.second.visibility == DynamoVisibility.PRIVATE
                                    )
                                val targetPair: Pair<DynamoClassDecl, DynamoMethodDecl>? = when {
                                    isFinalOrPrivate -> resolved
                                    concrete.size == 1 -> resolveMethod(concrete[0], methodName, instr.argRegs.size)
                                    else -> null
                                }
                                if (targetPair != null && !targetPair.second.function.isAsync && !targetPair.second.function.isGenerator) {
                                    val targetFn = targetPair.second.function
                                    val usesThis = targetFn.blocks.any { b ->
                                        b.instructions.any { it.opcode == DynamoOpcode.LOAD_THIS }
                                    }
                                    if (usesThis) {
                                        val bridgeId = getOrCreateStaticBridge(targetPair.first, targetFn)
                                        val symIdx = poolSession.internSymbol(bridgeId)
                                        val newArgs = IntArray(instr.argRegs.size + 1)
                                        newArgs[0] = instr.srcA
                                        instr.argRegs.copyInto(newArgs, destinationOffset = 1)
                                        rewritten = DynamoInstruction(
                                            DynamoOpcode.CALL_DIRECT,
                                            dst = instr.dst,
                                            symbolIndex = symIdx,
                                            argRegs = newArgs,
                                            line = instr.line
                                        )
                                    } else {
                                        val symIdx = poolSession.internSymbol(targetFn.id)
                                        rewritten = DynamoInstruction(
                                            DynamoOpcode.CALL_DIRECT,
                                            dst = instr.dst,
                                            symbolIndex = symIdx,
                                            argRegs = instr.argRegs,
                                            line = instr.line
                                        )
                                    }
                                    changed = true
                                    devirtCount++
                                }
                            }
                        }
                        DynamoOpcode.GET_PROP_IC, DynamoOpcode.SET_PROP_IC -> {
                            val propName = fn.constantPool.symbols.getOrNull(instr.symbolIndex)
                            val recvFqn = (regTypes.getOrNull(instr.srcA) as? DynamoType.Ref)?.fqn
                            val recvCls = recvFqn?.let { classByName[it] }
                            if (propName != null && recvCls != null) {
                                val concrete = if (DynamoModifier.FINAL in recvCls.modifiers) {
                                    listOf(recvCls)
                                } else {
                                    concreteDescendants(recvCls.qualifiedName)
                                }
                                val targetCls = when {
                                    DynamoModifier.FINAL in recvCls.modifiers -> recvCls
                                    concrete.size == 1 -> concrete[0]
                                    else -> null
                                }
                                val field = (targetCls ?: recvCls).let { resolveField(it, propName) }
                                val canDirectField = when {
                                    field != null && field.getterFunctionId == null && field.setterFunctionId == null ->
                                        targetCls != null || field.visibility == DynamoVisibility.PRIVATE || DynamoModifier.FINAL in field.modifiers
                                    field == null && DynamoModifier.FINAL in recvCls.modifiers ->
                                        resolveMethod(recvCls, propName, 0) == null
                                    else -> false
                                }
                                if (canDirectField) {
                                    val symIdx = poolSession.internSymbol(propName)
                                    rewritten = if (instr.opcode == DynamoOpcode.GET_PROP_IC) {
                                        DynamoInstruction(
                                            DynamoOpcode.GET_FIELD,
                                            dst = instr.dst,
                                            srcA = instr.srcA,
                                            symbolIndex = symIdx,
                                            line = instr.line
                                        )
                                    } else {
                                        DynamoInstruction(
                                            DynamoOpcode.SET_FIELD,
                                            srcA = instr.srcA,
                                            srcB = instr.srcB,
                                            symbolIndex = symIdx,
                                            line = instr.line
                                        )
                                    }
                                    changed = true
                                    devirtCount++
                                }
                            }
                        }
                        else -> Unit
                    }

                    val finalInstr = rewritten ?: instr
                    newInstrs.add(finalInstr)

                    if (finalInstr.dst in regTypes.indices) {
                        regTypes[finalInstr.dst] = when (finalInstr.opcode) {
                            DynamoOpcode.LOAD_THIS -> if (ownerFqn != null) DynamoType.Ref(ownerFqn) else fn.registerTypes[finalInstr.dst]
                            DynamoOpcode.MOVE -> regTypes.getOrNull(finalInstr.srcA) ?: fn.registerTypes[finalInstr.dst]
                            DynamoOpcode.NEW_OBJECT, DynamoOpcode.NEW_INSTANCE -> {
                                val sym = fn.constantPool.symbols.getOrNull(finalInstr.symbolIndex)
                                if (sym != null) DynamoType.Ref(sym) else fn.registerTypes[finalInstr.dst]
                            }
                            else -> fn.registerTypes[finalInstr.dst]
                        }
                    }
                }
                block.copy(instructions = newInstrs)
            }

            return if (!changed) fn else fn.copy(blocks = newBlocks, constantPool = poolSession.build())
        }

        val rewritten = module.rewriteAllFunctions(::transformFn)
        val resultModule = if (devirtBridges.isEmpty()) {
            rewritten
        } else {
            rewritten.copy(functions = rewritten.functions + devirtBridges.values)
        }
        return resultModule to devirtCount
    }
}
