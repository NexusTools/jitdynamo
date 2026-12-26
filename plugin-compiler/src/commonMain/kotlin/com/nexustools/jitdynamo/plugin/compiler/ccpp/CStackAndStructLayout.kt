package com.nexustools.jitdynamo.plugin.compiler.ccpp

/**
 * Deterministic linear arena region layout and C/C++ struct field offset/alignment calculator.
 */
class CStackAndStructLayout(
    val arenaSizeBytes: Int = DEFAULT_ARENA_SIZE_BYTES,
    val baseOffset: Int = 0
) {
    data class FieldSpec(
        val name: String,
        val sizeBytes: Int,
        val alignmentBytes: Int
    )

    data class FieldLayout(
        val name: String,
        val offsetBytes: Int,
        val sizeBytes: Int,
        val alignmentBytes: Int
    )

    data class StructLayout(
        val name: String,
        val fields: List<FieldLayout>,
        val totalSizeBytes: Int,
        val alignmentBytes: Int
    ) {
        fun fieldOffset(fieldName: String): Int =
            fields.firstOrNull { it.name == fieldName }?.offsetBytes
                ?: throw IllegalArgumentException("Unknown field '$fieldName' in struct '$name'")
    }

    data class ArenaRegion(
        val name: String,
        val offsetBytes: Int,
        val sizeBytes: Int,
        val alignmentBytes: Int
    )

    private var cursorOffset: Int = baseOffset
    private val regions = ArrayList<ArenaRegion>()
    private val structs = LinkedHashMap<String, StructLayout>()

    val usedBytes: Int
        get() = cursorOffset - baseOffset

    val remainingBytes: Int
        get() = arenaSizeBytes - usedBytes

    fun registerStruct(name: String, fields: List<FieldSpec>): StructLayout {
        var offset = 0
        var maxAlign = 1
        val laidOut = ArrayList<FieldLayout>(fields.size)

        for (field in fields) {
            require(field.sizeBytes >= 0) { "Negative field size for '${field.name}' in struct '$name'" }
            val align = field.alignmentBytes.coerceAtLeast(1)
            require(isPowerOfTwo(align)) { "Alignment must be a power of two for '${field.name}': $align" }
            offset = alignUp(offset, align)
            laidOut.add(
                FieldLayout(
                    name = field.name,
                    offsetBytes = offset,
                    sizeBytes = field.sizeBytes,
                    alignmentBytes = align
                )
            )
            offset += field.sizeBytes
            if (align > maxAlign) {
                maxAlign = align
            }
        }

        val totalSize = alignUp(offset, maxAlign)
        val layout = StructLayout(
            name = name,
            fields = laidOut,
            totalSizeBytes = totalSize,
            alignmentBytes = maxAlign
        )
        structs[name] = layout
        return layout
    }

    fun getStruct(name: String): StructLayout? = structs[name]

    fun allocateRegion(name: String, sizeBytes: Int, alignmentBytes: Int = 8): ArenaRegion {
        require(sizeBytes >= 0) { "Arena region size must be non-negative: $sizeBytes" }
        val align = alignmentBytes.coerceAtLeast(1)
        require(isPowerOfTwo(align)) { "Arena region alignment must be a power of two: $align" }
        val alignedOffset = alignUp(cursorOffset, align)
        val endOffset = alignedOffset + sizeBytes
        if (endOffset - baseOffset > arenaSizeBytes) {
            throw IllegalStateException(
                "Arena overflow allocating '$name' ($sizeBytes bytes, align $align): " +
                    "remaining=$remainingBytes"
            )
        }
        val region = ArenaRegion(
            name = name,
            offsetBytes = alignedOffset,
            sizeBytes = sizeBytes,
            alignmentBytes = align
        )
        cursorOffset = endOffset
        regions.add(region)
        return region
    }

    fun allocatedRegions(): List<ArenaRegion> = regions.toList()

    fun reset() {
        cursorOffset = baseOffset
        regions.clear()
    }

    companion object {
        const val DEFAULT_ARENA_SIZE_BYTES: Int = 64 * 1024

        fun alignUp(value: Int, alignment: Int): Int {
            require(alignment > 0 && isPowerOfTwo(alignment)) {
                "Alignment must be a positive power of two: $alignment"
            }
            val mask = alignment - 1
            return (value + mask) and mask.inv()
        }

        fun sizeAndAlignmentForType(typeName: String): Pair<Int, Int> {
            val normalized = typeName.trim().removePrefix("const ").removePrefix("volatile ").trim()
            return when {
                normalized.endsWith('*') -> 8 to 8
                normalized in setOf("bool", "char", "signed char", "unsigned char", "int8_t", "uint8_t") -> 1 to 1
                normalized in setOf("short", "unsigned short", "int16_t", "uint16_t") -> 2 to 2
                normalized in setOf("int", "unsigned int", "int32_t", "uint32_t", "float") -> 4 to 4
                normalized in setOf(
                    "long", "unsigned long", "long long", "unsigned long long",
                    "int64_t", "uint64_t", "intptr_t", "uintptr_t", "size_t", "ptrdiff_t", "double"
                ) -> 8 to 8
                else -> 8 to 8
            }
        }

        private fun isPowerOfTwo(value: Int): Boolean = value > 0 && (value and (value - 1)) == 0
    }
}
