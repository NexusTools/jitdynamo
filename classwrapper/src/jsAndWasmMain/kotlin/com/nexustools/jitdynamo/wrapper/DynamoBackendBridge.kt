package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.wasm.WasmCompiledModule
import com.nexustools.jitdynamo.wasm.WasmDynamoEngine

internal actual object DynamoBackendBridge {
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.WASM_JIT

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(DynamoExecutionTier.WASM_JIT, DynamoExecutionTier.INTERPRETER)

    actual fun createBackendSession(
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy
    ): Any? = when (tier) {
        DynamoExecutionTier.INTERPRETER -> null
        DynamoExecutionTier.WASM_JIT -> WasmDynamoEngine(
            policy = tieringPolicy.copy(
                forceTier = DynamoExecutionTier.WASM_JIT,
                allowInterpreterFallback = false
            )
        )
        DynamoExecutionTier.JS_JIT -> {
            throw UnsupportedOperationException("Execution tier $tier is not enabled in classwrapper")
        }
        DynamoExecutionTier.JVM_BYTECODE,
        DynamoExecutionTier.JVM_JAVAC,
        DynamoExecutionTier.NATIVE_JIT -> {
            throw UnsupportedOperationException("Execution tier $tier is not supported on JS/WasmJS targets")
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
        DynamoExecutionTier.WASM_JIT -> {
            val engine = (session as? WasmDynamoEngine) ?: WasmDynamoEngine(
                policy = tieringPolicy.copy(
                    forceTier = DynamoExecutionTier.WASM_JIT,
                    allowInterpreterFallback = false
                )
            )
            engine.compileModule(module, hooks)
        }
        DynamoExecutionTier.JS_JIT -> {
            throw UnsupportedOperationException("Execution tier $tier is not enabled in classwrapper")
        }
        DynamoExecutionTier.JVM_BYTECODE,
        DynamoExecutionTier.JVM_JAVAC,
        DynamoExecutionTier.NATIVE_JIT -> {
            throw UnsupportedOperationException("Execution tier $tier is not supported on JS/WasmJS targets")
        }
    }

    actual fun exportJvmClassBytes(compiledModule: DynamoCompiledModule): Map<String, ByteArray> =
        emptyMap()

    actual fun exportNativeCodeInfo(compiledModule: DynamoCompiledModule): DynamoNativeCodeInfo {
        if (compiledModule is WasmCompiledModule) {
            val totalBytes = compiledModule.artifact.wasmBytes.size
            val sizes = LinkedHashMap<String, Int>()
            for (fn in compiledModule.functions.keys) {
                sizes[fn] = totalBytes
            }
            return DynamoNativeCodeInfo(
                available = true,
                tier = DynamoExecutionTier.WASM_JIT,
                functionNames = compiledModule.functions.keys.toList(),
                codeSizesByFunction = sizes,
                description = "WebAssembly JIT ($totalBytes bytes)"
            )
        }
        return DynamoNativeCodeInfo(
            available = false,
            tier = compiledModule.tier,
            functionNames = compiledModule.functions.keys.toList(),
            codeSizesByFunction = emptyMap(),
            description = "Portable interpreter on JS/WasmJS (${compiledModule.tier})"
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
