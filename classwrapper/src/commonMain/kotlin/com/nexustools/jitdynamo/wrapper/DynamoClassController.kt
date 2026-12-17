package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoPlatformNumbers
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlin.concurrent.Volatile

/**
 * Controller attached to every [DynamoWrapperMode.COMPILED_BACKED] wrapper class/instance,
 * supporting live execution-tier switching, module hot-reload, raw bytecode/native code
 * inspection, O(1) indexed member resolution, deterministic resource reclamation ([AutoCloseable]),
 * and dynamic member invocation without replacing consumer wrapper references.
 */
class DynamoClassController @kotlin.jvm.JvmOverloads constructor(
    initialModule: DynamoModule,
    val hooks: DynamoRuntimeHooks,
    initialTier: DynamoExecutionTier = DynamoBackendBridge.defaultTier(),
    val tieringPolicy: DynamoTieringPolicy = DynamoTieringPolicy()
) : AutoCloseable {
    private class ModuleIndex(module: DynamoModule) {
        val classesByName = HashMap<String, DynamoClassDecl>()
        val enumsByName = HashMap<String, DynamoEnumDecl>()
        val functionsByKey = HashMap<String, MutableList<DynamoFunctionDecl>>()
        val methodsByClass = HashMap<DynamoClassDecl, Map<String, List<DynamoMethodDecl>>>()
        val staticMethodsByClass = HashMap<DynamoClassDecl, Map<String, List<DynamoMethodDecl>>>()
        val staticFieldsByClass = HashMap<DynamoClassDecl, Map<String, DynamoFieldDecl>>()
        val enumMethodsByDecl = HashMap<DynamoEnumDecl, Map<String, List<DynamoMethodDecl>>>()
        val enumStaticMethodsByDecl = HashMap<DynamoEnumDecl, Map<String, List<DynamoMethodDecl>>>()

        init {
            for (cls in module.classes) {
                indexClass(cls, "")
            }
            for (en in module.enums) {
                indexEnum(en, "")
            }
            for (ns in module.namespaces) {
                indexNamespace(ns, "")
            }
            for (fn in module.allFunctions()) {
                functionsByKey.getOrPut(fn.id) { ArrayList(2) }.add(fn)
                if (fn.name != fn.id) {
                    functionsByKey.getOrPut(fn.name) { ArrayList(2) }.add(fn)
                }
            }
        }

        private fun indexClass(cls: DynamoClassDecl, prefix: String) {
            val prefixedName = if (prefix.isEmpty()) cls.name else "$prefix.${cls.name}"
            if (cls.name !in classesByName) classesByName[cls.name] = cls
            classesByName[cls.qualifiedName] = cls
            classesByName[prefixedName] = cls

            methodsByClass[cls] = groupMethodsByName(cls.methods)
            staticMethodsByClass[cls] = groupMethodsByName(cls.staticMethods)
            val fields = HashMap<String, DynamoFieldDecl>(cls.staticFields.size)
            for (sf in cls.staticFields) {
                fields[sf.name] = sf
            }
            staticFieldsByClass[cls] = fields

            for (nested in cls.nestedClasses) {
                indexClass(nested, prefixedName)
            }
        }

        private fun indexEnum(en: DynamoEnumDecl, prefix: String) {
            val prefixedName = if (prefix.isEmpty()) en.name else "$prefix.${en.name}"
            if (en.name !in enumsByName) enumsByName[en.name] = en
            enumsByName[en.qualifiedName] = en
            enumsByName[prefixedName] = en
            enumMethodsByDecl[en] = groupMethodsByName(en.methods)
            enumStaticMethodsByDecl[en] = groupMethodsByName(en.staticMethods)
        }

        private fun indexNamespace(ns: DynamoNamespaceDecl, prefix: String) {
            val nsPrefix = if (prefix.isEmpty()) ns.name else "$prefix.${ns.name}"
            for (cls in ns.classes) {
                indexClass(cls, nsPrefix)
            }
            for (en in ns.enums) {
                indexEnum(en, nsPrefix)
            }
            for (child in ns.namespaces) {
                indexNamespace(child, nsPrefix)
            }
        }

        private fun groupMethodsByName(methods: List<DynamoMethodDecl>): Map<String, List<DynamoMethodDecl>> {
            if (methods.isEmpty()) return emptyMap()
            val map = HashMap<String, ArrayList<DynamoMethodDecl>>(methods.size)
            for (m in methods) {
                map.getOrPut(m.name) { ArrayList(1) }.add(m)
            }
            return map
        }
    }

    var module: DynamoModule = initialModule
        private set

    var currentTier: DynamoExecutionTier = initialTier
        private set

    var reloadVersion: Long = 0L
        private set

    @Volatile
    var isClosed: Boolean = false
        private set

    private var moduleIndex: ModuleIndex = ModuleIndex(initialModule)
    private var backendSession: Any? = DynamoBackendBridge.createBackendSession(initialTier, tieringPolicy)

    @Volatile
    internal var dispatchToken: Any? = DynamoBackendBridge.createDispatchToken()
        private set

    var compiledModule: DynamoCompiledModule = try {
        DynamoBackendBridge.compileModule(initialModule, hooks, initialTier, tieringPolicy, backendSession)
    } catch (t: Throwable) {
        DynamoBackendBridge.invalidateDispatchToken(dispatchToken)
        DynamoBackendBridge.closeBackendSession(backendSession)
        throw t
    }
        private set

    private val staticFieldState = LinkedHashMap<String, Any?>()

    fun supportedTiers(): Set<DynamoExecutionTier> = DynamoBackendBridge.supportedTiers()

    fun switchTier(newTier: DynamoExecutionTier): DynamoCompiledModule {
        check(!isClosed) { "DynamoClassController has been closed" }
        val reuseSession = newTier == currentTier
        val nextSession = if (reuseSession) {
            backendSession
        } else {
            DynamoBackendBridge.createBackendSession(newTier, tieringPolicy)
        }
        val recompiled = try {
            DynamoBackendBridge.compileModule(module, hooks, newTier, tieringPolicy, nextSession)
        } catch (t: Throwable) {
            if (!reuseSession) {
                DynamoBackendBridge.closeBackendSession(nextSession)
            }
            throw t
        }
        val previousModule = compiledModule
        val previousSession = backendSession
        compiledModule = recompiled
        currentTier = newTier
        backendSession = nextSession
        rotateDispatchToken()
        previousModule.close()
        if (!reuseSession) {
            DynamoBackendBridge.closeBackendSession(previousSession)
        }
        return recompiled
    }

    fun hotReload(updatedModule: DynamoModule): DynamoCompiledModule {
        check(!isClosed) { "DynamoClassController has been closed" }
        val nextIndex = ModuleIndex(updatedModule)
        val recompiled = DynamoBackendBridge.compileModule(updatedModule, hooks, currentTier, tieringPolicy, backendSession)
        val previousModule = compiledModule
        module = updatedModule
        moduleIndex = nextIndex
        compiledModule = recompiled
        reloadVersion++
        rotateDispatchToken()
        if (previousModule !== recompiled) {
            previousModule.close()
        }
        return recompiled
    }

    fun exportJvmClassBytes(): Map<String, ByteArray> =
        DynamoBackendBridge.exportJvmClassBytes(compiledModule)

    fun exportNativeCodeInfo(): DynamoNativeCodeInfo =
        DynamoBackendBridge.exportNativeCodeInfo(compiledModule)

    fun createInstanceHandle(
        className: String,
        backingObject: Any? = null
    ): DynamoInstanceHandle = DynamoInstanceHandle(
        className = className,
        hooks = hooks,
        controller = this,
        backingObject = backingObject
    )

    fun invokeFunction(
        idOrName: String,
        args: Array<Any?> = emptyArray(),
        receiver: Any? = null
    ): Any? {
        check(!isClosed) { "DynamoClassController has been closed" }
        val effectiveReceiver = if (receiver is DynamoInstanceHandle) {
            DynamoBackendBridge.resolveReceiverForInvoke(
                compiledModule,
                findClassDecl(receiver.className),
                receiver
            )
        } else {
            receiver
        }
        val candidates = collectFunctionsMatching(idOrName)
        if (candidates.size > 1) {
            val selected = selectBestFunction(candidates, args)
            if (selected != null) {
                val fn = compiledModule.getFunction(selected.id) ?: compiledModule.getFunction(selected.name)
                if (fn != null) {
                    return fn.invoke(args, effectiveReceiver)
                }
            }
        }
        return compiledModule.invokeFunction(idOrName, args, effectiveReceiver)
    }

    fun invokeConstructor(
        instance: DynamoInstanceHandle,
        className: String,
        args: Array<Any?> = emptyArray()
    ): DynamoInstanceHandle {
        check(!isClosed) { "DynamoClassController has been closed" }
        val clsDecl = findClassDecl(className)
        DynamoBackendBridge.instantiateClass(compiledModule, clsDecl, args, instance)
        return instance
    }

    fun invokeMethod(
        instance: DynamoInstanceHandle,
        methodName: String,
        args: Array<Any?> = emptyArray()
    ): Any? {
        check(!isClosed) { "DynamoClassController has been closed" }
        val clsDecl = findClassDecl(instance.className)
        val receiver = DynamoBackendBridge.resolveReceiverForInvoke(compiledModule, clsDecl, instance)
        val methodDecl = clsDecl?.let { cls ->
            moduleIndex.methodsByClass[cls]?.get(methodName)?.let { selectBestMethod(it, args) }
        }
        if (methodDecl != null) {
            val fn = compiledModule.getFunction(methodDecl.function.id)
                ?: compiledModule.getFunction(methodDecl.function.name)
            if (fn != null) {
                return fn.invoke(args, receiver)
            }
        }
        val enumDecl = if (clsDecl == null) findEnumDecl(instance.className) else null
        val enumMethod = enumDecl?.let { en ->
            moduleIndex.enumMethodsByDecl[en]?.get(methodName)?.let { selectBestMethod(it, args) }
        }
        if (enumMethod != null) {
            val fn = compiledModule.getFunction(enumMethod.function.id)
                ?: compiledModule.getFunction(enumMethod.function.name)
            if (fn != null) {
                return fn.invoke(args, receiver)
            }
        }
        val directFn = compiledModule.getFunction("${instance.className}.$methodName")
            ?: compiledModule.getFunction("${instance.className}_$methodName")
            ?: compiledModule.getFunction(methodName)
        if (directFn != null) {
            return directFn.invoke(args, receiver)
        }
        return hooks.callMethod(instance.unwrap(), methodName, args)
    }

    fun invokeStatic(
        className: String,
        methodName: String,
        args: Array<Any?> = emptyArray()
    ): Any? {
        check(!isClosed) { "DynamoClassController has been closed" }
        val clsDecl = findClassDecl(className)
        val staticDecl = clsDecl?.let { cls ->
            moduleIndex.staticMethodsByClass[cls]?.get(methodName)?.let { selectBestMethod(it, args) }
        }
        if (staticDecl != null) {
            val fn = compiledModule.getFunction(staticDecl.function.id)
                ?: compiledModule.getFunction(staticDecl.function.name)
            if (fn != null) {
                return fn.invoke(args, null)
            }
        }
        val enumDecl = findEnumDecl(className)
        val enumStatic = enumDecl?.let { en ->
            moduleIndex.enumStaticMethodsByDecl[en]?.get(methodName)?.let { selectBestMethod(it, args) }
        }
        if (enumStatic != null) {
            val fn = compiledModule.getFunction(enumStatic.function.id)
                ?: compiledModule.getFunction(enumStatic.function.name)
            if (fn != null) {
                return fn.invoke(args, null)
            }
        }
        val directFn = compiledModule.getFunction("$className.$methodName")
            ?: compiledModule.getFunction("${className}_$methodName")
            ?: compiledModule.getFunction(methodName)
        if (directFn != null) {
            return directFn.invoke(args, null)
        }
        return hooks.callDirect("$className.$methodName", args)
    }

    fun readStaticField(className: String, fieldName: String): Any? {
        val key = "$className.$fieldName"
        if (staticFieldState.containsKey(key)) {
            return staticFieldState[key]
        }
        val clsDecl = findClassDecl(className)
        val fieldDecl = clsDecl?.let { moduleIndex.staticFieldsByClass[it]?.get(fieldName) }
        if (fieldDecl != null && (fieldDecl.hasExplicitInitializer || fieldDecl.initialValue != null)) {
            staticFieldState[key] = fieldDecl.initialValue
            return fieldDecl.initialValue
        }
        if (clsDecl != null && clsDecl.constants.containsKey(fieldName)) {
            return clsDecl.constants[fieldName]
        }
        return hooks.getProperty(className, fieldName)
    }

    fun writeStaticField(className: String, fieldName: String, value: Any?) {
        val key = "$className.$fieldName"
        staticFieldState[key] = value
        hooks.setProperty(className, fieldName, value)
    }

    fun readDynamicProperty(instance: DynamoInstanceHandle, name: String): Any? =
        instance.readProperty(name)

    fun writeDynamicProperty(instance: DynamoInstanceHandle, name: String, value: Any?) {
        instance.writeProperty(name, value)
    }

    fun invokeDynamicMethod(
        instance: DynamoInstanceHandle,
        methodName: String,
        vararg args: Any?
    ): Any? = invokeMethod(instance, methodName, arrayOf(*args))

    override fun close() {
        if (isClosed) return
        isClosed = true
        val token = dispatchToken
        dispatchToken = null
        DynamoBackendBridge.invalidateDispatchToken(token)
        compiledModule.close()
        DynamoBackendBridge.closeBackendSession(backendSession)
        backendSession = null
        staticFieldState.clear()
    }

    internal fun findClassDecl(className: String): DynamoClassDecl? =
        moduleIndex.classesByName[className]

    internal fun findEnumDecl(enumName: String): DynamoEnumDecl? =
        moduleIndex.enumsByName[enumName]

    internal fun resolveSingleMethodDecl(
        className: String,
        methodName: String,
        paramCount: Int
    ): DynamoMethodDecl? {
        val idx = moduleIndex
        val clsDecl = idx.classesByName[className]
        val candidates = if (clsDecl != null) {
            idx.methodsByClass[clsDecl]?.get(methodName)
        } else {
            idx.enumsByName[className]?.let { idx.enumMethodsByDecl[it]?.get(methodName) }
        } ?: return null
        val exact = candidates.filter { candidate ->
            val params = candidate.function.params
            params.size == paramCount && params.none { it.isVariadic }
        }
        return if (exact.size == 1) exact[0] else null
    }

    internal fun resolveReceiverForInvoke(handle: DynamoInstanceHandle): Any? =
        DynamoBackendBridge.resolveReceiverForInvoke(compiledModule, findClassDecl(handle.className), handle)

    private fun rotateDispatchToken() {
        val previous = dispatchToken
        dispatchToken = DynamoBackendBridge.createDispatchToken()
        DynamoBackendBridge.invalidateDispatchToken(previous)
    }

    private fun collectFunctionsMatching(idOrName: String): List<DynamoFunctionDecl> =
        moduleIndex.functionsByKey[idOrName].orEmpty()

    private fun selectBestMethod(
        candidates: List<DynamoMethodDecl>,
        args: Array<Any?>
    ): DynamoMethodDecl? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        val bestFn = selectBestFunction(candidates.map { it.function }, args) ?: return candidates.first()
        return candidates.firstOrNull { it.function === bestFn } ?: candidates.first()
    }

    private fun selectBestFunction(
        candidates: List<DynamoFunctionDecl>,
        args: Array<Any?>
    ): DynamoFunctionDecl? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        var best: DynamoFunctionDecl? = null
        var bestScore = Int.MIN_VALUE
        for (fn in candidates) {
            val score = scoreOverload(fn, args)
            if (score > bestScore) {
                bestScore = score
                best = fn
            }
        }
        return best ?: candidates.first()
    }

    private fun scoreOverload(fn: DynamoFunctionDecl, args: Array<Any?>): Int {
        val params = fn.params
        val hasVariadic = params.lastOrNull()?.isVariadic == true
        val requiredCount = params.count { !it.isVariadic && !it.hasDefaultValue && it.defaultValueFunctionId == null }
        val maxCount = if (hasVariadic) Int.MAX_VALUE else params.size
        if (args.size < requiredCount || args.size > maxCount) {
            return -10_000 - kotlin.math.abs(params.size - args.size)
        }
        var score = if (!hasVariadic && params.size == args.size) 500 else 250
        for (i in args.indices) {
            val param = if (i < params.size) params[i] else params.last()
            val paramType = param.type
            val expectedType = if (param.isVariadic && paramType is DynamoType.ArrayOf) {
                paramType.elementType
            } else {
                paramType
            }
            score += scoreArgTypeMatch(args[i], expectedType)
        }
        return score
    }

    internal companion object {
        private fun scoreArgTypeMatch(arg: Any?, expected: DynamoType): Int = when (expected) {
            DynamoType.Dynamic -> 5
            is DynamoType.Nullable -> if (arg == null) 40 else scoreArgTypeMatch(arg, expected.inner)
            is DynamoType.ByRef -> scoreArgTypeMatch(arg, expected.inner)
            DynamoType.Bool -> if (arg is Boolean) 50 else -10
            DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> when {
                DynamoPlatformNumbers.isIntegral32OrSmaller(arg) -> 50
                arg is Long -> 25
                arg is Number -> 10
                else -> -10
            }
            DynamoType.I64 -> when {
                arg is Long -> 50
                DynamoPlatformNumbers.isIntegral32OrSmaller(arg) -> 35
                arg is Number -> 15
                else -> -10
            }
            DynamoType.F32, DynamoType.F64 -> when {
                DynamoPlatformNumbers.isFloatingPoint(arg) -> 50
                arg is Number -> 25
                else -> -10
            }
            DynamoType.Str -> if (arg is String) 50 else -10
            is DynamoType.ArrayOf, is DynamoType.Tuple ->
                if (arg is List<*> || arg is Array<*>) 40 else -10
            is DynamoType.MapOf ->
                if (arg is Map<*, *>) 40 else -10
            is DynamoType.Ref -> when {
                arg == null -> -5
                arg is DynamoInstanceHandle &&
                    (arg.className == expected.fqn || arg.className.substringAfterLast('.') == expected.fqn.substringAfterLast('.')) -> 50
                else -> 15
            }
            is DynamoType.GenericRef -> when {
                arg == null -> -5
                arg is DynamoInstanceHandle &&
                    (arg.className == expected.fqn || arg.className.substringAfterLast('.') == expected.fqn.substringAfterLast('.')) -> 50
                else -> 15
            }
            is DynamoType.Union -> expected.types.maxOfOrNull { scoreArgTypeMatch(arg, it) } ?: 0
            is DynamoType.TypeVar -> 10
            is DynamoType.FunctionType, DynamoType.Void -> 5
        }

        internal fun selectBestConstructor(
            constructors: List<DynamoConstructorDecl>,
            args: Array<Any?>
        ): DynamoConstructorDecl? {
            if (constructors.isEmpty()) return null
            if (constructors.size == 1) return constructors[0]
            var best: DynamoConstructorDecl? = null
            var bestScore = Int.MIN_VALUE
            for (ctor in constructors) {
                val params = ctor.function.params
                val hasVariadic = params.lastOrNull()?.isVariadic == true
                val requiredCount = params.count { !it.isVariadic && !it.hasDefaultValue && it.defaultValueFunctionId == null }
                val maxCount = if (hasVariadic) Int.MAX_VALUE else params.size
                val score = if (args.size < requiredCount || args.size > maxCount) {
                    -10_000 - kotlin.math.abs(params.size - args.size)
                } else {
                    var s = if (!hasVariadic && params.size == args.size) 500 else 250
                    for (i in args.indices) {
                        val param = if (i < params.size) params[i] else params.last()
                        val paramType = param.type
                        val expectedType = if (param.isVariadic && paramType is DynamoType.ArrayOf) {
                            paramType.elementType
                        } else {
                            paramType
                        }
                        s += scoreArgTypeMatch(args[i], expectedType)
                    }
                    s
                }
                if (score > bestScore) {
                    bestScore = score
                    best = ctor
                }
            }
            return best ?: constructors.first()
        }
    }
}
