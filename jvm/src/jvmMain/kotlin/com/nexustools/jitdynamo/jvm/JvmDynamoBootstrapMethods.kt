package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import java.lang.invoke.CallSite
import java.lang.invoke.ConstantCallSite
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.invoke.MutableCallSite
import java.lang.ref.WeakReference
import kotlin.math.pow

/**
 * `invokedynamic` bootstrap methods building 4-way shape-guarded [MutableCallSite] +
 * [MethodHandles.guardWithTest] polymorphic inline caches and 2-way `(Long, Long)` / `(Double, Double)`
 * primitive-specialized dynamic opcode dispatchers.
 */
object JvmDynamoBootstrapMethods {
    const val INTERNAL_NAME = "com/nexustools/jitdynamo/jvm/JvmDynamoBootstrapMethods"

    private val lookup = MethodHandles.lookup()

    private val TEST_SHAPE_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "testShape",
        MethodType.methodType(Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java)
    )

    private val TEST_LONG_PAIR_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "testLongPair",
        MethodType.methodType(Boolean::class.javaPrimitiveType, Any::class.java, Any::class.java)
    )

    private val TEST_DOUBLE_PAIR_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "testDoublePair",
        MethodType.methodType(Boolean::class.javaPrimitiveType, Any::class.java, Any::class.java)
    )

    private val FAST_LONG_BINARY_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastLongBinary",
        MethodType.methodType(
            Any::class.java,
            DynamoOpcode::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        )
    )

    private val FAST_LONG_BINARY_PRIM_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastLongBinaryPrim",
        MethodType.methodType(
            Long::class.javaPrimitiveType,
            DynamoOpcode::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        )
    )

    private val FAST_LONG_BINARY_DOUBLE_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastLongBinaryDouble",
        MethodType.methodType(
            Double::class.javaPrimitiveType,
            DynamoOpcode::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        )
    )

    private val FAST_DOUBLE_BINARY_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastDoubleBinary",
        MethodType.methodType(
            Any::class.java,
            DynamoOpcode::class.java,
            Double::class.javaPrimitiveType,
            Double::class.javaPrimitiveType
        )
    )

    private val FAST_DOUBLE_BINARY_PRIM_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastDoubleBinaryPrim",
        MethodType.methodType(
            Double::class.javaPrimitiveType,
            DynamoOpcode::class.java,
            Double::class.javaPrimitiveType,
            Double::class.javaPrimitiveType
        )
    )

    private val FAST_LONG_COMPARE_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastLongCompare",
        MethodType.methodType(
            Any::class.java,
            DynamoOpcode::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        )
    )

    private val FAST_LONG_COMPARE_PRIM_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastLongComparePrim",
        MethodType.methodType(
            Boolean::class.javaPrimitiveType,
            DynamoOpcode::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        )
    )

    private val FAST_DOUBLE_COMPARE_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastDoubleCompare",
        MethodType.methodType(
            Any::class.java,
            DynamoOpcode::class.java,
            Double::class.javaPrimitiveType,
            Double::class.javaPrimitiveType
        )
    )

    private val FAST_DOUBLE_COMPARE_PRIM_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastDoubleComparePrim",
        MethodType.methodType(
            Boolean::class.javaPrimitiveType,
            DynamoOpcode::class.java,
            Double::class.javaPrimitiveType,
            Double::class.javaPrimitiveType
        )
    )

    private val UNBOX_I64_MH: MethodHandle = lookup.findStatic(
        JvmDynamoRuntimeSupport::class.java,
        "unboxI64",
        MethodType.methodType(Long::class.javaPrimitiveType, Any::class.java)
    )

    private val UNBOX_F64_MH: MethodHandle = lookup.findStatic(
        JvmDynamoRuntimeSupport::class.java,
        "unboxF64",
        MethodType.methodType(Double::class.javaPrimitiveType, Any::class.java)
    )

    private val UNBOX_BOOL_MH: MethodHandle = lookup.findStatic(
        JvmDynamoRuntimeSupport::class.java,
        "unboxBool",
        MethodType.methodType(Boolean::class.javaPrimitiveType, Any::class.java)
    )

    private val FAST_GET_PROP_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastGetProp",
        MethodType.methodType(
            Any::class.java,
            Int::class.javaPrimitiveType,
            DynamoPolymorphicIC::class.java,
            DynamoExecutionStats::class.java,
            Any::class.java
        )
    )

    private val FAST_SET_PROP_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastSetProp",
        MethodType.methodType(
            Void.TYPE,
            Int::class.javaPrimitiveType,
            DynamoPolymorphicIC::class.java,
            DynamoExecutionStats::class.java,
            Any::class.java,
            Any::class.java
        )
    )

    private val FAST_CALL_METHOD_MH: MethodHandle = lookup.findStatic(
        JvmDynamoBootstrapMethods::class.java,
        "fastCallMethod",
        MethodType.methodType(
            Any::class.java,
            Int::class.javaPrimitiveType,
            DynamoPolymorphicIC::class.java,
            DynamoExecutionStats::class.java,
            String::class.java,
            WeakReference::class.java,
            Any::class.java,
            Array<Any?>::class.java
        )
    )

    @JvmStatic
    fun bootstrapGetProp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType
    ): CallSite = bootstrapGetProp(callerLookup, name, type, name)

    @JvmStatic
    fun bootstrapGetProp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        propName: String
    ): CallSite = createGetPropCallSite(callerLookup.lookupClass(), type, propName, null, -1)

    @JvmStatic
    fun bootstrapGetProp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        propName: String,
        fnId: String,
        icSlotIndex: Int
    ): CallSite = createGetPropCallSite(callerLookup.lookupClass(), type, propName, fnId, icSlotIndex)

    @JvmStatic
    fun bootstrapSetProp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType
    ): CallSite = bootstrapSetProp(callerLookup, name, type, name)

    @JvmStatic
    fun bootstrapSetProp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        propName: String
    ): CallSite = createSetPropCallSite(callerLookup.lookupClass(), type, propName, null, -1)

    @JvmStatic
    fun bootstrapSetProp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        propName: String,
        fnId: String,
        icSlotIndex: Int
    ): CallSite = createSetPropCallSite(callerLookup.lookupClass(), type, propName, fnId, icSlotIndex)

    @JvmStatic
    fun bootstrapCallMethod(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType
    ): CallSite = bootstrapCallMethod(callerLookup, name, type, name)

    @JvmStatic
    fun bootstrapCallMethod(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        methodName: String
    ): CallSite = createCallMethodCallSite(callerLookup.lookupClass(), type, methodName, null, -1)

    @JvmStatic
    fun bootstrapCallMethod(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        methodName: String,
        fnId: String,
        icSlotIndex: Int
    ): CallSite = createCallMethodCallSite(callerLookup.lookupClass(), type, methodName, fnId, icSlotIndex)

    @JvmStatic
    fun bootstrapDynOp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType
    ): CallSite = bootstrapDynOp(callerLookup, name, type, name)

    @JvmStatic
    fun bootstrapDynOp(
        callerLookup: MethodHandles.Lookup,
        name: String,
        type: MethodType,
        opcodeName: String
    ): CallSite {
        val opcode = try {
            DynamoOpcode.valueOf(opcodeName)
        } catch (e: IllegalArgumentException) {
            throw DynamoException(opcodeName, "Unsupported dynamic opcode name: $opcodeName", e)
        }
        val callerClass = callerLookup.lookupClass()
        val callerRef = WeakReference(callerClass)
        val ctx = JvmHooksContext.getModuleContext(callerClass)
        val ctxRef = ctx?.let { WeakReference(it) }

        when (opcode) {
            DynamoOpcode.DYN_ADD,
            DynamoOpcode.DYN_SUB,
            DynamoOpcode.DYN_MUL,
            DynamoOpcode.DYN_DIV,
            DynamoOpcode.DYN_MOD,
            DynamoOpcode.DYN_POW,
            DynamoOpcode.DYN_BIT_AND,
            DynamoOpcode.DYN_BIT_OR,
            DynamoOpcode.DYN_BIT_XOR,
            DynamoOpcode.DYN_SHL,
            DynamoOpcode.DYN_SHR,
            DynamoOpcode.DYN_USHR -> {
                val slowRaw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynBinaryCtx",
                    MethodType.methodType(
                        Any::class.java,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        DynamoOpcode::class.java,
                        Any::class.java,
                        Any::class.java
                    )
                )
                val slow = MethodHandles.insertArguments(slowRaw, 0, callerRef, ctxRef, opcode)
                val slowTarget = adaptReturnAndArgs(slow, type)
                if (canUseDefaultBinaryFastPath(callerClass)) {
                    val switchPoint = JvmHooksContext.hooksOverrideSwitchPoint
                    val doubleSupported = opcode in FLOAT_BINARY_OPCODES
                    if (type.parameterCount() == 2 &&
                        type.parameterType(0) == Long::class.javaPrimitiveType &&
                        type.parameterType(1) == Long::class.javaPrimitiveType
                    ) {
                        val longBase = when {
                            type.returnType() == Long::class.javaPrimitiveType -> FAST_LONG_BINARY_PRIM_MH
                            opcode == DynamoOpcode.DYN_POW && type.returnType() == Double::class.javaPrimitiveType ->
                                FAST_LONG_BINARY_DOUBLE_MH
                            else -> FAST_LONG_BINARY_MH
                        }
                        val fastTarget = MethodHandles.insertArguments(longBase, 0, opcode).asType(type)
                        return ConstantCallSite(switchPoint.guardWithTest(fastTarget, slowTarget))
                    }
                    if (doubleSupported &&
                        type.parameterCount() == 2 &&
                        type.parameterType(0) == Double::class.javaPrimitiveType &&
                        type.parameterType(1) == Double::class.javaPrimitiveType
                    ) {
                        val doubleBase = if (type.returnType() == Double::class.javaPrimitiveType) {
                            FAST_DOUBLE_BINARY_PRIM_MH
                        } else {
                            FAST_DOUBLE_BINARY_MH
                        }
                        val fastTarget = MethodHandles.insertArguments(doubleBase, 0, opcode).asType(type)
                        return ConstantCallSite(switchPoint.guardWithTest(fastTarget, slowTarget))
                    }
                    val longTarget = MethodHandles.insertArguments(FAST_LONG_BINARY_MH, 0, opcode)
                    val doubleTarget = if (doubleSupported) {
                        MethodHandles.insertArguments(FAST_DOUBLE_BINARY_MH, 0, opcode)
                    } else {
                        null
                    }
                    var chain = slowTarget
                    if (doubleTarget != null) {
                        chain = MethodHandles.guardWithTest(
                            TEST_DOUBLE_PAIR_MH.asType(type.changeReturnType(Boolean::class.javaPrimitiveType)),
                            adaptReturnAndArgs(doubleTarget, type),
                            chain
                        )
                    }
                    chain = MethodHandles.guardWithTest(
                        TEST_LONG_PAIR_MH.asType(type.changeReturnType(Boolean::class.javaPrimitiveType)),
                        adaptReturnAndArgs(longTarget, type),
                        chain
                    )
                    return ConstantCallSite(switchPoint.guardWithTest(chain, slowTarget))
                }
                return ConstantCallSite(slowTarget)
            }
            DynamoOpcode.DYN_EQ,
            DynamoOpcode.DYN_NE,
            DynamoOpcode.DYN_STRICT_EQ,
            DynamoOpcode.DYN_STRICT_NE,
            DynamoOpcode.DYN_LT,
            DynamoOpcode.DYN_LE,
            DynamoOpcode.DYN_GT,
            DynamoOpcode.DYN_GE,
            DynamoOpcode.DYN_SPACESHIP -> {
                val slowRaw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynCompareCtx",
                    MethodType.methodType(
                        Any::class.java,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        DynamoOpcode::class.java,
                        Any::class.java,
                        Any::class.java
                    )
                )
                val slow = MethodHandles.insertArguments(slowRaw, 0, callerRef, ctxRef, opcode)
                val slowTarget = adaptReturnAndArgs(slow, type)
                if (canUseDefaultCompareFastPath(callerClass)) {
                    val switchPoint = JvmHooksContext.hooksOverrideSwitchPoint
                    val isBoolRet = type.returnType() == Boolean::class.javaPrimitiveType &&
                        opcode != DynamoOpcode.DYN_SPACESHIP
                    if (type.parameterCount() == 2 &&
                        type.parameterType(0) == Long::class.javaPrimitiveType &&
                        type.parameterType(1) == Long::class.javaPrimitiveType
                    ) {
                        val longBase = if (isBoolRet) FAST_LONG_COMPARE_PRIM_MH else FAST_LONG_COMPARE_MH
                        val fastTarget = MethodHandles.insertArguments(longBase, 0, opcode).asType(type)
                        return ConstantCallSite(switchPoint.guardWithTest(fastTarget, slowTarget))
                    }
                    if (type.parameterCount() == 2 &&
                        type.parameterType(0) == Double::class.javaPrimitiveType &&
                        type.parameterType(1) == Double::class.javaPrimitiveType
                    ) {
                        val doubleBase = if (isBoolRet) FAST_DOUBLE_COMPARE_PRIM_MH else FAST_DOUBLE_COMPARE_MH
                        val fastTarget = MethodHandles.insertArguments(doubleBase, 0, opcode).asType(type)
                        return ConstantCallSite(switchPoint.guardWithTest(fastTarget, slowTarget))
                    }
                    val longTarget = MethodHandles.insertArguments(FAST_LONG_COMPARE_MH, 0, opcode)
                    val doubleTarget = MethodHandles.insertArguments(FAST_DOUBLE_COMPARE_MH, 0, opcode)
                    var chain = slowTarget
                    chain = MethodHandles.guardWithTest(
                        TEST_DOUBLE_PAIR_MH.asType(type.changeReturnType(Boolean::class.javaPrimitiveType)),
                        adaptReturnAndArgs(doubleTarget, type),
                        chain
                    )
                    chain = MethodHandles.guardWithTest(
                        TEST_LONG_PAIR_MH.asType(type.changeReturnType(Boolean::class.javaPrimitiveType)),
                        adaptReturnAndArgs(longTarget, type),
                        chain
                    )
                    return ConstantCallSite(switchPoint.guardWithTest(chain, slowTarget))
                }
                return ConstantCallSite(slowTarget)
            }
            DynamoOpcode.DYN_CONCAT -> {
                val raw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynConcatCtx",
                    MethodType.methodType(
                        Any::class.java,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        Any::class.java,
                        Any::class.java
                    )
                )
                return ConstantCallSite(MethodHandles.insertArguments(raw, 0, callerRef, ctxRef).asType(type))
            }
            DynamoOpcode.DYN_NEG,
            DynamoOpcode.DYN_POS,
            DynamoOpcode.DYN_BIT_NOT,
            DynamoOpcode.DYN_NOT -> {
                val raw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynUnaryCtx",
                    MethodType.methodType(
                        Any::class.java,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        DynamoOpcode::class.java,
                        Any::class.java
                    )
                )
                return ConstantCallSite(MethodHandles.insertArguments(raw, 0, callerRef, ctxRef, opcode).asType(type))
            }
            DynamoOpcode.DYN_TO_BOOL -> {
                val raw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynToBoolCtx",
                    MethodType.methodType(
                        Boolean::class.javaPrimitiveType,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        Any::class.java
                    )
                )
                return ConstantCallSite(MethodHandles.insertArguments(raw, 0, callerRef, ctxRef).asType(type))
            }
            DynamoOpcode.DYN_TYPEOF -> {
                val raw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynTypeOfCtx",
                    MethodType.methodType(
                        String::class.java,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        Any::class.java
                    )
                )
                return ConstantCallSite(MethodHandles.insertArguments(raw, 0, callerRef, ctxRef).asType(type))
            }
            DynamoOpcode.DYN_INSTANCEOF -> {
                val raw = lookup.findStatic(
                    JvmDynamoBootstrapMethods::class.java,
                    "execDynInstanceOfCtx",
                    MethodType.methodType(
                        Boolean::class.javaPrimitiveType,
                        WeakReference::class.java,
                        WeakReference::class.java,
                        Any::class.java,
                        Any::class.java,
                        String::class.java
                    )
                )
                return ConstantCallSite(MethodHandles.insertArguments(raw, 0, callerRef, ctxRef).asType(type))
            }
            else -> throw DynamoException(opcode, "Unsupported dynamic opcode for invokedynamic: $opcode")
        }
    }

    private fun adaptReturnAndArgs(mh: MethodHandle, targetType: MethodType): MethodHandle {
        val adapted = when (targetType.returnType()) {
            Long::class.javaPrimitiveType -> MethodHandles.filterReturnValue(mh, UNBOX_I64_MH)
            Double::class.javaPrimitiveType -> MethodHandles.filterReturnValue(mh, UNBOX_F64_MH)
            Boolean::class.javaPrimitiveType -> MethodHandles.filterReturnValue(mh, UNBOX_BOOL_MH)
            else -> mh
        }
        return adapted.asType(targetType)
    }

    private fun canUseDefaultBinaryFastPath(callerClass: Class<*>): Boolean {
        val hooks = JvmHooksContext.getModuleContext(callerClass)?.hooks
            ?: JvmHooksContext.currentHooksOrNull()
            ?: return false
        if (hooks !is DynamoDefaultRuntimeHooks) return false
        if (hooks.javaClass == DynamoDefaultRuntimeHooks::class.java) return true
        return hooks.javaClass.getMethod(
            "dynamicBinary",
            DynamoOpcode::class.java,
            Any::class.java,
            Any::class.java
        ).declaringClass == DynamoDefaultRuntimeHooks::class.java
    }

    private fun canUseDefaultCompareFastPath(callerClass: Class<*>): Boolean {
        val hooks = JvmHooksContext.getModuleContext(callerClass)?.hooks
            ?: JvmHooksContext.currentHooksOrNull()
            ?: return false
        if (hooks !is DynamoDefaultRuntimeHooks) return false
        if (hooks.javaClass == DynamoDefaultRuntimeHooks::class.java) return true
        return hooks.javaClass.getMethod(
            "dynamicCompare",
            DynamoOpcode::class.java,
            Any::class.java,
            Any::class.java
        ).declaringClass == DynamoDefaultRuntimeHooks::class.java
    }

    private fun createGetPropCallSite(
        callerClass: Class<*>,
        type: MethodType,
        propName: String,
        fnId: String?,
        icSlotIndex: Int
    ): CallSite {
        val (ic, stats, ctx) = resolveIcAndStats(callerClass, propName, fnId, icSlotIndex)
        val site = GetPropPicSite(WeakReference(callerClass), type, propName, ic, stats)
        site.target = site.missHandle
        ctx?.registerCallSite(site)
        return site
    }

    private fun createSetPropCallSite(
        callerClass: Class<*>,
        type: MethodType,
        propName: String,
        fnId: String?,
        icSlotIndex: Int
    ): CallSite {
        val (ic, stats, ctx) = resolveIcAndStats(callerClass, propName, fnId, icSlotIndex)
        val site = SetPropPicSite(WeakReference(callerClass), type, propName, ic, stats)
        site.target = site.missHandle
        ctx?.registerCallSite(site)
        return site
    }

    private fun createCallMethodCallSite(
        callerClass: Class<*>,
        type: MethodType,
        methodName: String,
        fnId: String?,
        icSlotIndex: Int
    ): CallSite {
        val (ic, stats, ctx) = resolveIcAndStats(callerClass, methodName, fnId, icSlotIndex)
        val site = CallMethodPicSite(WeakReference(callerClass), type, methodName, ic, stats)
        site.target = site.missHandle
        ctx?.registerCallSite(site)
        return site
    }

    private fun resolveIcAndStats(
        callerClass: Class<*>,
        memberName: String,
        fnId: String?,
        icSlotIndex: Int
    ): Triple<DynamoPolymorphicIC, DynamoExecutionStats?, JvmHooksContext.ModuleContext?> {
        val ctx = JvmHooksContext.getModuleContext(callerClass)
        val ic = if (ctx != null && fnId != null && icSlotIndex >= 0) {
            ctx.findBinding(fnId)?.icSlots?.getOrNull(icSlotIndex) ?: DynamoPolymorphicIC(memberName)
        } else {
            DynamoPolymorphicIC(memberName)
        }
        return Triple(ic, ctx?.stats, ctx)
    }

    private fun requireCallerClass(ref: WeakReference<Class<*>>): Class<*> =
        ref.get() ?: throw DynamoException(ref, "Compiled caller class has been unloaded")

    private class GetPropPicSite(
        private val callerClassRef: WeakReference<Class<*>>,
        type: MethodType,
        private val propName: String,
        private val ic: DynamoPolymorphicIC,
        private val stats: DynamoExecutionStats?
    ) : MutableCallSite(type) {
        val missHandle: MethodHandle = lookup.findVirtual(
            GetPropPicSite::class.java,
            "handleMiss",
            MethodType.methodType(Any::class.java, Any::class.java)
        ).bindTo(this).asType(type)

        private val megamorphicHandle: MethodHandle = lookup.findVirtual(
            GetPropPicSite::class.java,
            "handleMegamorphic",
            MethodType.methodType(Any::class.java, Any::class.java)
        ).bindTo(this).asType(type)

        fun handleMegamorphic(target: Any?): Any? {
            ic.missCount++
            stats?.let { it.icMisses++ }
            return JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef)).getProperty(target, propName)
        }

        fun handleMiss(target: Any?): Any? {
            val hooks = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef))
            if (target is DynamoShapeObject) {
                synchronized(this) {
                    val shapeId = target.dynamoShapeId
                    val existing = ic.lookupSlot(shapeId)
                    if (existing >= 0) {
                        if (JvmHooksContext.trackIcHitStats) {
                            ic.hitCount++
                            stats?.let { it.icHits++ }
                        }
                        return target.readDynamoSlot(existing)
                    }
                    ic.missCount++
                    stats?.let { it.icMisses++ }
                    if (ic.state == DynamoPolymorphicIC.State.MEGAMORPHIC ||
                        ic.entryCount >= DynamoPolymorphicIC.MAX_ENTRIES
                    ) {
                        ic.recordShape(shapeId, 0)
                        setTarget(megamorphicHandle)
                        return hooks.getProperty(target, propName)
                    }
                    val resolved = target.resolveDynamoSlot(propName)
                    if (resolved >= 0) {
                        ic.recordShape(shapeId, resolved)
                        rebuildChain()
                        return target.readDynamoSlot(resolved)
                    }
                }
                return hooks.getProperty(target, propName)
            }
            ic.missCount++
            stats?.let { it.icMisses++ }
            return hooks.getProperty(target, propName)
        }

        private fun rebuildChain() {
            val entries = ic.snapshotEntries()
            var chain: MethodHandle = missHandle
            for (i in entries.indices.reversed()) {
                val (shapeId, slotIdx) = entries[i]
                val test = MethodHandles.insertArguments(TEST_SHAPE_MH, 0, shapeId)
                val fast = MethodHandles.insertArguments(FAST_GET_PROP_MH, 0, slotIdx, ic, stats)
                    .asType(type())
                chain = MethodHandles.guardWithTest(test, fast, chain)
            }
            setTarget(chain)
        }
    }

    private class SetPropPicSite(
        private val callerClassRef: WeakReference<Class<*>>,
        type: MethodType,
        private val propName: String,
        private val ic: DynamoPolymorphicIC,
        private val stats: DynamoExecutionStats?
    ) : MutableCallSite(type) {
        val missHandle: MethodHandle = lookup.findVirtual(
            SetPropPicSite::class.java,
            "handleMiss",
            MethodType.methodType(Void.TYPE, Any::class.java, Any::class.java)
        ).bindTo(this).asType(type)

        private val megamorphicHandle: MethodHandle = lookup.findVirtual(
            SetPropPicSite::class.java,
            "handleMegamorphic",
            MethodType.methodType(Void.TYPE, Any::class.java, Any::class.java)
        ).bindTo(this).asType(type)

        fun handleMegamorphic(target: Any?, value: Any?) {
            ic.missCount++
            stats?.let { it.icMisses++ }
            JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef)).setProperty(target, propName, value)
        }

        fun handleMiss(target: Any?, value: Any?) {
            val hooks = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef))
            if (target is DynamoShapeObject) {
                synchronized(this) {
                    val shapeId = target.dynamoShapeId
                    val existing = ic.lookupSlot(shapeId)
                    if (existing >= 0) {
                        if (JvmHooksContext.trackIcHitStats) {
                            ic.hitCount++
                            stats?.let { it.icHits++ }
                        }
                        target.writeDynamoSlot(existing, value)
                        return
                    }
                    ic.missCount++
                    stats?.let { it.icMisses++ }
                    if (ic.state == DynamoPolymorphicIC.State.MEGAMORPHIC ||
                        ic.entryCount >= DynamoPolymorphicIC.MAX_ENTRIES
                    ) {
                        ic.recordShape(shapeId, 0)
                        setTarget(megamorphicHandle)
                        hooks.setProperty(target, propName, value)
                        return
                    }
                    val resolved = target.resolveDynamoSlot(propName)
                    if (resolved >= 0) {
                        ic.recordShape(shapeId, resolved)
                        rebuildChain()
                        target.writeDynamoSlot(resolved, value)
                        return
                    }
                }
                hooks.setProperty(target, propName, value)
                return
            }
            ic.missCount++
            stats?.let { it.icMisses++ }
            hooks.setProperty(target, propName, value)
        }

        private fun rebuildChain() {
            val entries = ic.snapshotEntries()
            var chain: MethodHandle = missHandle
            for (i in entries.indices.reversed()) {
                val (shapeId, slotIdx) = entries[i]
                val test = MethodHandles.insertArguments(TEST_SHAPE_MH, 0, shapeId)
                val fast = MethodHandles.insertArguments(FAST_SET_PROP_MH, 0, slotIdx, ic, stats)
                    .asType(type())
                chain = MethodHandles.guardWithTest(test, fast, chain)
            }
            setTarget(chain)
        }
    }

    private class CallMethodPicSite(
        private val callerClassRef: WeakReference<Class<*>>,
        type: MethodType,
        private val methodName: String,
        private val ic: DynamoPolymorphicIC,
        private val stats: DynamoExecutionStats?
    ) : MutableCallSite(type) {
        val missHandle: MethodHandle = lookup.findVirtual(
            CallMethodPicSite::class.java,
            "handleMiss",
            MethodType.methodType(Any::class.java, Any::class.java, Array<Any?>::class.java)
        ).bindTo(this).asType(type)

        private val megamorphicHandle: MethodHandle = lookup.findVirtual(
            CallMethodPicSite::class.java,
            "handleMegamorphic",
            MethodType.methodType(Any::class.java, Any::class.java, Array<Any?>::class.java)
        ).bindTo(this).asType(type)

        fun handleMegamorphic(receiver: Any?, args: Array<Any?>): Any? {
            ic.missCount++
            stats?.let { it.icMisses++ }
            return JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef)).callMethod(receiver, methodName, args)
        }

        fun handleMiss(receiver: Any?, args: Array<Any?>): Any? {
            val hooks = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef))
            if (receiver is DynamoShapeObject) {
                synchronized(this) {
                    val shapeId = receiver.dynamoShapeId
                    val existing = ic.lookupSlot(shapeId)
                    if (existing >= 0) {
                        if (JvmHooksContext.trackIcHitStats) {
                            ic.hitCount++
                            stats?.let { it.icHits++ }
                        }
                        val member = receiver.readDynamoSlot(existing)
                        return if (member != null) {
                            hooks.callDynamic(member, receiver, args)
                        } else {
                            hooks.callMethod(receiver, methodName, args)
                        }
                    }
                    ic.missCount++
                    stats?.let { it.icMisses++ }
                    if (ic.state == DynamoPolymorphicIC.State.MEGAMORPHIC ||
                        ic.entryCount >= DynamoPolymorphicIC.MAX_ENTRIES
                    ) {
                        ic.recordShape(shapeId, 0)
                        setTarget(megamorphicHandle)
                        return hooks.callMethod(receiver, methodName, args)
                    }
                    val resolved = receiver.resolveDynamoSlot(methodName)
                    if (resolved >= 0) {
                        ic.recordShape(shapeId, resolved)
                        rebuildChain()
                        val member = receiver.readDynamoSlot(resolved)
                        if (member != null) {
                            return hooks.callDynamic(member, receiver, args)
                        }
                    }
                }
                return hooks.callMethod(receiver, methodName, args)
            }
            ic.missCount++
            stats?.let { it.icMisses++ }
            return hooks.callMethod(receiver, methodName, args)
        }

        private fun rebuildChain() {
            val entries = ic.snapshotEntries()
            var chain: MethodHandle = missHandle
            for (i in entries.indices.reversed()) {
                val (shapeId, slotIdx) = entries[i]
                val test = MethodHandles.insertArguments(TEST_SHAPE_MH, 0, shapeId)
                val fast = MethodHandles.insertArguments(
                    FAST_CALL_METHOD_MH,
                    0,
                    slotIdx,
                    ic,
                    stats,
                    methodName,
                    callerClassRef
                ).asType(type())
                chain = MethodHandles.guardWithTest(test, fast, chain)
            }
            setTarget(chain)
        }
    }

    @JvmStatic
    fun testShape(expectedShapeId: Int, target: Any?): Boolean =
        target is DynamoShapeObject && target.dynamoShapeId == expectedShapeId

    @JvmStatic
    fun testLongPair(left: Any?, right: Any?): Boolean = left is Long && right is Long

    @JvmStatic
    fun testDoublePair(left: Any?, right: Any?): Boolean = left is Double && right is Double

    @JvmStatic
    fun fastLongBinary(opcode: DynamoOpcode, a: Long, b: Long): Any = when (opcode) {
        DynamoOpcode.DYN_POW -> a.toDouble().pow(b.toDouble())
        else -> fastLongBinaryPrim(opcode, a, b)
    }

    @JvmStatic
    fun fastLongBinaryPrim(opcode: DynamoOpcode, a: Long, b: Long): Long = when (opcode) {
        DynamoOpcode.DYN_ADD -> a + b
        DynamoOpcode.DYN_SUB -> a - b
        DynamoOpcode.DYN_MUL -> a * b
        DynamoOpcode.DYN_DIV -> a / b
        DynamoOpcode.DYN_MOD -> a % b
        DynamoOpcode.DYN_POW -> a.toDouble().pow(b.toDouble()).toLong()
        DynamoOpcode.DYN_BIT_AND -> a and b
        DynamoOpcode.DYN_BIT_OR -> a or b
        DynamoOpcode.DYN_BIT_XOR -> a xor b
        DynamoOpcode.DYN_SHL -> a shl b.toInt()
        DynamoOpcode.DYN_SHR -> a shr b.toInt()
        DynamoOpcode.DYN_USHR -> a ushr b.toInt()
        else -> throw DynamoException(opcode, "Unsupported binary opcode: $opcode")
    }

    @JvmStatic
    fun fastLongBinaryDouble(opcode: DynamoOpcode, a: Long, b: Long): Double = when (opcode) {
        DynamoOpcode.DYN_POW -> a.toDouble().pow(b.toDouble())
        else -> throw DynamoException(opcode, "Unsupported floating-return long opcode: $opcode")
    }

    @JvmStatic
    fun fastDoubleBinary(opcode: DynamoOpcode, a: Double, b: Double): Any =
        fastDoubleBinaryPrim(opcode, a, b)

    @JvmStatic
    fun fastDoubleBinaryPrim(opcode: DynamoOpcode, a: Double, b: Double): Double = when (opcode) {
        DynamoOpcode.DYN_ADD -> a + b
        DynamoOpcode.DYN_SUB -> a - b
        DynamoOpcode.DYN_MUL -> a * b
        DynamoOpcode.DYN_DIV -> a / b
        DynamoOpcode.DYN_MOD -> a % b
        DynamoOpcode.DYN_POW -> a.pow(b)
        else -> throw DynamoException(opcode, "Unsupported floating binary opcode: $opcode")
    }

    @JvmStatic
    fun fastLongCompare(opcode: DynamoOpcode, a: Long, b: Long): Any = when (opcode) {
        DynamoOpcode.DYN_SPACESHIP -> a.compareTo(b)
        else -> fastLongComparePrim(opcode, a, b)
    }

    @JvmStatic
    fun fastLongComparePrim(opcode: DynamoOpcode, a: Long, b: Long): Boolean = when (opcode) {
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> a == b
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> a != b
        DynamoOpcode.DYN_LT -> a < b
        DynamoOpcode.DYN_LE -> a <= b
        DynamoOpcode.DYN_GT -> a > b
        DynamoOpcode.DYN_GE -> a >= b
        else -> throw DynamoException(opcode, "Unsupported compare opcode: $opcode")
    }

    @JvmStatic
    fun fastDoubleCompare(opcode: DynamoOpcode, a: Double, b: Double): Any = when (opcode) {
        DynamoOpcode.DYN_SPACESHIP -> a.compareTo(b)
        else -> fastDoubleComparePrim(opcode, a, b)
    }

    @JvmStatic
    fun fastDoubleComparePrim(opcode: DynamoOpcode, a: Double, b: Double): Boolean = when (opcode) {
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> java.lang.Double.compare(a, b) == 0
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> java.lang.Double.compare(a, b) != 0
        DynamoOpcode.DYN_LT -> a < b
        DynamoOpcode.DYN_LE -> a <= b
        DynamoOpcode.DYN_GT -> a > b
        DynamoOpcode.DYN_GE -> a >= b
        else -> throw DynamoException(opcode, "Unsupported compare opcode: $opcode")
    }

    @JvmStatic
    fun fastGetProp(
        slotIndex: Int,
        ic: DynamoPolymorphicIC,
        stats: DynamoExecutionStats?,
        target: Any?
    ): Any? {
        if (JvmHooksContext.trackIcHitStats) {
            synchronized(ic) {
                ic.hitCount++
                stats?.let { it.icHits++ }
            }
        }
        return (target as DynamoShapeObject).readDynamoSlot(slotIndex)
    }

    @JvmStatic
    fun fastSetProp(
        slotIndex: Int,
        ic: DynamoPolymorphicIC,
        stats: DynamoExecutionStats?,
        target: Any?,
        value: Any?
    ) {
        if (JvmHooksContext.trackIcHitStats) {
            synchronized(ic) {
                ic.hitCount++
                stats?.let { it.icHits++ }
            }
        }
        (target as DynamoShapeObject).writeDynamoSlot(slotIndex, value)
    }

    @JvmStatic
    fun fastCallMethod(
        slotIndex: Int,
        ic: DynamoPolymorphicIC,
        stats: DynamoExecutionStats?,
        methodName: String,
        callerClassRef: WeakReference<Class<*>>,
        target: Any?,
        args: Array<Any?>
    ): Any? {
        if (JvmHooksContext.trackIcHitStats) {
            synchronized(ic) {
                ic.hitCount++
                stats?.let { it.icHits++ }
            }
        }
        val shapeObj = target as DynamoShapeObject
        val member = shapeObj.readDynamoSlot(slotIndex)
        val hooks = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef))
        return if (member != null) {
            hooks.callDynamic(member, shapeObj, args)
        } else {
            hooks.callMethod(shapeObj, methodName, args)
        }
    }

    @JvmStatic
    private fun execDynBinaryCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        opcode: DynamoOpcode,
        left: Any?,
        right: Any?
    ): Any? = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .dynamicBinary(opcode, left, right)

    @JvmStatic
    private fun execDynConcatCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        left: Any?,
        right: Any?
    ): Any? = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .dynamicConcat(left, right)

    @JvmStatic
    private fun execDynCompareCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        opcode: DynamoOpcode,
        left: Any?,
        right: Any?
    ): Any? = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .dynamicCompare(opcode, left, right)

    @JvmStatic
    private fun execDynUnaryCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        opcode: DynamoOpcode,
        value: Any?
    ): Any? = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .dynamicUnary(opcode, value)

    @JvmStatic
    private fun execDynToBoolCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        value: Any?
    ): Boolean = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .isTruthy(value)

    @JvmStatic
    private fun execDynTypeOfCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        value: Any?
    ): String = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .typeOf(value)

    @JvmStatic
    private fun execDynInstanceOfCtx(
        callerClassRef: WeakReference<Class<*>>,
        ctxRef: WeakReference<JvmHooksContext.ModuleContext>?,
        value: Any?,
        target: Any?,
        typeName: String?
    ): Boolean = JvmHooksContext.resolveHooks(requireCallerClass(callerClassRef), ctxRef)
        .instanceOf(value, target, typeName)

    @JvmStatic
    fun execDynBinaryRef(
        callerClassRef: WeakReference<Class<*>>,
        opcode: DynamoOpcode,
        left: Any?,
        right: Any?
    ): Any? = execDynBinary(requireCallerClass(callerClassRef), opcode, left, right)

    @JvmStatic
    fun execDynConcatRef(callerClassRef: WeakReference<Class<*>>, left: Any?, right: Any?): Any? =
        execDynConcat(requireCallerClass(callerClassRef), left, right)

    @JvmStatic
    fun execDynCompareRef(
        callerClassRef: WeakReference<Class<*>>,
        opcode: DynamoOpcode,
        left: Any?,
        right: Any?
    ): Any? = execDynCompare(requireCallerClass(callerClassRef), opcode, left, right)

    @JvmStatic
    fun execDynUnaryRef(callerClassRef: WeakReference<Class<*>>, opcode: DynamoOpcode, value: Any?): Any? =
        execDynUnary(requireCallerClass(callerClassRef), opcode, value)

    @JvmStatic
    fun execDynToBoolRef(callerClassRef: WeakReference<Class<*>>, value: Any?): Boolean =
        execDynToBool(requireCallerClass(callerClassRef), value)

    @JvmStatic
    fun execDynTypeOfRef(callerClassRef: WeakReference<Class<*>>, value: Any?): String =
        execDynTypeOf(requireCallerClass(callerClassRef), value)

    @JvmStatic
    fun execDynInstanceOfRef(
        callerClassRef: WeakReference<Class<*>>,
        value: Any?,
        target: Any?,
        typeName: String?
    ): Boolean = execDynInstanceOf(requireCallerClass(callerClassRef), value, target, typeName)

    @JvmStatic
    fun execDynBinary(callerClass: Class<*>, opcode: DynamoOpcode, left: Any?, right: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicBinary(opcode, left, right)

    @JvmStatic
    fun execDynConcat(callerClass: Class<*>, left: Any?, right: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicConcat(left, right)

    @JvmStatic
    fun execDynCompare(callerClass: Class<*>, opcode: DynamoOpcode, left: Any?, right: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicCompare(opcode, left, right)

    @JvmStatic
    fun execDynUnary(callerClass: Class<*>, opcode: DynamoOpcode, value: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicUnary(opcode, value)

    @JvmStatic
    fun execDynToBool(callerClass: Class<*>, value: Any?): Boolean =
        JvmHooksContext.resolveHooks(callerClass).isTruthy(value)

    @JvmStatic
    fun execDynTypeOf(callerClass: Class<*>, value: Any?): String =
        JvmHooksContext.resolveHooks(callerClass).typeOf(value)

    @JvmStatic
    fun execDynInstanceOf(callerClass: Class<*>, value: Any?, target: Any?, typeName: String?): Boolean =
        JvmHooksContext.resolveHooks(callerClass).instanceOf(value, target, typeName)

    private val FLOAT_BINARY_OPCODES = setOf(
        DynamoOpcode.DYN_ADD,
        DynamoOpcode.DYN_SUB,
        DynamoOpcode.DYN_MUL,
        DynamoOpcode.DYN_DIV,
        DynamoOpcode.DYN_MOD,
        DynamoOpcode.DYN_POW
    )
}
