package com.nexustools.jitdynamo.jvm

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Deduplicating JVMS v55 constant pool and `BootstrapMethods` table builder.
 */
class JvmConstantPoolBuilder {
    enum class RefKind(val code: Int) {
        GET_FIELD(1),
        GET_STATIC(2),
        PUT_FIELD(3),
        PUT_STATIC(4),
        INVOKE_VIRTUAL(5),
        INVOKE_STATIC(6),
        INVOKE_SPECIAL(7),
        NEW_INVOKE_SPECIAL(8),
        INVOKE_INTERFACE(9)
    }

    sealed class Entry {
        data class Utf8(val value: String) : Entry()
        data class Integer(val value: Int) : Entry()
        data class Float(val rawBits: Int) : Entry()
        data class Long(val value: kotlin.Long) : Entry()
        data class Double(val rawBits: kotlin.Long) : Entry()
        data class ClassRef(val nameIndex: Int) : Entry()
        data class StringRef(val utf8Index: Int) : Entry()
        data class FieldRef(val classIndex: Int, val nameAndTypeIndex: Int) : Entry()
        data class MethodRef(val classIndex: Int, val nameAndTypeIndex: Int) : Entry()
        data class InterfaceMethodRef(val classIndex: Int, val nameAndTypeIndex: Int) : Entry()
        data class NameAndType(val nameIndex: Int, val descriptorIndex: Int) : Entry()
        data class MethodHandle(val refKind: Int, val refIndex: Int) : Entry()
        data class MethodType(val descriptorIndex: Int) : Entry()
        data class InvokeDynamic(val bsmIndex: Int, val nameAndTypeIndex: Int) : Entry()
    }

    data class BootstrapMethodEntry(
        val methodHandleIndex: Int,
        val argumentIndices: IntArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is BootstrapMethodEntry) return false
            return methodHandleIndex == other.methodHandleIndex &&
                argumentIndices.contentEquals(other.argumentIndices)
        }

        override fun hashCode(): Int {
            var result = methodHandleIndex
            result = 31 * result + argumentIndices.contentHashCode()
            return result
        }
    }

    private val entriesByIndex = ArrayList<Entry?>().apply { add(null) } // index 0 unused
    private val utf8Map = HashMap<String, Int>()
    private val intMap = HashMap<Int, Int>()
    private val floatMap = HashMap<Int, Int>()
    private val longMap = HashMap<Long, Int>()
    private val doubleMap = HashMap<Long, Int>()
    private val classMap = HashMap<Int, Int>()
    private val stringMap = HashMap<Int, Int>()
    private val nameAndTypeMap = HashMap<Long, Int>()
    private val fieldRefMap = HashMap<Long, Int>()
    private val methodRefMap = HashMap<Long, Int>()
    private val interfaceMethodRefMap = HashMap<Long, Int>()
    private val methodHandleMap = HashMap<Long, Int>()
    private val methodTypeMap = HashMap<Int, Int>()
    private val invokeDynamicMap = HashMap<Long, Int>()

    private val bsmEntries = ArrayList<BootstrapMethodEntry>()
    private val bsmIndexMap = HashMap<BootstrapMethodEntry, Int>()

    val count: Int
        get() = entriesByIndex.size

    val bootstrapMethods: List<BootstrapMethodEntry>
        get() = bsmEntries

    fun entryAt(index: Int): Entry? = entriesByIndex.getOrNull(index)

    fun addUtf8(value: String): Int = utf8Map.getOrPut(value) {
        val idx = entriesByIndex.size
        entriesByIndex.add(Entry.Utf8(value))
        idx
    }

    fun addInteger(value: Int): Int = intMap.getOrPut(value) {
        val idx = entriesByIndex.size
        entriesByIndex.add(Entry.Integer(value))
        idx
    }

    fun addFloat(value: Float): Int {
        val bits = java.lang.Float.floatToRawIntBits(value)
        return floatMap.getOrPut(bits) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.Float(bits))
            idx
        }
    }

    fun addLong(value: Long): Int = longMap.getOrPut(value) {
        val idx = entriesByIndex.size
        entriesByIndex.add(Entry.Long(value))
        entriesByIndex.add(null) // 8-byte constant occupies 2 slots
        idx
    }

    fun addDouble(value: Double): Int {
        val bits = java.lang.Double.doubleToRawLongBits(value)
        return doubleMap.getOrPut(bits) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.Double(bits))
            entriesByIndex.add(null) // 8-byte constant occupies 2 slots
            idx
        }
    }

    fun addClass(internalName: String): Int {
        val normalized = JvmTypeDescriptor.toInternalName(internalName)
        val nameIdx = addUtf8(normalized)
        return classMap.getOrPut(nameIdx) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.ClassRef(nameIdx))
            idx
        }
    }

    fun addString(value: String): Int {
        val utf8Idx = addUtf8(value)
        return stringMap.getOrPut(utf8Idx) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.StringRef(utf8Idx))
            idx
        }
    }

    fun addNameAndType(name: String, descriptor: String): Int {
        val nameIdx = addUtf8(name)
        val descIdx = addUtf8(descriptor)
        val key = packPair(nameIdx, descIdx)
        return nameAndTypeMap.getOrPut(key) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.NameAndType(nameIdx, descIdx))
            idx
        }
    }

    fun addFieldref(ownerInternalName: String, name: String, descriptor: String): Int {
        val clsIdx = addClass(ownerInternalName)
        val natIdx = addNameAndType(name, descriptor)
        val key = packPair(clsIdx, natIdx)
        return fieldRefMap.getOrPut(key) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.FieldRef(clsIdx, natIdx))
            idx
        }
    }

    fun addMethodref(ownerInternalName: String, name: String, descriptor: String): Int {
        val clsIdx = addClass(ownerInternalName)
        val natIdx = addNameAndType(name, descriptor)
        val key = packPair(clsIdx, natIdx)
        return methodRefMap.getOrPut(key) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.MethodRef(clsIdx, natIdx))
            idx
        }
    }

    fun addInterfaceMethodref(ownerInternalName: String, name: String, descriptor: String): Int {
        val clsIdx = addClass(ownerInternalName)
        val natIdx = addNameAndType(name, descriptor)
        val key = packPair(clsIdx, natIdx)
        return interfaceMethodRefMap.getOrPut(key) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.InterfaceMethodRef(clsIdx, natIdx))
            idx
        }
    }

    fun addMethodHandle(refKind: RefKind, refIndex: Int): Int {
        val key = packPair(refKind.code, refIndex)
        return methodHandleMap.getOrPut(key) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.MethodHandle(refKind.code, refIndex))
            idx
        }
    }

    fun addMethodType(descriptor: String): Int {
        val descIdx = addUtf8(descriptor)
        return methodTypeMap.getOrPut(descIdx) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.MethodType(descIdx))
            idx
        }
    }

    fun addBootstrapMethod(methodHandleIndex: Int, argumentIndices: IntArray): Int {
        val entry = BootstrapMethodEntry(methodHandleIndex, argumentIndices.copyOf())
        return bsmIndexMap.getOrPut(entry) {
            val idx = bsmEntries.size
            bsmEntries.add(entry)
            idx
        }
    }

    fun addInvokeDynamic(
        bsmOwnerInternalName: String,
        bsmMethodName: String,
        bsmDescriptor: String,
        bsmArguments: List<Any>,
        callSiteName: String,
        callSiteDescriptor: String,
        bsmOwnerIsInterface: Boolean = false
    ): Int {
        val bsmRef = if (bsmOwnerIsInterface) {
            addInterfaceMethodref(bsmOwnerInternalName, bsmMethodName, bsmDescriptor)
        } else {
            addMethodref(bsmOwnerInternalName, bsmMethodName, bsmDescriptor)
        }
        val bsmHandleIdx = addMethodHandle(RefKind.INVOKE_STATIC, bsmRef)
        val argIndices = IntArray(bsmArguments.size) { i ->
            when (val arg = bsmArguments[i]) {
                is String -> addString(arg)
                is Int -> addInteger(arg)
                is Long -> addLong(arg)
                is Float -> addFloat(arg)
                is Double -> addDouble(arg)
                else -> throw IllegalArgumentException("Unsupported BSM static argument: $arg")
            }
        }
        val bsmAttrIdx = addBootstrapMethod(bsmHandleIdx, argIndices)
        val natIdx = addNameAndType(callSiteName, callSiteDescriptor)
        val key = packPair(bsmAttrIdx, natIdx)
        return invokeDynamicMap.getOrPut(key) {
            val idx = entriesByIndex.size
            entriesByIndex.add(Entry.InvokeDynamic(bsmAttrIdx, natIdx))
            idx
        }
    }

    fun resolveClassInternalName(classCpIndex: Int): String? {
        val cls = entriesByIndex.getOrNull(classCpIndex) as? Entry.ClassRef ?: return null
        return (entriesByIndex.getOrNull(cls.nameIndex) as? Entry.Utf8)?.value
    }

    fun resolveMemberInfo(memberCpIndex: Int): Triple<String, String, String>? {
        val (clsIdx, natIdx) = when (val entry = entriesByIndex.getOrNull(memberCpIndex)) {
            is Entry.FieldRef -> entry.classIndex to entry.nameAndTypeIndex
            is Entry.MethodRef -> entry.classIndex to entry.nameAndTypeIndex
            is Entry.InterfaceMethodRef -> entry.classIndex to entry.nameAndTypeIndex
            else -> return null
        }
        val owner = resolveClassInternalName(clsIdx) ?: return null
        val nat = entriesByIndex.getOrNull(natIdx) as? Entry.NameAndType ?: return null
        val name = (entriesByIndex.getOrNull(nat.nameIndex) as? Entry.Utf8)?.value ?: return null
        val desc = (entriesByIndex.getOrNull(nat.descriptorIndex) as? Entry.Utf8)?.value ?: return null
        return Triple(owner, name, desc)
    }

    fun resolveInvokeDynamicInfo(indyCpIndex: Int): Pair<String, String>? {
        val indy = entriesByIndex.getOrNull(indyCpIndex) as? Entry.InvokeDynamic ?: return null
        val nat = entriesByIndex.getOrNull(indy.nameAndTypeIndex) as? Entry.NameAndType ?: return null
        val name = (entriesByIndex.getOrNull(nat.nameIndex) as? Entry.Utf8)?.value ?: return null
        val desc = (entriesByIndex.getOrNull(nat.descriptorIndex) as? Entry.Utf8)?.value ?: return null
        return name to desc
    }

    fun writeTo(out: DataOutputStream) {
        out.writeShort(entriesByIndex.size)
        var i = 1
        while (i < entriesByIndex.size) {
            val entry = entriesByIndex[i]
            if (entry == null) {
                i++
                continue
            }
            when (entry) {
                is Entry.Utf8 -> {
                    out.writeByte(TAG_UTF8)
                    val bytes = encodeModifiedUtf8(entry.value)
                    require(bytes.size <= 65535) { "CONSTANT_Utf8 exceeds 65535 bytes: ${bytes.size}" }
                    out.writeShort(bytes.size)
                    out.write(bytes)
                }
                is Entry.Integer -> {
                    out.writeByte(TAG_INTEGER)
                    out.writeInt(entry.value)
                }
                is Entry.Float -> {
                    out.writeByte(TAG_FLOAT)
                    out.writeInt(entry.rawBits)
                }
                is Entry.Long -> {
                    out.writeByte(TAG_LONG)
                    out.writeLong(entry.value)
                    i++ // skip second slot
                }
                is Entry.Double -> {
                    out.writeByte(TAG_DOUBLE)
                    out.writeLong(entry.rawBits)
                    i++ // skip second slot
                }
                is Entry.ClassRef -> {
                    out.writeByte(TAG_CLASS)
                    out.writeShort(entry.nameIndex)
                }
                is Entry.StringRef -> {
                    out.writeByte(TAG_STRING)
                    out.writeShort(entry.utf8Index)
                }
                is Entry.FieldRef -> {
                    out.writeByte(TAG_FIELDREF)
                    out.writeShort(entry.classIndex)
                    out.writeShort(entry.nameAndTypeIndex)
                }
                is Entry.MethodRef -> {
                    out.writeByte(TAG_METHODREF)
                    out.writeShort(entry.classIndex)
                    out.writeShort(entry.nameAndTypeIndex)
                }
                is Entry.InterfaceMethodRef -> {
                    out.writeByte(TAG_INTERFACE_METHODREF)
                    out.writeShort(entry.classIndex)
                    out.writeShort(entry.nameAndTypeIndex)
                }
                is Entry.NameAndType -> {
                    out.writeByte(TAG_NAME_AND_TYPE)
                    out.writeShort(entry.nameIndex)
                    out.writeShort(entry.descriptorIndex)
                }
                is Entry.MethodHandle -> {
                    out.writeByte(TAG_METHOD_HANDLE)
                    out.writeByte(entry.refKind)
                    out.writeShort(entry.refIndex)
                }
                is Entry.MethodType -> {
                    out.writeByte(TAG_METHOD_TYPE)
                    out.writeShort(entry.descriptorIndex)
                }
                is Entry.InvokeDynamic -> {
                    out.writeByte(TAG_INVOKE_DYNAMIC)
                    out.writeShort(entry.bsmIndex)
                    out.writeShort(entry.nameAndTypeIndex)
                }
            }
            i++
        }
    }

    private fun packPair(a: Int, b: Int): Long = (a.toLong() shl 32) or (b.toLong() and 0xFFFF_FFFFL)

    private fun encodeModifiedUtf8(str: String): ByteArray {
        val baos = ByteArrayOutputStream(str.length)
        for (i in str.indices) {
            val c = str[i].code
            when {
                c in 0x0001..0x007F -> baos.write(c)
                c == 0x0000 || c in 0x0080..0x07FF -> {
                    baos.write(0xC0 or ((c shr 6) and 0x1F))
                    baos.write(0x80 or (c and 0x3F))
                }
                else -> {
                    baos.write(0xE0 or ((c shr 12) and 0x0F))
                    baos.write(0x80 or ((c shr 6) and 0x3F))
                    baos.write(0x80 or (c and 0x3F))
                }
            }
        }
        return baos.toByteArray()
    }

    companion object {
        const val TAG_UTF8 = 1
        const val TAG_INTEGER = 3
        const val TAG_FLOAT = 4
        const val TAG_LONG = 5
        const val TAG_DOUBLE = 6
        const val TAG_CLASS = 7
        const val TAG_STRING = 8
        const val TAG_FIELDREF = 9
        const val TAG_METHODREF = 10
        const val TAG_INTERFACE_METHODREF = 11
        const val TAG_NAME_AND_TYPE = 12
        const val TAG_METHOD_HANDLE = 15
        const val TAG_METHOD_TYPE = 16
        const val TAG_INVOKE_DYNAMIC = 18
    }
}
