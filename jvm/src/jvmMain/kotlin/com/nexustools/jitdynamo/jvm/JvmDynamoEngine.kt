package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Direct JVMS v55.0 bytecode compiler and execution engine for [DynamoModule] and [DynamoFunctionDecl],
 * running [DynamoOptimizationPipeline] (defaulting to [DynamoOptimizationLevel.O3]), emitting `.class`
 * files directly without `javac`, and supporting SHA-256 caching, DEX-compatible lowering, and clean
 * module/file eviction.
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

        val customPassIds = customPasses
            .sortedWith(compareBy<DynamoIrOptimizationPass>({ it.priority }, { it.id }))
            .map { "${it.phase.ordinal}:${it.priority}:${it.id}" }
        val sha256Key = bytecodeCache.computeModuleKey(
            module = module,
            optimizationLevel = optimizationLevel,
            customPassIds = customPassIds,
            dexCompatible = dexCompatible
        )
        val cached = bytecodeCache.get(sha256Key)
        val cacheHit: Boolean
        val effectiveModule: DynamoModule
        val classBytes: Map<String, ByteArray>
        val templateBindings: List<JvmHooksContext.FunctionBinding>
        val topLevelInitId: String?

        if (cached != null) {
            cacheHit = true
            effectiveModule = cached.optimizedModule ?: module
            classBytes = cached.classBytes.mapValues { (_, bytes) -> bytes.copyOf() }
            templateBindings = cached.bindingsSnapshot
            topLevelInitId = cached.topLevelInitFunctionId
        } else {
            cacheHit = false
            effectiveModule = if (optimizationLevel != DynamoOptimizationLevel.O0) {
                DynamoOptimizationPipeline(
                    level = optimizationLevel,
                    intrinsicRegistry = intrinsicRegistry,
                    customPasses = customPasses
                ).optimizeModule(module)
            } else {
                module
            }
            val emitted = classFileWriter.emitModule(
                module = effectiveModule,
                parentClassLoader = parentClassLoader,
                dexCompatible = dexCompatible
            )
            classBytes = emitted.classBytes
            templateBindings = emitted.bindings
            topLevelInitId = emitted.topLevelInitFunctionId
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

        val classLoader = DynamoClassLoader(parentClassLoader)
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

        val loadedClasses = classLoader.defineAll(classBytes)
        moduleContext.putLoadedClasses(loadedClasses)

        val compiledById = LinkedHashMap<String, DynamoCompiledFunction>(freshBindings.size)
        val compiledByName = LinkedHashMap<String, DynamoCompiledFunction>(freshBindings.size)
        val tier = DynamoExecutionTier.JVM_BYTECODE
        for (binding in freshBindings) {
            val compiledFn = JvmCompiledFunction(binding, moduleContext, tier)
            compiledById[binding.declaration.id] = compiledFn
            if (binding.declaration.name !in compiledByName) {
                compiledByName[binding.declaration.name] = compiledFn
            }
        }

        val topInitFn = topLevelInitId?.let { compiledById[it] }
        val compiledModule = JvmCompiledModule(
            declaration = effectiveModule,
            tier = tier,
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
            ?: throw IllegalStateException("Compiled function '${fn.id}' missing from generated module")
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

    private fun trackCompiledModule(key: String, sourceFile: String, compiledModule: JvmCompiledModule) {
        val list = activeModulesByKey.computeIfAbsent(key) { CopyOnWriteArrayList() }
        list.removeIf { it.get() == null }
        list.add(WeakReference(compiledModule))
        val normalized = normalizePath(sourceFile)
        keysBySourceFile.computeIfAbsent(normalized) { ConcurrentHashMap.newKeySet() }.add(key)
    }

    private fun normalizePath(path: String): String = path.replace('\\', '/')
}
