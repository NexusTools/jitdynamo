package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

internal actual object DynamoBackendBridge {
    actual fun defaultTier(): DynamoExecutionTier = DynamoExecutionTier.INTERPRETER

    actual fun supportedTiers(): Set<DynamoExecutionTier> =
        setOf(DynamoExecutionTier.INTERPRETER)

    actual fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy
    ): DynamoCompiledModule {
        if (tier != DynamoExecutionTier.INTERPRETER) {
            throw UnsupportedOperationException("Execution tier $tier is not supported on Android (portable interpreter + AOT only)")
        }
        return DynamoInterpreter(hooks = hooks, tieringPolicy = tieringPolicy).compileModule(module)
    }

    actual fun exportJvmClassBytes(compiledModule: DynamoCompiledModule): Map<String, ByteArray> =
        emptyMap()

    actual fun exportNativeCodeInfo(compiledModule: DynamoCompiledModule): DynamoNativeCodeInfo =
        DynamoNativeCodeInfo(
            available = false,
            tier = compiledModule.tier,
            functionNames = compiledModule.functions.keys.toList(),
            codeSizesByFunction = emptyMap(),
            description = "Android portable interpreter (native W^X JIT disabled)"
        )

    actual fun instantiateClass(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        args: Array<Any?>,
        handle: DynamoInstanceHandle
    ): Any? {
        handle.ctorArgsSnapshot = args.copyOf()
        if (classDecl != null && classDecl.constructors.isNotEmpty()) {
            val ctor = classDecl.constructors.firstOrNull { it.function.params.size == args.size }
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
