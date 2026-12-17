package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Runtime support helpers invoked directly by JVM bytecode emitted by [JvmMethodCodeEmitter].
 */
object JvmDynamoRuntimeSupport {
    const val INTERNAL_NAME = "com/nexustools/jitdynamo/jvm/JvmDynamoRuntimeSupport"

    private val MISSING_FIELD_SENTINEL = Any()
    private val OPCODES_BY_ORDINAL = DynamoOpcode.entries.toTypedArray()
    private val EMPTY_ANY_ARRAY: Array<Any?> = emptyArray()

    private val declaredFieldCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    }

    private val methodHandleCache = object : ClassValue<ConcurrentHashMap<String, MethodHandle>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, MethodHandle> = ConcurrentHashMap()
    }

    private const val MAX_TYPE_SPEC_CACHE_ENTRIES = 4096
    private val typeSpecCache = ConcurrentHashMap<String, DynamoType>()
    private val typeSpecQueue = ConcurrentLinkedQueue<String>()

    fun clearClassCaches(cls: Class<*>) {
        declaredFieldCache.remove(cls)
        methodHandleCache.remove(cls)
    }

    @JvmStatic
    fun resolveHooks(callerClass: Class<*>): DynamoRuntimeHooks =
        JvmHooksContext.resolveHooks(callerClass)

    @JvmStatic
    fun currentReceiver(): Any? = JvmHooksContext.currentReceiver()

    @JvmStatic
    fun isF32Truthy(value: Float): Boolean = value != 0.0f && !value.isNaN()

    @JvmStatic
    fun isF64Truthy(value: Double): Boolean = value != 0.0 && !value.isNaN()

    @JvmStatic
    fun unboxBool(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    @JvmStatic
    fun unboxI8(value: Any?): Byte = DynamoValueCodec.toLong(value).toByte()

    @JvmStatic
    fun unboxU8(value: Any?): Int = DynamoValueCodec.toInt(value) and 0xFF

    @JvmStatic
    fun unboxI16(value: Any?): Short = DynamoValueCodec.toLong(value).toShort()

    @JvmStatic
    fun unboxI32(value: Any?): Int = DynamoValueCodec.toInt(value)

    @JvmStatic
    fun unboxI64(value: Any?): Long = DynamoValueCodec.toLong(value)

    @JvmStatic
    fun unboxF32(value: Any?): Float = DynamoValueCodec.toDouble(value).toFloat()

    @JvmStatic
    fun unboxF64(value: Any?): Double = DynamoValueCodec.toDouble(value)

    @JvmStatic
    fun unboxStr(value: Any?): String {
        if (value == null) {
            throw DynamoException(null, "Cannot coerce null to non-nullable Str")
        }
        return DynamoValueCodec.toStringValue(value)
    }

    @JvmStatic
    fun toBoolean(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    @JvmStatic
    fun toInt(value: Any?): Int = DynamoValueCodec.toInt(value)

    @JvmStatic
    fun toLong(value: Any?): Long = DynamoValueCodec.toLong(value)

    @JvmStatic
    fun toDouble(value: Any?): Double = DynamoValueCodec.toDouble(value)

    @JvmStatic
    fun unwrapException(hooks: DynamoRuntimeHooks, throwable: Throwable): Any? =
        if (throwable is DynamoException) throwable.payload else hooks.wrapException(throwable)

    @JvmStatic
    fun getFieldOrProperty(hooks: DynamoRuntimeHooks, target: Any?, name: String): Any? {
        if (target is DynamoShapeObject) {
            val slot = target.resolveDynamoSlot(name)
            if (slot >= 0) {
                return target.readDynamoSlot(slot)
            }
        } else if (target != null && target !is Map<*, *>) {
            val field = findDeclaredInstanceField(target.javaClass, name)
            if (field != null) {
                return field.get(target)
            }
        }
        return hooks.getProperty(target, name)
    }

    @JvmStatic
    fun setFieldOrProperty(hooks: DynamoRuntimeHooks, target: Any?, name: String, value: Any?) {
        if (target is DynamoShapeObject) {
            val slot = target.resolveDynamoSlot(name)
            if (slot >= 0) {
                target.writeDynamoSlot(slot, value)
                return
            }
        } else if (target != null && target !is Map<*, *>) {
            val field = findDeclaredInstanceField(target.javaClass, name)
            if (field != null) {
                field.set(target, coerceJavaArg(value, field.type))
                return
            }
        }
        hooks.setProperty(target, name, value)
    }

    @JvmStatic
    fun callDirect(
        callerClass: Class<*>,
        hooks: DynamoRuntimeHooks,
        functionName: String,
        args: Array<Any?>
    ): Any? {
        val context = JvmHooksContext.getModuleContext(callerClass)
        val binding = context?.findBinding(functionName)
        if (binding != null) {
            return invokeBinding(binding, context, args, receiver = null, captures = emptyArray())
        }
        return hooks.callDirect(functionName, args)
    }

    @JvmStatic
    fun makeClosure(
        callerClass: Class<*>,
        hooks: DynamoRuntimeHooks,
        fnId: String,
        captures: Array<Any?>
    ): Any {
        val context = JvmHooksContext.getModuleContext(callerClass)
            ?: throw DynamoException(callerClass, "No module context bound for ${callerClass.name}")
        val binding = context.findBinding(fnId)
            ?: throw DynamoException(fnId, "Closure target function '$fnId' not found in module '${context.module.name}'")
        val executor: (Array<Any?>) -> Any? = { callArgs ->
            JvmHooksContext.withHooks(hooks) {
                invokeBinding(binding, context, callArgs, receiver = null, captures = captures)
            }
        }
        return hooks.createClosure(binding.declaration, captures, executor)
    }

    @JvmStatic
    fun newInstance(
        callerClass: Class<*>,
        hooks: DynamoRuntimeHooks,
        className: String,
        args: Array<Any?>
    ): Any {
        val context = JvmHooksContext.getModuleContext(callerClass)
        val binaryName = JvmTypeDescriptor.toBinaryName(className)
        var targetClass: Class<*>? = context?.getLoadedClass(className)
            ?: context?.getLoadedClass(binaryName)
        if (targetClass == null) {
            var loader: ClassLoader? = callerClass.classLoader
            while (loader != null) {
                if (loader is DynamoClassLoader && !loader.isClosed) {
                    val loaderCtx = JvmHooksContext.getModuleContext(loader)
                    val resolved = loaderCtx?.getLoadedClass(className)
                        ?: loaderCtx?.getLoadedClass(binaryName)
                        ?: loader.getDefinedClass(binaryName)
                    if (resolved != null) {
                        targetClass = resolved
                        break
                    }
                }
                loader = loader.parent
            }
        }
        if (targetClass == null && binaryName.contains('.')) {
            val lookupLoader = callerClass.classLoader ?: JvmDynamoRuntimeSupport::class.java.classLoader
            targetClass = resolveClasspathClass(binaryName, lookupLoader)
        }
        if (targetClass != null &&
            !targetClass.isInterface &&
            !targetClass.isEnum &&
            !java.lang.reflect.Modifier.isAbstract(targetClass.modifiers)
        ) {
            val ctors = targetClass.constructors.filter { it.parameterCount == args.size }
            val ctor = when (ctors.size) {
                0 -> null
                1 -> ctors[0]
                else -> selectMatchingConstructor(ctors, args)
            }
            if (ctor != null) {
                val paramTypes = ctor.parameterTypes
                val coerced = Array<Any?>(args.size) { idx ->
                    coerceJavaArg(args[idx], paramTypes[idx])
                }
                return try {
                    ctor.newInstance(*coerced)
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException ?: e
                }
            }
        }
        return hooks.newInstance(className, args)
    }

    @JvmStatic
    fun castByTypeSpec(hooks: DynamoRuntimeHooks, value: Any?, typeSpec: String): Any? =
        hooks.cast(value, parseTypeSpecCached(typeSpec))

    @JvmStatic
    fun coerceByTypeSpec(value: Any?, typeSpec: String): Any? =
        DynamoValueCodec.coerceToType(value, parseTypeSpecCached(typeSpec))

    @JvmStatic
    fun matchesGuardType(hooks: DynamoRuntimeHooks, value: Any?, typeSpec: String): Boolean =
        hooks.matchesGuardType(value, parseTypeSpecCached(typeSpec))

    @JvmStatic
    fun loadPrecompiledRegex(callerClass: Class<*>, fnId: String, constIndex: Int): Any {
        val context = JvmHooksContext.getModuleContext(callerClass)
            ?: throw DynamoException(callerClass, "No module context bound for ${callerClass.name}")
        val pool = context.constantPoolFor(fnId)
            ?: throw DynamoException(fnId, "No constant pool bound for function '$fnId'")
        val descriptor = pool.regexDescriptors[constIndex]
        context.regexCache[descriptor]?.let { return it }
        val resolved = JvmHooksContext.resolveHooks(callerClass).resolvePrecompiledRegex(descriptor)
        val prev = context.regexCache.putIfAbsent(descriptor, resolved)
        return prev ?: resolved
    }

    @JvmStatic
    fun loadFormatTemplate(callerClass: Class<*>, fnId: String, constIndex: Int): Any {
        val context = JvmHooksContext.getModuleContext(callerClass)
            ?: throw DynamoException(callerClass, "No module context bound for ${callerClass.name}")
        val pool = context.constantPoolFor(fnId)
            ?: throw DynamoException(fnId, "No constant pool bound for function '$fnId'")
        val descriptor = pool.formatTemplates[constIndex]
        context.formatTemplateCache[descriptor]?.let { return it }
        val resolved = JvmHooksContext.resolveHooks(callerClass).resolveFormatTemplate(descriptor)
        val prev = context.formatTemplateCache.putIfAbsent(descriptor, resolved)
        return prev ?: resolved
    }

    @JvmStatic
    fun loadPrecompiledObject(callerClass: Class<*>, fnId: String, constIndex: Int): Any {
        val context = JvmHooksContext.getModuleContext(callerClass)
            ?: throw DynamoException(callerClass, "No module context bound for ${callerClass.name}")
        val pool = context.constantPoolFor(fnId)
            ?: throw DynamoException(fnId, "No constant pool bound for function '$fnId'")
        val descriptor = pool.precompiledArtifacts[constIndex]
        context.precompiledArtifactCache[descriptor]?.let { return it }
        val resolved = JvmHooksContext.resolveHooks(callerClass).resolvePrecompiledArtifact(descriptor)
        val prev = context.precompiledArtifactCache.putIfAbsent(descriptor, resolved)
        return prev ?: resolved
    }

    @JvmStatic
    fun copyByteBlob(callerClass: Class<*>, fnId: String, constIndex: Int): ByteArray {
        val context = JvmHooksContext.getModuleContext(callerClass)
            ?: throw DynamoException(callerClass, "No module context bound for ${callerClass.name}")
        val pool = context.constantPoolFor(fnId)
            ?: throw DynamoException(fnId, "No constant pool bound for function '$fnId'")
        return pool.byteBlobs[constIndex].copyOf()
    }

    @JvmStatic
    fun dexDynBinary(callerClass: Class<*>, opcodeOrdinal: Int, left: Any?, right: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicBinary(OPCODES_BY_ORDINAL[opcodeOrdinal], left, right)

    @JvmStatic
    fun dexDynCompare(callerClass: Class<*>, opcodeOrdinal: Int, left: Any?, right: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicCompare(OPCODES_BY_ORDINAL[opcodeOrdinal], left, right)

    @JvmStatic
    fun dexDynUnary(callerClass: Class<*>, opcodeOrdinal: Int, value: Any?): Any? =
        JvmHooksContext.resolveHooks(callerClass).dynamicUnary(OPCODES_BY_ORDINAL[opcodeOrdinal], value)

    @JvmStatic
    fun dexGetPropIc(
        callerClass: Class<*>,
        target: Any?,
        propName: String,
        fnId: String,
        icSlotIndex: Int
    ): Any? {
        val ctx = JvmHooksContext.getModuleContext(callerClass)
        val ic = ctx?.findBinding(fnId)?.icSlots?.getOrNull(icSlotIndex)
        val stats = ctx?.stats
        if (ic != null && target is DynamoShapeObject && ic.state != DynamoPolymorphicIC.State.MEGAMORPHIC) {
            val shapeId = target.dynamoShapeId
            if (shapeId != -1) {
                val hitSlot = ic.lookupSlot(shapeId)
                if (hitSlot >= 0) {
                    if (JvmHooksContext.trackIcHitStats) {
                        synchronized(ic) {
                            ic.hitCount++
                            stats?.let { it.icHits++ }
                        }
                    }
                    return target.readDynamoSlot(hitSlot)
                }
            }
            val hooks = JvmHooksContext.resolveHooks(callerClass)
            synchronized(ic) {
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
                if (ic.entryCount >= DynamoPolymorphicIC.MAX_ENTRIES) {
                    ic.recordShape(shapeId, 0)
                    return hooks.getProperty(target, propName)
                }
                val resolved = target.resolveDynamoSlot(propName)
                if (resolved >= 0) {
                    ic.recordShape(shapeId, resolved)
                    return target.readDynamoSlot(resolved)
                }
            }
            return hooks.getProperty(target, propName)
        }
        val hooks = JvmHooksContext.resolveHooks(callerClass)
        ic?.let { synchronized(it) { it.missCount++ } }
        stats?.let { it.icMisses++ }
        return hooks.getProperty(target, propName)
    }

    @JvmStatic
    fun dexSetPropIc(
        callerClass: Class<*>,
        target: Any?,
        value: Any?,
        propName: String,
        fnId: String,
        icSlotIndex: Int
    ) {
        val ctx = JvmHooksContext.getModuleContext(callerClass)
        val ic = ctx?.findBinding(fnId)?.icSlots?.getOrNull(icSlotIndex)
        val stats = ctx?.stats
        if (ic != null && target is DynamoShapeObject && ic.state != DynamoPolymorphicIC.State.MEGAMORPHIC) {
            val shapeId = target.dynamoShapeId
            if (shapeId != -1) {
                val hitSlot = ic.lookupSlot(shapeId)
                if (hitSlot >= 0) {
                    if (JvmHooksContext.trackIcHitStats) {
                        synchronized(ic) {
                            ic.hitCount++
                            stats?.let { it.icHits++ }
                        }
                    }
                    target.writeDynamoSlot(hitSlot, value)
                    return
                }
            }
            val hooks = JvmHooksContext.resolveHooks(callerClass)
            synchronized(ic) {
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
                if (ic.entryCount >= DynamoPolymorphicIC.MAX_ENTRIES) {
                    ic.recordShape(shapeId, 0)
                    hooks.setProperty(target, propName, value)
                    return
                }
                val resolved = target.resolveDynamoSlot(propName)
                if (resolved >= 0) {
                    ic.recordShape(shapeId, resolved)
                    target.writeDynamoSlot(resolved, value)
                    return
                }
            }
            hooks.setProperty(target, propName, value)
            return
        }
        val hooks = JvmHooksContext.resolveHooks(callerClass)
        ic?.let { synchronized(it) { it.missCount++ } }
        stats?.let { it.icMisses++ }
        hooks.setProperty(target, propName, value)
    }

    @JvmStatic
    fun dexCallMethodIc(
        callerClass: Class<*>,
        receiver: Any?,
        args: Array<Any?>,
        methodName: String,
        fnId: String,
        icSlotIndex: Int
    ): Any? {
        val ctx = JvmHooksContext.getModuleContext(callerClass)
        val ic = ctx?.findBinding(fnId)?.icSlots?.getOrNull(icSlotIndex)
        val stats = ctx?.stats
        val hooks = JvmHooksContext.resolveHooks(callerClass)
        if (ic != null && receiver is DynamoShapeObject && ic.state != DynamoPolymorphicIC.State.MEGAMORPHIC) {
            val shapeId = receiver.dynamoShapeId
            if (shapeId != -1) {
                val hitSlot = ic.lookupSlot(shapeId)
                if (hitSlot >= 0) {
                    if (JvmHooksContext.trackIcHitStats) {
                        synchronized(ic) {
                            ic.hitCount++
                            stats?.let { it.icHits++ }
                        }
                    }
                    val member = receiver.readDynamoSlot(hitSlot)
                    return if (member != null) {
                        hooks.callDynamic(member, receiver, args)
                    } else {
                        hooks.callMethod(receiver, methodName, args)
                    }
                }
            }
            synchronized(ic) {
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
                if (ic.entryCount >= DynamoPolymorphicIC.MAX_ENTRIES) {
                    ic.recordShape(shapeId, 0)
                    return hooks.callMethod(receiver, methodName, args)
                }
                val resolved = receiver.resolveDynamoSlot(methodName)
                if (resolved >= 0) {
                    ic.recordShape(shapeId, resolved)
                    val member = receiver.readDynamoSlot(resolved)
                    if (member != null) {
                        return hooks.callDynamic(member, receiver, args)
                    }
                }
            }
            return hooks.callMethod(receiver, methodName, args)
        }
        ic?.let { synchronized(it) { it.missCount++ } }
        stats?.let { it.icMisses++ }
        return hooks.callMethod(receiver, methodName, args)
    }

    @JvmStatic
    fun createGenerator(
        ownerClass: Class<*>,
        stepMethodName: String,
        registerCount: Int,
        params: Array<Any?>,
        captures: Array<Any?>
    ): JvmGenerator {
        val state = Array<Any?>(registerCount + 4) { null }
        state[registerCount] = 0 // stateIndex
        state[registerCount + 1] = params
        state[registerCount + 2] = captures
        state[registerCount + 3] = false // isDone
        val mt = MethodType.methodType(
            Any::class.java,
            Array<Any?>::class.java,
            Any::class.java
        )
        val stepHandle = MethodHandles.publicLookup().findStatic(ownerClass, stepMethodName, mt)
        return JvmGenerator(state, stepHandle)
    }

    private fun resolveSpreaderHandle(
        binding: JvmHooksContext.FunctionBinding,
        context: JvmHooksContext.ModuleContext
    ): MethodHandle {
        binding.cachedSpreaderHandle?.let { return it }
        val mh = resolveMethodHandle(binding, context)
        val arity = mh.type().parameterCount()
        val spreader = mh.asType(MethodType.genericMethodType(arity)).asSpreader(Array<Any?>::class.java, arity)
        binding.cachedSpreaderHandle = spreader
        return spreader
    }

    private fun isAlreadyExactType(value: Any?, type: DynamoType): Boolean = when (type) {
        DynamoType.I64 -> value is Long
        DynamoType.F64 -> value is Double
        DynamoType.I32 -> value is Int
        DynamoType.F32 -> value is Float
        DynamoType.Bool -> value is Boolean
        DynamoType.Dynamic -> true
        is DynamoType.Ref -> type.fqn == "java/lang/Object"
        else -> false
    }

    private fun allParamsMatchExact(
        args: Array<Any?>,
        params: List<com.nexustools.jitdynamo.ir.DynamoParamDecl>
    ): Boolean {
        for (i in params.indices) {
            if (!isAlreadyExactType(args[i], params[i].type)) return false
        }
        return true
    }

    fun invokeBinding(
        binding: JvmHooksContext.FunctionBinding,
        context: JvmHooksContext.ModuleContext,
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): Any? {
        val spreader = resolveSpreaderHandle(binding, context)
        val params = binding.declaration.params
        val paramCount = params.size
        val callArray: Array<Any?> = if (binding.isStatic && !binding.hasCapturesParam) {
            when {
                paramCount == 0 -> EMPTY_ANY_ARRAY
                args.size == paramCount && allParamsMatchExact(args, params) -> args
                else -> Array(paramCount) { i ->
                    val raw = if (i < args.size) args[i] else defaultForType(params[i].type)
                    if (isAlreadyExactType(raw, params[i].type)) raw else DynamoValueCodec.coerceToType(raw, params[i].type)
                }
            }
        } else {
            val hasReceiver = !binding.isStatic
            val totalLen = paramCount + (if (hasReceiver) 1 else 0) + (if (binding.hasCapturesParam) 1 else 0)
            val arr = arrayOfNulls<Any?>(totalLen)
            var idx = 0
            if (hasReceiver) {
                arr[idx++] = receiver
            }
            for (i in 0 until paramCount) {
                val raw = if (i < args.size) args[i] else defaultForType(params[i].type)
                arr[idx++] = if (isAlreadyExactType(raw, params[i].type)) raw else DynamoValueCodec.coerceToType(raw, params[i].type)
            }
            if (binding.hasCapturesParam) {
                val expectedCaps = binding.declaration.captureNames.size
                arr[idx] = if (captures.size == expectedCaps) {
                    captures
                } else {
                    Array(expectedCaps) { ci -> if (ci < captures.size) captures[ci] else null }
                }
            }
            arr
        }
        val result = if (binding.isStatic && receiver != null) {
            JvmHooksContext.withReceiver(receiver) {
                spreader.invokeExact(callArray)
            }
        } else {
            spreader.invokeExact(callArray)
        }
        return if (binding.declaration.returnType == DynamoType.Void) Unit else result
    }

    fun resolveMethodHandle(
        binding: JvmHooksContext.FunctionBinding,
        context: JvmHooksContext.ModuleContext
    ): MethodHandle {
        val loader = context.classLoaderOrNull()
        val ownerClass = context.getLoadedClass(binding.ownerBinaryName)
            ?: loader?.loadClass(binding.ownerBinaryName)
            ?: throw DynamoException(binding, "Class '${binding.ownerBinaryName}' unavailable (module may be closed)")
        val cacheMap = methodHandleCache.get(ownerClass)
        val cacheKey = "${binding.jvmMethodName}${binding.descriptor}"
        cacheMap[cacheKey]?.let { return it }

        val methodType = MethodType.fromMethodDescriptorString(binding.descriptor, ownerClass.classLoader)
        val publicLookup = MethodHandles.publicLookup()
        val resolved = try {
            if (binding.isStatic) {
                publicLookup.findStatic(ownerClass, binding.jvmMethodName, methodType)
            } else {
                publicLookup.findVirtual(ownerClass, binding.jvmMethodName, methodType)
            }
        } catch (iae: IllegalAccessException) {
            val cause = iae.cause
            if (cause is VerifyError || cause is ClassFormatError || cause is NoClassDefFoundError) {
                throw cause
            }
            val privateLookup = MethodHandles.privateLookupIn(ownerClass, MethodHandles.lookup())
            if (binding.isStatic) {
                privateLookup.findStatic(ownerClass, binding.jvmMethodName, methodType)
            } else {
                privateLookup.findVirtual(ownerClass, binding.jvmMethodName, methodType)
            }
        }
        val prev = cacheMap.putIfAbsent(cacheKey, resolved)
        return prev ?: resolved
    }

    fun serializeType(type: DynamoType): String {
        val sb = StringBuilder()
        appendSerializedType(sb, type)
        return sb.toString()
    }

    private fun appendSerializedType(sb: StringBuilder, type: DynamoType) {
        when (type) {
            DynamoType.Void -> sb.append('V')
            DynamoType.Bool -> sb.append('Z')
            DynamoType.I8 -> sb.append('B')
            DynamoType.U8 -> sb.append('u')
            DynamoType.I16 -> sb.append('h')
            DynamoType.I32 -> sb.append('I')
            DynamoType.I64 -> sb.append('J')
            DynamoType.F32 -> sb.append('F')
            DynamoType.F64 -> sb.append('D')
            DynamoType.Str -> sb.append('S')
            DynamoType.Dynamic -> sb.append('*')
            is DynamoType.Ref -> {
                sb.append('R').append(type.fqn.length).append(':').append(type.fqn)
            }
            is DynamoType.GenericRef -> {
                sb.append('G').append(type.fqn.length).append(':').append(type.fqn)
                sb.append(type.typeArguments.size).append(':')
                for (arg in type.typeArguments) appendSerializedType(sb, arg)
            }
            is DynamoType.Union -> {
                sb.append('U').append(type.types.size).append(':')
                for (t in type.types) appendSerializedType(sb, t)
            }
            is DynamoType.ArrayOf -> {
                sb.append('[')
                appendSerializedType(sb, type.elementType)
            }
            is DynamoType.MapOf -> {
                sb.append('M')
                appendSerializedType(sb, type.keyType)
                appendSerializedType(sb, type.valueType)
            }
            is DynamoType.Tuple -> {
                sb.append('T').append(type.elements.size).append(':')
                for (e in type.elements) appendSerializedType(sb, e)
            }
            is DynamoType.Nullable -> {
                sb.append('?')
                appendSerializedType(sb, type.inner)
            }
            is DynamoType.ByRef -> {
                sb.append('&')
                appendSerializedType(sb, type.inner)
            }
            is DynamoType.TypeVar -> {
                sb.append('t').append(type.name.length).append(':').append(type.name)
                sb.append(type.upperBounds.size).append(':')
                for (b in type.upperBounds) appendSerializedType(sb, b)
            }
            is DynamoType.FunctionType -> {
                sb.append('P').append(if (type.isAsync) '1' else '0')
                sb.append(type.paramTypes.size).append(':')
                for (p in type.paramTypes) appendSerializedType(sb, p)
                appendSerializedType(sb, type.returnType)
            }
        }
    }

    fun deserializeType(spec: String): DynamoType {
        if (spec.startsWith("R:")) return DynamoType.Ref(spec.substring(2))
        val pos = IntArray(1)
        return readSerializedType(spec, pos)
    }

    private fun parseTypeSpecCached(spec: String): DynamoType {
        typeSpecCache[spec]?.let { return it }
        val parsed = deserializeType(spec)
        if (typeSpecCache.putIfAbsent(spec, parsed) == null) {
            typeSpecQueue.add(spec)
            while (typeSpecCache.size > MAX_TYPE_SPEC_CACHE_ENTRIES) {
                val evicted = typeSpecQueue.poll() ?: break
                typeSpecCache.remove(evicted)
            }
        }
        return typeSpecCache[spec] ?: parsed
    }

    private fun readLenString(spec: String, pos: IntArray): String {
        val colon = spec.indexOf(':', pos[0])
        val len = spec.substring(pos[0], colon).toInt()
        val start = colon + 1
        pos[0] = start + len
        return spec.substring(start, start + len)
    }

    private fun readCount(spec: String, pos: IntArray): Int {
        val colon = spec.indexOf(':', pos[0])
        val count = spec.substring(pos[0], colon).toInt()
        pos[0] = colon + 1
        return count
    }

    private fun readSerializedType(spec: String, pos: IntArray): DynamoType {
        if (pos[0] >= spec.length) return DynamoType.Dynamic
        return when (spec[pos[0]++]) {
            'V' -> DynamoType.Void
            'Z' -> DynamoType.Bool
            'B' -> DynamoType.I8
            'u' -> DynamoType.U8
            'h' -> DynamoType.I16
            'I' -> DynamoType.I32
            'J' -> DynamoType.I64
            'F' -> DynamoType.F32
            'D' -> DynamoType.F64
            'S' -> DynamoType.Str
            '*' -> DynamoType.Dynamic
            'R' -> DynamoType.Ref(readLenString(spec, pos))
            'G' -> {
                val fqn = readLenString(spec, pos)
                val count = readCount(spec, pos)
                val args = List(count) { readSerializedType(spec, pos) }
                DynamoType.GenericRef(fqn, args)
            }
            'U' -> {
                val count = readCount(spec, pos)
                DynamoType.Union(List(count) { readSerializedType(spec, pos) })
            }
            '[' -> DynamoType.ArrayOf(readSerializedType(spec, pos))
            'M' -> {
                val k = readSerializedType(spec, pos)
                val v = readSerializedType(spec, pos)
                DynamoType.MapOf(k, v)
            }
            'T' -> {
                val count = readCount(spec, pos)
                DynamoType.Tuple(List(count) { readSerializedType(spec, pos) })
            }
            '?' -> DynamoType.Nullable(readSerializedType(spec, pos))
            '&' -> DynamoType.ByRef(readSerializedType(spec, pos))
            't' -> {
                val name = readLenString(spec, pos)
                val count = readCount(spec, pos)
                val bounds = List(count) { readSerializedType(spec, pos) }
                DynamoType.TypeVar(name, bounds)
            }
            'P' -> {
                val isAsync = spec[pos[0]++] == '1'
                val count = readCount(spec, pos)
                val params = List(count) { readSerializedType(spec, pos) }
                val ret = readSerializedType(spec, pos)
                DynamoType.FunctionType(params, ret, isAsync)
            }
            else -> DynamoType.Dynamic
        }
    }

    private fun defaultForType(type: DynamoType): Any? = when (type) {
        DynamoType.Bool -> false
        DynamoType.I8 -> 0.toByte()
        DynamoType.U8, DynamoType.I32 -> 0
        DynamoType.I16 -> 0.toShort()
        DynamoType.I64 -> 0L
        DynamoType.F32 -> 0.0f
        DynamoType.F64 -> 0.0
        else -> null
    }

    private fun findDeclaredInstanceField(startClass: Class<*>, name: String): Field? {
        val cache = declaredFieldCache.get(startClass)
        val existing = cache[name]
        if (existing != null) {
            return if (existing === MISSING_FIELD_SENTINEL) null else existing as Field
        }
        var cls: Class<*>? = startClass
        while (cls != null && cls != Any::class.java) {
            try {
                val field = cls.getDeclaredField(name)
                if (!Modifier.isStatic(field.modifiers)) {
                    val accessible = (Modifier.isPublic(field.modifiers) && Modifier.isPublic(cls.modifiers)) ||
                        field.trySetAccessible()
                    if (accessible) {
                        cache.putIfAbsent(name, field)
                        return field
                    }
                }
            } catch (_: NoSuchFieldException) {
                // Continue searching superclass chain.
            }
            cls = cls.superclass
        }
        cache.putIfAbsent(name, MISSING_FIELD_SENTINEL)
        return null
    }

    private fun resolveClasspathClass(binaryName: String, loader: ClassLoader?): Class<*>? {
        if (binaryName.isEmpty()) return null
        val resolved = try {
            Class.forName(binaryName, false, loader)
        } catch (_: ClassNotFoundException) {
            return null
        } catch (_: NoClassDefFoundError) {
            return null
        }
        val ownerLoader = resolved.classLoader
        if (ownerLoader is DynamoClassLoader && ownerLoader.isClosed) {
            return null
        }
        return resolved
    }

    private fun selectMatchingConstructor(
        ctors: List<java.lang.reflect.Constructor<*>>,
        args: Array<Any?>
    ): java.lang.reflect.Constructor<*>? {
        val exact = ctors.filter { ctor ->
            val params = ctor.parameterTypes
            args.indices.all { idx -> isJavaArgDirectlyCompatible(args[idx], params[idx]) }
        }
        return if (exact.size == 1) exact[0] else null
    }

    private fun isJavaArgDirectlyCompatible(arg: Any?, targetClass: Class<*>): Boolean {
        if (arg == null) return !targetClass.isPrimitive
        if (targetClass.isInstance(arg)) return true
        return when (targetClass) {
            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> arg is Boolean
            Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> arg is Byte
            Short::class.javaPrimitiveType, Short::class.javaObjectType -> arg is Short || arg is Byte
            Char::class.javaPrimitiveType, Char::class.javaObjectType -> arg is Char
            Int::class.javaPrimitiveType, Int::class.javaObjectType -> arg is Int || arg is Short || arg is Byte
            Long::class.javaPrimitiveType, Long::class.javaObjectType -> arg is Long || arg is Int || arg is Short || arg is Byte
            Float::class.javaPrimitiveType, Float::class.javaObjectType -> arg is Float || arg is Int || arg is Short || arg is Byte
            Double::class.javaPrimitiveType, Double::class.javaObjectType -> arg is Double || arg is Float || arg is Long || arg is Int
            else -> false
        }
    }

    private fun coerceJavaArg(value: Any?, targetClass: Class<*>): Any? = when (targetClass) {
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> DynamoValueCodec.toBoolean(value)
        Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> DynamoValueCodec.toInt(value).toByte()
        Short::class.javaPrimitiveType, Short::class.javaObjectType -> DynamoValueCodec.toInt(value).toShort()
        Char::class.javaPrimitiveType, Char::class.javaObjectType -> DynamoValueCodec.toInt(value).toChar()
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> DynamoValueCodec.toInt(value)
        Long::class.javaPrimitiveType, Long::class.javaObjectType -> DynamoValueCodec.toLong(value)
        Float::class.javaPrimitiveType, Float::class.javaObjectType -> DynamoValueCodec.toDouble(value).toFloat()
        Double::class.javaPrimitiveType, Double::class.javaObjectType -> DynamoValueCodec.toDouble(value)
        String::class.java -> if (value == null) null else DynamoValueCodec.toStringValue(value)
        else -> value
    }
}
