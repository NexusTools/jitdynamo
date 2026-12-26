package com.nexustools.jitdynamo.wasm

import com.nexustools.jitdynamo.interpreter.DynamoInterpretedModule
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Compiled module handle managed by [RemoteWasmDynamoEngine] that executes numeric kernels inside
 * a remote WebAssembly host (e.g., iOS `WKWebView`) and transparently supports Tier 0 interpreter
 * fallback when Lockdown Mode or WebContent crash-loop degradation occurs.
 */
class RemoteWasmCompiledModule internal constructor(
    override val declaration: DynamoModule,
    val moduleKey: String,
    val artifact: WasmModuleArtifact,
    private val engine: RemoteWasmDynamoEngine,
    private val hooks: DynamoRuntimeHooks,
    initialInterpreterModule: DynamoInterpretedModule?,
    private val onCloseCallback: ((RemoteWasmCompiledModule) -> Unit)? = null
) : DynamoCompiledModule, AutoCloseable {
    private class RemoteFunctionStub(
        override val declaration: DynamoFunctionDecl,
        private val owner: RemoteWasmCompiledModule
    ) : DynamoCompiledFunction {
        override val tier: DynamoExecutionTier
            get() = owner.tier

        override val invocationCount: Long
            get() = 0L

        override val backEdgeCount: Long
            get() = 0L

        override val icSlots: List<DynamoPolymorphicIC> =
            declaration.icSlotNames.map { DynamoPolymorphicIC(it) }

        override fun invoke(args: Array<Any?>, receiver: Any?): Any? {
            owner.checkOpenAndHealthy()
            val interp = owner.interpreterModuleOrNull()
            if (interp != null) {
                return interp.invokeFunction(declaration.id, args, receiver)
            }
            throw DynamoException(
                this,
                "RemoteWasmCompiledModule '${owner.declaration.name}' executes on remote WASM_JIT tier; " +
                    "resolve numeric kernels via resolveRemoteKernel() and invokeArenaAsync() / invokeArenaBatchAsync()"
            )
        }
    }

    internal val transport: WasmHostTransport
        get() = engine.transport

    internal val stats: DynamoExecutionStats
        get() = engine.stats

    private var interpreterModule: DynamoInterpretedModule? = initialInterpreterModule
    private var remoteFailureCause: Throwable? = null
    private var needsRecovery: Boolean = false
    private val recoveryMutex = Mutex()

    private var cachedArenaSnapshot: ByteArray? = null
    private var cachedArenaByteLength: Int = 0
    private var syncedArenaRef: DynamoLinearArena? = null
    private var syncedArenaLength: Int = -1

    private val remoteFunctionStubsById: Map<String, DynamoCompiledFunction> = buildMap {
        for (meta in artifact.functions) {
            put(meta.id, RemoteFunctionStub(meta.declaration, this@RemoteWasmCompiledModule))
        }
    }
    private val remoteFunctionStubsByName: Map<String, DynamoCompiledFunction> = buildMap {
        for (meta in artifact.functions) {
            if (meta.name !in this) {
                put(meta.name, remoteFunctionStubsById.getValue(meta.id))
            }
        }
    }

    var isClosed: Boolean = false
        private set

    var recoveryCount: Int = 0
        private set

    val isInterpreterFallback: Boolean
        get() = interpreterModule != null

    override val tier: DynamoExecutionTier
        get() = if (interpreterModule != null) DynamoExecutionTier.INTERPRETER else DynamoExecutionTier.WASM_JIT

    override val functions: Map<String, DynamoCompiledFunction>
        get() = interpreterModule?.functions ?: LinkedHashMap(remoteFunctionStubsById)

    override fun getFunction(idOrName: String): DynamoCompiledFunction? {
        if (isClosed) return null
        val interp = interpreterModule
        if (interp != null) {
            return interp.getFunction(idOrName)
        }
        return remoteFunctionStubsById[idOrName] ?: remoteFunctionStubsByName[idOrName]
    }

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        checkOpenAndHealthy()
        val interp = interpreterModule
        if (interp != null) {
            return interp.invokeFunction(idOrName, args, receiver)
        }
        throw DynamoException(
            this,
            "RemoteWasmCompiledModule '${declaration.name}' cannot invoke '$idOrName' synchronously on " +
                "remote WASM_JIT tier; use resolveRemoteKernel('$idOrName')?.invokeArenaAsync(...)"
        )
    }

    override fun executeTopLevelInit(): Any? {
        checkOpenAndHealthy()
        val interp = interpreterModule
        if (interp != null) {
            return interp.executeTopLevelInit()
        }
        if (declaration.topLevelInit == null) {
            return Unit
        }
        throw DynamoException(
            this,
            "RemoteWasmCompiledModule '${declaration.name}' cannot run topLevelInit synchronously on remote WASM_JIT tier"
        )
    }

    override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? =
        resolveRemoteKernel(idOrName)

    fun resolveRemoteKernel(idOrName: String): RemoteWasmNumericKernel? {
        if (isClosed) return null
        val meta = artifact.findFunction(idOrName) ?: return null
        return RemoteWasmNumericKernel(meta, this)
    }

    suspend fun invokeExportAsync(
        idOrName: String,
        args: List<Any?> = emptyList(),
        fuelLimit: Long = Long.MAX_VALUE
    ): Any? {
        checkOpenAndHealthy()
        val interp = interpreterModule
        if (interp != null) {
            return interp.invokeFunction(idOrName, args.toTypedArray(), null)
        }
        recoverIfNeeded()
        val meta = artifact.findFunction(idOrName)
            ?: throw DynamoException(
                this,
                "Function '$idOrName' not found in RemoteWasmCompiledModule '${declaration.name}'"
            )
        stats.recordInvocation(DynamoExecutionTier.WASM_JIT)
        return transport.invokeExportAsync(moduleKey, meta.exportName, args, fuelLimit)
    }

    suspend fun closeAsync() {
        val wasRemote = !isClosed && interpreterModule == null
        closeInternal()
        if (wasRemote) {
            transport.disposeModule(moduleKey)
        }
    }

    override fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        if (isClosed) return
        isClosed = true
        needsRecovery = false
        syncedArenaRef = null
        syncedArenaLength = -1
        cachedArenaSnapshot = null
        cachedArenaByteLength = 0
        interpreterModule?.close()
        interpreterModule = null
        onCloseCallback?.invoke(this)
    }

    internal fun interpreterModuleOrNull(): DynamoInterpretedModule? = interpreterModule

    internal fun checkOpenAndHealthy() {
        if (isClosed) {
            throw DynamoException(this, "RemoteWasmCompiledModule '${declaration.name}' has been closed")
        }
        remoteFailureCause?.let { throw it }
    }

    internal fun markNeedsRecovery() {
        if (!isClosed && interpreterModule == null && remoteFailureCause == null) {
            needsRecovery = true
        }
    }

    internal fun degradeToInterpreter() {
        if (isClosed || interpreterModule != null) return
        interpreterModule = engine.createInterpreterModule(declaration, hooks)
        needsRecovery = false
        remoteFailureCause = null
    }

    internal fun markRemoteFailed(cause: Throwable) {
        if (isClosed) return
        needsRecovery = false
        remoteFailureCause = cause
    }

    internal suspend fun recoverIfNeeded() {
        if (isClosed || interpreterModule != null || !needsRecovery) return
        recoveryMutex.withLock {
            if (isClosed || interpreterModule != null || !needsRecovery) return
            remoteFailureCause?.let { throw it }
            transport.instantiateModule(
                moduleId = moduleKey,
                artifact = artifact,
                initialMemoryPages = engine.initialMemoryPages,
                maxMemoryPages = engine.maxMemoryPages
            )
            val snap = cachedArenaSnapshot
            if (snap != null && snap.isNotEmpty()) {
                transport.uploadArenaSlice(moduleKey, 0, snap)
            }
            needsRecovery = false
            recoveryCount++
        }
    }

    internal fun needsInitialArenaSync(arena: DynamoLinearArena): Boolean =
        syncedArenaRef !== arena || syncedArenaLength != arena.byteLength

    internal fun markArenaSynced(arena: DynamoLinearArena) {
        syncedArenaRef = arena
        syncedArenaLength = arena.byteLength
    }

    internal fun recordFullSnapshot(fullBytes: ByteArray, arenaLength: Int) {
        cachedArenaSnapshot = fullBytes.copyOf()
        cachedArenaByteLength = arenaLength
    }

    internal fun recordUploadedSlices(arena: DynamoLinearArena, slices: List<WasmHostTransport.DirtySlice>) {
        val currentSnap = cachedArenaSnapshot
        if (currentSnap == null || cachedArenaByteLength != arena.byteLength) {
            recordFullSnapshot(WasmArenaDirtyTracker.readArenaRange(arena, 0, arena.byteLength), arena.byteLength)
            return
        }
        for (slice in slices) {
            applySliceToSnapshot(currentSnap, slice)
        }
    }

    internal fun recordOutputSlices(slices: List<WasmHostTransport.DirtySlice>) {
        if (slices.isEmpty()) return
        var snap = cachedArenaSnapshot
        var requiredLen = cachedArenaByteLength
        for (slice in slices) {
            val end = slice.byteOffset + slice.bytes.size
            if (end > requiredLen) requiredLen = end
        }
        if (snap == null || snap.size < requiredLen) {
            val grown = ByteArray(requiredLen)
            snap?.copyInto(grown)
            snap = grown
            cachedArenaSnapshot = snap
            cachedArenaByteLength = requiredLen
        }
        for (slice in slices) {
            applySliceToSnapshot(snap, slice)
        }
    }

    private fun applySliceToSnapshot(snapshot: ByteArray, slice: WasmHostTransport.DirtySlice) {
        val end = slice.byteOffset + slice.bytes.size
        if (end <= snapshot.size) {
            slice.bytes.copyInto(snapshot, destinationOffset = slice.byteOffset)
        }
    }
}
