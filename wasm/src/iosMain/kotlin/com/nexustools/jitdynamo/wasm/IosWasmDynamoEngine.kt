@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRunLoopAddSource
import platform.CoreFoundation.CFRunLoopGetCurrent
import platform.CoreFoundation.CFRunLoopRemoveSource
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.CFRunLoopSourceContext
import platform.CoreFoundation.CFRunLoopSourceCreate
import platform.CoreFoundation.CFRunLoopSourceSignal
import platform.CoreFoundation.CFRunLoopWakeUp
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.Foundation.NSThread
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Public iOS/iPadOS WebAssembly JIT engine facade backed by [IosWkWebViewWasmTransport] and
 * [RemoteWasmDynamoEngine], supporting Apple Lockdown Mode detection and automatic Tier 0 fallback.
 */
class IosWasmDynamoEngine(
    val policy: DynamoTieringPolicy = DynamoTieringPolicy(
        forceTier = DynamoExecutionTier.WASM_JIT,
        allowInterpreterFallback = true
    ),
    val stats: DynamoExecutionStats = DynamoExecutionStats(),
    val optimizationLevel: DynamoOptimizationLevel = DynamoOptimizationLevel.O3,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT,
    val customPasses: List<DynamoIrOptimizationPass> = emptyList(),
    val initialMemoryPages: Int = 16,
    val maxMemoryPages: Int = 1024,
    val maxProcessRestartsInWindow: Int = 2,
    val loopFuelLimit: Long = Long.MAX_VALUE
) : AutoCloseable {
    private val delegate = RemoteWasmDynamoEngine(
        transport = IosWkWebViewWasmTransport(),
        policy = policy,
        stats = stats,
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses,
        initialMemoryPages = initialMemoryPages,
        maxMemoryPages = maxMemoryPages,
        maxProcessRestartsInWindow = maxProcessRestartsInWindow,
        enableFuelWatchdog = true,
        enableCooperativeSyscalls = true
    )
    private val syncBridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val availability: WkWebViewWasmAvailability?
        get() = delegate.availability

    val isLockdownModeFallback: Boolean
        get() = delegate.isLockdownModeFallback

    val activeTierReason: String
        get() = delegate.activeTierReason

    val isClosed: Boolean
        get() = delegate.isClosed

    val activeModuleCount: Int
        get() = delegate.activeModuleCount

    suspend fun probeAvailability(): WkWebViewWasmAvailability =
        delegate.probeAvailability()

    suspend fun compileModuleAsync(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks = DynamoDefaultRuntimeHooks(),
        moduleKey: String = module.name
    ): RemoteWasmCompiledModule =
        delegate.compileModuleAsync(module, hooks, moduleKey)

    fun compileModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks = DynamoDefaultRuntimeHooks(),
        moduleKey: String = module.name
    ): RemoteWasmCompiledModule {
        if (NSThread.isMainThread) {
            throw DynamoException(
                this,
                "IosWasmDynamoEngine.compileModule() cannot block the iOS main thread because WKWebView " +
                    "dispatches on the main queue; call compileModuleAsync() instead"
            )
        }
        val completed = AtomicBoolean(false)
        var compiledResult: RemoteWasmCompiledModule? = null
        var failureResult: Throwable? = null

        memScoped {
            val callerRunLoop = CFRunLoopGetCurrent()
            val sourceCtx = alloc<CFRunLoopSourceContext>()
            val wakeupSource = CFRunLoopSourceCreate(kCFAllocatorDefault, 0, sourceCtx.ptr)
                ?: throw DynamoException(this@IosWasmDynamoEngine, "Failed to allocate CFRunLoopSource")
            CFRunLoopAddSource(callerRunLoop, wakeupSource, kCFRunLoopDefaultMode)
            try {
                syncBridgeScope.launch {
                    try {
                        compiledResult = delegate.compileModuleAsync(module, hooks, moduleKey)
                    } catch (t: Throwable) {
                        failureResult = t
                    } finally {
                        completed.store(true)
                        CFRunLoopSourceSignal(wakeupSource)
                        CFRunLoopWakeUp(callerRunLoop)
                    }
                }
                while (!completed.load()) {
                    CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.25, true)
                }
            } finally {
                CFRunLoopRemoveSource(callerRunLoop, wakeupSource, kCFRunLoopDefaultMode)
                CFRelease(wakeupSource)
            }
        }

        failureResult?.let { throw it }
        return compiledResult
            ?: throw DynamoException(this, "IosWasmDynamoEngine.compileModule() finished without a result")
    }

    fun evictModule(key: String): Boolean = delegate.evictModule(key)

    suspend fun evictModuleAsync(key: String): Boolean = delegate.evictModuleAsync(key)

    fun invalidateFile(sourceFile: String): Int = delegate.invalidateFile(sourceFile)

    suspend fun invalidateFileAsync(sourceFile: String): Int = delegate.invalidateFileAsync(sourceFile)

    suspend fun closeAsync() {
        syncBridgeScope.cancel()
        delegate.closeAsync()
    }

    override fun close() {
        syncBridgeScope.cancel()
        delegate.close()
    }
}
