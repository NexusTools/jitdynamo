package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.math.pow

private class DefaultCell(var value: Any?)

private class DefaultClosure(
    val function: DynamoFunctionDecl,
    val captures: Array<Any?>,
    val executor: (Array<Any?>) -> Any?
) : DynamoCallable, (Array<Any?>) -> Any? {
    override fun invoke(args: Array<Any?>): Any? = executor(args)

    override fun call(receiver: Any?, vararg args: Any?): Any? {
        val argArray = Array<Any?>(args.size) { i -> args[i] }
        return executor(argArray)
    }
}

/**
 * Portable default [DynamoRuntimeHooks] implementation supporting arithmetic, comparisons,
 * unary operations, properties, indices, static storage, lexical environments, closures,
 * mutable cells, and exception handling across all KMP targets.
 */
open class DynamoDefaultRuntimeHooks : DynamoRuntimeHooks {
    protected val env = LinkedHashMap<String, Any?>()
    protected val statics = LinkedHashMap<String, Any?>()
    protected val objectProps = LinkedHashMap<Any, MutableMap<String, Any?>>()
    protected val listIndices = LinkedHashMap<Any, MutableMap<Any?, Any?>>()
    protected val precompiledArtifactCache = LinkedHashMap<DynamoPrecompiledArtifactDescriptor, Any>()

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
                else -> throw UnsupportedOperationException("Unsupported floating binary opcode: $opcode")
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
            else -> throw UnsupportedOperationException("Unsupported binary opcode: $opcode")
        }
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        val l = DynamoValueAdapter.toHostValue(left)
        val r = DynamoValueAdapter.toHostValue(right)
        return when (opcode) {
            DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> l == r
            DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> l != r
            DynamoOpcode.DYN_LT -> DynamoValueCodec.toDouble(l) < DynamoValueCodec.toDouble(r)
            DynamoOpcode.DYN_LE -> DynamoValueCodec.toDouble(l) <= DynamoValueCodec.toDouble(r)
            DynamoOpcode.DYN_GT -> DynamoValueCodec.toDouble(l) > DynamoValueCodec.toDouble(r)
            DynamoOpcode.DYN_GE -> DynamoValueCodec.toDouble(l) >= DynamoValueCodec.toDouble(r)
            DynamoOpcode.DYN_SPACESHIP -> DynamoValueCodec.toDouble(l).compareTo(DynamoValueCodec.toDouble(r))
            else -> throw UnsupportedOperationException("Unsupported compare opcode: $opcode")
        }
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
            else -> throw UnsupportedOperationException("Unsupported unary opcode: $opcode")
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
                    objectProps.getOrPut(t) { LinkedHashMap() }[name] = value
                }
            }
            is MutableMap<*, *> -> (t as MutableMap<String, Any?>)[name] = value
            else -> objectProps.getOrPut(t) { LinkedHashMap() }[name] = value
        }
    }

    override fun deleteProperty(target: Any?, name: String): Boolean {
        val t = DynamoValueAdapter.toHostValue(target) ?: return false
        return when (t) {
            is MutableMap<*, *> -> t.remove(name) != null
            else -> objectProps[t]?.remove(name) != null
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
            else -> listIndices.getOrPut(t) { LinkedHashMap() }[DynamoValueAdapter.toHostValue(index)] = value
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
            else -> listIndices[t]?.remove(DynamoValueAdapter.toHostValue(index)) != null
        }
    }

    override fun getStatic(ownerAndMember: String): Any? = statics[ownerAndMember]

    override fun setStatic(ownerAndMember: String, value: Any?) {
        statics[ownerAndMember] = value
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? {
        throw UnsupportedOperationException("Unbound callDirect: $functionName")
    }

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        val member = getProperty(receiver, methodName)
        val callable = DynamoValueAdapter.toCallableOrNull(member)
        if (callable != null) {
            return callable.call(receiver, *args)
        }
        throw UnsupportedOperationException("Unbound callMethod: $methodName")
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? {
        val callable = DynamoValueAdapter.toCallableOrNull(callee)
            ?: throw UnsupportedOperationException("Unbound callDynamic: $callee")
        return callable.call(receiver, *args)
    }

    override fun construct(callee: Any?, args: Array<Any?>): Any? {
        val callable = DynamoValueAdapter.toCallableOrNull(callee)
            ?: throw UnsupportedOperationException("Unbound construct: $callee")
        return callable.call(null, *args)
    }

    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>()

    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()

    override fun newInstance(className: String, args: Array<Any?>): Any {
        throw UnsupportedOperationException("Unbound newInstance: $className")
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
        env[name] = value
    }

    override fun defineEnv(name: String, value: Any?) {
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
        precompiledArtifactCache[descriptor]?.let { return it }
        val resolved: Any = when {
            descriptor.payload.isNotEmpty() -> LinkedHashMap(descriptor.payload)
            descriptor.binaryPayload.isNotEmpty() -> descriptor.binaryPayload.copyOf()
            else -> descriptor
        }
        precompiledArtifactCache[descriptor] = resolved
        return resolved
    }

    companion object {
        val INSTANCE: DynamoDefaultRuntimeHooks = DynamoDefaultRuntimeHooks()
    }
}
