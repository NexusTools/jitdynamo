package com.nexustools.jitdynamo.wasm

/**
 * Spec-compliant WebAssembly 1.0 + 2.0 Fixed-Width SIMD binary encoder supporting LEB128
 * integer encoding, little-endian IEEE-754 floats, all standard sections (`Type(1)` through
 * `Data(11)`), and custom `"name"` debug sections.
 */
class WasmBinaryWriter {
    enum class ValueType(val byte: Int) {
        I32(0x7F),
        I64(0x7E),
        F32(0x7D),
        F64(0x7C),
        V128(0x7B),
        FUNCREF(0x70),
        EXTERNREF(0x6F);

        companion object {
            const val VOID_BLOCK: Int = 0x40
        }
    }

    enum class SectionId(val id: Int) {
        CUSTOM(0),
        TYPE(1),
        IMPORT(2),
        FUNCTION(3),
        TABLE(4),
        MEMORY(5),
        GLOBAL(6),
        EXPORT(7),
        START(8),
        ELEMENT(9),
        CODE(10),
        DATA(11)
    }

    enum class ExportKind(val byte: Int) {
        FUNC(0x00),
        TABLE(0x01),
        MEM(0x02),
        GLOBAL(0x03)
    }

    data class Limits(
        val initial: Int,
        val maximum: Int? = null
    )

    data class FuncType(
        val params: List<ValueType>,
        val results: List<ValueType>
    )

    sealed class ImportDesc {
        data class Func(val typeIndex: Int) : ImportDesc()
        data class Table(val elemType: ValueType, val limits: Limits) : ImportDesc()
        data class Memory(val limits: Limits) : ImportDesc()
        data class Global(val valueType: ValueType, val mutable: Boolean) : ImportDesc()
    }

    data class ImportEntry(
        val module: String,
        val name: String,
        val desc: ImportDesc
    )

    data class TableEntry(
        val elemType: ValueType,
        val limits: Limits
    )

    data class GlobalEntry(
        val valueType: ValueType,
        val mutable: Boolean,
        val initExpr: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is GlobalEntry) return false
            return valueType == other.valueType && mutable == other.mutable && initExpr.contentEquals(other.initExpr)
        }

        override fun hashCode(): Int {
            var r = valueType.hashCode()
            r = 31 * r + mutable.hashCode()
            r = 31 * r + initExpr.contentHashCode()
            return r
        }
    }

    data class ExportEntry(
        val name: String,
        val kind: ExportKind,
        val index: Int
    )

    data class ElementSegment(
        val tableIndex: Int,
        val offsetExpr: ByteArray,
        val funcIndices: IntArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ElementSegment) return false
            return tableIndex == other.tableIndex &&
                offsetExpr.contentEquals(other.offsetExpr) &&
                funcIndices.contentEquals(other.funcIndices)
        }

        override fun hashCode(): Int {
            var r = tableIndex
            r = 31 * r + offsetExpr.contentHashCode()
            r = 31 * r + funcIndices.contentHashCode()
            return r
        }
    }

    data class LocalDecl(
        val count: Int,
        val type: ValueType
    )

    data class CodeBody(
        val locals: List<LocalDecl>,
        val instructions: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CodeBody) return false
            return locals == other.locals && instructions.contentEquals(other.instructions)
        }

        override fun hashCode(): Int = 31 * locals.hashCode() + instructions.contentHashCode()
    }

    data class DataSegment(
        val memoryIndex: Int,
        val offsetExpr: ByteArray,
        val bytes: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DataSegment) return false
            return memoryIndex == other.memoryIndex &&
                offsetExpr.contentEquals(other.offsetExpr) &&
                bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var r = memoryIndex
            r = 31 * r + offsetExpr.contentHashCode()
            r = 31 * r + bytes.contentHashCode()
            return r
        }
    }

    data class FunctionNameEntry(
        val funcIndex: Int,
        val name: String,
        val localNames: List<Pair<Int, String>> = emptyList()
    )

    object Opcodes {
        // Control instructions
        const val UNREACHABLE = 0x00
        const val NOP = 0x01
        const val BLOCK = 0x02
        const val LOOP = 0x03
        const val IF = 0x04
        const val ELSE = 0x05
        const val END = 0x0B
        const val BR = 0x0C
        const val BR_IF = 0x0D
        const val BR_TABLE = 0x0E
        const val RETURN = 0x0F
        const val CALL = 0x10
        const val CALL_INDIRECT = 0x11

        // Parametric instructions
        const val DROP = 0x1A
        const val SELECT = 0x1B

        // Variable instructions
        const val LOCAL_GET = 0x20
        const val LOCAL_SET = 0x21
        const val LOCAL_TEE = 0x22
        const val GLOBAL_GET = 0x23
        const val GLOBAL_SET = 0x24

        // Memory instructions
        const val I32_LOAD = 0x28
        const val I64_LOAD = 0x29
        const val F32_LOAD = 0x2A
        const val F64_LOAD = 0x2B
        const val I32_LOAD8_S = 0x2C
        const val I32_LOAD8_U = 0x2D
        const val I32_LOAD16_S = 0x2E
        const val I32_LOAD16_U = 0x2F
        const val I32_STORE = 0x36
        const val I64_STORE = 0x37
        const val F32_STORE = 0x38
        const val F64_STORE = 0x39
        const val I32_STORE8 = 0x3A
        const val I32_STORE16 = 0x3B
        const val MEMORY_SIZE = 0x3F
        const val MEMORY_GROW = 0x40

        // Constants
        const val I32_CONST = 0x41
        const val I64_CONST = 0x42
        const val F32_CONST = 0x43
        const val F64_CONST = 0x44

        // Numeric i32
        const val I32_EQZ = 0x45
        const val I32_EQ = 0x46
        const val I32_NE = 0x47
        const val I32_LT_S = 0x48
        const val I32_LT_U = 0x49
        const val I32_GT_S = 0x4A
        const val I32_GT_U = 0x4B
        const val I32_LE_S = 0x4C
        const val I32_LE_U = 0x4D
        const val I32_GE_S = 0x4E
        const val I32_GE_U = 0x4F

        // Numeric i64
        const val I64_EQZ = 0x50
        const val I64_EQ = 0x51
        const val I64_NE = 0x52
        const val I64_LT_S = 0x53
        const val I64_LT_U = 0x54
        const val I64_GT_S = 0x55
        const val I64_GT_U = 0x56
        const val I64_LE_S = 0x57
        const val I64_LE_U = 0x58
        const val I64_GE_S = 0x59
        const val I64_GE_U = 0x5A

        // Numeric f32
        const val F32_EQ = 0x5B
        const val F32_NE = 0x5C
        const val F32_LT = 0x5D
        const val F32_GT = 0x5E
        const val F32_LE = 0x5F
        const val F32_GE = 0x60

        // Numeric f64
        const val F64_EQ = 0x61
        const val F64_NE = 0x62
        const val F64_LT = 0x63
        const val F64_GT = 0x64
        const val F64_LE = 0x65
        const val F64_GE = 0x66

        // i32 arithmetic/bitwise
        const val I32_CLZ = 0x67
        const val I32_CTZ = 0x68
        const val I32_POPCNT = 0x69
        const val I32_ADD = 0x6A
        const val I32_SUB = 0x6B
        const val I32_MUL = 0x6C
        const val I32_DIV_S = 0x6D
        const val I32_DIV_U = 0x6E
        const val I32_REM_S = 0x6F
        const val I32_REM_U = 0x70
        const val I32_AND = 0x71
        const val I32_OR = 0x72
        const val I32_XOR = 0x73
        const val I32_SHL = 0x74
        const val I32_SHR_S = 0x75
        const val I32_SHR_U = 0x76
        const val I32_ROTL = 0x77
        const val I32_ROTR = 0x78

        // i64 arithmetic/bitwise
        const val I64_CLZ = 0x79
        const val I64_CTZ = 0x7A
        const val I64_POPCNT = 0x7B
        const val I64_ADD = 0x7C
        const val I64_SUB = 0x7D
        const val I64_MUL = 0x7E
        const val I64_DIV_S = 0x7F
        const val I64_DIV_U = 0x80
        const val I64_REM_S = 0x81
        const val I64_REM_U = 0x82
        const val I64_AND = 0x83
        const val I64_OR = 0x84
        const val I64_XOR = 0x85
        const val I64_SHL = 0x86
        const val I64_SHR_S = 0x87
        const val I64_SHR_U = 0x88
        const val I64_ROTL = 0x89
        const val I64_ROTR = 0x8A

        // f32 ops
        const val F32_ABS = 0x8B
        const val F32_NEG = 0x8C
        const val F32_CEIL = 0x8D
        const val F32_FLOOR = 0x8E
        const val F32_TRUNC = 0x8F
        const val F32_NEAREST = 0x90
        const val F32_SQRT = 0x91
        const val F32_ADD = 0x92
        const val F32_SUB = 0x93
        const val F32_MUL = 0x94
        const val F32_DIV = 0x95
        const val F32_MIN = 0x96
        const val F32_MAX = 0x97
        const val F32_COPYSIGN = 0x98

        // f64 ops
        const val F64_ABS = 0x99
        const val F64_NEG = 0x9A
        const val F64_CEIL = 0x9B
        const val F64_FLOOR = 0x9C
        const val F64_TRUNC = 0x9D
        const val F64_NEAREST = 0x9E
        const val F64_SQRT = 0x9F
        const val F64_ADD = 0xA0
        const val F64_SUB = 0xA1
        const val F64_MUL = 0xA2
        const val F64_DIV = 0xA3
        const val F64_MIN = 0xA4
        const val F64_MAX = 0xA5
        const val F64_COPYSIGN = 0xA6

        // Conversions & reinterpretations
        const val I32_WRAP_I64 = 0xA7
        const val I32_TRUNC_F32_S = 0xA8
        const val I32_TRUNC_F32_U = 0xA9
        const val I32_TRUNC_F64_S = 0xAA
        const val I32_TRUNC_F64_U = 0xAB
        const val I64_EXTEND_I32_S = 0xAC
        const val I64_EXTEND_I32_U = 0xAD
        const val I64_TRUNC_F32_S = 0xAE
        const val I64_TRUNC_F32_U = 0xAF
        const val I64_TRUNC_F64_S = 0xB0
        const val I64_TRUNC_F64_U = 0xB1
        const val F32_CONVERT_I32_S = 0xB2
        const val F32_CONVERT_I32_U = 0xB3
        const val F32_CONVERT_I64_S = 0xB4
        const val F32_CONVERT_I64_U = 0xB5
        const val F32_DEMOTE_F64 = 0xB6
        const val F64_CONVERT_I32_S = 0xB7
        const val F64_CONVERT_I32_U = 0xB8
        const val F64_CONVERT_I64_S = 0xB9
        const val F64_CONVERT_I64_U = 0xBA
        const val F64_PROMOTE_F32 = 0xBB
        const val I32_REINTERPRET_F32 = 0xBC
        const val I64_REINTERPRET_F64 = 0xBD
        const val F32_REINTERPRET_I32 = 0xBE
        const val F64_REINTERPRET_I64 = 0xBF
        const val I32_EXTEND8_S = 0xC0
        const val I32_EXTEND16_S = 0xC1
        const val I64_EXTEND8_S = 0xC2
        const val I64_EXTEND16_S = 0xC3
        const val I64_EXTEND32_S = 0xC4

        // Prefix opcodes (0xFC = misc saturating trunc / bulk memory, 0xFD = SIMD 128-bit)
        const val PREFIX_MISC = 0xFC
        const val MISC_I32_TRUNC_SAT_F32_S = 0x00
        const val MISC_I32_TRUNC_SAT_F32_U = 0x01
        const val MISC_I32_TRUNC_SAT_F64_S = 0x02
        const val MISC_I32_TRUNC_SAT_F64_U = 0x03
        const val MISC_I64_TRUNC_SAT_F32_S = 0x04
        const val MISC_I64_TRUNC_SAT_F32_U = 0x05
        const val MISC_I64_TRUNC_SAT_F64_S = 0x06
        const val MISC_I64_TRUNC_SAT_F64_U = 0x07
        const val MISC_MEMORY_COPY = 0x0A
        const val MISC_MEMORY_FILL = 0x0B

        // WASM 2.0 Fixed-Width SIMD (0xFD prefix + u32 sub-opcode)
        const val PREFIX_SIMD = 0xFD
        const val SIMD_V128_LOAD = 0x00
        const val SIMD_V128_STORE = 0x0B
        const val SIMD_V128_CONST = 0x0C
        const val SIMD_I32X4_SPLAT = 0x11
        const val SIMD_I64X2_SPLAT = 0x12
        const val SIMD_F32X4_SPLAT = 0x13
        const val SIMD_F64X2_SPLAT = 0x14
        const val SIMD_I32X4_EXTRACT_LANE = 0x1B
        const val SIMD_I32X4_REPLACE_LANE = 0x1C
        const val SIMD_I64X2_EXTRACT_LANE = 0x1D
        const val SIMD_I64X2_REPLACE_LANE = 0x1E
        const val SIMD_F32X4_EXTRACT_LANE = 0x1F
        const val SIMD_F32X4_REPLACE_LANE = 0x20
        const val SIMD_F64X2_EXTRACT_LANE = 0x21
        const val SIMD_F64X2_REPLACE_LANE = 0x22
        const val SIMD_I32X4_ADD = 0xAE
        const val SIMD_I32X4_SUB = 0xB1
        const val SIMD_I32X4_MUL = 0xB5
        const val SIMD_F32X4_ADD = 0xE4
        const val SIMD_F32X4_SUB = 0xE5
        const val SIMD_F32X4_MUL = 0xE6
        const val SIMD_F32X4_DIV = 0xE7
        const val SIMD_F64X2_SQRT = 0xEF
        const val SIMD_F64X2_ADD = 0xF0
        const val SIMD_F64X2_SUB = 0xF1
        const val SIMD_F64X2_MUL = 0xF2
        const val SIMD_F64X2_DIV = 0xF3
    }

    private var buf = ByteArray(256)
    private var size = 0

    val byteLength: Int
        get() = size

    fun clear() {
        size = 0
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)

    fun writeByte(byte: Int) {
        ensureCapacity(1)
        buf[size++] = (byte and 0xFF).toByte()
    }

    fun writeBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        ensureCapacity(bytes.size)
        bytes.copyInto(buf, destinationOffset = size)
        size += bytes.size
    }

    fun writeHeader() {
        // Magic "\0asm" and version 1 (little-endian)
        writeByte(0x00)
        writeByte(0x61)
        writeByte(0x73)
        writeByte(0x6D)
        writeByte(0x01)
        writeByte(0x00)
        writeByte(0x00)
        writeByte(0x00)
    }

    fun writeU32(value: Int) {
        var v = value
        while (true) {
            val byte = v and 0x7F
            v = v ushr 7
            if (v == 0) {
                writeByte(byte)
                return
            }
            writeByte(byte or 0x80)
        }
    }

    fun writeS32(value: Int) {
        var v = value
        while (true) {
            val byte = v and 0x7F
            v = v shr 7
            val signBit = (byte and 0x40) != 0
            if ((v == 0 && !signBit) || (v == -1 && signBit)) {
                writeByte(byte)
                return
            }
            writeByte(byte or 0x80)
        }
    }

    fun writeS64(value: Long) {
        var v = value
        while (true) {
            val byte = (v and 0x7FL).toInt()
            v = v shr 7
            val signBit = (byte and 0x40) != 0
            if ((v == 0L && !signBit) || (v == -1L && signBit)) {
                writeByte(byte)
                return
            }
            writeByte(byte or 0x80)
        }
    }

    fun writeF32(value: Float) {
        val bits = value.toRawBits()
        writeByte(bits and 0xFF)
        writeByte((bits ushr 8) and 0xFF)
        writeByte((bits ushr 16) and 0xFF)
        writeByte((bits ushr 24) and 0xFF)
    }

    fun writeF64(value: Double) {
        val bits = value.toRawBits()
        writeByte((bits and 0xFFL).toInt())
        writeByte(((bits ushr 8) and 0xFFL).toInt())
        writeByte(((bits ushr 16) and 0xFFL).toInt())
        writeByte(((bits ushr 24) and 0xFFL).toInt())
        writeByte(((bits ushr 32) and 0xFFL).toInt())
        writeByte(((bits ushr 40) and 0xFFL).toInt())
        writeByte(((bits ushr 48) and 0xFFL).toInt())
        writeByte(((bits ushr 56) and 0xFFL).toInt())
    }

    fun writeV128Const(lo: Long, hi: Long) {
        writeByte(Opcodes.PREFIX_SIMD)
        writeU32(Opcodes.SIMD_V128_CONST)
        for (shift in 0 until 64 step 8) {
            writeByte(((lo ushr shift) and 0xFFL).toInt())
        }
        for (shift in 0 until 64 step 8) {
            writeByte(((hi ushr shift) and 0xFFL).toInt())
        }
    }

    fun writeSimdOp(subOpcode: Int) {
        writeByte(Opcodes.PREFIX_SIMD)
        writeU32(subOpcode)
    }

    fun writeMiscOp(subOpcode: Int) {
        writeByte(Opcodes.PREFIX_MISC)
        writeU32(subOpcode)
    }

    fun writeMemArg(alignPow2: Int = 0, offset: Int = 0) {
        writeU32(alignPow2)
        writeU32(offset)
    }

    fun writeName(name: String) {
        val utf8 = name.encodeToByteArray()
        writeU32(utf8.size)
        writeBytes(utf8)
    }

    fun writeLimits(limits: Limits) {
        if (limits.maximum == null) {
            writeByte(0x00)
            writeU32(limits.initial)
        } else {
            writeByte(0x01)
            writeU32(limits.initial)
            writeU32(limits.maximum)
        }
    }

    fun writeSection(sectionId: SectionId, payload: ByteArray) {
        writeByte(sectionId.id)
        writeU32(payload.size)
        writeBytes(payload)
    }

    fun writeCustomSection(name: String, payload: ByteArray) {
        val sec = WasmBinaryWriter()
        sec.writeName(name)
        sec.writeBytes(payload)
        writeSection(SectionId.CUSTOM, sec.toByteArray())
    }

    fun writeTypeSection(types: List<FuncType>) {
        if (types.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(types.size)
        for (ft in types) {
            sec.writeByte(0x60)
            sec.writeU32(ft.params.size)
            for (p in ft.params) sec.writeByte(p.byte)
            sec.writeU32(ft.results.size)
            for (r in ft.results) sec.writeByte(r.byte)
        }
        writeSection(SectionId.TYPE, sec.toByteArray())
    }

    fun writeImportSection(imports: List<ImportEntry>) {
        if (imports.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(imports.size)
        for (imp in imports) {
            sec.writeName(imp.module)
            sec.writeName(imp.name)
            when (val d = imp.desc) {
                is ImportDesc.Func -> {
                    sec.writeByte(0x00)
                    sec.writeU32(d.typeIndex)
                }
                is ImportDesc.Table -> {
                    sec.writeByte(0x01)
                    sec.writeByte(d.elemType.byte)
                    sec.writeLimits(d.limits)
                }
                is ImportDesc.Memory -> {
                    sec.writeByte(0x02)
                    sec.writeLimits(d.limits)
                }
                is ImportDesc.Global -> {
                    sec.writeByte(0x03)
                    sec.writeByte(d.valueType.byte)
                    sec.writeByte(if (d.mutable) 0x01 else 0x00)
                }
            }
        }
        writeSection(SectionId.IMPORT, sec.toByteArray())
    }

    fun writeFunctionSection(typeIndices: List<Int>) {
        if (typeIndices.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(typeIndices.size)
        for (idx in typeIndices) {
            sec.writeU32(idx)
        }
        writeSection(SectionId.FUNCTION, sec.toByteArray())
    }

    fun writeTableSection(tables: List<TableEntry>) {
        if (tables.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(tables.size)
        for (t in tables) {
            sec.writeByte(t.elemType.byte)
            sec.writeLimits(t.limits)
        }
        writeSection(SectionId.TABLE, sec.toByteArray())
    }

    fun writeMemorySection(memories: List<Limits>) {
        if (memories.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(memories.size)
        for (m in memories) {
            sec.writeLimits(m)
        }
        writeSection(SectionId.MEMORY, sec.toByteArray())
    }

    fun writeGlobalSection(globals: List<GlobalEntry>) {
        if (globals.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(globals.size)
        for (g in globals) {
            sec.writeByte(g.valueType.byte)
            sec.writeByte(if (g.mutable) 0x01 else 0x00)
            sec.writeBytes(g.initExpr)
            sec.writeByte(Opcodes.END)
        }
        writeSection(SectionId.GLOBAL, sec.toByteArray())
    }

    fun writeExportSection(exports: List<ExportEntry>) {
        if (exports.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(exports.size)
        for (ex in exports) {
            sec.writeName(ex.name)
            sec.writeByte(ex.kind.byte)
            sec.writeU32(ex.index)
        }
        writeSection(SectionId.EXPORT, sec.toByteArray())
    }

    fun writeStartSection(funcIndex: Int) {
        val sec = WasmBinaryWriter()
        sec.writeU32(funcIndex)
        writeSection(SectionId.START, sec.toByteArray())
    }

    fun writeElementSection(segments: List<ElementSegment>) {
        if (segments.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(segments.size)
        for (seg in segments) {
            // Active segment flags (0 = table 0 with expr, 2 = explicit tableIndex with elemkind 0x00)
            if (seg.tableIndex == 0) {
                sec.writeU32(0)
                sec.writeBytes(seg.offsetExpr)
                sec.writeByte(Opcodes.END)
                sec.writeU32(seg.funcIndices.size)
                for (fnIdx in seg.funcIndices) sec.writeU32(fnIdx)
            } else {
                sec.writeU32(2)
                sec.writeU32(seg.tableIndex)
                sec.writeBytes(seg.offsetExpr)
                sec.writeByte(Opcodes.END)
                sec.writeByte(0x00)
                sec.writeU32(seg.funcIndices.size)
                for (fnIdx in seg.funcIndices) sec.writeU32(fnIdx)
            }
        }
        writeSection(SectionId.ELEMENT, sec.toByteArray())
    }

    fun writeCodeSection(bodies: List<CodeBody>) {
        if (bodies.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(bodies.size)
        for (body in bodies) {
            val fnWriter = WasmBinaryWriter()
            val compressedLocals = compressLocals(body.locals)
            fnWriter.writeU32(compressedLocals.size)
            for (loc in compressedLocals) {
                fnWriter.writeU32(loc.count)
                fnWriter.writeByte(loc.type.byte)
            }
            fnWriter.writeBytes(body.instructions)
            fnWriter.writeByte(Opcodes.END)
            val raw = fnWriter.toByteArray()
            sec.writeU32(raw.size)
            sec.writeBytes(raw)
        }
        writeSection(SectionId.CODE, sec.toByteArray())
    }

    fun writeDataSection(segments: List<DataSegment>) {
        if (segments.isEmpty()) return
        val sec = WasmBinaryWriter()
        sec.writeU32(segments.size)
        for (seg in segments) {
            if (seg.memoryIndex == 0) {
                sec.writeU32(0)
            } else {
                sec.writeU32(2)
                sec.writeU32(seg.memoryIndex)
            }
            sec.writeBytes(seg.offsetExpr)
            sec.writeByte(Opcodes.END)
            sec.writeU32(seg.bytes.size)
            sec.writeBytes(seg.bytes)
        }
        writeSection(SectionId.DATA, sec.toByteArray())
    }

    fun writeNameCustomSection(
        moduleName: String?,
        functionNames: List<FunctionNameEntry>
    ) {
        val payload = WasmBinaryWriter()
        if (!moduleName.isNullOrEmpty()) {
            val sub = WasmBinaryWriter()
            sub.writeName(moduleName)
            val subBytes = sub.toByteArray()
            payload.writeByte(0x00)
            payload.writeU32(subBytes.size)
            payload.writeBytes(subBytes)
        }
        if (functionNames.isNotEmpty()) {
            val sortedFuncs = functionNames.sortedBy { it.funcIndex }
            val fnSub = WasmBinaryWriter()
            fnSub.writeU32(sortedFuncs.size)
            for (entry in sortedFuncs) {
                fnSub.writeU32(entry.funcIndex)
                fnSub.writeName(entry.name)
            }
            val fnBytes = fnSub.toByteArray()
            payload.writeByte(0x01)
            payload.writeU32(fnBytes.size)
            payload.writeBytes(fnBytes)

            val withLocals = sortedFuncs.filter { it.localNames.isNotEmpty() }
            if (withLocals.isNotEmpty()) {
                val locSub = WasmBinaryWriter()
                locSub.writeU32(withLocals.size)
                for (entry in withLocals) {
                    locSub.writeU32(entry.funcIndex)
                    val sortedLocals = entry.localNames.sortedBy { it.first }
                    locSub.writeU32(sortedLocals.size)
                    for ((locIdx, locName) in sortedLocals) {
                        locSub.writeU32(locIdx)
                        locSub.writeName(locName)
                    }
                }
                val locBytes = locSub.toByteArray()
                payload.writeByte(0x02)
                payload.writeU32(locBytes.size)
                payload.writeBytes(locBytes)
            }
        }
        val bytes = payload.toByteArray()
        if (bytes.isNotEmpty()) {
            writeCustomSection("name", bytes)
        }
    }

    private fun compressLocals(locals: List<LocalDecl>): List<LocalDecl> {
        if (locals.isEmpty()) return emptyList()
        val result = ArrayList<LocalDecl>(locals.size)
        for (loc in locals) {
            if (loc.count <= 0) continue
            val last = result.lastOrNull()
            if (last != null && last.type == loc.type) {
                result[result.lastIndex] = LocalDecl(last.count + loc.count, loc.type)
            } else {
                result.add(loc)
            }
        }
        return result
    }

    private fun ensureCapacity(extra: Int) {
        val required = size + extra
        if (required <= buf.size) return
        var newCap = buf.size * 2
        while (newCap < required) {
            newCap *= 2
        }
        buf = buf.copyOf(newCap)
    }

    companion object {
        fun i32ConstExpr(value: Int): ByteArray = WasmBinaryWriter().apply {
            writeByte(Opcodes.I32_CONST)
            writeS32(value)
        }.toByteArray()

        fun i64ConstExpr(value: Long): ByteArray = WasmBinaryWriter().apply {
            writeByte(Opcodes.I64_CONST)
            writeS64(value)
        }.toByteArray()

        fun f32ConstExpr(value: Float): ByteArray = WasmBinaryWriter().apply {
            writeByte(Opcodes.F32_CONST)
            writeF32(value)
        }.toByteArray()

        fun f64ConstExpr(value: Double): ByteArray = WasmBinaryWriter().apply {
            writeByte(Opcodes.F64_CONST)
            writeF64(value)
        }.toByteArray()
    }
}
