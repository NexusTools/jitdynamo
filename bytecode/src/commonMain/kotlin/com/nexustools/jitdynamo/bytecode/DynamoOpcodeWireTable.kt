package com.nexustools.jitdynamo.bytecode

import com.nexustools.jitdynamo.ir.DynamoOpcode

/**
 * Explicit wire-stable `u16` opcode and operand-presence encoding table for `.dynbc` v1.0.
 * Wire codes are permanently pinned and strictly decoupled from [DynamoOpcode.ordinal].
 */
object DynamoOpcodeWireTable {
    data class Entry(
        val opcode: DynamoOpcode,
        val wireCode: Int,
        val operandMask: Int
    )

    const val OP_DST: Int = 1 shl 0
    const val OP_SRC_A: Int = 1 shl 1
    const val OP_SRC_B: Int = 1 shl 2
    const val OP_SRC_C: Int = 1 shl 3
    const val OP_CONST_INDEX: Int = 1 shl 4
    const val OP_SYMBOL_INDEX: Int = 1 shl 5
    const val OP_IMM_LONG: Int = 1 shl 6
    const val OP_IMM_DOUBLE: Int = 1 shl 7
    const val OP_IMM_BOOL: Int = 1 shl 8
    const val OP_IC_SLOT: Int = 1 shl 9
    const val OP_TARGET_BLOCK: Int = 1 shl 10
    const val OP_FALSE_BLOCK: Int = 1 shl 11
    const val OP_PREDICATE: Int = 1 shl 12
    const val OP_SWITCH: Int = 1 shl 13
    const val OP_ARG_REGS: Int = 1 shl 14
    const val OP_TYPE_ARG: Int = 1 shl 15

    private val entriesList: List<Entry> = buildEntries()
    private val byOpcode: Array<Entry?> = arrayOfNulls(DynamoOpcode.entries.size)
    private val byWireCode: HashMap<Int, Entry> = HashMap(entriesList.size * 2)

    init {
        for (entry in entriesList) {
            require(entry.wireCode in 0..0xFFFF) {
                "Wire code 0x${entry.wireCode.toString(16)} out of u16 range for ${entry.opcode}"
            }
            val prevByOp = byOpcode[entry.opcode.ordinal]
            require(prevByOp == null) { "Duplicate wire entry for opcode ${entry.opcode}" }
            val prevByWire = byWireCode.put(entry.wireCode, entry)
            require(prevByWire == null) {
                "Duplicate wire code 0x${entry.wireCode.toString(16)} for ${entry.opcode} and ${prevByWire?.opcode}"
            }
            byOpcode[entry.opcode.ordinal] = entry
        }
        for (op in DynamoOpcode.entries) {
            require(byOpcode[op.ordinal] != null) { "Missing wire table entry for opcode $op" }
        }
    }

    val allEntries: List<Entry>
        get() = entriesList

    fun entryFor(opcode: DynamoOpcode): Entry =
        byOpcode[opcode.ordinal] ?: throw DynamoBytecodeException("Unmapped opcode: $opcode")

    fun entryForWireCodeOrNull(wireCode: Int): Entry? = byWireCode[wireCode]

    fun entryForWireCode(wireCode: Int): Entry =
        byWireCode[wireCode] ?: throw DynamoBytecodeException("Unknown bytecode wire opcode: 0x${wireCode.toString(16)}")

    fun wireCodeOf(opcode: DynamoOpcode): Int = entryFor(opcode).wireCode

    fun opcodeOf(wireCode: Int): DynamoOpcode = entryForWireCode(wireCode).opcode

    private fun buildEntries(): List<Entry> {
        val dstOnly = OP_DST
        val dstSrcA = OP_DST or OP_SRC_A
        val dstSrcAB = OP_DST or OP_SRC_A or OP_SRC_B
        val dstSrcABC = OP_DST or OP_SRC_A or OP_SRC_B or OP_SRC_C
        val cmpMask = OP_DST or OP_SRC_A or OP_SRC_B or OP_PREDICATE
        val dstConst = OP_DST or OP_CONST_INDEX
        val dstSymArgs = OP_DST or OP_SYMBOL_INDEX or OP_ARG_REGS
        val memLoadMask = OP_DST or OP_SRC_A or OP_SRC_B or OP_IMM_LONG
        val memStoreMask = OP_SRC_A or OP_SRC_B or OP_SRC_C or OP_IMM_LONG

        return listOf(
            // Core
            Entry(DynamoOpcode.NOP, 0x0000, 0),
            Entry(DynamoOpcode.MOVE, 0x0001, dstSrcA),

            // Constants & Loads
            Entry(DynamoOpcode.CONST_I32, 0x0010, OP_DST or OP_CONST_INDEX or OP_IMM_LONG),
            Entry(DynamoOpcode.CONST_I64, 0x0011, OP_DST or OP_CONST_INDEX or OP_IMM_LONG),
            Entry(DynamoOpcode.CONST_F64, 0x0012, OP_DST or OP_CONST_INDEX or OP_IMM_DOUBLE),
            Entry(DynamoOpcode.CONST_BOOL, 0x0013, OP_DST or OP_IMM_BOOL),
            Entry(DynamoOpcode.CONST_STR, 0x0014, dstConst),
            Entry(DynamoOpcode.CONST_BYTES, 0x0015, dstConst),
            Entry(DynamoOpcode.CONST_NULL, 0x0016, dstOnly),
            Entry(DynamoOpcode.LOAD_PARAM, 0x0017, OP_DST or OP_IMM_LONG),
            Entry(DynamoOpcode.LOAD_THIS, 0x0018, dstOnly),
            Entry(DynamoOpcode.LOAD_PRECOMPILED_REGEX, 0x0019, dstConst),
            Entry(DynamoOpcode.LOAD_FORMAT_TEMPLATE, 0x001A, dstConst),
            Entry(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, 0x001B, dstConst),

            // Typed I64 / F64 / Conversions / Box
            Entry(DynamoOpcode.ADD_I64, 0x0020, dstSrcAB),
            Entry(DynamoOpcode.SUB_I64, 0x0021, dstSrcAB),
            Entry(DynamoOpcode.MUL_I64, 0x0022, dstSrcAB),
            Entry(DynamoOpcode.DIV_I64, 0x0023, dstSrcAB),
            Entry(DynamoOpcode.REM_I64, 0x0024, dstSrcAB),
            Entry(DynamoOpcode.NEG_I64, 0x0025, dstSrcA),
            Entry(DynamoOpcode.AND_I64, 0x0026, dstSrcAB),
            Entry(DynamoOpcode.OR_I64, 0x0027, dstSrcAB),
            Entry(DynamoOpcode.XOR_I64, 0x0028, dstSrcAB),
            Entry(DynamoOpcode.SHL_I64, 0x0029, dstSrcAB),
            Entry(DynamoOpcode.SHR_I64, 0x002A, dstSrcAB),
            Entry(DynamoOpcode.USHR_I64, 0x002B, dstSrcAB),
            Entry(DynamoOpcode.CMP_I64, 0x002C, cmpMask),
            Entry(DynamoOpcode.ADD_F64, 0x002D, dstSrcAB),
            Entry(DynamoOpcode.SUB_F64, 0x002E, dstSrcAB),
            Entry(DynamoOpcode.MUL_F64, 0x002F, dstSrcAB),
            Entry(DynamoOpcode.DIV_F64, 0x0030, dstSrcAB),
            Entry(DynamoOpcode.REM_F64, 0x0031, dstSrcAB),
            Entry(DynamoOpcode.NEG_F64, 0x0032, dstSrcA),
            Entry(DynamoOpcode.CMP_F64, 0x0033, cmpMask),
            Entry(DynamoOpcode.CONV_I64_F64, 0x0034, dstSrcA),
            Entry(DynamoOpcode.CONV_F64_I64, 0x0035, dstSrcA),
            Entry(DynamoOpcode.CONV_I32_I64, 0x0036, dstSrcA),
            Entry(DynamoOpcode.CONV_I64_I32, 0x0037, dstSrcA),
            Entry(DynamoOpcode.BOX, 0x0038, dstSrcA or OP_TYPE_ARG),
            Entry(DynamoOpcode.UNBOX, 0x0039, dstSrcA or OP_TYPE_ARG),

            // Dynamic Operations
            Entry(DynamoOpcode.DYN_ADD, 0x0040, dstSrcAB),
            Entry(DynamoOpcode.DYN_SUB, 0x0041, dstSrcAB),
            Entry(DynamoOpcode.DYN_MUL, 0x0042, dstSrcAB),
            Entry(DynamoOpcode.DYN_DIV, 0x0043, dstSrcAB),
            Entry(DynamoOpcode.DYN_MOD, 0x0044, dstSrcAB),
            Entry(DynamoOpcode.DYN_POW, 0x0045, dstSrcAB),
            Entry(DynamoOpcode.DYN_CONCAT, 0x0046, dstSrcAB),
            Entry(DynamoOpcode.STR_CONCAT_N, 0x0047, OP_DST or OP_ARG_REGS),
            Entry(DynamoOpcode.DYN_BIT_AND, 0x0048, dstSrcAB),
            Entry(DynamoOpcode.DYN_BIT_OR, 0x0049, dstSrcAB),
            Entry(DynamoOpcode.DYN_BIT_XOR, 0x004A, dstSrcAB),
            Entry(DynamoOpcode.DYN_SHL, 0x004B, dstSrcAB),
            Entry(DynamoOpcode.DYN_SHR, 0x004C, dstSrcAB),
            Entry(DynamoOpcode.DYN_USHR, 0x004D, dstSrcAB),
            Entry(DynamoOpcode.DYN_EQ, 0x004E, dstSrcAB),
            Entry(DynamoOpcode.DYN_NE, 0x004F, dstSrcAB),
            Entry(DynamoOpcode.DYN_STRICT_EQ, 0x0050, dstSrcAB),
            Entry(DynamoOpcode.DYN_STRICT_NE, 0x0051, dstSrcAB),
            Entry(DynamoOpcode.DYN_LT, 0x0052, dstSrcAB),
            Entry(DynamoOpcode.DYN_LE, 0x0053, dstSrcAB),
            Entry(DynamoOpcode.DYN_GT, 0x0054, dstSrcAB),
            Entry(DynamoOpcode.DYN_GE, 0x0055, dstSrcAB),
            Entry(DynamoOpcode.DYN_SPACESHIP, 0x0056, dstSrcAB),
            Entry(DynamoOpcode.DYN_NEG, 0x0057, dstSrcA),
            Entry(DynamoOpcode.DYN_POS, 0x0058, dstSrcA),
            Entry(DynamoOpcode.DYN_BIT_NOT, 0x0059, dstSrcA),
            Entry(DynamoOpcode.DYN_NOT, 0x005A, dstSrcA),
            Entry(DynamoOpcode.DYN_TO_BOOL, 0x005B, dstSrcA),
            Entry(DynamoOpcode.DYN_TYPEOF, 0x005C, dstSrcA),
            Entry(DynamoOpcode.DYN_INSTANCEOF, 0x005D, dstSrcAB or OP_SYMBOL_INDEX or OP_TYPE_ARG),
            Entry(DynamoOpcode.DYN_CAST, 0x005E, dstSrcA or OP_TYPE_ARG),

            // Objects, Arrays, Properties, Indices, Statics
            Entry(DynamoOpcode.NEW_OBJECT, 0x0060, OP_DST or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.NEW_ARRAY, 0x0061, OP_DST or OP_ARG_REGS),
            Entry(DynamoOpcode.NEW_INSTANCE, 0x0062, dstSymArgs),
            Entry(DynamoOpcode.CONSTRUCT, 0x0063, dstSrcA or OP_ARG_REGS),
            Entry(DynamoOpcode.GET_FIELD, 0x0064, dstSrcA or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.SET_FIELD, 0x0065, OP_SRC_A or OP_SRC_B or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.GET_PROP_IC, 0x0066, dstSrcA or OP_SYMBOL_INDEX or OP_IC_SLOT),
            Entry(DynamoOpcode.SET_PROP_IC, 0x0067, OP_SRC_A or OP_SRC_B or OP_SYMBOL_INDEX or OP_IC_SLOT),
            Entry(DynamoOpcode.GET_INDEX, 0x0068, dstSrcAB),
            Entry(DynamoOpcode.SET_INDEX, 0x0069, OP_SRC_A or OP_SRC_B or OP_SRC_C),
            Entry(DynamoOpcode.DELETE_PROP, 0x006A, dstSrcA or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.DELETE_INDEX, 0x006B, dstSrcAB),
            Entry(DynamoOpcode.GET_STATIC, 0x006C, OP_DST or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.SET_STATIC, 0x006D, OP_SRC_A or OP_SYMBOL_INDEX),

            // Calls, Closures, Cells, Environments
            Entry(DynamoOpcode.CALL_DIRECT, 0x0070, dstSymArgs),
            Entry(DynamoOpcode.CALL_VIRTUAL, 0x0071, dstSrcA or OP_SYMBOL_INDEX or OP_ARG_REGS),
            Entry(DynamoOpcode.CALL_METHOD_IC, 0x0072, dstSrcA or OP_SYMBOL_INDEX or OP_IC_SLOT or OP_ARG_REGS),
            Entry(DynamoOpcode.CALL_DYNAMIC, 0x0073, dstSrcAB or OP_ARG_REGS),
            Entry(DynamoOpcode.MAKE_CLOSURE, 0x0074, dstSymArgs),
            Entry(DynamoOpcode.ALLOC_CELL, 0x0075, dstSrcA),
            Entry(DynamoOpcode.LOAD_CELL, 0x0076, dstSrcA),
            Entry(DynamoOpcode.STORE_CELL, 0x0077, OP_SRC_A or OP_SRC_B),
            Entry(DynamoOpcode.LOAD_ENV, 0x0078, OP_DST or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.STORE_ENV, 0x0079, OP_SRC_A or OP_SYMBOL_INDEX),
            Entry(DynamoOpcode.DEFINE_ENV, 0x007A, OP_SRC_A or OP_SYMBOL_INDEX),

            // Control Flow & Exceptions
            Entry(DynamoOpcode.JUMP, 0x0080, OP_TARGET_BLOCK),
            Entry(DynamoOpcode.BRANCH_IF_TRUE, 0x0081, OP_SRC_A or OP_TARGET_BLOCK or OP_FALSE_BLOCK),
            Entry(DynamoOpcode.BRANCH_IF_FALSE, 0x0082, OP_SRC_A or OP_TARGET_BLOCK or OP_FALSE_BLOCK),
            Entry(DynamoOpcode.GUARD_TYPE, 0x0083, dstSrcA or OP_TARGET_BLOCK or OP_FALSE_BLOCK or OP_TYPE_ARG),
            Entry(DynamoOpcode.SWITCH_TABLE, 0x0084, OP_SRC_A or OP_TARGET_BLOCK or OP_SWITCH),
            Entry(DynamoOpcode.RETURN, 0x0085, OP_SRC_A),
            Entry(DynamoOpcode.RETURN_VOID, 0x0086, 0),
            Entry(DynamoOpcode.THROW, 0x0087, OP_SRC_A),
            Entry(DynamoOpcode.CATCH_EXCEPTION, 0x0088, dstOnly),
            Entry(DynamoOpcode.YIELD, 0x0089, dstSrcA),
            Entry(DynamoOpcode.AWAIT, 0x008A, dstSrcA),

            // Typed I32 & F64 Conversions
            Entry(DynamoOpcode.ADD_I32, 0x0090, dstSrcAB),
            Entry(DynamoOpcode.SUB_I32, 0x0091, dstSrcAB),
            Entry(DynamoOpcode.MUL_I32, 0x0092, dstSrcAB),
            Entry(DynamoOpcode.DIV_I32, 0x0093, dstSrcAB),
            Entry(DynamoOpcode.REM_I32, 0x0094, dstSrcAB),
            Entry(DynamoOpcode.NEG_I32, 0x0095, dstSrcA),
            Entry(DynamoOpcode.AND_I32, 0x0096, dstSrcAB),
            Entry(DynamoOpcode.OR_I32, 0x0097, dstSrcAB),
            Entry(DynamoOpcode.XOR_I32, 0x0098, dstSrcAB),
            Entry(DynamoOpcode.SHL_I32, 0x0099, dstSrcAB),
            Entry(DynamoOpcode.SHR_I32, 0x009A, dstSrcAB),
            Entry(DynamoOpcode.USHR_I32, 0x009B, dstSrcAB),
            Entry(DynamoOpcode.CMP_I32, 0x009C, cmpMask),
            Entry(DynamoOpcode.CONV_I32_F64, 0x009D, dstSrcA),
            Entry(DynamoOpcode.CONV_F64_I32, 0x009E, dstSrcA),

            // Bitcasts & Selects
            Entry(DynamoOpcode.F64_TO_BITS_I64, 0x00A0, dstSrcA),
            Entry(DynamoOpcode.I64_BITS_TO_F64, 0x00A1, dstSrcA),
            Entry(DynamoOpcode.SELECT_I32, 0x00A2, dstSrcABC),
            Entry(DynamoOpcode.SELECT_I64, 0x00A3, dstSrcABC),
            Entry(DynamoOpcode.SELECT_F64, 0x00A4, dstSrcABC),

            // Hardware & Transcendental FP Math
            Entry(DynamoOpcode.SQRT_F64, 0x00B0, dstSrcA),
            Entry(DynamoOpcode.ABS_F64, 0x00B1, dstSrcA),
            Entry(DynamoOpcode.MIN_F64, 0x00B2, dstSrcAB),
            Entry(DynamoOpcode.MAX_F64, 0x00B3, dstSrcAB),
            Entry(DynamoOpcode.FLOOR_F64, 0x00B4, dstSrcA),
            Entry(DynamoOpcode.CEIL_F64, 0x00B5, dstSrcA),
            Entry(DynamoOpcode.TRUNC_F64, 0x00B6, dstSrcA),
            Entry(DynamoOpcode.COPYSIGN_F64, 0x00B7, dstSrcAB),
            Entry(DynamoOpcode.FMA_F64, 0x00B8, dstSrcABC),
            Entry(DynamoOpcode.EXP_F64, 0x00B9, dstSrcA),
            Entry(DynamoOpcode.EXPM1_F64, 0x00BA, dstSrcA),
            Entry(DynamoOpcode.LOG_F64, 0x00BB, dstSrcA),
            Entry(DynamoOpcode.LOG1P_F64, 0x00BC, dstSrcA),
            Entry(DynamoOpcode.POW_F64, 0x00BD, dstSrcAB),
            Entry(DynamoOpcode.SIN_F64, 0x00BE, dstSrcA),
            Entry(DynamoOpcode.COS_F64, 0x00BF, dstSrcA),
            Entry(DynamoOpcode.TANH_F64, 0x00C0, dstSrcA),
            Entry(DynamoOpcode.SINH_F64, 0x00C1, dstSrcA),
            Entry(DynamoOpcode.COSH_F64, 0x00C2, dstSrcA),
            Entry(DynamoOpcode.ATAN2_F64, 0x00C3, dstSrcAB),
            Entry(DynamoOpcode.ERF_F64, 0x00C4, dstSrcA),
            Entry(DynamoOpcode.HYPOT_F64, 0x00C5, dstSrcAB),

            // Linear Arena / Buffer Memory
            Entry(DynamoOpcode.MEM_LOAD_F64, 0x00D0, memLoadMask),
            Entry(DynamoOpcode.MEM_STORE_F64, 0x00D1, memStoreMask),
            Entry(DynamoOpcode.MEM_LOAD_I32, 0x00D2, memLoadMask),
            Entry(DynamoOpcode.MEM_STORE_I32, 0x00D3, memStoreMask),
            Entry(DynamoOpcode.MEM_LOAD_I64, 0x00D4, memLoadMask),
            Entry(DynamoOpcode.MEM_STORE_I64, 0x00D5, memStoreMask),
            Entry(DynamoOpcode.MEM_LOAD_U8, 0x00D6, memLoadMask),
            Entry(DynamoOpcode.MEM_STORE_U8, 0x00D7, memStoreMask),
            Entry(DynamoOpcode.MEM_COPY, 0x00D8, memStoreMask or OP_ARG_REGS),
            Entry(DynamoOpcode.MEM_FILL, 0x00D9, memStoreMask or OP_ARG_REGS),
            Entry(DynamoOpcode.MEM_LEN, 0x00DA, OP_DST or OP_SRC_A or OP_IMM_LONG),

            // Capability-gated Host Syscall
            Entry(
                DynamoOpcode.HOST_SYSCALL,
                0x00E0,
                dstSrcABC or OP_SYMBOL_INDEX or OP_IMM_LONG or OP_IMM_BOOL or OP_ARG_REGS
            ),

            // Wave 2 narrow/FP linear arena memory, unsigned math, F32 conversions, indirect table call
            Entry(DynamoOpcode.MEM_LOAD_I8, 0x00E1, memLoadMask),
            Entry(DynamoOpcode.MEM_LOAD_I16, 0x00E2, memLoadMask),
            Entry(DynamoOpcode.MEM_LOAD_U16, 0x00E3, memLoadMask),
            Entry(DynamoOpcode.MEM_LOAD_F32, 0x00E4, memLoadMask),
            Entry(DynamoOpcode.MEM_STORE_I16, 0x00E5, memStoreMask),
            Entry(DynamoOpcode.MEM_STORE_F32, 0x00E6, memStoreMask),
            Entry(DynamoOpcode.MEM_GROW, 0x00E7, memLoadMask),
            Entry(DynamoOpcode.UDIV_I32, 0x00E8, dstSrcAB),
            Entry(DynamoOpcode.UREM_I32, 0x00E9, dstSrcAB),
            Entry(DynamoOpcode.UDIV_I64, 0x00EA, dstSrcAB),
            Entry(DynamoOpcode.UREM_I64, 0x00EB, dstSrcAB),
            Entry(DynamoOpcode.CMP_U32, 0x00EC, cmpMask),
            Entry(DynamoOpcode.CMP_U64, 0x00ED, cmpMask),
            Entry(DynamoOpcode.F64_TO_F32, 0x00EE, dstSrcA),
            Entry(DynamoOpcode.F32_TO_F64, 0x00EF, dstSrcA),
            Entry(DynamoOpcode.CALL_INDIRECT_TABLE, 0x00F0, dstSrcA or OP_SYMBOL_INDEX or OP_ARG_REGS)
        )
    }
}
