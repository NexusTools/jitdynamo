package com.nexustools.jitdynamo.native

import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoCompiledModule
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoNumericKernel
import kotlinx.cinterop.Arena
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.set

/**
 * Compiled module handle managing tiered / Native JIT [NativeCompiledFunction]s,
 * module-scoped [NativeCodeSlab] W^X memory, direct native-to-native call tables,
 * class hierarchy tables, and condvar-drained resource teardown.
 */
@OptIn(ExperimentalForeignApi::class)
class NativeCompiledModule internal constructor(
    override val declaration: DynamoModule,
    val moduleKey: String,
    val generation: Long,
    private val compiledFunctionsById: MutableMap<String, NativeCompiledFunction>,
    private val compiledFunctionsByName: MutableMap<String, NativeCompiledFunction>,
    private val topLevelInitFn: NativeCompiledFunction?,
    private val allOwnedFunctions: MutableList<NativeCompiledFunction>,
    private val defaultTier: DynamoExecutionTier,
    private val directCallTable: CArrayPointer<LongVar>,
    private val directCallTableSlotCount: Int,
    private val directCallTableArena: Arena,
    internal val codeSlab: NativeCodeSlab,
    private val classHierarchyTable: NativeClassHierarchyTable,
    private val functionLookup: MutableMap<String, DynamoCompiledFunction>,
    private val onCloseCallback: ((NativeCompiledModule, List<NativeCompiledFunction>) -> Unit)? = null
) : DynamoCompiledModule, AutoCloseable {

    private val drainGuard = NativeCallDrainGuard()

    val isClosed: Boolean
        get() = drainGuard.isClosed

    override val tier: DynamoExecutionTier
        get() = if (drainGuard.isClosed) {
            defaultTier
        } else if (allOwnedFunctions.any { it.tier == DynamoExecutionTier.NATIVE_JIT }) {
            DynamoExecutionTier.NATIVE_JIT
        } else {
            defaultTier
        }

    override val functions: Map<String, DynamoCompiledFunction>
        get() = compiledFunctionsById

    override fun getFunction(idOrName: String): DynamoCompiledFunction? =
        compiledFunctionsById[idOrName] ?: compiledFunctionsByName[idOrName]

    override fun invokeFunction(idOrName: String, args: Array<Any?>, receiver: Any?): Any? {
        enterCallFrame()
        return try {
            val fn = getFunction(idOrName)
                ?: throw IllegalArgumentException("Function '$idOrName' not found in module '${declaration.name}'")
            fn.invoke(args, receiver)
        } finally {
            exitCallFrame()
        }
    }

    override fun executeTopLevelInit(): Any? {
        enterCallFrame()
        return try {
            topLevelInitFn?.invoke(emptyArray(), null) ?: Unit
        } finally {
            exitCallFrame()
        }
    }

    override fun resolveNumericKernel(idOrName: String): DynamoNumericKernel? {
        val fn = compiledFunctionsById[idOrName] ?: compiledFunctionsByName[idOrName] ?: return null
        val firstType = fn.declaration.params.firstOrNull()?.type
        val passArenaParam = firstType != null && !firstType.isPrimitiveNumeric() && firstType != DynamoType.Str
        return object : DynamoNumericKernel {
            override val name: String = fn.declaration.name

            override fun invokeArena(arena: DynamoLinearArena, iArg0: Int, iArg1: Int, fArg0: Double): Int =
                fn.executeNumericKernel(arena, iArg0, iArg1, fArg0, passArenaParam)
        }
    }

    internal fun enterCallFrame() {
        drainGuard.enterFrame("NativeCompiledModule '${declaration.name}' has been closed")
    }

    internal fun exitCallFrame() {
        drainGuard.exitFrame(::reclaimResources)
    }

    internal fun isActiveOnCurrentThread(): Boolean =
        drainGuard.isActiveOnCurrentThread

    internal fun ownedFunctionsSnapshot(): List<NativeCompiledFunction> =
        allOwnedFunctions.toList()

    internal fun registerDynamicFunction(fn: NativeCompiledFunction) {
        allOwnedFunctions.add(fn)
        compiledFunctionsById[fn.declaration.id] = fn
        if (fn.declaration.name !in compiledFunctionsByName) {
            compiledFunctionsByName[fn.declaration.name] = fn
        }
    }

    override fun close() {
        drainGuard.close(
            onBeforeWait = {
                val totalSlots = directCallTableSlotCount * NativeFrameLayout.DIRECT_CALL_ENTRY_STRIDE_SLOTS
                for (i in 0 until totalSlots) {
                    directCallTable[i] = 0L
                }
                for (fn in allOwnedFunctions) {
                    fn.markClosedFromModule()
                }
            },
            onReclaim = ::reclaimResources
        )
    }

    private fun reclaimResources() {
        val closedSnapshot = allOwnedFunctions.toList()
        onCloseCallback?.invoke(this, closedSnapshot)
        for (fn in closedSnapshot) {
            fn.reclaimFromModule()
        }
        allOwnedFunctions.clear()
        compiledFunctionsById.clear()
        compiledFunctionsByName.clear()
        functionLookup.clear()
        classHierarchyTable.clear()
        codeSlab.close()
        directCallTableArena.clear()
    }
}
