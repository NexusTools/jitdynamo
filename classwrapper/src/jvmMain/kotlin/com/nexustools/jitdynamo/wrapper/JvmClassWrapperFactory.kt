package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.jvm.DynamoClassLoader
import com.nexustools.jitdynamo.jvm.JvmClassFileWriter
import com.nexustools.jitdynamo.jvm.JvmConstantPoolBuilder
import com.nexustools.jitdynamo.jvm.JvmMethodCodeEmitter
import com.nexustools.jitdynamo.jvm.JvmTypeDescriptor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runtime direct-bytecode generator (using [JvmClassFileWriter], [JvmConstantPoolBuilder],
 * [JvmMethodCodeEmitter], and [DynamoClassLoader]) that takes any Java/Kotlin interface or
 * open class `Class<T>` plus a [DynamoClassDecl] or [DynamoInstanceHandle] and generates a real
 * JVMS v55 `.class` implementing/extending `T` directly at runtime.
 */
class JvmClassWrapperFactory(
    parentClassLoader: ClassLoader = JvmClassWrapperFactory::class.java.classLoader
) {
    private val classLoader = DynamoClassLoader(parentClassLoader)
    private val classFileWriter = JvmClassFileWriter()
    private val generatedClassCache = ConcurrentHashMap<Class<*>, Class<*>>()
    private val generatedBytesCache = ConcurrentHashMap<Class<*>, ByteArray>()
    private val seq = AtomicInteger(0)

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
        generatedBytesCache[targetType]?.copyOf()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrGenerateWrapperClass(targetType: Class<T>): Class<T> {
        val existing = generatedClassCache[targetType]
        if (existing != null) return existing as Class<T>

        val generated = generateWrapperClassInternal(targetType)
        val raced = generatedClassCache.putIfAbsent(targetType, generated)
        return (raced ?: generated) as Class<T>
    }

    private fun <T : Any> generateWrapperClassInternal(targetType: Class<T>): Class<T> {
        if (!targetType.isInterface && Modifier.isFinal(targetType.modifiers)) {
            throw IllegalArgumentException("Cannot generate runtime wrapper subclass for final class ${targetType.name}")
        }
        if (!targetType.isInterface) {
            val hasNoArg = runCatching { targetType.getDeclaredConstructor() }
                .getOrNull()
                ?.let { !Modifier.isPrivate(it.modifiers) }
                ?: false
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
        emitter.emitLdcString(method.name)

        val paramTypes = method.parameterTypes
        emitter.emitIconst(paramTypes.size)
        emitter.emitAnewarray("java/lang/Object")

        var localSlot = 1
        for (i in paramTypes.indices) {
            val pType = paramTypes[i]
            emitter.emitOp(0x59) // dup
            emitter.emitIconst(i)
            emitLoadAndBox(emitter, pType, localSlot)
            emitter.emitOp(0x53) // aastore
            localSlot += slotSize(pType)
        }

        emitter.emitInvokeVirtual(
            CONTROLLER_INTERNAL,
            "invokeMethod",
            "($HANDLE_DESC${JvmTypeDescriptor.STRING_DESC}[Ljava/lang/Object;)${JvmTypeDescriptor.OBJECT_DESC}"
        )
        emitUnboxAndReturn(emitter, method.returnType)

        return JvmClassFileWriter.MethodSpec(
            accessFlags = JvmClassFileWriter.ACC_PUBLIC,
            name = method.name,
            descriptor = desc,
            codeAttributeBytes = emitter.buildCodeAttributeBytes()
        )
    }

    private fun emitLoadAndBox(emitter: JvmMethodCodeEmitter, paramType: Class<*>, slot: Int) {
        when (paramType) {
            java.lang.Boolean.TYPE -> {
                emitter.emitIload(slot)
                emitter.emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
            }
            java.lang.Byte.TYPE -> {
                emitter.emitIload(slot)
                emitter.emitInvokeStatic("java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;")
            }
            java.lang.Short.TYPE -> {
                emitter.emitIload(slot)
                emitter.emitInvokeStatic("java/lang/Short", "valueOf", "(S)Ljava/lang/Short;")
            }
            java.lang.Character.TYPE -> {
                emitter.emitIload(slot)
                emitter.emitInvokeStatic("java/lang/Character", "valueOf", "(C)Ljava/lang/Character;")
            }
            java.lang.Integer.TYPE -> {
                emitter.emitIload(slot)
                emitter.emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
            }
            java.lang.Long.TYPE -> {
                emitter.emitLload(slot)
                emitter.emitInvokeStatic("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;")
            }
            java.lang.Float.TYPE -> {
                emitter.emitFload(slot)
                emitter.emitInvokeStatic("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;")
            }
            java.lang.Double.TYPE -> {
                emitter.emitDload(slot)
                emitter.emitInvokeStatic("java/lang/Double", "valueOf", "(D)Ljava/lang/Double;")
            }
            else -> emitter.emitAload(slot)
        }
    }

    private fun emitUnboxAndReturn(emitter: JvmMethodCodeEmitter, returnType: Class<*>) {
        when (returnType) {
            java.lang.Void.TYPE -> {
                emitter.emitOp(0x57) // pop
                emitter.emitOp(0xB1) // return
            }
            java.lang.Boolean.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F) // swap
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toBoolean", "(Ljava/lang/Object;)Z")
                emitter.emitOp(0xAC) // ireturn
            }
            java.lang.Byte.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0x91) // i2b
                emitter.emitOp(0xAC)
            }
            java.lang.Short.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0x93) // i2s
                emitter.emitOp(0xAC)
            }
            java.lang.Character.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0x92) // i2c
                emitter.emitOp(0xAC)
            }
            java.lang.Integer.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toInt", "(Ljava/lang/Object;)I")
                emitter.emitOp(0xAC)
            }
            java.lang.Long.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toLong", "(Ljava/lang/Object;)J")
                emitter.emitOp(0xAD) // lreturn
            }
            java.lang.Float.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toDouble", "(Ljava/lang/Object;)D")
                emitter.emitOp(0x90) // d2f
                emitter.emitOp(0xAE) // freturn
            }
            java.lang.Double.TYPE -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toDouble", "(Ljava/lang/Object;)D")
                emitter.emitOp(0xAF) // dreturn
            }
            String::class.java -> {
                emitter.emitGetStatic(VALUE_CODEC_INTERNAL, "INSTANCE", VALUE_CODEC_DESC)
                emitter.emitOp(0x5F)
                emitter.emitInvokeVirtual(VALUE_CODEC_INTERNAL, "toStringValue", "(Ljava/lang/Object;)Ljava/lang/String;")
                emitter.emitOp(0xB0) // areturn
            }
            else -> {
                if (returnType != Any::class.java) {
                    emitter.emitCheckcast(jvmClassDescriptorInternalName(returnType))
                }
                emitter.emitOp(0xB0) // areturn
            }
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

    private fun jvmClassDescriptorInternalName(clazz: Class<*>): String =
        clazz.name.replace('.', '/')

    private fun slotSize(clazz: Class<*>): Int =
        if (clazz == java.lang.Long.TYPE || clazz == java.lang.Double.TYPE) 2 else 1

    companion object {
        private const val FIELD_CONTROLLER = "dynamoController"
        private const val FIELD_HANDLE = "dynamoHandle"
        private const val CONTROLLER_INTERNAL = "com/nexustools/jitdynamo/wrapper/DynamoClassController"
        private const val CONTROLLER_DESC = "L$CONTROLLER_INTERNAL;"
        private const val HANDLE_INTERNAL = "com/nexustools/jitdynamo/wrapper/DynamoInstanceHandle"
        private const val HANDLE_DESC = "L$HANDLE_INTERNAL;"
        private const val VALUE_CODEC_INTERNAL = "com/nexustools/jitdynamo/spi/DynamoValueCodec"
        private const val VALUE_CODEC_DESC = "L$VALUE_CODEC_INTERNAL;"
    }
}
