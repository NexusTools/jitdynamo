package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoRegisterClass
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Shared module-level compilation metadata enabling direct native-to-native `CALL_DIRECT`
 * linkage and class-hierarchy fastpaths across functions in the same [DynamoModule].
 */
class NativeModuleCompileContext(
    val module: DynamoModule,
    val functions: List<DynamoFunctionDecl> = module.allFunctions(),
    val classHierarchy: NativeClassHierarchyTable = NativeClassHierarchyTable(module)
) {
    class CalleeDescriptor(
        val slot: Int,
        val function: DynamoFunctionDecl,
        val paramSlotTypes: Array<DynamoType>,
        val frameRegSlotCount: Int,
        val maxArgStagingSlots: Int
    )

    private val slotById = LinkedHashMap<String, Int>(functions.size)
    private val slotByName = LinkedHashMap<String, Int>(functions.size)
    private val descriptors = ArrayList<CalleeDescriptor>(functions.size)

    init {
        val nameCounts = HashMap<String, Int>(functions.size)
        for (fn in functions) {
            nameCounts[fn.name] = (nameCounts[fn.name] ?: 0) + 1
        }
        for ((slot, fn) in functions.withIndex()) {
            val summary = analyzeFunctionInterface(fn)
            val desc = CalleeDescriptor(
                slot = slot,
                function = fn,
                paramSlotTypes = summary.paramSlotTypes,
                frameRegSlotCount = fn.registerCount,
                maxArgStagingSlots = summary.maxArgStagingSlots
            )
            descriptors.add(desc)
            slotById[fn.id] = slot
            if (nameCounts[fn.name] == 1 && fn.name !in slotById) {
                slotByName[fn.name] = slot
            } else if (fn.name !in slotByName) {
                slotByName[fn.name] = slot
            }
        }
    }

    val functionCount: Int
        get() = descriptors.size

    fun descriptorAt(slot: Int): CalleeDescriptor = descriptors[slot]

    fun slotOf(fnIdOrName: String): Int? = slotById[fnIdOrName] ?: slotByName[fnIdOrName]

    fun resolveDirectCallee(symbol: String): CalleeDescriptor? {
        val slot = slotOf(symbol) ?: return null
        val desc = descriptors[slot]
        // Generators and closure-capturing functions keep full closure/env dispatch via trampoline.
        if (desc.function.isGenerator || desc.function.captureNames.isNotEmpty()) return null
        return desc
    }

    private class InterfaceSummary(
        val paramSlotTypes: Array<DynamoType>,
        val maxArgStagingSlots: Int
    )

    private fun analyzeFunctionInterface(fn: DynamoFunctionDecl): InterfaceSummary {
        var maxArgStaging = 0
        var maxParamIdx = fn.params.size + fn.captureNames.size - 1
        val loadParamTypesByIdx = LinkedHashMap<Int, LinkedHashSet<DynamoRegisterClass>>()
        val loadParamFirstType = LinkedHashMap<Int, DynamoType>()

        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.argRegs.size > maxArgStaging) {
                    maxArgStaging = instr.argRegs.size
                }
                if (instr.opcode == DynamoOpcode.LOAD_PARAM) {
                    val idx = instr.immLong.toInt()
                    if (idx > maxParamIdx) maxParamIdx = idx
                    val dstType = fn.registerTypes[instr.dst]
                    loadParamTypesByIdx.getOrPut(idx) { LinkedHashSet() }
                        .add(DynamoRegisterClass.fromType(dstType))
                    if (idx !in loadParamFirstType) {
                        loadParamFirstType[idx] = dstType
                    }
                }
            }
        }

        val paramSlotCount = (maxParamIdx + 1).coerceAtLeast(0)
        val paramSlotTypes = Array(paramSlotCount) { idx ->
            val classes = loadParamTypesByIdx[idx]
            when {
                idx < fn.params.size -> fn.params[idx].type
                classes != null && classes.size == 1 -> loadParamFirstType[idx] ?: DynamoType.Dynamic
                else -> DynamoType.Dynamic
            }
        }
        return InterfaceSummary(paramSlotTypes, maxArgStaging)
    }
}
