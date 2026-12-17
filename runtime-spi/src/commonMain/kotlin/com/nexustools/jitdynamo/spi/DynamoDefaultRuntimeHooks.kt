package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.math.pow

private val NOT_A_KOTLIN_FUNCTION = Any()

private class DefaultCell(var value: Any?)

private class DefaultClosure(
    val function: DynamoFunctionDecl,
    val captures: Array<Any?>,
    val executor: (Array<Any?>) -> Any?
) : DynamoCallable {
    override fun call(receiver: Any?, vararg args: Any?): Any? {
        val argArray = Array<Any?>(args.size) { i -> args[i] }
        return executor(argArray)
    }

    override fun callArray(receiver: Any?, args: Array<Any?>): Any? = executor(args)
}

/**
 * Portable default [DynamoRuntimeHooks] implementation supporting arithmetic, comparisons,
 * unary operations, properties, indices, static storage, lexical environments, closures,
 * mutable cells, and exception handling across all KMP targets.
 *
 * The shared [INSTANCE] singleton is strictly read-only/stateless across callers; construct a
 * fresh `DynamoDefaultRuntimeHooks()` when mutable environment, static, or expando state is needed.
 */
open class DynamoDefaultRuntimeHooks private constructor(
    private val readOnly: Boolean
) : DynamoRuntimeHooks {
    constructor() : this(readOnly = false)

    protected val env: MutableMap<String, Any?> = ConcurrentMutableMap()
    protected val statics: MutableMap<String, Any?> = ConcurrentMutableMap()
    protected val precompiledArtifactCache: MutableMap<DynamoPrecompiledArtifactDescriptor, Any> = ConcurrentMutableMap()
    private val objectProps = WeakIdentityMap<Any, MutableMap<String, Any?>>()
    private val listIndices = WeakIdentityMap<Any, MutableMap<Any?, Any?>>()

    private fun requireMutable(operation: String, target: Any? = null) {
        if (readOnly) {
            throw DynamoException(
                target,
                "DynamoDefaultRuntimeHooks.INSTANCE is read-only ($operation); construct DynamoDefaultRuntimeHooks() for mutable state"
            )
        }
    }

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        val l = DynamoValueAdapter.toHostValue(left)
        val r = DynamoValueAdapter.toHostValue(right)
        if (l is Double || r is Double || l is Float || r is Float || opcode == DynamoOpcode.DYN_POW) {
            val a = DynamoValueCodec.toDouble(l)
            val b = DynamoValueCodec.toDouble(r)
            return when (opcode) {
                DynamoOpcode.DYN_ADD -> a + b
                DynamoOpcode.DYN_SUB -> a - b
                DynamoOpcode.DYN_MUL -> a * b
                DynamoOpcode.DYN_DIV -> a / b
                DynamoOpcode.DYN_MOD -> a % b
                DynamoOpcode.DYN_POW -> a.pow(b)
                else -> throw DynamoException(opcode, "Unsupported floating binary opcode: $opcode")
            }
        }
        val a = DynamoValueCodec.toLong(l)
        val b = DynamoValueCodec.toLong(r)
        return when (opcode) {
            DynamoOpcode.DYN_ADD -> a + b
            DynamoOpcode.DYN_SUB -> a - b
            DynamoOpcode.DYN_MUL -> a * b
            DynamoOpcode.DYN_DIV -> a / b
            DynamoOpcode.DYN_MOD -> a % b
            DynamoOpcode.DYN_BIT_AND -> a and b
            DynamoOpcode.DYN_BIT_OR -> a or b
            DynamoOpcode.DYN_BIT_XOR -> a xor b
            DynamoOpcode.DYN_SHL -> a shl b.toInt()
            DynamoOpcode.DYN_SHR -> a shr b.toInt()
            DynamoOpcode.DYN_USHR -> a ushr b.toInt()
            else -> throw DynamoException(opcode, "Unsupported binary opcode: $opcode")
        }
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        val l = DynamoValueAdapter.toHostValue(left)
        val r = DynamoValueAdapter.toHostValue(right)
        return when (opcode) {
            DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> valuesEqual(l, r)
            DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> !valuesEqual(l, r)
            DynamoOpcode.DYN_LT -> {
                if (isFloatingNaN(l) || isFloatingNaN(r)) false else compareOrdered(l, r) < 0
            }
            DynamoOpcode.DYN_LE -> {
                if (isFloatingNaN(l) || isFloatingNaN(r)) false else compareOrdered(l, r) <= 0
            }
            DynamoOpcode.DYN_GT -> {
                if (isFloatingNaN(l) || isFloatingNaN(r)) false else compareOrdered(l, r) > 0
            }
            DynamoOpcode.DYN_GE -> {
                if (isFloatingNaN(l) || isFloatingNaN(r)) false else compareOrdered(l, r) >= 0
            }
            DynamoOpcode.DYN_SPACESHIP -> compareOrdered(l, r)
            else -> throw DynamoException(opcode, "Unsupported compare opcode: $opcode")
        }
    }

    private fun isIntegral64(value: Any?): Boolean =
        value is Long || DynamoPlatformNumbers.isIntegral32OrSmaller(value) ||
            value is UByte || value is UShort || value is UInt

    private fun isFloatingNaN(value: Any?): Boolean =
        (value is Double && value.isNaN()) || (value is Float && value.isNaN())

    private fun valuesEqual(l: Any?, r: Any?): Boolean {
        if (isIntegral64(l) && isIntegral64(r)) {
            return DynamoValueCodec.toLong(l) == DynamoValueCodec.toLong(r)
        }
        return l == r
    }

    private fun compareOrdered(l: Any?, r: Any?): Int {
        if (isIntegral64(l) && isIntegral64(r)) {
            return DynamoValueCodec.toLong(l).compareTo(DynamoValueCodec.toLong(r))
        }
        if (isIntegral64(l) && DynamoPlatformNumbers.isFloatingPoint(r)) {
            return compareLongToDouble(DynamoValueCodec.toLong(l), DynamoValueCodec.toDouble(r))
        }
        if (DynamoPlatformNumbers.isFloatingPoint(l) && isIntegral64(r)) {
            val d = DynamoValueCodec.toDouble(l)
            return if (d.isNaN()) 1 else -compareLongToDouble(DynamoValueCodec.toLong(r), d)
        }
        return DynamoValueCodec.toDouble(l).compareTo(DynamoValueCodec.toDouble(r))
    }

    private fun compareLongToDouble(l: Long, d: Double): Int {
        if (d.isNaN()) return 1
        if (d <= Long.MIN_VALUE.toDouble()) {
            return if (d == Long.MIN_VALUE.toDouble() && l == Long.MIN_VALUE) 0 else 1
        }
        if (d >= 9223372036854775808.0) return -1
        val dl = d.toLong()
        val dlAsDouble = dl.toDouble()
        if (d == dlAsDouble) return l.compareTo(dl)
        val cmpInt = l.compareTo(dl)
        if (cmpInt != 0) return cmpInt
        return if (d > dlAsDouble) -1 else 1
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? {
        val v = DynamoValueAdapter.toHostValue(value)
        return when (opcode) {
            DynamoOpcode.DYN_NEG -> when (v) {
                is Double -> -v
                is Float -> -v.toDouble()
                else -> -DynamoValueCodec.toLong(v)
            }
            DynamoOpcode.DYN_POS -> when (v) {
                is Double -> v
                is Float -> v.toDouble()
                else -> DynamoValueCodec.toLong(v)
            }
            DynamoOpcode.DYN_BIT_NOT -> DynamoValueCodec.toLong(v).inv()
            DynamoOpcode.DYN_NOT -> !isTruthy(v)
            else -> throw DynamoException(opcode, "Unsupported unary opcode: $opcode")
        }
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? =
        "${DynamoValueCodec.toStringValue(left)}${DynamoValueCodec.toStringValue(right)}"

    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    override fun typeOf(value: Any?): String {
        val v = DynamoValueAdapter.toHostValue(value)
        return when (v) {
            null -> "null"
            is Boolean -> "boolean"
            is Byte, is Short, is Int, is Long, is Float, is Double -> "number"
            is String -> "string"
            is DynamoCallable, is Function<*> -> "function"
            else -> "object"
        }
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean {
        val v = DynamoValueAdapter.toHostValue(value) ?: return false
        if (typeName != null) {
            val simple = v::class.simpleName
            if (simple == typeName || simple == typeName.substringAfterLast('.')) {
                return true
            }
        }
        val t = DynamoValueAdapter.toHostValue(target)
        if (t is String) {
            val simple = v::class.simpleName
            if (simple == t || simple == t.substringAfterLast('.')) {
                return true
            }
        }
        return false
    }

    override fun cast(value: Any?, targetType: DynamoType): Any? =
        DynamoValueCodec.coerceToType(value, targetType)

    override fun getProperty(target: Any?, name: String): Any? {
        val t = DynamoValueAdapter.toHostValue(target) ?: return null
        return when (t) {
            is DynamoShapeObject -> {
                val slot = t.resolveDynamoSlot(name)
                if (slot >= 0) t.readDynamoSlot(slot) else objectProps[t]?.get(name)
            }
            is Map<*, *> -> t[name]
            else -> objectProps[t]?.get(name)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun setProperty(target: Any?, name: String, value: Any?) {
        val t = DynamoValueAdapter.toHostValue(target) ?: return
        when (t) {
            is DynamoShapeObject -> {
                val slot = t.resolveDynamoSlot(name)
                if (slot >= 0) {
                    t.writeDynamoSlot(slot, value)
                } else {
                    requireMutable("setProperty", name)
                    objectProps.getOrPut(t) { ConcurrentMutableMap() }[name] = value
                }
            }
            is MutableMap<*, *> -> (t as MutableMap<String, Any?>)[name] = value
            else -> {
                requireMutable("setProperty", name)
                objectProps.getOrPut(t) { ConcurrentMutableMap() }[name] = value
            }
        }
    }

    override fun deleteProperty(target: Any?, name: String): Boolean {
        val t = DynamoValueAdapter.toHostValue(target) ?: return false
        return when (t) {
            is MutableMap<*, *> -> t.remove(name) != null
            else -> {
                requireMutable("deleteProperty", name)
                objectProps[t]?.remove(name) != null
            }
        }
    }

    override fun getIndex(target: Any?, index: Any?): Any? {
        val t = DynamoValueAdapter.toHostValue(target) ?: return null
        return when (t) {
            is List<*> -> t[DynamoValueCodec.toInt(index)]
            is Array<*> -> t[DynamoValueCodec.toInt(index)]
            is ByteArray -> t[DynamoValueCodec.toInt(index)]
            is IntArray -> t[DynamoValueCodec.toInt(index)]
            is LongArray -> t[DynamoValueCodec.toInt(index)]
            is DoubleArray -> t[DynamoValueCodec.toInt(index)]
            is Map<*, *> -> t[DynamoValueAdapter.toHostValue(index)]
            else -> listIndices[t]?.get(DynamoValueAdapter.toHostValue(index))
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun setIndex(target: Any?, index: Any?, value: Any?) {
        val t = DynamoValueAdapter.toHostValue(target) ?: return
        when (t) {
            is MutableList<*> -> (t as MutableList<Any?>)[DynamoValueCodec.toInt(index)] = value
            is Array<*> -> (t as Array<Any?>)[DynamoValueCodec.toInt(index)] = value
            is ByteArray -> t[DynamoValueCodec.toInt(index)] = DynamoValueCodec.toLong(value).toByte()
            is IntArray -> t[DynamoValueCodec.toInt(index)] = DynamoValueCodec.toInt(value)
            is LongArray -> t[DynamoValueCodec.toInt(index)] = DynamoValueCodec.toLong(value)
            is DoubleArray -> t[DynamoValueCodec.toInt(index)] = DynamoValueCodec.toDouble(value)
            is MutableMap<*, *> -> (t as MutableMap<Any?, Any?>)[DynamoValueAdapter.toHostValue(index)] = value
            else -> {
                requireMutable("setIndex", index)
                listIndices.getOrPut(t) { ConcurrentMutableMap() }[DynamoValueAdapter.toHostValue(index)] = value
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun deleteIndex(target: Any?, index: Any?): Boolean {
        val t = DynamoValueAdapter.toHostValue(target) ?: return false
        return when (t) {
            is MutableList<*> -> {
                val idx = DynamoValueCodec.toInt(index)
                if (idx in t.indices) {
                    (t as MutableList<Any?>)[idx] = null
                    true
                } else {
                    false
                }
            }
            is MutableMap<*, *> -> t.remove(DynamoValueAdapter.toHostValue(index)) != null
            else -> {
                requireMutable("deleteIndex", index)
                listIndices[t]?.remove(DynamoValueAdapter.toHostValue(index)) != null
            }
        }
    }

    override fun getStatic(ownerAndMember: String): Any? = statics[ownerAndMember]

    override fun setStatic(ownerAndMember: String, value: Any?) {
        requireMutable("setStatic", ownerAndMember)
        statics[ownerAndMember] = value
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        throw DynamoException(functionName, "Unbound callDirect: $functionName")
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        val member = getProperty(receiver, methodName)
        return invokeCalleeDirect(member, receiver, args)
            ?: throw DynamoException(methodName, "Unbound callMethod: $methodName")
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? =
        invokeCalleeDirect(callee, receiver, args)
            ?: throw DynamoException(callee, "Unbound callDynamic: $callee")

    override fun construct(callee: Any?, args: Array<Any?>): Any? =
        invokeCalleeDirect(callee, null, args)
            ?: throw DynamoException(callee, "Unbound construct: $callee")

    @Suppress("UNCHECKED_CAST")
    private fun invokeCalleeDirect(callee: Any?, receiver: Any?, args: Array<Any?>): Any? {
        var cur = callee
        for (depth in 0 until 8) {
            when (cur) {
                null -> return null
                is DynamoCallable -> return cur.callArray(receiver, args)
                is DynamoForeignValue -> {
                    val fc = cur.asForeignCallable()
                    if (fc != null) return fc.callArray(receiver, args)
                    val prim = cur.unwrapPrimitiveOrNull()
                    if (prim != null && prim !== cur) {
                        cur = prim
                        continue
                    }
                    return null
                }
                else -> {
                    val result = invokeKotlinFunctionDirect(cur, args, NOT_A_KOTLIN_FUNCTION)
                    return if (result !== NOT_A_KOTLIN_FUNCTION) result else null
                }
            }
        }
        return null
    }

    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>()

    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()

    override fun newInstance(className: String, args: Array<Any?>): Any {
        throw DynamoException(className, "Unbound newInstance: $className")
    }

    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = DefaultClosure(function, captures, executor)

    override fun allocCell(initialValue: Any?): Any = DefaultCell(initialValue)

    override fun loadCell(cell: Any?): Any? = when (cell) {
        is DefaultCell -> cell.value
        is Array<*> -> cell.firstOrNull()
        else -> cell
    }

    @Suppress("UNCHECKED_CAST")
    override fun storeCell(cell: Any?, value: Any?) {
        when (cell) {
            is DefaultCell -> cell.value = value
            is Array<*> -> if (cell.isNotEmpty()) (cell as Array<Any?>)[0] = value
        }
    }

    override fun loadEnv(name: String): Any? = env[name]

    override fun storeEnv(name: String, value: Any?) {
        requireMutable("storeEnv", name)
        env[name] = value
    }

    override fun defineEnv(name: String, value: Any?) {
        requireMutable("defineEnv", name)
        env[name] = value
    }

    override fun wrapException(throwable: Throwable): Any? =
        if (throwable is DynamoException && throwable.payload != null) throwable.payload else throwable

    override fun toThrowable(value: Any?): Throwable =
        value as? Throwable ?: DynamoException(value)

    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean {
        if (catchTypeFqn == null) return true
        val host = DynamoValueAdapter.toHostValue(exceptionValue) ?: return false
        val simple = host::class.simpleName
        return simple == catchTypeFqn || simple == catchTypeFqn.substringAfterLast('.')
    }

    override fun awaitValue(value: Any?): Any? = value

    override fun resolvePrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Any {
        if (!readOnly) {
            precompiledArtifactCache[descriptor]?.let { return it }
        }
        val resolved: Any = when {
            descriptor.payload.isNotEmpty() -> LinkedHashMap(descriptor.payload)
            descriptor.binaryPayload.isNotEmpty() -> descriptor.binaryPayload.copyOf()
            else -> descriptor
        }
        if (!readOnly) {
            precompiledArtifactCache[descriptor] = resolved
        }
        return resolved
    }

    companion object {
        val INSTANCE: DynamoDefaultRuntimeHooks = DynamoDefaultRuntimeHooks(readOnly = true)
    }
}
