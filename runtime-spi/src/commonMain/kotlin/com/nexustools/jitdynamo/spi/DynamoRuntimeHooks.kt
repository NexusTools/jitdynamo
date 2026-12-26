package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Language-agnostic runtime SPI implemented by host engines (JS, PHP, custom runtimes) to execute dynamic operations.
 */
interface DynamoRuntimeHooks {
    fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any?

    fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any?

    fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any?

    fun dynamicConcat(left: Any?, right: Any?): Any?

    fun isTruthy(value: Any?): Boolean

    fun typeOf(value: Any?): String

    fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean

    fun cast(value: Any?, targetType: DynamoType): Any?

    fun getProperty(target: Any?, name: String): Any?

    fun setProperty(target: Any?, name: String, value: Any?)

    fun deleteProperty(target: Any?, name: String): Boolean

    fun getIndex(target: Any?, index: Any?): Any?

    fun setIndex(target: Any?, index: Any?, value: Any?)

    fun deleteIndex(target: Any?, index: Any?): Boolean

    fun getStatic(ownerAndMember: String): Any?

    fun setStatic(ownerAndMember: String, value: Any?)

    fun callDirect(functionName: String, args: Array<Any?>): Any?

    fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any?

    fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any?

    fun construct(callee: Any?, args: Array<Any?>): Any?

    fun newObject(className: String?): Any

    fun newArray(elements: Array<Any?>): Any

    fun newInstance(className: String, args: Array<Any?>): Any

    fun createClosure(function: DynamoFunctionDecl, captures: Array<Any?>, executor: (Array<Any?>) -> Any?): Any

    fun allocCell(initialValue: Any?): Any

    fun loadCell(cell: Any?): Any?

    fun storeCell(cell: Any?, value: Any?)

    fun loadEnv(name: String): Any?

    fun storeEnv(name: String, value: Any?)

    fun defineEnv(name: String, value: Any?)

    fun wrapException(throwable: Throwable): Any?

    fun toThrowable(value: Any?): Throwable

    fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean

    fun awaitValue(value: Any?): Any?

    fun hostSyscall(target: String, args: Array<Any?>): Any? {
        throw DynamoCapabilityDeniedException(target)
    }

    fun hostSyscallArena(
        target: String,
        capId: Int,
        opId: Int,
        arena: DynamoLinearArena,
        reqOffset: Int,
        reqLength: Int,
        respOffset: Int,
        respCapacity: Int
    ): Int {
        throw DynamoCapabilityDeniedException(target)
    }

    fun onLoopBackEdge() {}

    fun onCallEnter(depth: Int) {}

    fun resolvePrecompiledRegex(descriptor: DynamoRegexDescriptor): Any = descriptor

    fun resolveFormatTemplate(descriptor: DynamoFormatTemplateDescriptor): Any = descriptor

    fun resolvePrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Any = descriptor

    fun concatStrings(parts: Array<Any?>): Any = buildString {
        for (p in parts) {
            if (p != null) {
                append(
                    DynamoValueCodec.asStringOrNull(p)
                        ?: if (p is DynamoForeignValue) DynamoValueCodec.toStringValue(p) else p.toString()
                )
            }
        }
    }

    fun matchesGuardType(value: Any?, targetType: DynamoType): Boolean {
        val hostVal = if (value is DynamoForeignValue) DynamoValueAdapter.toHostValue(value) else value
        return when (targetType) {
            DynamoType.Void -> hostVal == null || hostVal === Unit
            DynamoType.Dynamic -> true
            DynamoType.Bool -> hostVal is Boolean
            DynamoType.I8 -> DynamoPlatformNumbers.isByte(hostVal)
            DynamoType.U8 -> hostVal is UByte ||
                (DynamoPlatformNumbers.isInt(hostVal) && (hostVal as Number).toInt() in 0..255) ||
                (DynamoPlatformNumbers.isByte(hostVal) && (hostVal as Number).toInt() >= 0)
            DynamoType.I16 -> DynamoPlatformNumbers.isShort(hostVal) || DynamoPlatformNumbers.isByte(hostVal)
            DynamoType.I32 -> DynamoPlatformNumbers.isIntegral32OrSmaller(hostVal)
            DynamoType.I64 -> hostVal is Long || DynamoPlatformNumbers.isIntegral32OrSmaller(hostVal)
            DynamoType.F32 -> DynamoPlatformNumbers.isFloat(hostVal)
            DynamoType.F64 -> DynamoPlatformNumbers.isDoubleOrFloat(hostVal)
            DynamoType.Str -> hostVal is String
            is DynamoType.Nullable -> hostVal == null || matchesGuardType(hostVal, targetType.inner)
            is DynamoType.ByRef -> hostVal != null
            is DynamoType.ArrayOf -> hostVal is List<*> || hostVal is Array<*> ||
                hostVal is ByteArray || hostVal is ShortArray || hostVal is IntArray ||
                hostVal is LongArray || hostVal is FloatArray || hostVal is DoubleArray ||
                hostVal is BooleanArray
            is DynamoType.MapOf -> hostVal is Map<*, *>
            is DynamoType.Tuple -> hostVal is List<*> && hostVal.size == targetType.elements.size &&
                targetType.elements.indices.all { i -> matchesGuardType(hostVal[i], targetType.elements[i]) }
            is DynamoType.Union -> targetType.types.any { matchesGuardType(hostVal, it) }
            is DynamoType.FunctionType -> DynamoValueAdapter.toCallableOrNull(value) != null || hostVal is Function<*>
            is DynamoType.Ref -> hostVal != null && (
                hostVal::class.simpleName == targetType.fqn ||
                    hostVal::class.simpleName == targetType.fqn.substringAfterLast('.') ||
                    instanceOf(hostVal, null, targetType.fqn)
                )
            is DynamoType.GenericRef -> hostVal != null && (
                hostVal::class.simpleName == targetType.fqn ||
                    hostVal::class.simpleName == targetType.fqn.substringAfterLast('.') ||
                    instanceOf(hostVal, null, targetType.fqn)
                )
            is DynamoType.TypeVar -> if (targetType.upperBounds.isEmpty()) {
                true
            } else {
                targetType.upperBounds.all { matchesGuardType(hostVal, it) }
            }
        }
    }
}
