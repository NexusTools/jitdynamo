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
        val maxArgStagingSlots: Int,
        val isLeafNoThrowNoAlloc: Boolean = false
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
                maxArgStagingSlots = summary.maxArgStagingSlots,
                isLeafNoThrowNoAlloc = summary.isLeafNoThrowNoAlloc
            )
            descriptors.add(desc)
            slotById[fn.id] = slot
            if (nameCounts[fn.name] == 1 && fn.name !in slotById) {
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
        val maxArgStagingSlots: Int,
        val isLeafNoThrowNoAlloc: Boolean
    )

    private fun analyzeFunctionInterface(fn: DynamoFunctionDecl): InterfaceSummary {
        var maxArgStaging = 0
        var maxParamIdx = fn.params.size + fn.captureNames.size - 1
        val loadParamTypesByIdx = LinkedHashMap<Int, LinkedHashSet<DynamoRegisterClass>>()
        val loadParamFirstType = LinkedHashMap<Int, DynamoType>()

        var hasAnyObjRef = false
        for (r in 0 until fn.registerCount) {
            if (DynamoRegisterClass.fromType(fn.registerTypes[r]) == DynamoRegisterClass.OBJ_REF) {
                hasAnyObjRef = true
                break
            }
        }
        var leafNoThrowNoAlloc = !hasAnyObjRef && fn.tryRegions.isEmpty() && !fn.isGenerator && fn.captureNames.isEmpty()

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
                if (leafNoThrowNoAlloc && !isPureUnboxedNonThrowingOpcode(instr.opcode)) {
                    leafNoThrowNoAlloc = false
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
        return InterfaceSummary(paramSlotTypes, maxArgStaging, leafNoThrowNoAlloc)
    }

    private fun isPureUnboxedNonThrowingOpcode(opcode: DynamoOpcode): Boolean = when (opcode) {
        DynamoOpcode.NOP,
        DynamoOpcode.MOVE,
        DynamoOpcode.CONST_I32,
        DynamoOpcode.CONST_I64,
        DynamoOpcode.CONST_F64,
        DynamoOpcode.CONST_BOOL,
        DynamoOpcode.CONST_NULL,
        DynamoOpcode.LOAD_PARAM,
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
        DynamoOpcode.RETURN_VOID -> true
        else -> false
    }
}
