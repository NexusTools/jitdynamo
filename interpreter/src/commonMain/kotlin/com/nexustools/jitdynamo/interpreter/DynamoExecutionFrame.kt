package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoValueCodec

private enum class FinallyAction {
    JUMP_TARGET,
    RETURN_VALUE,
    RETHROW_EXCEPTION
}

private class PendingFinally(
    val region: DynamoTryRegion,
    val action: FinallyAction,
    val targetBlock: Int = -1,
    val returnValue: Any? = null,
    val exceptionThrowable: Throwable? = null,
    val originBlock: Int = -1
)

/**
 * Per-invocation register-window execution frame holding unboxed `LongArray`/`DoubleArray`
 * and boxed `Array<Any?>` slots along with resumable instruction pointer state.
 */
internal class DynamoExecutionFrame(
    internal val fn: DynamoFunctionDecl,
    private var args: Array<Any?>,
    private var receiver: Any?,
    private var captures: Array<Any?>,
    private val hooks: DynamoRuntimeHooks,
    private val stats: DynamoExecutionStats,
    private val icSlots: List<DynamoPolymorphicIC>,
    internal val interpreter: DynamoInterpreter,
    private val functionLookup: Map<String, DynamoInterpretedFunction>,
    private val interpretedFunction: DynamoInterpretedFunction?
) {
    private val intRegs = LongArray(fn.registerCount)
    private val fpRegs = DoubleArray(fn.registerCount)
    private val objRegs = arrayOfNulls<Any?>(fn.registerCount)
    private val sortedTryRegions: List<DynamoTryRegion> =
        interpretedFunction?.sortedTryRegions ?: fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
    private val hasFinallyRegions: Boolean =
        interpretedFunction?.hasFinallyRegions ?: fn.tryRegions.any { it.finallyBlock >= 0 }

    private val nestedLookup: Map<String, DynamoFunctionDecl> =
        interpretedFunction?.nestedLookup ?: buildMap {
            for (nested in fn.nestedFunctions) {
                put(nested.id, nested)
                put(nested.name, nested)
            }
        }

    private var blockId: Int = 0
    private var ip: Int = 0
    private var loopBackEdgeBudgetCounter: Int = 0
    private var pendingException: Any? = null
    private var yieldResultReg: Int = -1
    private var finallyStack: ArrayList<PendingFinally>? = null
    private var completedFinallyRegions: HashSet<DynamoTryRegion>? = null
    private var localRegexCache: Array<Any?>? = null
    private var localFormatTemplateCache: Array<Any?>? = null
    private var localPrecompiledArtifactCache: Array<Any?>? = null

    var yieldedValue: Any? = null
        private set

    var returnValue: Any? = Unit
        private set

    var isDone: Boolean = false
        private set

    private var hasStarted: Boolean = false

    fun resetForCall(args: Array<Any?>, receiver: Any?, captures: Array<Any?>) {
        this.args = args
        this.receiver = receiver
        this.captures = captures
        intRegs.fill(0L)
        fpRegs.fill(0.0)
        objRegs.fill(null)
        blockId = 0
        ip = 0
        loopBackEdgeBudgetCounter = 0
        pendingException = null
        yieldResultReg = -1
        yieldedValue = null
        returnValue = Unit
        isDone = false
        hasStarted = false
        finallyStack?.clear()
        completedFinallyRegions?.clear()
    }

    fun clearReferences() {
        args = EMPTY_ARGS
        receiver = null
        captures = EMPTY_ARGS
        objRegs.fill(null)
        pendingException = null
        yieldedValue = null
        returnValue = Unit
        finallyStack?.clear()
        completedFinallyRegions?.clear()
    }

    fun runUntilYieldOrReturn(sentValue: Any? = null): Boolean {
        if (isDone) return false
        hasStarted = true
        if (yieldResultReg >= 0) {
            writeBoxed(yieldResultReg, sentValue)
            yieldResultReg = -1
        }

        val pool = fn.constantPool
        val blocks = fn.blocks

        while (true) {
            val block = blocks[blockId]
            val instr = block.instructions[ip]

            try {
                when (instr.opcode) {
                    DynamoOpcode.NOP -> ip++

                    DynamoOpcode.MOVE -> {
                        val dstType = fn.registerTypes[instr.dst]
                        val srcType = fn.registerTypes[instr.srcA]
                        when {
                            dstType.isIntegerLike() && srcType.isIntegerLike() -> {
                                writeI64(instr.dst, intRegs[instr.srcA])
                            }
                            dstType.isFloatingPoint() && srcType.isFloatingPoint() -> {
                                writeF64(instr.dst, fpRegs[instr.srcA])
                            }
                            else -> writeBoxed(instr.dst, readBoxed(instr.srcA))
                        }
                        ip++
                    }

                    DynamoOpcode.CONST_I32 -> {
                        val raw = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                        if (fn.registerTypes[instr.dst].isIntegerLike()) {
                            writeI64(instr.dst, raw.toLong())
                        } else {
                            writeBoxed(instr.dst, raw)
                        }
                        ip++
                    }

                    DynamoOpcode.CONST_I64 -> {
                        val raw = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                        writeI64(instr.dst, raw)
                        ip++
                    }

                    DynamoOpcode.CONST_F64 -> {
                        val raw = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                        writeF64(instr.dst, raw)
                        ip++
                    }

                    DynamoOpcode.CONST_BOOL -> {
                        writeBool(instr.dst, instr.immBool)
                        ip++
                    }

                    DynamoOpcode.CONST_STR -> {
                        writeBoxed(instr.dst, pool.strings[instr.constIndex])
                        ip++
                    }

                    DynamoOpcode.CONST_BYTES -> {
                        writeBoxed(instr.dst, pool.byteBlobs[instr.constIndex].copyOf())
                        ip++
                    }

                    DynamoOpcode.CONST_NULL -> {
                        writeBoxed(instr.dst, null)
                        ip++
                    }

                    DynamoOpcode.LOAD_PARAM -> {
                        val idx = instr.immLong.toInt()
                        val value = when {
                            idx in fn.params.indices -> if (idx < args.size) args[idx] else null
                            idx >= fn.params.size && (idx - fn.params.size) in captures.indices ->
                                captures[idx - fn.params.size]
                            idx in args.indices -> args[idx]
                            else -> null
                        }
                        writeBoxed(instr.dst, value)
                        ip++
                    }

                    DynamoOpcode.LOAD_THIS -> {
                        writeBoxed(instr.dst, receiver)
                        ip++
                    }

                    DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                        val resolved = interpretedFunction?.resolveRegex(instr.constIndex, hooks) ?: run {
                            val descriptors = pool.regexDescriptors
                            val cache = localRegexCache ?: arrayOfNulls<Any?>(descriptors.size).also {
                                localRegexCache = it
                            }
                            cache[instr.constIndex] ?: hooks.resolvePrecompiledRegex(descriptors[instr.constIndex]).also {
                                cache[instr.constIndex] = it
                            }
                        }
                        writeBoxed(instr.dst, resolved)
                        ip++
                    }

                    DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                        val resolved = interpretedFunction?.resolveFormatTemplate(instr.constIndex, hooks) ?: run {
                            val descriptors = pool.formatTemplates
                            val cache = localFormatTemplateCache ?: arrayOfNulls<Any?>(descriptors.size).also {
                                localFormatTemplateCache = it
                            }
                            cache[instr.constIndex] ?: hooks.resolveFormatTemplate(descriptors[instr.constIndex]).also {
                                cache[instr.constIndex] = it
                            }
                        }
                        writeBoxed(instr.dst, resolved)
                        ip++
                    }

                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                        val resolved = interpretedFunction?.resolvePrecompiledArtifact(instr.constIndex, hooks) ?: run {
                            val descriptors = pool.precompiledArtifacts
                            val cache = localPrecompiledArtifactCache ?: arrayOfNulls<Any?>(descriptors.size).also {
                                localPrecompiledArtifactCache = it
                            }
                            cache[instr.constIndex] ?: hooks.resolvePrecompiledArtifact(descriptors[instr.constIndex]).also {
                                cache[instr.constIndex] = it
                            }
                        }
                        writeBoxed(instr.dst, resolved)
                        ip++
                    }

                    DynamoOpcode.ADD_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) + readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.SUB_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) - readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.MUL_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) * readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.DIV_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) / readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.REM_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) % readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.NEG_I64 -> {
                        writeI64(instr.dst, -readI64(instr.srcA))
                        ip++
                    }

                    DynamoOpcode.AND_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) and readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.OR_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) or readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.XOR_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) xor readI64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.SHL_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) shl readI64(instr.srcB).toInt())
                        ip++
                    }

                    DynamoOpcode.SHR_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) shr readI64(instr.srcB).toInt())
                        ip++
                    }

                    DynamoOpcode.USHR_I64 -> {
                        writeI64(instr.dst, readI64(instr.srcA) ushr readI64(instr.srcB).toInt())
                        ip++
                    }

                    DynamoOpcode.CMP_I64 -> {
                        val res = evalCmpLong(readI64(instr.srcA), readI64(instr.srcB), instr.predicate)
                        writeBool(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.ADD_F64 -> {
                        writeF64(instr.dst, readF64(instr.srcA) + readF64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.SUB_F64 -> {
                        writeF64(instr.dst, readF64(instr.srcA) - readF64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.MUL_F64 -> {
                        writeF64(instr.dst, readF64(instr.srcA) * readF64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.DIV_F64 -> {
                        writeF64(instr.dst, readF64(instr.srcA) / readF64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.REM_F64 -> {
                        writeF64(instr.dst, readF64(instr.srcA) % readF64(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.NEG_F64 -> {
                        writeF64(instr.dst, -readF64(instr.srcA))
                        ip++
                    }

                    DynamoOpcode.CMP_F64 -> {
                        val res = evalCmpDouble(readF64(instr.srcA), readF64(instr.srcB), instr.predicate)
                        writeBool(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.CONV_I64_F64 -> {
                        writeF64(instr.dst, readI64(instr.srcA).toDouble())
                        ip++
                    }

                    DynamoOpcode.CONV_F64_I64 -> {
                        writeI64(instr.dst, readF64(instr.srcA).toLong())
                        ip++
                    }

                    DynamoOpcode.CONV_I32_I64,
                    DynamoOpcode.CONV_I64_I32 -> {
                        writeI64(instr.dst, readI64(instr.srcA).toInt().toLong())
                        ip++
                    }

                    DynamoOpcode.BOX -> {
                        val boxed = readBoxed(instr.srcA)
                        val coerced = if (instr.typeArg != null) {
                            DynamoValueCodec.coerceToType(boxed, instr.typeArg!!)
                        } else {
                            boxed
                        }
                        writeBoxed(instr.dst, coerced)
                        ip++
                    }

                    DynamoOpcode.UNBOX -> {
                        val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                        writeBoxed(instr.dst, DynamoValueCodec.coerceToType(readBoxed(instr.srcA), targetType))
                        ip++
                    }

                    DynamoOpcode.DYN_ADD,
                    DynamoOpcode.DYN_SUB,
                    DynamoOpcode.DYN_MUL,
                    DynamoOpcode.DYN_DIV,
                    DynamoOpcode.DYN_MOD,
                    DynamoOpcode.DYN_POW,
                    DynamoOpcode.DYN_BIT_AND,
                    DynamoOpcode.DYN_BIT_OR,
                    DynamoOpcode.DYN_BIT_XOR,
                    DynamoOpcode.DYN_SHL,
                    DynamoOpcode.DYN_SHR,
                    DynamoOpcode.DYN_USHR -> {
                        val res = hooks.dynamicBinary(instr.opcode, readBoxed(instr.srcA), readBoxed(instr.srcB))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DYN_CONCAT -> {
                        val res = hooks.dynamicConcat(readBoxed(instr.srcA), readBoxed(instr.srcB))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.STR_CONCAT_N -> {
                        val parts = readArgs(instr.argRegs)
                        val res = hooks.concatStrings(parts)
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DYN_EQ,
                    DynamoOpcode.DYN_NE,
                    DynamoOpcode.DYN_STRICT_EQ,
                    DynamoOpcode.DYN_STRICT_NE,
                    DynamoOpcode.DYN_LT,
                    DynamoOpcode.DYN_LE,
                    DynamoOpcode.DYN_GT,
                    DynamoOpcode.DYN_GE,
                    DynamoOpcode.DYN_SPACESHIP -> {
                        val res = hooks.dynamicCompare(instr.opcode, readBoxed(instr.srcA), readBoxed(instr.srcB))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DYN_NEG,
                    DynamoOpcode.DYN_POS,
                    DynamoOpcode.DYN_BIT_NOT,
                    DynamoOpcode.DYN_NOT -> {
                        val res = hooks.dynamicUnary(instr.opcode, readBoxed(instr.srcA))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DYN_TO_BOOL -> {
                        val res = hooks.isTruthy(readBoxed(instr.srcA))
                        writeBool(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DYN_TYPEOF -> {
                        writeBoxed(instr.dst, hooks.typeOf(readBoxed(instr.srcA)))
                        ip++
                    }

                    DynamoOpcode.DYN_INSTANCEOF -> {
                        val target = if (instr.srcB >= 0) readBoxed(instr.srcB) else null
                        val typeName = if (instr.symbolIndex >= 0) pool.symbols[instr.symbolIndex] else null
                        val res = hooks.instanceOf(readBoxed(instr.srcA), target, typeName)
                        writeBool(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DYN_CAST -> {
                        val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                        writeBoxed(instr.dst, hooks.cast(readBoxed(instr.srcA), targetType))
                        ip++
                    }

                    DynamoOpcode.NEW_OBJECT -> {
                        val className = if (instr.symbolIndex >= 0) pool.symbols[instr.symbolIndex] else null
                        writeBoxed(instr.dst, hooks.newObject(className))
                        ip++
                    }

                    DynamoOpcode.NEW_ARRAY -> {
                        val elements = readArgs(instr.argRegs)
                        writeBoxed(instr.dst, hooks.newArray(elements))
                        ip++
                    }

                    DynamoOpcode.NEW_INSTANCE -> {
                        val className = pool.symbols[instr.symbolIndex]
                        val callArgs = readArgs(instr.argRegs)
                        writeBoxed(instr.dst, hooks.newInstance(className, callArgs))
                        ip++
                    }

                    DynamoOpcode.CONSTRUCT -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val callee = readBoxed(instr.srcA)
                        val callArgs = readArgs(instr.argRegs)
                        writeBoxed(instr.dst, hooks.construct(callee, callArgs))
                        ip++
                    }

                    DynamoOpcode.GET_FIELD -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val res = hooks.getProperty(readBoxed(instr.srcA), pool.symbols[instr.symbolIndex])
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.SET_FIELD -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        hooks.setProperty(readBoxed(instr.srcA), pool.symbols[instr.symbolIndex], readBoxed(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.GET_PROP_IC -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val ic = icSlots[instr.icSlot]
                        val prevH = ic.hitCount
                        val prevM = ic.missCount
                        val res = ic.getProperty(readBoxed(instr.srcA), hooks)
                        stats.icHits += (ic.hitCount - prevH)
                        stats.icMisses += (ic.missCount - prevM)
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.SET_PROP_IC -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val ic = icSlots[instr.icSlot]
                        val prevH = ic.hitCount
                        val prevM = ic.missCount
                        ic.setProperty(readBoxed(instr.srcA), readBoxed(instr.srcB), hooks)
                        stats.icHits += (ic.hitCount - prevH)
                        stats.icMisses += (ic.missCount - prevM)
                        ip++
                    }

                    DynamoOpcode.GET_INDEX -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val res = hooks.getIndex(readBoxed(instr.srcA), readBoxed(instr.srcB))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.SET_INDEX -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        hooks.setIndex(readBoxed(instr.srcA), readBoxed(instr.srcB), readBoxed(instr.srcC))
                        ip++
                    }

                    DynamoOpcode.DELETE_PROP -> {
                        val res = hooks.deleteProperty(readBoxed(instr.srcA), pool.symbols[instr.symbolIndex])
                        if (instr.dst >= 0) writeBool(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.DELETE_INDEX -> {
                        val res = hooks.deleteIndex(readBoxed(instr.srcA), readBoxed(instr.srcB))
                        if (instr.dst >= 0) writeBool(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.GET_STATIC -> {
                        val res = hooks.getStatic(pool.symbols[instr.symbolIndex])
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.SET_STATIC -> {
                        hooks.setStatic(pool.symbols[instr.symbolIndex], readBoxed(instr.srcA))
                        ip++
                    }

                    DynamoOpcode.CALL_DIRECT -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val fnName = pool.symbols[instr.symbolIndex]
                        val callArgs = readArgs(instr.argRegs)
                        val targetFn = functionLookup[fnName] ?: interpreter.findCompiledFunction(fnName)
                        val res = if (targetFn != null) {
                            targetFn.invoke(callArgs, null)
                        } else {
                            hooks.callDirect(fnName, callArgs)
                        }
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.CALL_VIRTUAL -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val res = hooks.callMethod(readBoxed(instr.srcA), pool.symbols[instr.symbolIndex], readArgs(instr.argRegs))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.CALL_METHOD_IC -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val res = executeCallMethodIc(instr, pool.symbols[instr.symbolIndex])
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.CALL_DYNAMIC -> {
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        val callee = readBoxed(instr.srcA)
                        val callReceiver = if (instr.srcB >= 0) readBoxed(instr.srcB) else null
                        val res = hooks.callDynamic(callee, callReceiver, readArgs(instr.argRegs))
                        if (instr.dst >= 0) writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.MAKE_CLOSURE -> {
                        val fnId = pool.symbols[instr.symbolIndex]
                        val closureDecl = nestedLookup[fnId]
                            ?: functionLookup[fnId]?.declaration
                            ?: interpreter.findCompiledFunction(fnId)?.declaration
                            ?: throw IllegalStateException("Closure target function '$fnId' not found")
                        val closureCaptures = readArgs(instr.argRegs)
                        val executor: (Array<Any?>) -> Any? = { callArgs ->
                            interpreter.executeFunction(
                                fn = closureDecl,
                                args = callArgs,
                                receiver = null,
                                captures = closureCaptures,
                                functionLookup = functionLookup
                            )
                        }
                        val closureObj = hooks.createClosure(closureDecl, closureCaptures, executor)
                        writeBoxed(instr.dst, closureObj)
                        ip++
                    }

                    DynamoOpcode.ALLOC_CELL -> {
                        val initVal = if (instr.srcA >= 0) readBoxed(instr.srcA) else null
                        writeBoxed(instr.dst, hooks.allocCell(initVal))
                        ip++
                    }

                    DynamoOpcode.LOAD_CELL -> {
                        writeBoxed(instr.dst, hooks.loadCell(readBoxed(instr.srcA)))
                        ip++
                    }

                    DynamoOpcode.STORE_CELL -> {
                        hooks.storeCell(readBoxed(instr.srcA), readBoxed(instr.srcB))
                        ip++
                    }

                    DynamoOpcode.LOAD_ENV -> {
                        val name = pool.symbols[instr.symbolIndex]
                        val capIdx = resolveCaptureSlot(instr.symbolIndex, name)
                        val res = if (capIdx >= 0 && capIdx < captures.size) {
                            val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                            if (isByRef) hooks.loadCell(captures[capIdx]) else captures[capIdx]
                        } else {
                            hooks.loadEnv(name)
                        }
                        writeBoxed(instr.dst, res)
                        ip++
                    }

                    DynamoOpcode.STORE_ENV -> {
                        val name = pool.symbols[instr.symbolIndex]
                        val value = readBoxed(instr.srcA)
                        val capIdx = resolveCaptureSlot(instr.symbolIndex, name)
                        if (capIdx >= 0 && capIdx < captures.size) {
                            val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                            if (isByRef) {
                                hooks.storeCell(captures[capIdx], value)
                            } else {
                                captures[capIdx] = value
                            }
                        } else {
                            hooks.storeEnv(name, value)
                        }
                        ip++
                    }

                    DynamoOpcode.DEFINE_ENV -> {
                        hooks.defineEnv(pool.symbols[instr.symbolIndex], readBoxed(instr.srcA))
                        ip++
                    }

                    DynamoOpcode.JUMP -> {
                        if (performBranchTransition(instr.targetBlock)) return false
                    }

                    DynamoOpcode.BRANCH_IF_TRUE -> {
                        val cond = evalCondition(instr.srcA)
                        if (performBranchTransition(if (cond) instr.targetBlock else instr.falseBlock)) return false
                    }

                    DynamoOpcode.BRANCH_IF_FALSE -> {
                        val cond = evalCondition(instr.srcA)
                        if (performBranchTransition(if (!cond) instr.targetBlock else instr.falseBlock)) return false
                    }

                    DynamoOpcode.GUARD_TYPE -> {
                        val guardType = instr.typeArg
                            ?: throw IllegalStateException("GUARD_TYPE requires typeArg")
                        val matched = hooks.matchesGuardType(readBoxed(instr.srcA), guardType)
                        if (performBranchTransition(if (matched) instr.targetBlock else instr.falseBlock)) return false
                    }

                    DynamoOpcode.SWITCH_TABLE -> {
                        val key = readI64(instr.srcA)
                        var chosen = instr.targetBlock
                        for (i in instr.switchKeys.indices) {
                            if (instr.switchKeys[i] == key) {
                                chosen = instr.switchTargets[i]
                                break
                            }
                        }
                        if (performBranchTransition(chosen)) return false
                    }

                    DynamoOpcode.RETURN -> {
                        val retVal = readBoxed(instr.srcA)
                        if (performReturnWithFinally(retVal, isVoid = false)) {
                            return false
                        }
                    }

                    DynamoOpcode.RETURN_VOID -> {
                        if (performReturnWithFinally(Unit, isVoid = true)) {
                            return false
                        }
                    }

                    DynamoOpcode.THROW -> {
                        stats.exceptionsThrown++
                        val thrownPayload = readBoxed(instr.srcA)
                        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                        var searchFrom = blockId
                        if (hasFinallyRegions) {
                            val stack = finallyStack
                            if (stack != null && stack.isNotEmpty() && blockId == stack.last().region.finallyBlock) {
                                val pending = stack.removeAt(stack.lastIndex)
                                val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                                    completedFinallyRegions = it
                                }
                                completed.add(pending.region)
                                searchFrom = pending.originBlock
                            } else if (stack == null || stack.isEmpty()) {
                                completedFinallyRegions?.clear()
                            }
                        }
                        val throwable = hooks.toThrowable(thrownPayload)
                        if (!dispatchException(thrownPayload, throwable, searchFrom)) {
                            isDone = true
                            returnValue = Unit
                            throw attachStackTraceIfNeeded(throwable, instr.line)
                        }
                    }

                    DynamoOpcode.CATCH_EXCEPTION -> {
                        writeBoxed(instr.dst, pendingException)
                        pendingException = null
                        ip++
                    }

                    DynamoOpcode.YIELD -> {
                        yieldedValue = readBoxed(instr.srcA)
                        yieldResultReg = instr.dst
                        ip++
                        return true
                    }

                    DynamoOpcode.AWAIT -> {
                        val awaited = hooks.awaitValue(readBoxed(instr.srcA))
                        if (instr.dst >= 0) writeBoxed(instr.dst, awaited)
                        ip++
                    }
                }
            } catch (t: Throwable) {
                if (instr.opcode == DynamoOpcode.THROW) {
                    throw t
                }
                stats.exceptionsThrown++
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                var searchFrom = blockId
                if (hasFinallyRegions) {
                    val stack = finallyStack
                    if (stack != null && stack.isNotEmpty() && blockId == stack.last().region.finallyBlock) {
                        val pending = stack.removeAt(stack.lastIndex)
                        val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                            completedFinallyRegions = it
                        }
                        completed.add(pending.region)
                        searchFrom = pending.originBlock
                    } else if (stack == null || stack.isEmpty()) {
                        completedFinallyRegions?.clear()
                    }
                }
                val payload = hooks.wrapException(t)
                if (!dispatchException(payload, t, searchFrom)) {
                    isDone = true
                    returnValue = Unit
                    throw attachStackTraceIfNeeded(t, instr.line)
                }
            }
        }
    }

    fun resumeWithThrow(thrownPayload: Any?, throwable: Throwable): Boolean {
        if (isDone || !hasStarted) {
            isDone = true
            returnValue = Unit
            throw throwable
        }
        yieldResultReg = -1
        stats.exceptionsThrown++
        var searchFrom = blockId
        if (hasFinallyRegions) {
            val stack = finallyStack
            if (stack != null && stack.isNotEmpty() && blockId == stack.last().region.finallyBlock) {
                val pending = stack.removeAt(stack.lastIndex)
                val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                    completedFinallyRegions = it
                }
                completed.add(pending.region)
                searchFrom = pending.originBlock
            } else if (stack == null || stack.isEmpty()) {
                completedFinallyRegions?.clear()
            }
        }
        if (!dispatchException(thrownPayload, throwable, searchFrom)) {
            isDone = true
            returnValue = Unit
            throw throwable
        }
        return runUntilYieldOrReturn(null)
    }

    private fun performReturnWithFinally(retVal: Any?, isVoid: Boolean): Boolean {
        if (hasFinallyRegions) {
            val stack = finallyStack
            if (stack != null && stack.isNotEmpty() && blockId == stack.last().region.finallyBlock) {
                val pending = stack.removeAt(stack.lastIndex)
                val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                    completedFinallyRegions = it
                }
                completed.add(pending.region)
                if (isVoid) {
                    completePendingFinally(pending)
                    return isDone
                }
                // Explicit non-void RETURN inside finally overrides pending return/exception/jump
                val outer = findReturnFinallyRegion(pending.originBlock)
                if (outer != null) {
                    stack.add(
                        PendingFinally(
                            region = outer,
                            action = FinallyAction.RETURN_VALUE,
                            returnValue = retVal,
                            originBlock = pending.originBlock
                        )
                    )
                    blockId = outer.finallyBlock
                    ip = 0
                    return false
                }
                completedFinallyRegions?.clear()
                returnValue = retVal
                isDone = true
                return true
            }

            if (stack == null || stack.isEmpty()) {
                completedFinallyRegions?.clear()
            }
            val region = findReturnFinallyRegion(blockId)
            if (region != null) {
                val activeStack = stack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                val origin = if (blockId == region.catchBlock) region.tryStartBlock else blockId
                activeStack.add(
                    PendingFinally(
                        region = region,
                        action = FinallyAction.RETURN_VALUE,
                        returnValue = retVal,
                        originBlock = origin
                    )
                )
                blockId = region.finallyBlock
                ip = 0
                return false
            }
        }
        returnValue = retVal
        isDone = true
        return true
    }

    private fun performBranchTransition(nextBlock: Int): Boolean {
        if (hasFinallyRegions) {
            val stack = finallyStack
            if (stack != null && stack.isNotEmpty() && blockId == stack.last().region.finallyBlock) {
                val pending = stack.removeAt(stack.lastIndex)
                val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                    completedFinallyRegions = it
                }
                completed.add(pending.region)
                completePendingFinally(pending)
                return isDone
            }
            if (stack == null || stack.isEmpty()) {
                completedFinallyRegions?.clear()
            }
            val exitRegion = findExitingFinallyRegion(blockId, nextBlock)
            if (exitRegion != null) {
                val activeStack = stack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                val origin = if (blockId == exitRegion.catchBlock) exitRegion.tryStartBlock else blockId
                activeStack.add(
                    PendingFinally(
                        region = exitRegion,
                        action = FinallyAction.JUMP_TARGET,
                        targetBlock = nextBlock,
                        originBlock = origin
                    )
                )
                blockId = exitRegion.finallyBlock
                ip = 0
                return false
            }
        }
        transitionTo(nextBlock)
        return false
    }

    private fun completePendingFinally(pending: PendingFinally) {
        when (pending.action) {
            FinallyAction.JUMP_TARGET -> {
                val outer = findExitingFinallyRegion(pending.originBlock, pending.targetBlock)
                if (outer != null) {
                    val activeStack = finallyStack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                    activeStack.add(
                        PendingFinally(
                            region = outer,
                            action = FinallyAction.JUMP_TARGET,
                            targetBlock = pending.targetBlock,
                            originBlock = pending.originBlock
                        )
                    )
                    blockId = outer.finallyBlock
                    ip = 0
                } else {
                    completedFinallyRegions?.clear()
                    transitionTo(pending.targetBlock)
                }
            }
            FinallyAction.RETURN_VALUE -> {
                val outer = findReturnFinallyRegion(pending.originBlock)
                if (outer != null) {
                    val activeStack = finallyStack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                    activeStack.add(
                        PendingFinally(
                            region = outer,
                            action = FinallyAction.RETURN_VALUE,
                            returnValue = pending.returnValue,
                            originBlock = pending.originBlock
                        )
                    )
                    blockId = outer.finallyBlock
                    ip = 0
                } else {
                    completedFinallyRegions?.clear()
                    returnValue = pending.returnValue
                    isDone = true
                }
            }
            FinallyAction.RETHROW_EXCEPTION -> {
                val t = pending.exceptionThrowable!!
                val payload = hooks.wrapException(t)
                if (!dispatchException(payload, t, pending.originBlock)) {
                    completedFinallyRegions?.clear()
                    throw attachStackTraceIfNeeded(t, -1)
                }
            }
        }
    }

    private fun isCurrentlyExecutingFinally(region: DynamoTryRegion): Boolean {
        val stack = finallyStack ?: return false
        for (i in stack.indices) {
            if (stack[i].region === region) return true
        }
        return false
    }

    private fun findExitingFinallyRegion(fromBlock: Int, nextBlock: Int): DynamoTryRegion? {
        val completed = completedFinallyRegions
        for (region in sortedTryRegions) {
            if (region.finallyBlock < 0) continue
            if (completed != null && region in completed) continue
            if (isCurrentlyExecutingFinally(region)) continue
            val inTry = fromBlock in region.tryStartBlock..region.tryEndBlock
            val inCatch = fromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
            if (inTry) {
                if (nextBlock !in region.tryStartBlock..region.tryEndBlock &&
                    nextBlock != region.finallyBlock &&
                    nextBlock != region.catchBlock
                ) {
                    return region
                }
            } else if (inCatch) {
                if (nextBlock != region.finallyBlock && nextBlock != region.catchBlock) {
                    return region
                }
            }
        }
        return null
    }

    private fun findReturnFinallyRegion(fromBlock: Int): DynamoTryRegion? {
        val completed = completedFinallyRegions
        for (region in sortedTryRegions) {
            if (region.finallyBlock < 0) continue
            if (completed != null && region in completed) continue
            if (isCurrentlyExecutingFinally(region)) continue
            val inTry = fromBlock in region.tryStartBlock..region.tryEndBlock
            val inCatch = fromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
            if (inTry || inCatch) {
                return region
            }
        }
        return null
    }

    private fun blockHasCatchInstruction(targetBlockId: Int): Boolean {
        val instrs = fn.blocks[targetBlockId].instructions
        for (i in instrs.indices) {
            if (instrs[i].opcode == DynamoOpcode.CATCH_EXCEPTION) return true
        }
        return false
    }

    private fun attachStackTraceIfNeeded(t: Throwable, line: Int): Throwable {
        if (t is DynamoException && t.stackTraceLines.isEmpty()) {
            if (line >= 0) interpreter.stackTrace.updateTopLine(line)
            return t.withStackTrace(interpreter.stackTrace.snapshot())
        }
        return t
    }

    private fun executeCallMethodIc(instr: DynamoInstruction, methodName: String): Any? {
        val ic = icSlots[instr.icSlot]
        val receiverObj = readBoxed(instr.srcA)
        val callArgs = readArgs(instr.argRegs)

        if (receiverObj is DynamoShapeObject &&
            ic.state != DynamoPolymorphicIC.State.MEGAMORPHIC
        ) {
            val cachedSlot = ic.lookupSlot(receiverObj.dynamoShapeId)
            if (cachedSlot >= 0) {
                ic.hitCount++
                stats.icHits++
                val member = receiverObj.readDynamoSlot(cachedSlot)
                return if (member != null) {
                    hooks.callDynamic(member, receiverObj, callArgs)
                } else {
                    hooks.callMethod(receiverObj, methodName, callArgs)
                }
            }
            ic.missCount++
            stats.icMisses++
            val resolved = receiverObj.resolveDynamoSlot(methodName)
            if (resolved >= 0) {
                ic.recordShape(receiverObj.dynamoShapeId, resolved)
                val member = receiverObj.readDynamoSlot(resolved)
                if (member != null) {
                    return hooks.callDynamic(member, receiverObj, callArgs)
                }
            }
            return hooks.callMethod(receiverObj, methodName, callArgs)
        }

        ic.missCount++
        stats.icMisses++
        return hooks.callMethod(receiverObj, methodName, callArgs)
    }

    private fun dispatchException(payload: Any?, throwable: Throwable, searchFromBlock: Int): Boolean {
        val completed = completedFinallyRegions
        for (region in sortedTryRegions) {
            if (completed != null && region in completed) continue
            if (isCurrentlyExecutingFinally(region)) continue
            val inCatch = searchFromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
            if (inCatch && region.finallyBlock >= 0) {
                val activeStack = finallyStack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                activeStack.add(
                    PendingFinally(
                        region = region,
                        action = FinallyAction.RETHROW_EXCEPTION,
                        exceptionThrowable = throwable,
                        originBlock = region.tryStartBlock
                    )
                )
                blockId = region.finallyBlock
                ip = 0
                return true
            }
            if (searchFromBlock !in region.tryStartBlock..region.tryEndBlock) continue

            val isPureFinally = region.finallyBlock >= 0 &&
                region.catchBlock == region.finallyBlock &&
                !blockHasCatchInstruction(region.finallyBlock)

            if (!isPureFinally && hooks.matchesExceptionType(payload, region.catchTypeFqn)) {
                completedFinallyRegions?.clear()
                pendingException = payload
                if (region.catchReg >= 0) {
                    writeBoxed(region.catchReg, payload)
                }
                blockId = region.catchBlock
                ip = 0
                return true
            }
            if (region.finallyBlock >= 0) {
                val activeStack = finallyStack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                activeStack.add(
                    PendingFinally(
                        region = region,
                        action = FinallyAction.RETHROW_EXCEPTION,
                        exceptionThrowable = throwable,
                        originBlock = searchFromBlock
                    )
                )
                blockId = region.finallyBlock
                ip = 0
                return true
            }
        }
        return false
    }

    private fun transitionTo(nextBlock: Int) {
        if (nextBlock <= blockId) {
            interpretedFunction?.recordBackEdge() ?: run { stats.loopBackEdges++ }
            if ((++loopBackEdgeBudgetCounter and 0xFF) == 0) {
                hooks.onLoopBackEdge()
            }
        }
        blockId = nextBlock
        ip = 0
    }

    private fun evalCondition(reg: Int): Boolean {
        val type = fn.registerTypes[reg]
        return when {
            type.isIntegerLike() -> intRegs[reg] != 0L
            type.isFloatingPoint() -> fpRegs[reg] != 0.0 && !fpRegs[reg].isNaN()
            else -> hooks.isTruthy(objRegs[reg])
        }
    }

    private fun readArgs(argRegs: IntArray): Array<Any?> =
        if (argRegs.isEmpty()) emptyArray() else Array(argRegs.size) { i -> readBoxed(argRegs[i]) }

    private fun readI64(reg: Int): Long {
        val type = fn.registerTypes[reg]
        return when {
            type.isIntegerLike() -> intRegs[reg]
            type.isFloatingPoint() -> fpRegs[reg].toLong()
            else -> DynamoValueCodec.toLong(objRegs[reg])
        }
    }

    private fun writeI64(reg: Int, value: Long) {
        val type = fn.registerTypes[reg]
        val normalized = when (type) {
            DynamoType.Bool -> if (value != 0L) 1L else 0L
            DynamoType.I8 -> value.toByte().toLong()
            DynamoType.U8 -> value and 0xFFL
            DynamoType.I16 -> value.toShort().toLong()
            DynamoType.I32 -> value.toInt().toLong()
            DynamoType.I64 -> value
            DynamoType.Void,
            DynamoType.F32,
            DynamoType.F64,
            DynamoType.Str,
            DynamoType.Dynamic,
            is DynamoType.Ref,
            is DynamoType.GenericRef,
            is DynamoType.Union,
            is DynamoType.ArrayOf,
            is DynamoType.MapOf,
            is DynamoType.Tuple,
            is DynamoType.Nullable,
            is DynamoType.ByRef,
            is DynamoType.TypeVar,
            is DynamoType.FunctionType -> value
        }
        intRegs[reg] = normalized
        if (!type.isIntegerLike()) {
            when (type) {
                DynamoType.F32 -> {
                    val f = normalized.toFloat()
                    fpRegs[reg] = f.toDouble()
                    objRegs[reg] = f
                }
                DynamoType.F64 -> {
                    val d = normalized.toDouble()
                    fpRegs[reg] = d
                    objRegs[reg] = d
                }
                DynamoType.Void,
                DynamoType.Bool,
                DynamoType.I8,
                DynamoType.U8,
                DynamoType.I16,
                DynamoType.I32,
                DynamoType.I64,
                DynamoType.Str,
                DynamoType.Dynamic,
                is DynamoType.Ref,
                is DynamoType.GenericRef,
                is DynamoType.Union,
                is DynamoType.ArrayOf,
                is DynamoType.MapOf,
                is DynamoType.Tuple,
                is DynamoType.Nullable,
                is DynamoType.ByRef,
                is DynamoType.TypeVar,
                is DynamoType.FunctionType -> {
                    objRegs[reg] = normalized
                }
            }
        }
    }

    private fun writeBool(reg: Int, value: Boolean) {
        val type = fn.registerTypes[reg]
        when {
            type.isIntegerLike() -> intRegs[reg] = if (value) 1L else 0L
            type.isFloatingPoint() -> fpRegs[reg] = if (value) 1.0 else 0.0
            else -> objRegs[reg] = value
        }
    }

    private fun readF64(reg: Int): Double {
        val type = fn.registerTypes[reg]
        return when {
            type.isFloatingPoint() -> fpRegs[reg]
            type.isIntegerLike() -> intRegs[reg].toDouble()
            else -> DynamoValueCodec.toDouble(objRegs[reg])
        }
    }

    private fun writeF64(reg: Int, value: Double) {
        val type = fn.registerTypes[reg]
        val normalized = if (type == DynamoType.F32) value.toFloat().toDouble() else value
        fpRegs[reg] = normalized
        if (!type.isFloatingPoint()) {
            if (type.isIntegerLike()) {
                intRegs[reg] = normalized.toLong()
            } else {
                objRegs[reg] = normalized
            }
        }
    }

    private fun readBoxed(reg: Int): Any? = when (fn.registerTypes[reg]) {
        DynamoType.Bool -> intRegs[reg] != 0L
        DynamoType.I8 -> intRegs[reg].toByte()
        DynamoType.U8 -> intRegs[reg].toInt() and 0xFF
        DynamoType.I16 -> intRegs[reg].toShort()
        DynamoType.I32 -> intRegs[reg].toInt()
        DynamoType.I64 -> intRegs[reg]
        DynamoType.F32 -> fpRegs[reg].toFloat()
        DynamoType.F64 -> fpRegs[reg]
        DynamoType.Void,
        DynamoType.Str,
        DynamoType.Dynamic,
        is DynamoType.Ref,
        is DynamoType.GenericRef,
        is DynamoType.Union,
        is DynamoType.ArrayOf,
        is DynamoType.MapOf,
        is DynamoType.Tuple,
        is DynamoType.Nullable,
        is DynamoType.ByRef,
        is DynamoType.TypeVar,
        is DynamoType.FunctionType -> objRegs[reg]
    }

    private fun writeBoxed(reg: Int, value: Any?) {
        when (fn.registerTypes[reg]) {
            DynamoType.Bool -> intRegs[reg] = if (DynamoValueCodec.toBoolean(value)) 1L else 0L
            DynamoType.I8 -> intRegs[reg] = DynamoValueCodec.toLong(value).toByte().toLong()
            DynamoType.U8 -> intRegs[reg] = DynamoValueCodec.toLong(value) and 0xFFL
            DynamoType.I16 -> intRegs[reg] = DynamoValueCodec.toLong(value).toShort().toLong()
            DynamoType.I32 -> intRegs[reg] = DynamoValueCodec.toInt(value).toLong()
            DynamoType.I64 -> intRegs[reg] = DynamoValueCodec.toLong(value)
            DynamoType.F32 -> fpRegs[reg] = DynamoValueCodec.toDouble(value).toFloat().toDouble()
            DynamoType.F64 -> fpRegs[reg] = DynamoValueCodec.toDouble(value)
            DynamoType.Void,
            DynamoType.Str,
            DynamoType.Dynamic,
            is DynamoType.Ref,
            is DynamoType.GenericRef,
            is DynamoType.Union,
            is DynamoType.ArrayOf,
            is DynamoType.MapOf,
            is DynamoType.Tuple,
            is DynamoType.Nullable,
            is DynamoType.ByRef,
            is DynamoType.TypeVar,
            is DynamoType.FunctionType -> objRegs[reg] = value
        }
    }

    private fun evalCmpLong(a: Long, b: Long, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun evalCmpDouble(a: Double, b: Double, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun resolveCaptureSlot(symbolIndex: Int, name: String): Int {
        val capMap = interpretedFunction?.captureSlotBySymbolIndex
        return if (capMap != null) {
            if (symbolIndex in capMap.indices) capMap[symbolIndex] else -1
        } else {
            fn.captureNames.indexOf(name)
        }
    }

    companion object {
        private val EMPTY_ARGS = emptyArray<Any?>()
    }
}
