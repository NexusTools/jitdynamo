package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.spi.DynamoCompiledFunction
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks

/**
 * Tier 0 interpreted handle for a [DynamoFunctionDecl], retaining per-site [DynamoPolymorphicIC] slots,
 * pooled execution frames, per-function constant-pool caches, and invocation/loop-back-edge hotness counters.
 */
class DynamoInterpretedFunction internal constructor(
    override val declaration: DynamoFunctionDecl,
    private val interpreter: DynamoInterpreter,
    private val functionLookup: Map<String, DynamoInterpretedFunction>,
    internal val sourceDeclaration: DynamoFunctionDecl = declaration
) : DynamoCompiledFunction {
    override val tier: DynamoExecutionTier = DynamoExecutionTier.INTERPRETER

    override var invocationCount: Long = 0L
        private set

    override var backEdgeCount: Long = 0L
        private set

    override val icSlots: List<DynamoPolymorphicIC> =
        declaration.icSlotNames.map { DynamoPolymorphicIC(it) }

    private var promotionNotified: Boolean = false
    private var regexCache: Array<Any?>? = null
    private var formatTemplateCache: Array<Any?>? = null
    private var precompiledArtifactCache: Array<Any?>? = null
    private val framePool = ArrayList<DynamoExecutionFrame>(4)

    internal val captureSlotBySymbolIndex: IntArray = run {
        val symbols = declaration.constantPool.symbols
        val captureNames = declaration.captureNames
        if (symbols.isEmpty() || captureNames.isEmpty()) {
            IntArray(0)
        } else {
            val nameToIdx = HashMap<String, Int>(captureNames.size * 2)
            for (i in captureNames.indices) {
                val name = captureNames[i]
                if (!nameToIdx.containsKey(name)) {
                    nameToIdx[name] = i
                }
            }
            IntArray(symbols.size) { symIdx -> nameToIdx[symbols[symIdx]] ?: -1 }
        }
    }

    internal val sortedTryRegions: List<DynamoTryRegion> =
        declaration.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }

    internal val hasFinallyRegions: Boolean =
        declaration.tryRegions.any { it.finallyBlock >= 0 }

    internal val nestedLookup: Map<String, DynamoFunctionDecl> = buildMap {
        for (nested in declaration.nestedFunctions) {
            put(nested.id, nested)
            put(nested.name, nested)
        }
    }

    internal val pooledFrameCount: Int
        get() = framePool.size

    override fun invoke(args: Array<Any?>, receiver: Any?): Any? =
        invokeWithCaptures(args, receiver, emptyArray())

    fun invokeWithCaptures(args: Array<Any?>, receiver: Any?, captures: Array<Any?>): Any? {
        invocationCount++
        interpreter.stats.recordInvocation(DynamoExecutionTier.INTERPRETER)
        checkInvocationPromotion()
        return interpreter.executeCompiled(this, args, receiver, captures, functionLookup)
    }

    internal fun rentFrame(
        args: Array<Any?>,
        receiver: Any?,
        captures: Array<Any?>
    ): DynamoExecutionFrame {
        val pooled = if (framePool.isNotEmpty()) framePool.removeAt(framePool.lastIndex) else null
        return if (pooled != null) {
            pooled.resetForCall(args, receiver, captures)
            pooled
        } else {
            DynamoExecutionFrame(
                fn = declaration,
                args = args,
                receiver = receiver,
                captures = captures,
                hooks = interpreter.hooks,
                stats = interpreter.stats,
                icSlots = icSlots,
                interpreter = interpreter,
                functionLookup = functionLookup,
                interpretedFunction = this
            )
        }
    }

    internal fun returnFrame(frame: DynamoExecutionFrame) {
        if (framePool.size < MAX_POOLED_FRAMES) {
            frame.clearReferences()
            framePool.add(frame)
        }
    }

    internal fun resolveRegex(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val descriptors = declaration.constantPool.regexDescriptors
        val cache = regexCache ?: arrayOfNulls<Any?>(descriptors.size).also { regexCache = it }
        val existing = cache[constIndex]
        if (existing != null) return existing
        val resolved = hooks.resolvePrecompiledRegex(descriptors[constIndex])
        cache[constIndex] = resolved
        return resolved
    }

    internal fun resolveFormatTemplate(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val descriptors = declaration.constantPool.formatTemplates
        val cache = formatTemplateCache ?: arrayOfNulls<Any?>(descriptors.size).also { formatTemplateCache = it }
        val existing = cache[constIndex]
        if (existing != null) return existing
        val resolved = hooks.resolveFormatTemplate(descriptors[constIndex])
        cache[constIndex] = resolved
        return resolved
    }

    internal fun resolvePrecompiledArtifact(constIndex: Int, hooks: DynamoRuntimeHooks): Any {
        val descriptors = declaration.constantPool.precompiledArtifacts
        val cache = precompiledArtifactCache ?: arrayOfNulls<Any?>(descriptors.size).also {
            precompiledArtifactCache = it
        }
        val existing = cache[constIndex]
        if (existing != null) return existing
        val resolved = hooks.resolvePrecompiledArtifact(descriptors[constIndex])
        cache[constIndex] = resolved
        return resolved
    }

    internal fun recordBackEdge() {
        backEdgeCount++
        interpreter.stats.loopBackEdges++
        val threshold = interpreter.tieringPolicy.loopBackEdgeThreshold
        if (!promotionNotified && threshold >= 0 && backEdgeCount >= threshold) {
            promotionNotified = true
            interpreter.notifyPromotion(declaration)
        }
    }

    private fun checkInvocationPromotion() {
        val threshold = interpreter.tieringPolicy.invocationThreshold
        if (!promotionNotified && threshold >= 0 && invocationCount >= threshold) {
            promotionNotified = true
            interpreter.notifyPromotion(declaration)
        }
    }

    companion object {
        private const val MAX_POOLED_FRAMES = 8
    }
}
