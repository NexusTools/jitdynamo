package com.nexustools.jitdynamo.wrapper

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy

internal expect object DynamoBackendBridge {
    fun defaultTier(): DynamoExecutionTier

    fun supportedTiers(): Set<DynamoExecutionTier>

    fun createBackendSession(
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy
    ): Any?

    fun closeBackendSession(session: Any?)

    fun createDispatchToken(): Any?

    fun invalidateDispatchToken(token: Any?)

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks,
        tier: DynamoExecutionTier,
        tieringPolicy: DynamoTieringPolicy,
        session: Any? = null
    ): DynamoCompiledModule

    fun exportJvmClassBytes(compiledModule: DynamoCompiledModule): Map<String, ByteArray>

    fun exportNativeCodeInfo(compiledModule: DynamoCompiledModule): DynamoNativeCodeInfo

    fun instantiateClass(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        args: Array<Any?>,
        handle: DynamoInstanceHandle
    ): Any?

    fun resolveReceiverForInvoke(
        compiledModule: DynamoCompiledModule,
        classDecl: DynamoClassDecl?,
        handle: DynamoInstanceHandle
    ): Any?

    fun readCompiledProperty(target: Any?, name: String): Pair<Boolean, Any?>

    fun writeCompiledProperty(target: Any?, name: String, value: Any?): Boolean
}
