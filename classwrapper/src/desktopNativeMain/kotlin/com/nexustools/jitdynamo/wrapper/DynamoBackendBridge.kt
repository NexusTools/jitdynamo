package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.native.NativeArchitecture
import com.nexustools.jitdynamo.native.NativeCompiledFunction
import com.nexustools.jitdynamo.native.NativeCompiledModule
import com.nexustools.jitdynamo.native.NativeJitEngine
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

internal actual object DynamoBackendBridge {
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.NATIVE_JIT

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(DynamoExecutionTier.INTERPRETER, DynamoExecutionTier.NATIVE_JIT)

    actual fun createBackendSession(
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy
    ): Any? = when (tier) {
        DynamoExecutionTier.INTERPRETER -> null
        DynamoExecutionTier.NATIVE_JIT -> {
            val policy = tieringPolicy.copy(
                forceTier = DynamoExecutionTier.NATIVE_JIT,
                allowInterpreterFallback = false
            )
            NativeJitEngine(policy = policy)
        }
        DynamoExecutionTier.JVM_BYTECODE,
        DynamoExecutionTier.JVM_JAVAC -> {
            throw UnsupportedOperationException("Execution tier $tier is not available on Desktop Native")
        }
        DynamoExecutionTier.WASM_JIT,
        DynamoExecutionTier.JS_JIT -> {
            throw DynamoException(null, "Execution tier $tier is not available on Desktop Native")
        }
    }

    actual fun closeBackendSession(session: Any?) {
        (session as? AutoCloseable)?.close()
    }

    actual fun createDispatchToken(): Any? = null

    actual fun invalidateDispatchToken(token: Any?) = Unit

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
        DynamoExecutionTier.NATIVE_JIT -> {
            val engine = (session as? NativeJitEngine) ?: run {
                val policy = tieringPolicy.copy(
                    forceTier = DynamoExecutionTier.NATIVE_JIT,
                    allowInterpreterFallback = false
                )
                NativeJitEngine(policy = policy)
            }
            engine.compileModule(module, hooks)
        }
        DynamoExecutionTier.JVM_BYTECODE,
        DynamoExecutionTier.JVM_JAVAC -> {
            throw UnsupportedOperationException("Execution tier $tier is not available on Desktop Native")
        }
        DynamoExecutionTier.WASM_JIT,
        DynamoExecutionTier.JS_JIT -> {
            throw DynamoException(null, "Execution tier $tier is not available on Desktop Native")
        }
    }

    actual fun exportJvmClassBytes(compiledModule: DynamoCompiledModule): Map<String, ByteArray> =
        emptyMap()

    actual fun exportNativeCodeInfo(compiledModule: DynamoCompiledModule): DynamoNativeCodeInfo {
        val arch = NativeArchitecture.currentHost()
        val abi = NativeArchitecture.defaultAbiFor(arch)
        val isNative = compiledModule is NativeCompiledModule && compiledModule.tier == DynamoExecutionTier.NATIVE_JIT
        val sizes = LinkedHashMap<String, Int>()
        if (isNative) {
            for ((name, fn) in compiledModule.functions) {
                sizes[name] = (fn as? NativeCompiledFunction)?.compiledCodeSizeBytes ?: 0
            }
        }
        return DynamoNativeCodeInfo(
            available = isNative,
            tier = compiledModule.tier,
            functionNames = compiledModule.functions.keys.toList(),
            codeSizesByFunction = sizes,
            description = if (isNative) {
                "Native JIT ($arch / ${abi.name})"
            } else {
                "Interpreter on Desktop Native ($arch)"
            }
        )
    }

    actual fun instantiateClass(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        args: Array<Any?>,
        handle: DynamoInstanceHandle
    ): Any? {
        handle.ctorArgsSnapshot = args.copyOf()
        if (classDecl != null && classDecl.constructors.isNotEmpty()) {
            val ctor = DynamoClassController.selectBestConstructor(classDecl.constructors, args)
                ?: classDecl.constructors.first()
            compiledModule.invokeFunction(ctor.function.id, args, handle)
        }
        handle.compiledModuleRef = compiledModule
        return handle
    }

    actual fun resolveReceiverForInvoke(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        handle: DynamoInstanceHandle
    ): Any? = handle

    actual fun readCompiledProperty(target: Any?, name: String): Pair<Boolean, Any?> = false to null

    actual fun writeCompiledProperty(target: Any?, name: String, value: Any?): Boolean = false
}
