package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.jvm.JvmCompiledModule
import com.nexustools.jitdynamo.jvm.JvmDynamoEngine
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import java.lang.invoke.SwitchPoint
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Modifier

internal actual object DynamoBackendBridge {
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.JVM_BYTECODE

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(
            DynamoExecutionTier.INTERPRETER,
            DynamoExecutionTier.JVM_BYTECODE,
            DynamoExecutionTier.JVM_JAVAC
        )

    actual fun createBackendSession(
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy
    ): Any? = when (tier) {
        DynamoExecutionTier.INTERPRETER -> null
        DynamoExecutionTier.JVM_BYTECODE -> JvmDynamoEngine(
            policy = tieringPolicy.copy(
                forceTier = DynamoExecutionTier.JVM_BYTECODE,
                allowInterpreterFallback = false
            )
        )
        DynamoExecutionTier.JVM_JAVAC -> JvmDynamoEngine(
            policy = tieringPolicy.copy(
                forceTier = DynamoExecutionTier.JVM_JAVAC,
                allowInterpreterFallback = false
            )
        )
        DynamoExecutionTier.NATIVE_JIT -> {
            throw UnsupportedOperationException("Execution tier NATIVE_JIT is not supported on JVM")
        }
        DynamoExecutionTier.WASM_JIT -> {
            throw DynamoException(null, "WASM_JIT is only supported on JS/Wasm targets")
        }
        DynamoExecutionTier.JS_JIT -> {
            throw DynamoException(null, "JS_JIT is only supported on JS/Wasm targets")
        }
    }

    actual fun closeBackendSession(session: Any?) {
        if (session is JvmDynamoEngine) {
            session.bytecodeCache.clear()
        }
        (session as? AutoCloseable)?.close()
    }

    actual fun createDispatchToken(): Any? = SwitchPoint()

    actual fun invalidateDispatchToken(token: Any?) {
        if (token is SwitchPoint) {
            SwitchPoint.invalidateAll(arrayOf(token))
        }
    }

    actual fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy,
        session: Any?
    ): DynamoCompiledModule = when (tier) {
        DynamoExecutionTier.INTERPRETER -> {
            DynamoInterpreter(hooks = hooks, tieringPolicy = tieringPolicy).compileModule(module)
        }
        DynamoExecutionTier.JVM_BYTECODE -> {
            val engine = (session as? JvmDynamoEngine) ?: JvmDynamoEngine(
                policy = tieringPolicy.copy(
                    forceTier = DynamoExecutionTier.JVM_BYTECODE,
                    allowInterpreterFallback = false
                )
            )
            engine.compileModule(module, hooks)
        }
        DynamoExecutionTier.JVM_JAVAC -> {
            val engine = (session as? JvmDynamoEngine) ?: JvmDynamoEngine(
                policy = tieringPolicy.copy(
                    forceTier = DynamoExecutionTier.JVM_JAVAC,
                    allowInterpreterFallback = false
                )
            )
            engine.compileModule(module, hooks)
        }
        DynamoExecutionTier.NATIVE_JIT -> {
            throw UnsupportedOperationException("Execution tier NATIVE_JIT is not supported on JVM")
        }
        DynamoExecutionTier.WASM_JIT -> {
            throw DynamoException(null, "WASM_JIT is only supported on JS/Wasm targets")
        }
        DynamoExecutionTier.JS_JIT -> {
            throw DynamoException(null, "JS_JIT is only supported on JS/Wasm targets")
        }
    }

    actual fun exportJvmClassBytes(compiledModule: DynamoCompiledModule): Map<String, ByteArray> =
        if (compiledModule is JvmCompiledModule) {
            compiledModule.classBytes.mapValues { (_, bytes) -> bytes.copyOf() }
        } else {
            emptyMap()
        }

    actual fun exportNativeCodeInfo(compiledModule: DynamoCompiledModule): DynamoNativeCodeInfo =
        DynamoNativeCodeInfo(
            available = false,
            tier = compiledModule.tier,
            functionNames = compiledModule.functions.keys.toList(),
            codeSizesByFunction = emptyMap(),
            description = "JVM execution tier (${compiledModule.tier})"
        )

    actual fun instantiateClass(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        args: Array<Any?>,
        handle: DynamoInstanceHandle
    ): Any? {
        handle.ctorArgsSnapshot = args.copyOf()
        if (compiledModule is JvmCompiledModule && classDecl != null) {
            val jvmObj = createJvmInstance(compiledModule, classDecl, args)
            syncSlotsToJvmObject(handle, jvmObj)
            handle.compiledInstance = jvmObj
            handle.compiledModuleRef = compiledModule
            return jvmObj
        }
        if (classDecl != null && classDecl.constructors.isNotEmpty()) {
            val ctor = DynamoClassController.selectBestConstructor(classDecl.constructors, args)
                ?: classDecl.constructors.first()
            compiledModule.invokeFunction(ctor.function.id, args, handle)
        }
        handle.compiledInstance = null
        handle.compiledModuleRef = compiledModule
        return handle
    }

    actual fun resolveReceiverForInvoke(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        handle: DynamoInstanceHandle
    ): Any? {
        if (compiledModule is JvmCompiledModule) {
            if (classDecl != null) {
                val existing = handle.compiledInstance
                if (existing != null && handle.compiledModuleRef === compiledModule) {
                    return existing
                }
                if (existing != null) {
                    syncJvmObjectToSlots(existing, handle)
                }
                val args = handle.ctorArgsSnapshot ?: emptyArray()
                val fresh = createJvmInstance(compiledModule, classDecl, args)
                syncSlotsToJvmObject(handle, fresh)
                handle.compiledInstance = fresh
                handle.compiledModuleRef = compiledModule
                return fresh
            }
            resolveJvmEnumConstant(compiledModule, handle)?.let { enumReceiver ->
                handle.compiledInstance = enumReceiver
                handle.compiledModuleRef = compiledModule
                return enumReceiver
            }
        }
        val previous = handle.compiledInstance
        if (previous != null) {
            if (!previous.javaClass.isEnum) {
                syncJvmObjectToSlots(previous, handle)
            }
            handle.compiledInstance = null
        }
        handle.compiledModuleRef = compiledModule
        return handle
    }

    private fun resolveJvmEnumConstant(
        compiledModule: JvmCompiledModule,
        handle: DynamoInstanceHandle
    ): Any? {
        val rawName = handle.className
        val normalized = rawName.substringAfterLast('.').replace('$', '.')
        val enumClass = compiledModule.loadedClasses[rawName]
            ?: compiledModule.loadedClasses.entries.firstOrNull { (key, cls) ->
                cls.isEnum && (
                    key == rawName ||
                        key.replace('$', '.').endsWith(".$rawName") ||
                        key.substringAfterLast('.').substringAfterLast('$') == normalized
                    )
            }?.value
            ?: return null
        if (!enumClass.isEnum) return null
        val constants = enumClass.enumConstants ?: return null
        val backingEnum = handle.backingObject as? Enum<*>
        if (backingEnum != null) {
            return constants.firstOrNull { (it as? Enum<*>)?.name == backingEnum.name }
                ?: constants.firstOrNull()
        }
        return constants.firstOrNull()
    }

    actual fun readCompiledProperty(target: Any?, name: String): Pair<Boolean, Any?> {
        if (target == null) return false to null
        if (target is DynamoShapeObject) {
            val slot = target.resolveDynamoSlot(name)
            return if (slot >= 0) {
                true to target.readDynamoSlot(slot)
            } else {
                false to null
            }
        }
        val field = findField(target.javaClass, name) ?: return false to null
        ensureFieldAccessible(field, target.javaClass)
        return true to field.get(target)
    }

    actual fun writeCompiledProperty(target: Any?, name: String, value: Any?): Boolean {
        if (target == null) return false
        if (target is DynamoShapeObject) {
            val slot = target.resolveDynamoSlot(name)
            if (slot < 0) return false
            target.writeDynamoSlot(slot, value)
            return true
        }
        val field = findField(target.javaClass, name) ?: return false
        ensureFieldAccessible(field, target.javaClass)
        field.set(target, coerceArg(value, field.type))
        return true
    }

    private fun ensureFieldAccessible(field: Field, targetClass: Class<*>) {
        val isPublic = Modifier.isPublic(field.modifiers) && Modifier.isPublic(field.declaringClass.modifiers)
        if (!isPublic && !field.trySetAccessible()) {
            throw DynamoException(
                null,
                "Field '${field.name}' on '${targetClass.name}' is not accessible"
            )
        }
    }

    private fun createJvmInstance(
        compiledModule: JvmCompiledModule,
        classDecl: DynamoClassDecl,
        args: Array<Any?>
    ): Any {
        val loadedClass = compiledModule.loadedClasses[classDecl.qualifiedName]
            ?: compiledModule.loadedClasses[classDecl.name]
            ?: compiledModule.classLoader.loadClass(classDecl.qualifiedName)
        val ctor = findConstructor(loadedClass, args)
        val paramTypes = ctor.parameterTypes
        val coerced = Array<Any?>(paramTypes.size) { idx ->
            val raw = if (idx < args.size) args[idx] else null
            coerceArg(raw, paramTypes[idx])
        }
        return ctor.newInstance(*coerced)
    }

    private fun findConstructor(loadedClass: Class<*>, args: Array<Any?>): Constructor<*> {
        val publicCtors = loadedClass.constructors
        val candidates = if (publicCtors.isNotEmpty()) publicCtors else loadedClass.declaredConstructors
        val ctor = selectConstructor(candidates, args)
        val isPublic = Modifier.isPublic(ctor.modifiers) && Modifier.isPublic(loadedClass.modifiers)
        if (!isPublic && !ctor.trySetAccessible()) {
            throw DynamoException(
                null,
                "Constructor on '${loadedClass.name}' is not accessible"
            )
        }
        return ctor
    }

    private fun selectConstructor(ctors: Array<Constructor<*>>, args: Array<Any?>): Constructor<*> {
        val exactArity = ctors.filter { it.parameterCount == args.size }
        if (exactArity.size == 1) return exactArity[0]
        if (exactArity.size > 1) {
            return exactArity.maxByOrNull { ctor ->
                val pubBonus = if (Modifier.isPublic(ctor.modifiers)) 1 else 0
                scoreConstructorArgs(ctor.parameterTypes, args) * 2 + pubBonus
            } ?: exactArity[0]
        }
        ctors.firstOrNull { it.parameterCount == 0 && Modifier.isPublic(it.modifiers) }?.let { return it }
        ctors.firstOrNull { it.parameterCount == 0 }?.let { return it }
        return ctors.first()
    }

    private fun scoreConstructorArgs(paramTypes: Array<Class<*>>, args: Array<Any?>): Int {
        var score = 0
        for (i in paramTypes.indices) {
            val arg = args[i]
            val pType = paramTypes[i]
            score += when {
                arg == null -> if (pType.isPrimitive) -50 else 10
                pType.isInstance(arg) -> 50
                pType == String::class.java -> if (arg is String) 50 else -10
                pType == Boolean::class.javaPrimitiveType || pType == Boolean::class.javaObjectType ->
                    if (arg is Boolean) 50 else -10
                pType.isPrimitive || Number::class.java.isAssignableFrom(pType) ->
                    if (arg is Number) 40 else -10
                else -> 5
            }
        }
        return score
    }

    private fun syncJvmObjectToSlots(jvmObj: Any, handle: DynamoInstanceHandle) {
        if (jvmObj is DynamoShapeObject) {
            val fieldNames = extractDynamoFieldNames(jvmObj)
            if (fieldNames != null) {
                for (name in fieldNames) {
                    val srcSlot = jvmObj.resolveDynamoSlot(name)
                    if (srcSlot >= 0) {
                        val dstSlot = handle.resolveDynamoSlot(name)
                        handle.writeDynamoSlot(dstSlot, jvmObj.readDynamoSlot(srcSlot))
                    }
                }
            } else {
                for ((name, dstSlot) in handle.snapshotSlots()) {
                    val srcSlot = jvmObj.resolveDynamoSlot(name)
                    if (srcSlot >= 0) {
                        handle.writeDynamoSlot(dstSlot, jvmObj.readDynamoSlot(srcSlot))
                    }
                }
            }
            return
        }
        var cur: Class<*>? = jvmObj.javaClass
        while (cur != null && cur != Any::class.java) {
            for (field in cur.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val isPublic = Modifier.isPublic(field.modifiers) && Modifier.isPublic(cur.modifiers)
                if (!isPublic && !field.trySetAccessible()) continue
                val slot = handle.resolveDynamoSlot(field.name)
                handle.writeDynamoSlot(slot, field.get(jvmObj))
            }
            cur = cur.superclass
        }
    }

    private fun syncSlotsToJvmObject(handle: DynamoInstanceHandle, jvmObj: Any) {
        if (jvmObj is DynamoShapeObject) {
            for ((name, slot) in handle.snapshotSlots()) {
                val targetSlot = jvmObj.resolveDynamoSlot(name)
                if (targetSlot >= 0) {
                    jvmObj.writeDynamoSlot(targetSlot, handle.readDynamoSlot(slot))
                }
            }
            return
        }
        for ((name, slot) in handle.snapshotSlots()) {
            val field = findField(jvmObj.javaClass, name) ?: continue
            if (Modifier.isStatic(field.modifiers)) continue
            val isPublic = Modifier.isPublic(field.modifiers) && Modifier.isPublic(field.declaringClass.modifiers)
            if (!isPublic && !field.trySetAccessible()) continue
            val v = handle.readDynamoSlot(slot)
            if (v != null || !field.type.isPrimitive) {
                field.set(jvmObj, coerceArg(v, field.type))
            }
        }
    }

    private fun extractDynamoFieldNames(target: DynamoShapeObject): Array<String>? =
        try {
            val method = target.javaClass.getMethod("__dynamoFieldNames")
            val raw = method.invoke(target)
            @Suppress("UNCHECKED_CAST")
            raw as? Array<String>
        } catch (_: NoSuchMethodException) {
            null
        }

    private fun findField(clazz: Class<*>, name: String): Field? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            try {
                return cur.getDeclaredField(name)
            } catch (_: NoSuchFieldException) {
                cur = cur.superclass
            }
        }
        return null
    }

    private fun coerceArg(value: Any?, targetClass: Class<*>): Any? = when (targetClass) {
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> DynamoValueCodec.toBoolean(value)
        Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> DynamoValueCodec.toInt(value).toByte()
        Short::class.javaPrimitiveType, Short::class.javaObjectType -> DynamoValueCodec.toInt(value).toShort()
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> DynamoValueCodec.toInt(value)
        Long::class.javaPrimitiveType, Long::class.javaObjectType -> DynamoValueCodec.toLong(value)
        Float::class.javaPrimitiveType, Float::class.javaObjectType -> DynamoValueCodec.toDouble(value).toFloat()
        Double::class.javaPrimitiveType, Double::class.javaObjectType -> DynamoValueCodec.toDouble(value)
        String::class.java -> if (value == null) null else DynamoValueCodec.toStringValue(value)
        else -> value
    }
}
