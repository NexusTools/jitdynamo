package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import java.lang.invoke.MutableCallSite
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe, `ThreadLocal`, `ClassLoader`-bound, and token-keyed registry associating
 * compiled JVM bytecode modules with their [DynamoRuntimeHooks] and IC runtime state.
 *
 * Uses weak references for [ClassLoader], [Class], and [MutableCallSite] bindings so unloaded
 * [DynamoClassLoader] instances and emitted classes can be reclaimed cleanly by the GC.
 */
object JvmHooksContext {
    data class FunctionBinding(
        val declaration: DynamoFunctionDecl,
        val ownerBinaryName: String,
        val jvmMethodName: String,
        val descriptor: String,
        val isStatic: Boolean,
        val icSlots: List<DynamoPolymorphicIC>,
        val hasCapturesParam: Boolean = false
    ) {
        @Volatile
        internal var cachedSpreaderHandle: java.lang.invoke.MethodHandle? = null
    }

    class ModuleContext(
        val module: DynamoModule,
        val hooks: DynamoRuntimeHooks,
        classLoader: ClassLoader,
        val stats: DynamoExecutionStats = DynamoExecutionStats(),
        val functionsById: Map<String, FunctionBinding>,
        val functionsByName: Map<String, FunctionBinding>,
        val constantPoolsByFnId: Map<String, DynamoConstantPool> = emptyMap()
    ) {
        private val classLoaderRef: WeakReference<ClassLoader> = WeakReference(classLoader)
        private val loadedClassRefs = ConcurrentHashMap<String, WeakReference<Class<*>>>()
        private val callSiteRefs = ConcurrentLinkedQueue<WeakReference<MutableCallSite>>()

        val regexCache = ConcurrentHashMap<DynamoRegexDescriptor, Any>()
        val formatTemplateCache = ConcurrentHashMap<DynamoFormatTemplateDescriptor, Any>()
        val precompiledArtifactCache = ConcurrentHashMap<DynamoPrecompiledArtifactDescriptor, Any>()

        fun classLoaderOrNull(): ClassLoader? = classLoaderRef.get()

        fun putLoadedClasses(classes: Map<String, Class<*>>) {
            for ((name, cls) in classes) {
                loadedClassRefs[name] = WeakReference(cls)
            }
        }

        fun getLoadedClass(name: String): Class<*>? = loadedClassRefs[name]?.get()

        fun findBinding(idOrName: String): FunctionBinding? =
            functionsById[idOrName] ?: functionsByName[idOrName]

        fun constantPoolFor(fnId: String): DynamoConstantPool? =
            constantPoolsByFnId[fnId] ?: functionsById[fnId]?.declaration?.constantPool

        fun registerCallSite(site: MutableCallSite) {
            callSiteRefs.add(WeakReference(site))
        }

        fun clear() {
            for (binding in functionsById.values) {
                binding.cachedSpreaderHandle = null
            }
            for (binding in functionsByName.values) {
                binding.cachedSpreaderHandle = null
            }
            for (ref in loadedClassRefs.values) {
                val cls = ref.get()
                if (cls != null) {
                    JvmDynamoRuntimeSupport.clearClassCaches(cls)
                    classContextCache.remove(cls)
                }
            }
            loadedClassRefs.clear()
            regexCache.clear()
            formatTemplateCache.clear()
            precompiledArtifactCache.clear()
            callSiteRefs.clear()
            classLoaderRef.clear()
        }
    }

    private val nextToken = AtomicLong(1L)
    private val tokenRegistry = ConcurrentHashMap<Long, DynamoRuntimeHooks>()
    private val classLoaderRegistry: MutableMap<ClassLoader, ModuleContext> =
        Collections.synchronizedMap(WeakHashMap())
    private val classContextCache = object : ClassValue<WeakReference<ModuleContext>?>() {
        override fun computeValue(type: Class<*>): WeakReference<ModuleContext>? =
            getModuleContext(type.classLoader)?.let { WeakReference(it) }
    }

    private val threadHooksStack = ThreadLocal.withInitial { ArrayDeque<DynamoRuntimeHooks>() }
    private val threadReceiverStack = ThreadLocal.withInitial { ArrayDeque<Any?>() }
    private val nullReceiverSentinel = Any()

    fun registerToken(hooks: DynamoRuntimeHooks): Long {
        val token = nextToken.getAndIncrement()
        tokenRegistry[token] = hooks
        return token
    }

    fun registerToken(token: Long, hooks: DynamoRuntimeHooks) {
        tokenRegistry[token] = hooks
    }

    fun unregisterToken(token: Long): DynamoRuntimeHooks? = tokenRegistry.remove(token)

    fun getHooksByToken(token: Long): DynamoRuntimeHooks? = tokenRegistry[token]

    fun requireHooksByToken(token: Long): DynamoRuntimeHooks =
        tokenRegistry[token] ?: throw IllegalStateException("No DynamoRuntimeHooks registered for token $token")

    fun registerClassLoaderContext(classLoader: ClassLoader, context: ModuleContext) {
        classLoaderRegistry[classLoader] = context
    }

    fun unregisterClassLoader(classLoader: ClassLoader?) {
        if (classLoader == null) return
        val removed = classLoaderRegistry.remove(classLoader)
        removed?.clear()
    }

    fun getModuleContext(classLoader: ClassLoader?): ModuleContext? {
        if (classLoader == null) return null
        return classLoaderRegistry[classLoader]
    }

    fun getModuleContext(callerClass: Class<*>): ModuleContext? {
        classContextCache.get(callerClass)?.get()?.let { return it }
        return getModuleContext(callerClass.classLoader)
    }

    fun currentHooksOrNull(): DynamoRuntimeHooks? = threadHooksStack.get().lastOrNull()

    fun pushHooks(hooks: DynamoRuntimeHooks) {
        threadHooksStack.get().addLast(hooks)
    }

    fun popHooks() {
        val stack = threadHooksStack.get()
        if (stack.isNotEmpty()) {
            stack.removeLast()
        }
    }

    inline fun <T> withHooks(hooks: DynamoRuntimeHooks, block: () -> T): T {
        pushHooks(hooks)
        return try {
            block()
        } finally {
            popHooks()
        }
    }

    fun currentReceiver(): Any? {
        val top = threadReceiverStack.get().lastOrNull() ?: return null
        return if (top === nullReceiverSentinel) null else top
    }

    fun pushReceiver(receiver: Any?) {
        threadReceiverStack.get().addLast(receiver ?: nullReceiverSentinel)
    }

    fun popReceiver() {
        val stack = threadReceiverStack.get()
        if (stack.isNotEmpty()) {
            stack.removeLast()
        }
    }

    inline fun <T> withReceiver(receiver: Any?, block: () -> T): T {
        pushReceiver(receiver)
        return try {
            block()
        } finally {
            popReceiver()
        }
    }

    fun resolveHooks(callerClass: Class<*>): DynamoRuntimeHooks =
        currentHooksOrNull()
            ?: getModuleContext(callerClass)?.hooks
            ?: throw IllegalStateException("No DynamoRuntimeHooks bound for ${callerClass.name}")
}
