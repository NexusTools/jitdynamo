package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

/**
 * Controller attached to every [DynamoWrapperMode.COMPILED_BACKED] wrapper class/instance,
 * supporting live execution-tier switching, module hot-reload, raw bytecode/native code
 * inspection, overloaded member resolution, and dynamic member invocation without replacing
 * consumer wrapper references.
 */
class DynamoClassController @kotlin.jvm.JvmOverloads constructor(
    initialModule: DynamoModule,
    val hooks: DynamoRuntimeHooks,
    initialTier: DynamoExecutionTier = DynamoBackendBridge.defaultTier(),
    val tieringPolicy: DynamoTieringPolicy = DynamoTieringPolicy()
) {
    var module: DynamoModule = initialModule
        private set

    var currentTier: DynamoExecutionTier = initialTier
        private set

    var reloadVersion: Long = 0L
        private set

    var compiledModule: DynamoCompiledModule =
        DynamoBackendBridge.compileModule(initialModule, hooks, initialTier, tieringPolicy)
        private set

    private val staticFieldState = LinkedHashMap<String, Any?>()

    fun supportedTiers(): Set<DynamoExecutionTier> = DynamoBackendBridge.supportedTiers()

    fun switchTier(newTier: DynamoExecutionTier): DynamoCompiledModule {
        val recompiled = DynamoBackendBridge.compileModule(module, hooks, newTier, tieringPolicy)
        compiledModule = recompiled
        currentTier = newTier
        return recompiled
    }

    fun hotReload(updatedModule: DynamoModule): DynamoCompiledModule {
        val recompiled = DynamoBackendBridge.compileModule(updatedModule, hooks, currentTier, tieringPolicy)
        module = updatedModule
        compiledModule = recompiled
        reloadVersion++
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
        val clsDecl = findClassDecl(className)
        DynamoBackendBridge.instantiateClass(compiledModule, clsDecl, args, instance)
        return instance
    }

    fun invokeMethod(
        instance: DynamoInstanceHandle,
        methodName: String,
        args: Array<Any?> = emptyArray()
    ): Any? {
        val clsDecl = findClassDecl(instance.className)
        val receiver = DynamoBackendBridge.resolveReceiverForInvoke(compiledModule, clsDecl, instance)
        val methodDecl = clsDecl?.methods?.let { methods ->
            selectBestMethod(methods.filter { it.name == methodName }, args)
        }
        if (methodDecl != null) {
            val fn = compiledModule.getFunction(methodDecl.function.id)
                ?: compiledModule.getFunction(methodDecl.function.name)
            if (fn != null) {
                return fn.invoke(args, receiver)
            }
        }
        val enumDecl = if (clsDecl == null) findEnumDecl(instance.className) else null
        val enumMethod = enumDecl?.methods?.let { methods ->
            selectBestMethod(methods.filter { it.name == methodName }, args)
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
        val clsDecl = findClassDecl(className)
        val staticDecl = clsDecl?.staticMethods?.let { methods ->
            selectBestMethod(methods.filter { it.name == methodName }, args)
        }
        if (staticDecl != null) {
            val fn = compiledModule.getFunction(staticDecl.function.id)
                ?: compiledModule.getFunction(staticDecl.function.name)
            if (fn != null) {
                return fn.invoke(args, null)
            }
        }
        val enumDecl = findEnumDecl(className)
        val enumStatic = enumDecl?.staticMethods?.let { methods ->
            selectBestMethod(methods.filter { it.name == methodName }, args)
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
        val fieldDecl = clsDecl?.staticFields?.firstOrNull { it.name == fieldName }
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

    private fun findClassDecl(className: String): DynamoClassDecl? {
        for (cls in module.classes) {
            findClassInClass(cls, className, "")?.let { return it }
        }
        for (ns in module.namespaces) {
            findClassInNamespace(ns, className, "")?.let { return it }
        }
        return null
    }

    private fun findClassInClass(
        cls: DynamoClassDecl,
        targetName: String,
        prefix: String
    ): DynamoClassDecl? {
        val prefixedName = if (prefix.isEmpty()) cls.name else "$prefix.${cls.name}"
        if (cls.name == targetName || cls.qualifiedName == targetName || prefixedName == targetName) {
            return cls
        }
        for (nested in cls.nestedClasses) {
            findClassInClass(nested, targetName, prefixedName)?.let { return it }
        }
        return null
    }

    private fun findClassInNamespace(
        ns: DynamoNamespaceDecl,
        targetName: String,
        prefix: String
    ): DynamoClassDecl? {
        val nsPrefix = if (prefix.isEmpty()) ns.name else "$prefix.${ns.name}"
        for (cls in ns.classes) {
            findClassInClass(cls, targetName, nsPrefix)?.let { return it }
        }
        for (child in ns.namespaces) {
            findClassInNamespace(child, targetName, nsPrefix)?.let { return it }
        }
        return null
    }

    private fun findEnumDecl(enumName: String): DynamoEnumDecl? {
        module.enums.firstOrNull { it.name == enumName || it.qualifiedName == enumName }?.let { return it }
        for (ns in module.namespaces) {
            findEnumInNamespace(ns, enumName, "")?.let { return it }
        }
        return null
    }

    private fun findEnumInNamespace(
        ns: DynamoNamespaceDecl,
        targetName: String,
        prefix: String
    ): DynamoEnumDecl? {
        val nsPrefix = if (prefix.isEmpty()) ns.name else "$prefix.${ns.name}"
        for (en in ns.enums) {
            val prefixedName = "$nsPrefix.${en.name}"
            if (en.name == targetName || en.qualifiedName == targetName || prefixedName == targetName) {
                return en
            }
        }
        for (child in ns.namespaces) {
            findEnumInNamespace(child, targetName, nsPrefix)?.let { return it }
        }
        return null
    }

    private fun collectFunctionsMatching(idOrName: String): List<DynamoFunctionDecl> =
        module.allFunctions().filter { it.id == idOrName || it.name == idOrName }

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

    private fun scoreArgTypeMatch(arg: Any?, expected: DynamoType): Int {
        return when (expected) {
            DynamoType.Dynamic -> 5
            is DynamoType.Nullable -> if (arg == null) 40 else scoreArgTypeMatch(arg, expected.inner)
            is DynamoType.ByRef -> scoreArgTypeMatch(arg, expected.inner)
            DynamoType.Bool -> if (arg is Boolean) 50 else -10
            DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.I32 -> when (arg) {
                is Byte, is Short, is Int -> 50
                is Long -> 25
                is Number -> 10
                else -> -10
            }
            DynamoType.I64 -> when (arg) {
                is Long -> 50
                is Byte, is Short, is Int -> 35
                is Number -> 15
                else -> -10
            }
            DynamoType.F32, DynamoType.F64 -> when (arg) {
                is Double, is Float -> 50
                is Number -> 25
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
    }
}
