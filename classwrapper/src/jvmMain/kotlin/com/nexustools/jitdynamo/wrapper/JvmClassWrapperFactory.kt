package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.jvm.DynamoClassLoader
import com.nexustools.jitdynamo.jvm.JvmClassFileWriter
import com.nexustools.jitdynamo.jvm.JvmCompiledModule
import com.nexustools.jitdynamo.jvm.JvmConstantPoolBuilder
import com.nexustools.jitdynamo.jvm.JvmMethodCodeEmitter
import com.nexustools.jitdynamo.jvm.JvmTypeDescriptor
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import java.lang.invoke.CallSite
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.invoke.MutableCallSite
import java.lang.invoke.SwitchPoint
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runtime direct-bytecode generator (using [JvmClassFileWriter], [JvmConstantPoolBuilder],
 * [JvmMethodCodeEmitter], and [DynamoClassLoader]) that takes any Java/Kotlin interface or
 * open class `Class<T>` plus a [DynamoClassDecl] or [DynamoInstanceHandle] and generates a real
 * JVMS v55 `.class` implementing/extending `T` directly at runtime with `SwitchPoint`-guarded
 * `MethodHandle` dispatch and deterministic [AutoCloseable] reclamation.
 */
class JvmClassWrapperFactory(
    parentClassLoader: ClassLoader = JvmClassWrapperFactory::class.java.classLoader
) : AutoCloseable {
    private val classLoader = DynamoClassLoader(parentClassLoader)
    private val classFileWriter = JvmClassFileWriter()
    private val cacheLock = Any()
    private val generatedClassCache =
        Collections.synchronizedMap(WeakHashMap<Class<*>, WeakReference<Class<*>>>())
    private val generatedBytesCache =
        Collections.synchronizedMap(WeakHashMap<Class<*>, ByteArray>())
    private val seq = AtomicInteger(0)

    @Volatile
    private var closed: Boolean = false

    fun <T : Any> wrapInterfaceOrClass(
        targetType: Class<T>,
        controller: DynamoClassController,
        classDecl: DynamoClassDecl,
        vararg ctorArgs: Any?
    ): T {
        val handle = controller.createInstanceHandle(classDecl.name)
        controller.invokeConstructor(handle, classDecl.name, arrayOf(*ctorArgs))
        return wrapHandle(targetType, handle, controller)
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> wrapHandle(
        targetType: Class<T>,
        handle: DynamoInstanceHandle,
        controller: DynamoClassController
    ): T {
        val proxyClass = getOrGenerateWrapperClass(targetType)
        val ctor = proxyClass.getConstructor(
            DynamoClassController::class.java,
            DynamoInstanceHandle::class.java
        )
        return ctor.newInstance(controller, handle)
    }

    fun getGeneratedClassBytes(targetType: Class<*>): ByteArray? =
        synchronized(cacheLock) {
            generatedBytesCache[targetType]?.copyOf()
        }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrGenerateWrapperClass(targetType: Class<T>): Class<T> {
        check(!closed) { "JvmClassWrapperFactory has been closed" }
        synchronized(cacheLock) {
            check(!closed) { "JvmClassWrapperFactory has been closed" }
            generatedClassCache[targetType]?.get()?.let { return it as Class<T> }
            val generated = generateWrapperClassInternal(targetType)
            generatedClassCache[targetType] = WeakReference(generated)
            return generated
        }
    }

    override fun close() {
        if (closed) return
        synchronized(cacheLock) {
            if (closed) return
            closed = true
            generatedClassCache.clear()
            generatedBytesCache.clear()
        }
        classLoader.close()
    }

    private fun <T : Any> generateWrapperClassInternal(targetType: Class<T>): Class<T> {
        if (!targetType.isInterface && Modifier.isFinal(targetType.modifiers)) {
            throw IllegalArgumentException("Cannot generate runtime wrapper subclass for final class ${targetType.name}")
        }
        if (!targetType.isInterface) {
            val hasNoArg = try {
                !Modifier.isPrivate(targetType.getDeclaredConstructor().modifiers)
            } catch (_: NoSuchMethodException) {
                false
            }
            if (!hasNoArg) {
                throw IllegalArgumentException(
                    "Open class ${targetType.name} must declare a public or protected no-arg constructor for runtime wrapping"
                )
            }
        }

        val id = seq.incrementAndGet()
        val safeSimple = targetType.simpleName.ifEmpty { "Proxy" }.replace(Regex("[^A-Za-z0-9_$]"), "_")
        val pkgPrefix = if (targetType.packageName.isNotEmpty() && !targetType.packageName.startsWith("java.")) {
            targetType.packageName.replace('.', '/') + "/"
        } else {
            "com/nexustools/jitdynamo/wrapper/generated/"
        }
        val thisInternal = "${pkgPrefix}${safeSimple}\$DynamoProxy\$$id"
        val thisBinary = thisInternal.replace('/', '.')

        val targetInternal = JvmTypeDescriptor.toInternalName(targetType.name)
        val superInternal = if (targetType.isInterface) "java/lang/Object" else targetInternal
        val interfaces = if (targetType.isInterface) listOf(targetInternal) else emptyList()

        val cp = JvmConstantPoolBuilder()
        val fields = listOf(
            JvmClassFileWriter.FieldSpec(
                accessFlags = JvmClassFileWriter.ACC_PRIVATE or JvmClassFileWriter.ACC_FINAL,
                name = FIELD_CONTROLLER,
                descriptor = CONTROLLER_DESC
            ),
            JvmClassFileWriter.FieldSpec(
                accessFlags = JvmClassFileWriter.ACC_PRIVATE or JvmClassFileWriter.ACC_FINAL,
                name = FIELD_HANDLE,
                descriptor = HANDLE_DESC
            )
        )

        val methods = ArrayList<JvmClassFileWriter.MethodSpec>()
        methods.add(emitConstructor(thisInternal, superInternal, cp))
        methods.add(emitFieldGetter(thisInternal, "getDynamoController", CONTROLLER_DESC, FIELD_CONTROLLER, cp))
        methods.add(emitFieldGetter(thisInternal, "getDynamoHandle", HANDLE_DESC, FIELD_HANDLE, cp))

        val overridable = collectOverridableMethods(targetType)
        for (method in overridable) {
            methods.add(emitDelegatedMethod(thisInternal, method, cp))
        }

        val bytes = classFileWriter.assembleClassFile(
            constantPool = cp,
            accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_SUPER,
            thisInternalName = thisInternal,
            superInternalName = superInternal,
            interfaces = interfaces,
            fields = fields,
            methods = methods,
            sourceFile = "${safeSimple}.dynamo"
        )
        generatedBytesCache[targetType] = bytes.copyOf()

        val loaded = classLoader.defineAll(mapOf(thisBinary to bytes))
        @Suppress("UNCHECKED_CAST")
        return loaded.getValue(thisBinary) as Class<T>
    }

    private fun emitConstructor(
        thisInternal: String,
        superInternal: String,
        cp: JvmConstantPoolBuilder
    ): JvmClassFileWriter.MethodSpec {
        val desc = "($CONTROLLER_DESC$HANDLE_DESC)V"
        val emitter = JvmMethodCodeEmitter(thisInternal, "<init>", desc, isStatic = false, cp)
        emitter.ensureMinLocals(3)
        emitter.emitAload(0)
        emitter.emitInvokeSpecial(superInternal, "<init>", "()V")
        emitter.emitAload(0)
        emitter.emitAload(1)
        emitter.emitPutField(thisInternal, FIELD_CONTROLLER, CONTROLLER_DESC)
        emitter.emitAload(0)
        emitter.emitAload(2)
        emitter.emitPutField(thisInternal, FIELD_HANDLE, HANDLE_DESC)
        emitter.emitOp(0xB1) // return
        return JvmClassFileWriter.MethodSpec(
            accessFlags = JvmClassFileWriter.ACC_PUBLIC,
            name = "<init>",
            descriptor = desc,
            codeAttributeBytes = emitter.buildCodeAttributeBytes()
        )
    }

    private fun emitFieldGetter(
        thisInternal: String,
        methodName: String,
        fieldDesc: String,
        fieldName: String,
        cp: JvmConstantPoolBuilder
    ): JvmClassFileWriter.MethodSpec {
        val desc = "()$fieldDesc"
        val emitter = JvmMethodCodeEmitter(thisInternal, methodName, desc, isStatic = false, cp)
        emitter.ensureMinLocals(1)
        emitter.emitAload(0)
        emitter.emitGetField(thisInternal, fieldName, fieldDesc)
        emitter.emitOp(0xB0) // areturn
        return JvmClassFileWriter.MethodSpec(
            accessFlags = JvmClassFileWriter.ACC_PUBLIC,
            name = methodName,
            descriptor = desc,
            codeAttributeBytes = emitter.buildCodeAttributeBytes()
        )
    }

    private fun emitDelegatedMethod(
        thisInternal: String,
        method: Method,
        cp: JvmConstantPoolBuilder
    ): JvmClassFileWriter.MethodSpec {
        val desc = jvmMethodDescriptor(method)
        val emitter = JvmMethodCodeEmitter(thisInternal, method.name, desc, isStatic = false, cp)

        var paramSlots = 1
        for (pType in method.parameterTypes) {
            paramSlots += slotSize(pType)
        }
        emitter.ensureMinLocals(paramSlots)

        emitter.emitAload(0)
        emitter.emitGetField(thisInternal, FIELD_CONTROLLER, CONTROLLER_DESC)
        emitter.emitAload(0)
        emitter.emitGetField(thisInternal, FIELD_HANDLE, HANDLE_DESC)

        var localSlot = 1
        for (pType in method.parameterTypes) {
            emitLoadRawParam(emitter, pType, localSlot)
            localSlot += slotSize(pType)
        }

        val callSiteDesc = "($CONTROLLER_DESC$HANDLE_DESC${desc.substring(1)}"
        emitter.emitInvokeDynamic(
            bsmOwnerInternalName = FACTORY_INTERNAL,
            bsmMethodName = "bootstrapProxyDispatch",
            bsmDescriptor = BSM_DESCRIPTOR,
            bsmArguments = emptyList(),
            callSiteName = method.name,
            callSiteDescriptor = callSiteDesc
        )
        emitTypedReturn(emitter, method.returnType)

        return JvmClassFileWriter.MethodSpec(
            accessFlags = JvmClassFileWriter.ACC_PUBLIC,
            name = method.name,
            descriptor = desc,
            codeAttributeBytes = emitter.buildCodeAttributeBytes()
        )
    }

    private fun emitLoadRawParam(emitter: JvmMethodCodeEmitter, paramType: Class<*>, slot: Int) {
        when (paramType) {
            java.lang.Boolean.TYPE,
            java.lang.Byte.TYPE,
            java.lang.Short.TYPE,
            java.lang.Character.TYPE,
            java.lang.Integer.TYPE -> emitter.emitIload(slot)
            java.lang.Long.TYPE -> emitter.emitLload(slot)
            java.lang.Float.TYPE -> emitter.emitFload(slot)
            java.lang.Double.TYPE -> emitter.emitDload(slot)
            else -> emitter.emitAload(slot)
        }
    }

    private fun emitTypedReturn(emitter: JvmMethodCodeEmitter, returnType: Class<*>) {
        when (returnType) {
            java.lang.Void.TYPE -> emitter.emitOp(0xB1) // return
            java.lang.Boolean.TYPE,
            java.lang.Byte.TYPE,
            java.lang.Short.TYPE,
            java.lang.Character.TYPE,
            java.lang.Integer.TYPE -> emitter.emitOp(0xAC) // ireturn
            java.lang.Long.TYPE -> emitter.emitOp(0xAD) // lreturn
            java.lang.Float.TYPE -> emitter.emitOp(0xAE) // freturn
            java.lang.Double.TYPE -> emitter.emitOp(0xAF) // dreturn
            else -> emitter.emitOp(0xB0) // areturn
        }
    }

    private fun collectOverridableMethods(targetType: Class<*>): List<Method> {
        val seen = LinkedHashMap<String, Method>()
        val candidates = ArrayList<Method>()
        candidates.addAll(targetType.methods)
        var cur: Class<*>? = targetType
        while (cur != null && cur != Any::class.java) {
            candidates.addAll(cur.declaredMethods)
            cur = cur.superclass
        }
        for (m in candidates) {
            if (m.declaringClass == Any::class.java) continue
            if (Modifier.isStatic(m.modifiers) || Modifier.isFinal(m.modifiers) || Modifier.isPrivate(m.modifiers)) continue
            if (m.isBridge || m.isSynthetic) continue
            val key = "${m.name}${jvmMethodDescriptor(m)}"
            seen.putIfAbsent(key, m)
        }
        return seen.values.toList()
    }

    private fun jvmMethodDescriptor(method: Method): String = buildString {
        append('(')
        for (p in method.parameterTypes) {
            append(jvmTypeDescriptor(p))
        }
        append(')')
        append(jvmTypeDescriptor(method.returnType))
    }

    private fun jvmTypeDescriptor(clazz: Class<*>): String = when (clazz) {
        java.lang.Void.TYPE -> "V"
        java.lang.Boolean.TYPE -> "Z"
        java.lang.Byte.TYPE -> "B"
        java.lang.Short.TYPE -> "S"
        java.lang.Character.TYPE -> "C"
        java.lang.Integer.TYPE -> "I"
        java.lang.Long.TYPE -> "J"
        java.lang.Float.TYPE -> "F"
        java.lang.Double.TYPE -> "D"
        else -> if (clazz.isArray) {
            clazz.name.replace('.', '/')
        } else {
            "L${clazz.name.replace('.', '/')};"
        }
    }

    private fun slotSize(clazz: Class<*>): Int =
        if (clazz == java.lang.Long.TYPE || clazz == java.lang.Double.TYPE) 2 else 1

    internal class ProxyCallSiteState(
        val site: MutableCallSite,
        val methodName: String
    ) {
        lateinit var fallback: MethodHandle
    }

    companion object {
        private const val FIELD_CONTROLLER = "dynamoController"
        private const val FIELD_HANDLE = "dynamoHandle"
        private const val FACTORY_INTERNAL = "com/nexustools/jitdynamo/wrapper/JvmClassWrapperFactory"
        private const val CONTROLLER_INTERNAL = "com/nexustools/jitdynamo/wrapper/DynamoClassController"
        private const val CONTROLLER_DESC = "L$CONTROLLER_INTERNAL;"
        private const val HANDLE_INTERNAL = "com/nexustools/jitdynamo/wrapper/DynamoInstanceHandle"
        private const val HANDLE_DESC = "L$HANDLE_INTERNAL;"
        private const val BSM_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;"

        private val LOOKUP = MethodHandles.privateLookupIn(Companion::class.java, MethodHandles.lookup())

        private val DISPATCH_AND_RELINK_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "dispatchAndRelink",
            MethodType.methodType(
                Any::class.java,
                ProxyCallSiteState::class.java,
                DynamoClassController::class.java,
                DynamoInstanceHandle::class.java,
                Array<Any?>::class.java
            )
        ).bindTo(this)

        private val INVOKE_CONTROLLER_METHOD_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "invokeControllerMethod",
            MethodType.methodType(
                Any::class.java,
                String::class.java,
                DynamoClassController::class.java,
                DynamoInstanceHandle::class.java,
                Array<Any?>::class.java
            )
        ).bindTo(this)

        private val CONTROLLER_MATCHES_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "controllerMatches",
            MethodType.methodType(
                Boolean::class.javaPrimitiveType,
                DynamoClassController::class.java,
                DynamoClassController::class.java
            )
        ).bindTo(this)

        private val RESOLVE_COMPILED_RECEIVER_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "resolveCompiledReceiver",
            MethodType.methodType(
                Any::class.java,
                DynamoClassController::class.java,
                DynamoInstanceHandle::class.java
            )
        ).bindTo(this)

        private val CODEC_TO_BOOL_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToBoolean",
            MethodType.methodType(Boolean::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_BYTE_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToByte",
            MethodType.methodType(Byte::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_SHORT_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToShort",
            MethodType.methodType(Short::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_CHAR_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToChar",
            MethodType.methodType(Char::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_INT_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToInt",
            MethodType.methodType(Int::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_LONG_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToLong",
            MethodType.methodType(Long::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_FLOAT_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToFloat",
            MethodType.methodType(Float::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_DOUBLE_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToDouble",
            MethodType.methodType(Double::class.javaPrimitiveType, Any::class.java)
        ).bindTo(this)

        private val CODEC_TO_STRING_MH: MethodHandle = LOOKUP.findVirtual(
            Companion::class.java,
            "codecToString",
            MethodType.methodType(String::class.java, Any::class.java)
        ).bindTo(this)

        @Suppress("unused")
        @JvmStatic
        fun bootstrapProxyDispatch(
            lookup: MethodHandles.Lookup,
            methodName: String,
            callSiteType: MethodType
        ): CallSite {
            val site = MutableCallSite(callSiteType)
            val state = ProxyCallSiteState(site, methodName)
            val argCount = callSiteType.parameterCount() - 2
            val rawFallback = DISPATCH_AND_RELINK_MH
                .bindTo(state)
                .asCollector(Array<Any?>::class.java, argCount)
            val fallback = adaptReturnHandle(rawFallback, callSiteType.returnType())
                .asType(callSiteType)
            state.fallback = fallback
            site.target = fallback
            return site
        }

        private fun dispatchAndRelink(
            state: ProxyCallSiteState,
            controller: DynamoClassController,
            handle: DynamoInstanceHandle,
            args: Array<Any?>
        ): Any? {
            if (controller.isClosed) {
                return controller.invokeMethod(handle, state.methodName, args)
            }
            val callSiteType = state.site.type()
            val argCount = callSiteType.parameterCount() - 2
            val sp = controller.dispatchToken as? SwitchPoint
            val directCore = tryBuildDirectCoreHandle(controller, handle, state.methodName, callSiteType)
            if (directCore != null && sp != null) {
                val guarded = sp.guardWithTest(
                    MethodHandles.guardWithTest(
                        CONTROLLER_MATCHES_MH.bindTo(controller),
                        directCore,
                        state.fallback
                    ),
                    state.fallback
                )
                state.site.target = guarded
                val invokeArgs = Array<Any?>(args.size + 2) { idx ->
                    when (idx) {
                        0 -> controller
                        1 -> handle
                        else -> args[idx - 2]
                    }
                }
                return directCore.invokeWithArguments(*invokeArgs)
            }
            if (sp != null) {
                val rawSlow = INVOKE_CONTROLLER_METHOD_MH
                    .bindTo(state.methodName)
                    .asCollector(Array<Any?>::class.java, argCount)
                val adaptedSlow = adaptReturnHandle(rawSlow, callSiteType.returnType())
                    .asType(callSiteType)
                val guarded = sp.guardWithTest(
                    MethodHandles.guardWithTest(
                        CONTROLLER_MATCHES_MH.bindTo(controller),
                        adaptedSlow,
                        state.fallback
                    ),
                    state.fallback
                )
                state.site.target = guarded
            }
            return controller.invokeMethod(handle, state.methodName, args)
        }

        private fun tryBuildDirectCoreHandle(
            controller: DynamoClassController,
            handle: DynamoInstanceHandle,
            methodName: String,
            callSiteType: MethodType
        ): MethodHandle? {
            val jvmModule = controller.compiledModule as? JvmCompiledModule ?: return null
            val argCount = callSiteType.parameterCount() - 2
            val methodDecl = controller.resolveSingleMethodDecl(handle.className, methodName, argCount)
                ?: return null
            val fn = methodDecl.function
            if (jvmModule.tier == DynamoExecutionTier.JVM_JAVAC && fn.isAsync) return null
            val directMh = jvmModule.resolveDirectMethodHandle(fn.id)
                ?: jvmModule.resolveDirectMethodHandle(fn.name)
                ?: return null

            val mhParamCount = directMh.type().parameterCount()
            return when {
                mhParamCount == argCount + 1 -> {
                    val adapted = adaptDirectSignature(directMh, hasReceiver = true, callSiteType = callSiteType)
                    val dropped = MethodHandles.dropArguments(
                        adapted,
                        1,
                        DynamoClassController::class.java,
                        DynamoInstanceHandle::class.java
                    )
                    MethodHandles.foldArguments(dropped, RESOLVE_COMPILED_RECEIVER_MH)
                }
                mhParamCount == argCount && !usesLoadThis(fn) -> {
                    val adapted = adaptDirectSignature(directMh, hasReceiver = false, callSiteType = callSiteType)
                    MethodHandles.dropArguments(
                        adapted,
                        0,
                        DynamoClassController::class.java,
                        DynamoInstanceHandle::class.java
                    )
                }
                else -> null
            }
        }

        private fun adaptDirectSignature(
            directMh: MethodHandle,
            hasReceiver: Boolean,
            callSiteType: MethodType
        ): MethodHandle {
            var current = adaptReturnHandle(directMh, callSiteType.returnType())
            val firstArgOffset = if (hasReceiver) 1 else 0
            val argCount = callSiteType.parameterCount() - 2

            for (i in 0 until argCount) {
                val callerType = callSiteType.parameterType(i + 2)
                val targetIndex = firstArgOffset + i
                val calleeType = current.type().parameterType(targetIndex)
                if (callerType == Any::class.java && calleeType != Any::class.java) {
                    codecFromObjectHandle(calleeType)?.let { conv ->
                        current = MethodHandles.filterArguments(current, targetIndex, conv)
                    }
                }
            }

            val desiredParams = ArrayList<Class<*>>(firstArgOffset + argCount)
            if (hasReceiver) {
                desiredParams.add(Any::class.java)
            }
            for (i in 0 until argCount) {
                desiredParams.add(callSiteType.parameterType(i + 2))
            }
            val desiredType = MethodType.methodType(callSiteType.returnType(), desiredParams)
            return MethodHandles.explicitCastArguments(current, desiredType)
        }

        private fun adaptReturnHandle(rawMh: MethodHandle, targetReturn: Class<*>): MethodHandle {
            val rawReturn = rawMh.type().returnType()
            if (rawReturn == targetReturn) return rawMh
            if (targetReturn == java.lang.Void.TYPE) {
                return rawMh.asType(rawMh.type().changeReturnType(java.lang.Void.TYPE))
            }
            if (rawReturn.isPrimitive && targetReturn.isPrimitive &&
                rawReturn != java.lang.Boolean.TYPE && targetReturn != java.lang.Boolean.TYPE
            ) {
                return MethodHandles.explicitCastArguments(
                    rawMh,
                    rawMh.type().changeReturnType(targetReturn)
                )
            }
            val codecFilter = codecFromObjectHandle(targetReturn)
            if (codecFilter != null) {
                val boxedMh = rawMh.asType(rawMh.type().changeReturnType(Any::class.java))
                return MethodHandles.filterReturnValue(boxedMh, codecFilter)
            }
            return rawMh.asType(rawMh.type().changeReturnType(targetReturn))
        }

        private fun codecFromObjectHandle(targetType: Class<*>): MethodHandle? = when (targetType) {
            java.lang.Boolean.TYPE -> CODEC_TO_BOOL_MH
            java.lang.Byte.TYPE -> CODEC_TO_BYTE_MH
            java.lang.Short.TYPE -> CODEC_TO_SHORT_MH
            java.lang.Character.TYPE -> CODEC_TO_CHAR_MH
            java.lang.Integer.TYPE -> CODEC_TO_INT_MH
            java.lang.Long.TYPE -> CODEC_TO_LONG_MH
            java.lang.Float.TYPE -> CODEC_TO_FLOAT_MH
            java.lang.Double.TYPE -> CODEC_TO_DOUBLE_MH
            String::class.java -> CODEC_TO_STRING_MH
            else -> null
        }

        private fun usesLoadThis(fn: DynamoFunctionDecl): Boolean =
            fn.blocks.any { block -> block.instructions.any { it.opcode == DynamoOpcode.LOAD_THIS } }

        private fun invokeControllerMethod(
            methodName: String,
            controller: DynamoClassController,
            handle: DynamoInstanceHandle,
            args: Array<Any?>
        ): Any? = controller.invokeMethod(handle, methodName, args)

        private fun controllerMatches(
            expected: DynamoClassController,
            actual: DynamoClassController
        ): Boolean = expected === actual

        private fun resolveCompiledReceiver(
            controller: DynamoClassController,
            handle: DynamoInstanceHandle
        ): Any? {
            val existing = handle.compiledInstance
            if (existing != null && handle.compiledModuleRef === controller.compiledModule) {
                return existing
            }
            return controller.resolveReceiverForInvoke(handle)
        }

        private fun codecToBoolean(v: Any?): Boolean = DynamoValueCodec.toBoolean(v)
        private fun codecToByte(v: Any?): Byte = DynamoValueCodec.toInt(v).toByte()
        private fun codecToShort(v: Any?): Short = DynamoValueCodec.toInt(v).toShort()
        private fun codecToChar(v: Any?): Char = DynamoValueCodec.toInt(v).toChar()
        private fun codecToInt(v: Any?): Int = DynamoValueCodec.toInt(v)
        private fun codecToLong(v: Any?): Long = DynamoValueCodec.toLong(v)
        private fun codecToFloat(v: Any?): Float = DynamoValueCodec.toDouble(v).toFloat()
        private fun codecToDouble(v: Any?): Double = DynamoValueCodec.toDouble(v)
        private fun codecToString(v: Any?): String = DynamoValueCodec.toStringValue(v)
    }
}
