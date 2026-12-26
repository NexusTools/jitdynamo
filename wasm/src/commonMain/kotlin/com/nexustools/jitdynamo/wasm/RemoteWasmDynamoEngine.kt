package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.interpreter.DynamoInterpretedModule
import com.nexustools.jitdynamo.interpreter.DynamoInterpreter
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Remote WebAssembly JIT engine delegating compilation to [WasmIrCompiler] and execution to a
 * [WasmHostTransport] (e.g., iOS/iPadOS `WKWebView`), with automatic Lockdown Mode detection,
 * WebContent crash recovery, and deterministic crash-loop degradation to [DynamoInterpreter].
 */
class RemoteWasmDynamoEngine(
    val transport: WasmHostTransport,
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
    val enableFuelWatchdog: Boolean = false,
    val enableCooperativeSyscalls: Boolean = false
) : AutoCloseable {
    private val compiler = WasmIrCompiler(
        optimizationLevel = optimizationLevel,
        intrinsicRegistry = intrinsicRegistry,
        customPasses = customPasses,
        enableFuelWatchdog = enableFuelWatchdog,
        enableCooperativeSyscalls = enableCooperativeSyscalls
    )
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val modulesByKey = LinkedHashMap<String, RemoteWasmCompiledModule>()
    private val hooksByModuleKey = LinkedHashMap<String, DynamoRuntimeHooks>()
    private val keysBySourceFile = LinkedHashMap<String, MutableSet<String>>()
    private val terminationMarks = ArrayList<TimeMark>()

    private var cachedAvailability: WkWebViewWasmAvailability? = null
    private var crashLoopDegraded: Boolean = false
    private var crashLoopFailure: DynamoException? = null

    var isClosed: Boolean = false
        private set

    var processTerminationCount: Int = 0
        private set

    val availability: WkWebViewWasmAvailability?
        get() = cachedAvailability

    val isLockdownModeFallback: Boolean
        get() = cachedAvailability?.status == WkWebViewWasmAvailability.Status.UNAVAILABLE_LOCKDOWN_MODE &&
            policy.allowInterpreterFallback

    var activeTierReason: String = "Remote WebAssembly availability probe pending"
        private set

    val activeModuleCount: Int
        get() = modulesByKey.size

    init {
        require(initialMemoryPages >= 1) { "initialMemoryPages must be >= 1 (was $initialMemoryPages)" }
        require(maxMemoryPages >= initialMemoryPages) {
            "maxMemoryPages ($maxMemoryPages) must be >= initialMemoryPages ($initialMemoryPages)"
        }
        require(maxProcessRestartsInWindow >= 0) {
            "maxProcessRestartsInWindow must be >= 0 (was $maxProcessRestartsInWindow)"
        }
        transport.setProcessTerminatedListener {
            handleProcessTerminated()
        }
        transport.setSyscallHandler(object : WasmHostSyscallHandler {
            override suspend fun handle(request: WasmHostSyscallRequest): WasmHostSyscallReply =
                dispatchSyscall(request)
        })
    }

    private suspend fun dispatchSyscall(req: WasmHostSyscallRequest): WasmHostSyscallReply {
        val hooks = hooksByModuleKey[req.moduleId]
            ?: return WasmHostSyscallReply(
                errorType = "DynamoCapabilityDeniedException",
                errorMessage = "No hooks registered for module '${req.moduleId}'"
            )
        return try {
            if (!req.isArena) {
                val res = hooks.hostSyscall(req.target, req.args.toTypedArray())
                WasmHostSyscallReply(value = res)
            } else {
                val reqBytes = if (req.reqLength > 0) {
                    transport.downloadArenaSlice(req.moduleId, req.reqOffset, req.reqLength)
                } else {
                    ByteArray(0)
                }
                val arenaSize = maxOf(req.reqOffset + req.reqLength, req.respOffset + req.respCapacity, 64)
                val arena = DynamoLinearArena(arenaSize)
                try {
                    if (reqBytes.isNotEmpty()) {
                        WasmArenaDirtyTracker.writeArenaRange(arena, req.reqOffset, reqBytes)
                    }
                    val respLen = hooks.hostSyscallArena(
                        req.target,
                        req.capId,
                        req.opId,
                        arena,
                        req.reqOffset,
                        req.reqLength,
                        req.respOffset,
                        req.respCapacity
                    )
                    val respBytes = if (respLen > 0) {
                        WasmArenaDirtyTracker.readArenaRange(arena, req.respOffset, respLen)
                    } else {
                        ByteArray(0)
                    }
                    WasmHostSyscallReply(replyLength = respLen, replyBytes = respBytes)
                } finally {
                    arena.close()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            WasmHostSyscallReply(
                errorType = t::class.simpleName ?: "DynamoException",
                errorMessage = t.message
            )
        }
    }

    suspend fun probeAvailability(): WkWebViewWasmAvailability {
        checkOpen()
        cachedAvailability?.let { return it }
        val probed = transport.probeAvailability()
        cachedAvailability = probed
        updateTierReasonFromAvailability(probed)
        return probed
    }

    suspend fun compileModuleAsync(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks = DynamoDefaultRuntimeHooks(),
        moduleKey: String = module.name
    ): RemoteWasmCompiledModule {
        checkOpen()
        validatePolicy()
        evictModuleAsync(moduleKey)

        val artifact = compiler.compileModule(module)

        if (policy.forceTier == DynamoExecutionTier.INTERPRETER) {
            activeTierReason = "Policy forced Tier 0 interpreter execution"
            val interpMod = createInterpreterModule(artifact.module, hooks)
            return registerCompiledModule(moduleKey, artifact, hooks, interpMod)
        }

        if (crashLoopDegraded) {
            if (policy.allowInterpreterFallback) {
                val interpMod = createInterpreterModule(artifact.module, hooks)
                return registerCompiledModule(moduleKey, artifact, hooks, interpMod)
            }
            throw crashLoopFailure ?: DynamoException(
                this,
                "Remote WebAssembly engine degraded after crash-loop and allowInterpreterFallback=false"
            )
        }

        val avail = probeAvailability()
        if (!avail.isAvailable) {
            if (policy.allowInterpreterFallback) {
                val interpMod = createInterpreterModule(artifact.module, hooks)
                return registerCompiledModule(moduleKey, artifact, hooks, interpMod)
            }
            throw DynamoException(
                avail,
                "Remote WebAssembly JIT unavailable (${avail.status}: ${avail.detail}) and allowInterpreterFallback=false"
            )
        }

        transport.instantiateModule(
            moduleId = moduleKey,
            artifact = artifact,
            initialMemoryPages = initialMemoryPages,
            maxMemoryPages = maxMemoryPages
        )
        return registerCompiledModule(moduleKey, artifact, hooks, initialInterpreterModule = null)
    }

    fun evictModule(key: String): Boolean {
        val mod = modulesByKey.remove(key) ?: return false
        hooksByModuleKey.remove(key)
        removeSourceKey(mod.declaration.sourceFile, key)
        mod.close()
        return true
    }

    suspend fun evictModuleAsync(key: String): Boolean {
        val mod = modulesByKey.remove(key) ?: return false
        hooksByModuleKey.remove(key)
        removeSourceKey(mod.declaration.sourceFile, key)
        mod.closeAsync()
        return true
    }

    fun invalidateFile(sourceFile: String): Int {
        val keys = keysBySourceFile.remove(sourceFile)?.toList() ?: return 0
        var count = 0
        for (k in keys) {
            if (evictModule(k)) count++
        }
        return count
    }

    suspend fun invalidateFileAsync(sourceFile: String): Int {
        val keys = keysBySourceFile.remove(sourceFile)?.toList() ?: return 0
        var count = 0
        for (k in keys) {
            if (evictModuleAsync(k)) count++
        }
        return count
    }

    suspend fun closeAsync() {
        if (isClosed) return
        isClosed = true
        transport.setProcessTerminatedListener(null)
        transport.setSyscallHandler(null)
        val snapshot = modulesByKey.values.toList()
        modulesByKey.clear()
        hooksByModuleKey.clear()
        keysBySourceFile.clear()
        for (mod in snapshot) {
            mod.closeAsync()
        }
        engineScope.cancel()
        transport.close()
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        transport.setProcessTerminatedListener(null)
        transport.setSyscallHandler(null)
        val snapshot = modulesByKey.values.toList()
        modulesByKey.clear()
        hooksByModuleKey.clear()
        keysBySourceFile.clear()
        for (mod in snapshot) {
            mod.close()
        }
        engineScope.cancel()
        transport.close()
    }

    internal fun createInterpreterModule(
        module: DynamoModule,
        hooks: DynamoRuntimeHooks
    ): DynamoInterpretedModule =
        DynamoInterpreter(
            hooks = hooks,
            tieringPolicy = policy,
            stats = stats,
            optimizationLevel = optimizationLevel,
            intrinsicRegistry = intrinsicRegistry,
            customPasses = customPasses
        ).compileModule(module)

    private fun handleProcessTerminated() {
        if (isClosed) return
        processTerminationCount++
        terminationMarks.removeAll { it.elapsedNow() > CRASH_WINDOW_DURATION }
        terminationMarks.add(TimeSource.Monotonic.markNow())

        val snapshot = modulesByKey.values.toList()
        if (terminationMarks.size > maxProcessRestartsInWindow) {
            crashLoopDegraded = true
            cachedAvailability = WkWebViewWasmAvailability(
                status = WkWebViewWasmAvailability.Status.UNAVAILABLE_WEBCONTENT_FAILED,
                supportsSimd = false,
                supportsWorker = false,
                detail = "WebContent process terminated ${terminationMarks.size} times within 10s"
            )
            if (policy.allowInterpreterFallback) {
                activeTierReason =
                    "WebContent process crash-loop (> $maxProcessRestartsInWindow restarts in 10s); degraded to Tier 0 interpreter fallback"
                for (mod in snapshot) {
                    mod.degradeToInterpreter()
                }
            } else {
                val failure = DynamoException(
                    cachedAvailability,
                    "WebContent process crash-loop (> $maxProcessRestartsInWindow restarts in 10s) with allowInterpreterFallback=false"
                )
                crashLoopFailure = failure
                activeTierReason =
                    "WebContent process crash-loop (> $maxProcessRestartsInWindow restarts in 10s); remote modules failed"
                for (mod in snapshot) {
                    mod.markRemoteFailed(failure)
                }
            }
            return
        }

        for (mod in snapshot) {
            mod.markNeedsRecovery()
        }
        engineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            for (mod in snapshot) {
                if (!mod.isClosed && !mod.isInterpreterFallback) {
                    try {
                        mod.recoverIfNeeded()
                    } catch (t: Throwable) {
                        if (policy.allowInterpreterFallback) {
                            mod.degradeToInterpreter()
                        } else {
                            mod.markRemoteFailed(
                                t as? DynamoException ?: DynamoException(t, "WebContent recovery failed: ${t.message}", t)
                            )
                        }
                    }
                }
            }
        }
    }

    private fun registerCompiledModule(
        moduleKey: String,
        artifact: WasmModuleArtifact,
        hooks: DynamoRuntimeHooks,
        initialInterpreterModule: DynamoInterpretedModule?
    ): RemoteWasmCompiledModule {
        val compiled = RemoteWasmCompiledModule(
            declaration = artifact.module,
            moduleKey = moduleKey,
            artifact = artifact,
            engine = this,
            hooks = hooks,
            initialInterpreterModule = initialInterpreterModule,
            onCloseCallback = { closedMod ->
                if (modulesByKey[moduleKey] === closedMod) {
                    modulesByKey.remove(moduleKey)
                    hooksByModuleKey.remove(moduleKey)
                    removeSourceKey(closedMod.declaration.sourceFile, moduleKey)
                }
            }
        )
        modulesByKey[moduleKey] = compiled
        hooksByModuleKey[moduleKey] = hooks
        keysBySourceFile.getOrPut(artifact.module.sourceFile) { LinkedHashSet() }.add(moduleKey)
        return compiled
    }

    private fun removeSourceKey(sourceFile: String, key: String) {
        keysBySourceFile[sourceFile]?.let { set ->
            set.remove(key)
            if (set.isEmpty()) keysBySourceFile.remove(sourceFile)
        }
    }

    private fun updateTierReasonFromAvailability(avail: WkWebViewWasmAvailability) {
        activeTierReason = when (avail.status) {
            WkWebViewWasmAvailability.Status.AVAILABLE ->
                "WKWebView WebAssembly JIT active (simd=${avail.supportsSimd}, worker=${avail.supportsWorker})"
            WkWebViewWasmAvailability.Status.UNAVAILABLE_LOCKDOWN_MODE ->
                if (policy.allowInterpreterFallback) {
                    "Apple Lockdown Mode disabled WebAssembly JIT (${avail.detail}); using Tier 0 interpreter fallback"
                } else {
                    "Apple Lockdown Mode disabled WebAssembly JIT (${avail.detail}); interpreter fallback disabled"
                }
            WkWebViewWasmAvailability.Status.UNAVAILABLE_WEBCONTENT_FAILED ->
                if (policy.allowInterpreterFallback) {
                    "WKWebView WebContent failed (${avail.detail}); using Tier 0 interpreter fallback"
                } else {
                    "WKWebView WebContent failed (${avail.detail}); interpreter fallback disabled"
                }
        }
    }

    private fun checkOpen() {
        if (isClosed) {
            throw DynamoException(this, "RemoteWasmDynamoEngine has been closed")
        }
    }

    private fun validatePolicy() {
        val forced = policy.forceTier
        if (forced != null && forced != DynamoExecutionTier.WASM_JIT && forced != DynamoExecutionTier.INTERPRETER) {
            throw DynamoException(
                forced,
                "RemoteWasmDynamoEngine only supports WASM_JIT or INTERPRETER tiers (requested $forced)"
            )
        }
    }

    private companion object {
        private val CRASH_WINDOW_DURATION = 10.seconds
    }
}
