package com.nexustools.jitdynamo.native

/**
 * Resizable machine-code byte buffer with label binding and branch relocation patching.
 */
internal class NativeCodeBuffer(initialCapacity: Int = 256) {
    enum class RelocationKind {
        X86Rel32,
        Arm64Branch26,
        Arm64Branch19,
        Arm32Branch24
    }

    private data class Relocation(
        val patchOffset: Int,
        val label: NativeLabel,
        val kind: RelocationKind
    )

    private var bytes = ByteArray(initialCapacity.coerceAtLeast(16))
    private val relocations = mutableListOf<Relocation>()

    var size: Int = 0
        private set

    fun createLabel(name: String? = null): NativeLabel = NativeLabel(name)

    fun emit8(value: Int) {
        ensureCapacity(1)
        bytes[size++] = (value and 0xFF).toByte()
    }

    fun emit16LE(value: Int) {
        ensureCapacity(2)
        bytes[size++] = (value and 0xFF).toByte()
        bytes[size++] = ((value ushr 8) and 0xFF).toByte()
    }

    fun emit32LE(value: Int) {
        ensureCapacity(4)
        bytes[size++] = (value and 0xFF).toByte()
        bytes[size++] = ((value ushr 8) and 0xFF).toByte()
        bytes[size++] = ((value ushr 16) and 0xFF).toByte()
        bytes[size++] = ((value ushr 24) and 0xFF).toByte()
    }

    fun emit64LE(value: Long) {
        ensureCapacity(8)
        for (shift in 0 until 64 step 8) {
            bytes[size++] = ((value ushr shift) and 0xFFL).toByte()
        }
    }

    fun emitBytes(data: ByteArray) {
        if (data.isEmpty()) return
        ensureCapacity(data.size)
        data.copyInto(bytes, destinationOffset = size)
        size += data.size
    }

    fun bind(label: NativeLabel) {
        label.bindAt(size)
    }

    fun addRelocation(patchOffset: Int, label: NativeLabel, kind: RelocationKind) {
        require(patchOffset >= 0 && patchOffset + 4 <= size) {
            "Relocation patchOffset=$patchOffset out of bounds for buffer size=$size"
        }
        relocations += Relocation(patchOffset, label, kind)
    }

    fun resolveRelocations() {
        for (reloc in relocations) {
            if (!reloc.label.isBound) {
                throw IllegalStateException("Unresolved branch label: ${reloc.label}")
            }
            val targetOffset = reloc.label.boundOffset
            val patchOffset = reloc.patchOffset
            when (reloc.kind) {
                RelocationKind.X86Rel32 -> {
                    val disp = targetOffset.toLong() - (patchOffset.toLong() + 4L)
                    if (disp < Int.MIN_VALUE.toLong() || disp > Int.MAX_VALUE.toLong()) {
                        throw IllegalStateException("X86Rel32 branch out of range: $disp bytes")
                    }
                    write32LE(patchOffset, disp.toInt())
                }
                RelocationKind.Arm64Branch26 -> {
                    val byteOffset = targetOffset.toLong() - patchOffset.toLong()
                    if ((byteOffset and 3L) != 0L) {
                        throw IllegalStateException(
                            "Arm64Branch26 target offset $targetOffset is not 4-byte aligned relative to $patchOffset"
                        )
                    }
                    val imm26 = byteOffset shr 2
                    val minImm26 = -(1L shl 25)
                    val maxImm26 = (1L shl 25) - 1L
                    if (imm26 < minImm26 || imm26 > maxImm26) {
                        throw IllegalStateException("Arm64Branch26 out of range: $byteOffset bytes")
                    }
                    val existing = read32LE(patchOffset)
                    val patched = (existing and 0xFC000000.toInt()) or (imm26.toInt() and 0x03FFFFFF)
                    write32LE(patchOffset, patched)
                }
                RelocationKind.Arm64Branch19 -> {
                    val byteOffset = targetOffset.toLong() - patchOffset.toLong()
                    if ((byteOffset and 3L) != 0L) {
                        throw IllegalStateException(
                            "Arm64Branch19 target offset $targetOffset is not 4-byte aligned relative to $patchOffset"
                        )
                    }
                    val imm19 = byteOffset shr 2
                    val minImm19 = -(1L shl 18)
                    val maxImm19 = (1L shl 18) - 1L
                    if (imm19 < minImm19 || imm19 > maxImm19) {
                        throw IllegalStateException("Arm64Branch19 out of range: $byteOffset bytes")
                    }
                    val existing = read32LE(patchOffset)
                    val imm19Mask = 0x00FFFFE0
                    val patched = (existing and imm19Mask.inv()) or ((imm19.toInt() and 0x7FFFF) shl 5)
                    write32LE(patchOffset, patched)
                }
                RelocationKind.Arm32Branch24 -> {
                    // ARM B/BL imm24 is encoded relative to (PC + 8), 4-byte aligned.
                    val byteOffset = targetOffset.toLong() - (patchOffset.toLong() + 8L)
                    if ((byteOffset and 3L) != 0L) {
                        throw IllegalStateException(
                            "Arm32Branch24 target offset $targetOffset is not 4-byte aligned relative to $patchOffset"
                        )
                    }
                    val imm24 = byteOffset shr 2
                    val minImm24 = -(1L shl 23)
                    val maxImm24 = (1L shl 23) - 1L
                    if (imm24 < minImm24 || imm24 > maxImm24) {
                        throw IllegalStateException("Arm32Branch24 out of range: $byteOffset bytes")
                    }
                    val existing = read32LE(patchOffset)
                    val patched = (existing and 0xFF000000.toInt()) or (imm24.toInt() and 0x00FFFFFF)
                    write32LE(patchOffset, patched)
                }
            }
        }
        relocations.clear()
    }

    fun toByteArray(): ByteArray {
        resolveRelocations()
        return bytes.copyOf(size)
    }

    private fun ensureCapacity(additional: Int) {
        val required = size + additional
        if (required <= bytes.size) return
        var newCap = bytes.size * 2
        while (newCap < required) {
            newCap *= 2
        }
        bytes = bytes.copyOf(newCap)
    }

    private fun read32LE(offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun write32LE(offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
