package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.aot.java.JavaIdentifierSanitizer
import com.nexustools.jitdynamo.aot.java.JavaSourceEmitter
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Direct JVMS v55.0 bytecode and optional `javac` ([DynamoExecutionTier.JVM_JAVAC]) compiler and
 * execution engine for [DynamoModule] and [DynamoFunctionDecl], running [DynamoOptimizationPipeline]
 * (defaulting to [DynamoOptimizationLevel.O3]), supporting SHA-256 caching, DEX-compatible lowering,
 * and clean module/file eviction.
 */
class JvmDynamoEngine @JvmOverloads constructor(
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(forceTier = DynamoExecutionTier.JVM_BYTECODE),
    val bytecodeCache: JvmBytecodeCache = JvmBytecodeCache(),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val dexCompatible: Boolean = false
) {
    private val verifier = DynamoIrVerifier()
    private val classFileWriter = JvmClassFileWriter()
    private val javaSourceCompilerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { JvmJavaSourceCompiler() }

    private val activeModulesByKey = ConcurrentHashMap<String, CopyOnWriteArrayList<WeakReference<JvmCompiledModule>>>()
    private val keysBySourceFile = ConcurrentHashMap<String, MutableSet<String>>()

    val isJavaCompilerInitialized: Boolean
        get() = javaSourceCompilerDelegate.isInitialized()

    @JvmOverloads
    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        parentClassLoader: ClassLoader? = DynamoClassLoader::class.java.classLoader
    ): JvmCompiledModule {
        verifier.verifyModule(module)

        val targetTier = if (policy.forceTier == DynamoExecutionTier.JVM_JAVAC) {
            DynamoExecutionTier.JVM_JAVAC
        } else {
            DynamoExecutionTier.JVM_BYTECODE
        }

        val customPassIds = customPasses
            .sortedWith(compareBy<DynamoIrOptimizationPass>({ it.priority }, { it.id }))
            .map { "${it.phase.ordinal}:${it.priority}:${it.id}" }
        val intrinsicFingerprint = computeIntrinsicRegistryFingerprint(module)
        val requiresLoopHooks = if (targetTier == DynamoExecutionTier.JVM_JAVAC) {
            false
        } else {
            hooksRequireLoopCallback(hooks)
        }
        val sha256Key = bytecodeCache.computeModuleKey(
            module = module,
            optimizationLevel = optimizationLevel,
            customPassIds = customPassIds,
            dexCompatible = dexCompatible,
            intrinsicRegistryFingerprint = intrinsicFingerprint,
            tier = targetTier,
            requiresLoopHooks = requiresLoopHooks
        )
        val cached = bytecodeCache.get(sha256Key)
        val cacheHit: Boolean
        val effectiveModule: DynamoModule
        val classBytes: Map<String, ByteArray>
        val templateBindings: List<JvmHooksContext.FunctionBinding>
        val topLevelInitId: String?

        val classLoader = DynamoClassLoader(parentClassLoader)
        val preloadedClasses: Map<String, Class<*>>?

        if (cached != null) {
            cacheHit = true
            effectiveModule = cached.optimizedModule ?: module
            classBytes = cached.classBytes.mapValues { (_, bytes) -> bytes.copyOf() }
            templateBindings = cached.bindingsSnapshot
            topLevelInitId = cached.topLevelInitFunctionId
            preloadedClasses = null
        } else {
            cacheHit = false
            effectiveModule = when {
                optimizationLevel != DynamoOptimizationLevel.O0 -> {
                    DynamoOptimizationPipeline(
                        level = optimizationLevel,
                        intrinsicRegistry = intrinsicRegistry,
                        customPasses = customPasses
                    ).optimizeModule(module)
                }
                customPasses.isNotEmpty() -> runCustomPassesAtO0(module)
                else -> module
            }
            if (targetTier == DynamoExecutionTier.JVM_JAVAC) {
                val rawSources = JavaSourceEmitter(
                    optimizationLevel = DynamoOptimizationLevel.O0,
                    intrinsicRegistry = intrinsicRegistry
                ).emitModule(effectiveModule)
                classBytes = if (rawSources.isEmpty()) {
                    emptyMap()
                } else {
                    val javaSources = LinkedHashMap<String, String>(rawSources.size)
                    for ((fileKey, sourceCode) in rawSources) {
                        val binaryName = fileKey.removeSuffix(".java").replace('/', '.')
                        javaSources[binaryName] = sourceCode
                    }
                    javaSourceCompilerDelegate.value.compile(javaSources)
                }
                val loadedForIntrospection = try {
                    classLoader.defineAll(classBytes)
                } catch (t: Throwable) {
                    classLoader.close()
                    throw t
                }
                preloadedClasses = loadedForIntrospection
                templateBindings = collectJavacBindings(effectiveModule, loadedForIntrospection)
                topLevelInitId = effectiveModule.topLevelInit?.id
            } else {
                val emitted = classFileWriter.emitModule(
                    module = effectiveModule,
                    parentClassLoader = parentClassLoader,
                    dexCompatible = dexCompatible,
                    requiresLoopHooks = requiresLoopHooks
                )
                classBytes = emitted.classBytes
                templateBindings = emitted.bindings
                topLevelInitId = emitted.topLevelInitFunctionId
                preloadedClasses = null
            }
            bytecodeCache.put(
                sha256Key,
                JvmBytecodeCache.CacheEntry(
                    classBytes = classBytes.mapValues { (_, bytes) -> bytes.copyOf() },
                    bindingsSnapshot = templateBindings,
                    topLevelInitFunctionId = topLevelInitId,
                    optimizedModule = effectiveModule
                )
            )
        }

        val freshBindings = templateBindings.map { b ->
            JvmHooksContext.FunctionBinding(
                declaration = b.declaration,
                ownerBinaryName = b.ownerBinaryName,
                jvmMethodName = b.jvmMethodName,
                descriptor = b.descriptor,
                isStatic = b.isStatic,
                icSlots = b.declaration.icSlotNames.map { DynamoPolymorphicIC(it) },
                hasCapturesParam = b.hasCapturesParam
            )
        }

        val bindingsById = LinkedHashMap<String, JvmHooksContext.FunctionBinding>(freshBindings.size)
        val bindingsByName = LinkedHashMap<String, JvmHooksContext.FunctionBinding>(freshBindings.size)
        for (binding in freshBindings) {
            bindingsById[binding.declaration.id] = binding
            if (binding.declaration.name !in bindingsByName) {
                bindingsByName[binding.declaration.name] = binding
            }
        }

        val constantPoolsByFnId = LinkedHashMap<String, DynamoConstantPool>()
        for (fn in effectiveModule.allFunctions()) {
            constantPoolsByFnId[fn.id] = fn.constantPool
        }
        for (binding in freshBindings) {
            constantPoolsByFnId[binding.declaration.id] = binding.declaration.constantPool
        }

        val stats = DynamoExecutionStats()
        val moduleContext = JvmHooksContext.ModuleContext(
            module = effectiveModule,
            hooks = hooks,
            classLoader = classLoader,
            stats = stats,
            functionsById = bindingsById,
            functionsByName = bindingsByName,
            constantPoolsByFnId = constantPoolsByFnId
        )
        JvmHooksContext.registerClassLoaderContext(classLoader, moduleContext)

        val loadedClasses = try {
            preloadedClasses ?: classLoader.defineAll(classBytes)
        } catch (t: Throwable) {
            try {
                moduleContext.clear()
            } finally {
                classLoader.close()
            }
            throw t
        }
        moduleContext.putLoadedClasses(loadedClasses)
        if (targetTier == DynamoExecutionTier.JVM_JAVAC) {
            bindJavacHooks(loadedClasses, hooks)
        }

        val compiledById = LinkedHashMap<String, DynamoCompiledFunction>(freshBindings.size)
        val compiledByName = LinkedHashMap<String, DynamoCompiledFunction>(freshBindings.size)
        for (binding in freshBindings) {
            val compiledFn = JvmCompiledFunction(binding, moduleContext, targetTier)
            compiledById[binding.declaration.id] = compiledFn
            if (binding.declaration.name !in compiledByName) {
                compiledByName[binding.declaration.name] = compiledFn
            }
        }

        val topInitFn = topLevelInitId?.let { compiledById[it] }
        val compiledModule = JvmCompiledModule(
            declaration = effectiveModule,
            tier = targetTier,
            functions = compiledById,
            classBytes = classBytes,
            classLoader = classLoader,
            loadedClasses = loadedClasses,
            cacheHit = cacheHit,
            stats = stats,
            functionsByName = compiledByName,
            topLevelInitFn = topInitFn,
            moduleContext = moduleContext,
            cacheKey = sha256Key
        )

        trackCompiledModule(sha256Key, module.sourceFile, compiledModule)
        return compiledModule
    }

    fun compileFunction(fn: DynamoFunctionDecl, hooks: DynamoRuntimeHooks): DynamoCompiledFunction {
        val syntheticModule = DynamoModule(
            name = "SingleFn_${fn.name}_${fn.id}",
            packageName = "com.nexustools.jitdynamo.generated",
            sourceFile = fn.sourceSpan?.file ?: "<function:${fn.name}>",
            functions = listOf(fn),
            exports = listOf(fn.id)
        )
        val compiledModule = compileModule(syntheticModule, hooks)
        return compiledModule.getFunction(fn.id)
            ?: compiledModule.getFunction(fn.name)
            ?: throw DynamoException(fn, "Compiled function '${fn.id}' missing from generated module")
    }

    fun evictModule(key: String): Boolean {
        val cacheRemoved = bytecodeCache.evict(key)
        val refs = activeModulesByKey.remove(key)
        var moduleClosed = false
        if (refs != null) {
            for (ref in refs) {
                val mod = ref.get()
                if (mod != null) {
                    mod.close()
                    moduleClosed = true
                }
            }
            refs.clear()
        }
        for ((_, keys) in keysBySourceFile) {
            keys.remove(key)
        }
        return cacheRemoved || moduleClosed
    }

    fun invalidateFile(path: String): Int {
        val normalized = normalizePath(path)
        val keys = keysBySourceFile.remove(normalized)?.toList() ?: return 0
        var evicted = 0
        for (key in keys) {
            if (evictModule(key)) {
                evicted++
            }
        }
        return evicted
    }

    fun compileJavaSources(sources: Map<String, String>): Map<String, ByteArray> =
        javaSourceCompilerDelegate.value.compile(sources)

    fun clearCache() {
        val allKeys = activeModulesByKey.keys.toList()
        for (key in allKeys) {
            evictModule(key)
        }
        keysBySourceFile.clear()
        bytecodeCache.clear()
        if (javaSourceCompilerDelegate.isInitialized()) {
            javaSourceCompilerDelegate.value.clearCache()
        }
    }

    private fun runCustomPassesAtO0(module: DynamoModule): DynamoModule {
        val sorted = customPasses.sortedWith(
            compareBy<DynamoIrOptimizationPass>({ it.phase.ordinal }, { it.priority }, { it.id })
        )
        var current = module
        for (pass in sorted) {
            val ctx = DynamoOptimizationPassContext(
                module = current,
                level = DynamoOptimizationLevel.O0,
                intrinsics = intrinsicRegistry
            )
            current = pass.optimize(current, ctx)
        }
        return current
    }

    private fun computeIntrinsicRegistryFingerprint(module: DynamoModule): String {
        if (intrinsicRegistry === DynamoPureIntrinsicRegistry.DEFAULT) {
            return "DEFAULT"
        }
        val symbols = LinkedHashSet<String>()
        fun collectSymbols(fn: DynamoFunctionDecl) {
            symbols.addAll(fn.constantPool.symbols)
            for (nested in fn.nestedFunctions) {
                collectSymbols(nested)
            }
        }
        fun collectClassSymbols(cls: DynamoClassDecl) {
            cls.constructors.forEach { collectSymbols(it.function) }
            cls.methods.forEach { collectSymbols(it.function) }
            cls.staticMethods.forEach { collectSymbols(it.function) }
            cls.nestedClasses.forEach(::collectClassSymbols)
        }
        fun collectEnumSymbols(en: DynamoEnumDecl) {
            en.methods.forEach { collectSymbols(it.function) }
            en.staticMethods.forEach { collectSymbols(it.function) }
        }
        fun collectNsSymbols(ns: DynamoNamespaceDecl) {
            ns.functions.forEach(::collectSymbols)
            ns.classes.forEach(::collectClassSymbols)
            ns.enums.forEach(::collectEnumSymbols)
            ns.namespaces.forEach(::collectNsSymbols)
        }
        module.topLevelInit?.let(::collectSymbols)
        module.functions.forEach(::collectSymbols)
        module.classes.forEach(::collectClassSymbols)
        module.enums.forEach(::collectEnumSymbols)
        module.namespaces.forEach(::collectNsSymbols)

        return buildString {
            append("id=").append(System.identityHashCode(intrinsicRegistry))
            for (sym in symbols.sorted()) {
                val pure = intrinsicRegistry.isPure(sym)
                val hasEval = intrinsicRegistry.hasEvaluator(sym)
                if (pure || hasEval) {
                    append(';').append(sym)
                        .append('=')
                        .append(if (pure) '1' else '0')
                        .append(if (hasEval) '1' else '0')
                }
            }
        }
    }

    private fun bindJavacHooks(loadedClasses: Map<String, Class<*>>, hooks: DynamoRuntimeHooks) {
        val setterType = MethodType.methodType(Void.TYPE, DynamoRuntimeHooks::class.java)
        val pubLookup = MethodHandles.publicLookup()
        for (cls in loadedClasses.values) {
            for (methodName in JAVAC_HOOK_SETTER_NAMES) {
                val hasStaticSetter = cls.declaredMethods.any { m ->
                    m.name == methodName &&
                        Modifier.isStatic(m.modifiers) &&
                        m.parameterCount == 1 &&
                        m.parameterTypes[0] == DynamoRuntimeHooks::class.java
                }
                if (!hasStaticSetter) continue
                val mh = try {
                    pubLookup.findStatic(cls, methodName, setterType)
                } catch (_: IllegalAccessException) {
                    MethodHandles.privateLookupIn(cls, MethodHandles.lookup())
                        .findStatic(cls, methodName, setterType)
                }
                mh.invoke(hooks)
            }
        }
    }

    private fun collectJavacBindings(
        module: DynamoModule,
        loadedClasses: Map<String, Class<*>>
    ): List<JvmHooksContext.FunctionBinding> {
        val bindings = ArrayList<JvmHooksContext.FunctionBinding>()

        fun qualifyJavaName(pkg: String, simpleName: String): String {
            val sPkg = JavaIdentifierSanitizer.sanitizePackageName(pkg)
            val sName = JavaIdentifierSanitizer.sanitizeTypeName(simpleName)
            return if (sPkg.isEmpty()) sName else "$sPkg.$sName"
        }

        fun resolveDescriptor(
            ownerBinaryName: String,
            jvmMethodName: String,
            isStatic: Boolean,
            fn: DynamoFunctionDecl
        ): String {
            val ownerClass = loadedClasses[ownerBinaryName]
            if (ownerClass != null) {
                val candidates = ownerClass.declaredMethods.filter { m ->
                    m.name == jvmMethodName &&
                        Modifier.isStatic(m.modifiers) == isStatic &&
                        m.parameterCount == fn.params.size &&
                        !m.isBridge &&
                        !m.isSynthetic
                }
                val chosen = if (candidates.size == 1) {
                    candidates[0]
                } else if (candidates.size > 1) {
                    val expectedDesc = JvmTypeDescriptor.methodDescriptor(fn.params.map { it.type }, fn.returnType)
                    candidates.firstOrNull { m ->
                        MethodType.methodType(m.returnType, m.parameterTypes).toMethodDescriptorString() == expectedDesc
                    } ?: candidates[0]
                } else {
                    null
                }
                if (chosen != null) {
                    return MethodType.methodType(chosen.returnType, chosen.parameterTypes).toMethodDescriptorString()
                }
            }
            return JvmTypeDescriptor.methodDescriptor(fn.params.map { it.type }, fn.returnType)
        }

        fun addBinding(ownerBinaryName: String, jvmMethodName: String, isStatic: Boolean, fn: DynamoFunctionDecl) {
            bindings.add(
                JvmHooksContext.FunctionBinding(
                    declaration = fn,
                    ownerBinaryName = ownerBinaryName,
                    jvmMethodName = jvmMethodName,
                    descriptor = resolveDescriptor(ownerBinaryName, jvmMethodName, isStatic, fn),
                    isStatic = isStatic,
                    icSlots = fn.icSlotNames.map { DynamoPolymorphicIC(it) },
                    hasCapturesParam = false
                )
            )
        }

        fun visitClass(cls: DynamoClassDecl, binaryName: String) {
            for (m in cls.methods) {
                val isAbstract = DynamoModifier.ABSTRACT in m.modifiers ||
                    DynamoModifier.EXTERN in m.modifiers ||
                    m.function.blocks.isEmpty()
                if (!isAbstract) {
                    val mName = JavaIdentifierSanitizer.sanitizeIdentifier(m.name)
                    val isStatic = DynamoModifier.STATIC in m.modifiers
                    addBinding(binaryName, mName, isStatic, m.function)
                }
            }
            for (sm in cls.staticMethods) {
                val mName = JavaIdentifierSanitizer.sanitizeIdentifier(sm.name)
                addBinding(binaryName, mName, true, sm.function)
            }
            for (nested in cls.nestedClasses) {
                val nestedBinary = "$binaryName\$${JavaIdentifierSanitizer.sanitizeTypeName(nested.name)}"
                visitClass(nested, nestedBinary)
            }
        }

        fun visitEnum(en: DynamoEnumDecl, binaryName: String) {
            for (m in en.methods) {
                val isAbstract = DynamoModifier.ABSTRACT in m.modifiers || m.function.blocks.isEmpty()
                if (!isAbstract) {
                    val mName = JavaIdentifierSanitizer.sanitizeIdentifier(m.name)
                    val isStatic = DynamoModifier.STATIC in m.modifiers
                    addBinding(binaryName, mName, isStatic, m.function)
                }
            }
            for (sm in en.staticMethods) {
                val mName = JavaIdentifierSanitizer.sanitizeIdentifier(sm.name)
                addBinding(binaryName, mName, true, sm.function)
            }
        }

        fun visitNamespace(ns: DynamoNamespaceDecl, binaryName: String) {
            for (fn in ns.functions) {
                addBinding(binaryName, JavaIdentifierSanitizer.sanitizeIdentifier(fn.name), true, fn)
            }
            for (en in ns.enums) {
                visitEnum(en, "$binaryName\$${JavaIdentifierSanitizer.sanitizeTypeName(en.name)}")
            }
            for (cls in ns.classes) {
                visitClass(cls, "$binaryName\$${JavaIdentifierSanitizer.sanitizeTypeName(cls.name)}")
            }
            for (sub in ns.namespaces) {
                visitNamespace(sub, "$binaryName\$${JavaIdentifierSanitizer.sanitizeTypeName(sub.name)}")
            }
        }

        for (en in module.enums) {
            visitEnum(en, qualifyJavaName(en.packageName.ifEmpty { module.packageName }, en.name))
        }
        for (cls in module.classes) {
            visitClass(cls, qualifyJavaName(cls.packageName.ifEmpty { module.packageName }, cls.name))
        }
        for (ns in module.namespaces) {
            visitNamespace(ns, qualifyJavaName(module.packageName, ns.name))
        }

        if (module.functions.isNotEmpty() || module.topLevelInit != null || module.constants.isNotEmpty()) {
            val base = JavaIdentifierSanitizer.sanitizeTypeName(
                module.name.ifBlank { "DynamoScript" }.replaceFirstChar { it.uppercaseChar() }
            )
            val existingNames = buildSet {
                module.classes.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.interfaces.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.enums.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
                module.namespaces.forEach { add(JavaIdentifierSanitizer.sanitizeTypeName(it.name)) }
            }
            val cand = "${base}Module"
            val scriptClassName = if (cand in existingNames) "${base}ScriptModule" else cand
            val scriptBinaryName = qualifyJavaName(module.packageName, scriptClassName)
            module.topLevelInit?.let { initFn ->
                addBinding(scriptBinaryName, "topLevelInit", true, initFn)
            }
            for (fn in module.functions) {
                addBinding(scriptBinaryName, JavaIdentifierSanitizer.sanitizeIdentifier(fn.name), true, fn)
            }
        }

        return bindings
    }

    private fun trackCompiledModule(key: String, sourceFile: String, compiledModule: JvmCompiledModule) {
        val list = activeModulesByKey.computeIfAbsent(key) { CopyOnWriteArrayList() }
        list.removeIf { it.get() == null }
        list.add(WeakReference(compiledModule))
        val normalized = normalizePath(sourceFile)
        keysBySourceFile.computeIfAbsent(normalized) { ConcurrentHashMap.newKeySet() }.add(key)
    }

    private fun normalizePath(path: String): String = path.replace('\\', '/')

    private fun hooksRequireLoopCallback(hooks: DynamoRuntimeHooks): Boolean {
        if (hooks.javaClass == DynamoDefaultRuntimeHooks::class.java) {
            return false
        }
        return try {
            val method = hooks.javaClass.getMethod("onLoopBackEdge")
            method.declaringClass != DynamoRuntimeHooks::class.java &&
                method.declaringClass != DynamoDefaultRuntimeHooks::class.java
        } catch (_: NoSuchMethodException) {
            true
        }
    }

    private companion object {
        val JAVAC_HOOK_SETTER_NAMES = arrayOf("setStaticDynamoHooks", "setDynamoHooks")
    }
}
