package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFma
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.ErfApproximation
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionStats
import com.nexustools.jitdynamo.spi.DynamoLinearArena
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoStackTraceSupport
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.math.truncate
import kotlin.math.withSign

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
 * Per-invocation register-window execution frame holding compact unboxed `LongArray`/`DoubleArray`
 * and boxed `Array<Any?>` slots over a pre-flattened instruction stream.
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
    private val interpretedFunction: DynamoInterpretedFunction?,
    private val layout: FlattenedFunctionLayout = interpretedFunction?.layout ?: FlattenedFunctionLayout.build(fn)
) {
    private val intRegs = if (layout.intRegCount == 0) EMPTY_LONG_ARRAY else LongArray(layout.intRegCount)
    private val fpRegs = if (layout.fpRegCount == 0) EMPTY_DOUBLE_ARRAY else DoubleArray(layout.fpRegCount)
    private val objRegs = if (layout.objRegCount == 0) EMPTY_OBJ_ARRAY else arrayOfNulls<Any?>(layout.objRegCount)
    private val regKinds = layout.regKinds
    private val regSlots = layout.regSlots
    private val flatInstructions = layout.flatInstructions
    private val blockStartPcs = layout.blockStartPcs
    private val instrBlockIds = layout.instrBlockIds
    private val switchTables = layout.switchTables
    private val sortedTryRegions: List<DynamoTryRegion> = layout.sortedTryRegions
    private val hasFinallyRegions: Boolean = layout.hasFinallyRegions
    private val nestedLookup: Map<String, DynamoFunctionDecl> = layout.nestedLookup

    private var pc: Int = 0
    private var loopBackEdgeBudgetCounter: Int = 0
    private var pendingException: Any? = null
    private var yieldResultReg: Int = -1
    private var finallyStack: ArrayList<PendingFinally>? = null
    private var completedFinallyRegions: HashSet<DynamoTryRegion>? = null
    private var localRegexCache: Array<Any?>? = null
    private var localFormatTemplateCache: Array<Any?>? = null
    private var localPrecompiledArtifactCache: Array<Any?>? = null
    private var propagateThrownDirectly: Boolean = false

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
        if (intRegs.isNotEmpty()) intRegs.fill(0L)
        if (fpRegs.isNotEmpty()) fpRegs.fill(0.0)
        if (objRegs.isNotEmpty()) objRegs.fill(null)
        pc = 0
        loopBackEdgeBudgetCounter = 0
        pendingException = null
        yieldResultReg = -1
        yieldedValue = null
        returnValue = Unit
        isDone = false
        hasStarted = false
        propagateThrownDirectly = false
        finallyStack?.clear()
        completedFinallyRegions?.clear()
    }

    fun clearReferences() {
        args = EMPTY_ARGS
        receiver = null
        captures = EMPTY_ARGS
        if (objRegs.isNotEmpty()) objRegs.fill(null)
        pendingException = null
        yieldedValue = null
        returnValue = Unit
        propagateThrownDirectly = false
        finallyStack?.clear()
        completedFinallyRegions?.clear()
    }

    private fun currentBlockId(): Int =
        if (pc in instrBlockIds.indices) instrBlockIds[pc] else 0

    fun runUntilYieldOrReturn(sentValue: Any? = null): Boolean {
        if (isDone) return false
        hasStarted = true
        if (yieldResultReg >= 0) {
            writeBoxed(yieldResultReg, sentValue)
            yieldResultReg = -1
        }
        if (flatInstructions.isEmpty()) {
            returnValue = Unit
            isDone = true
            return false
        }

        val pool = fn.constantPool
        val symbols = pool.symbols
        val directTargets = interpretedFunction?.directCallTargets()
        var currentInstr: DynamoInstruction? = null
        var activeArena: DynamoLinearArena? = interpreter.currentArena()
        var pendingBackEdges = 0L
        val backEdgeThreshold = interpreter.tieringPolicy.loopBackEdgeThreshold
        val regKinds = this.regKinds
        val regSlots = this.regSlots
        val intRegs = this.intRegs
        val fpRegs = this.fpRegs
        val blockStartPcs = this.blockStartPcs
        val instrBlockIds = this.instrBlockIds
        val flatInstructions = this.flatInstructions
        val hasFinallyRegions = this.hasFinallyRegions
        val interpretedFn = this.interpretedFunction

        fun flushBackEdges() {
            if (pendingBackEdges > 0L) {
                interpretedFn?.recordBackEdges(pendingBackEdges) ?: stats.recordLoopBackEdges(pendingBackEdges)
                pendingBackEdges = 0L
            }
        }

        while (true) {
            try {
                while (pc < flatInstructions.size) {
                    val instr = flatInstructions[pc]
                    currentInstr = instr

                    when (instr.opcode) {
                        DynamoOpcode.NOP -> pc++

                        DynamoOpcode.CONST_I32 -> {
                            val dst = instr.dst
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_I32) {
                                val raw = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                                intRegs[regSlots[dst]] = raw.toLong()
                                pc++
                            } else {
                                execDataAndLoad(instr, pool)
                            }
                        }

                        DynamoOpcode.CONST_F64 -> {
                            val dst = instr.dst
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64) {
                                fpRegs[regSlots[dst]] = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                                pc++
                            } else {
                                execDataAndLoad(instr, pool)
                            }
                        }

                        DynamoOpcode.MOVE -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val dstKind = regKinds[dst]
                            val srcKind = regKinds[srcA]
                            if (dstKind == FlattenedFunctionLayout.KIND_F64 && srcKind == FlattenedFunctionLayout.KIND_F64) {
                                fpRegs[regSlots[dst]] = fpRegs[regSlots[srcA]]
                                pc++
                            } else if (dstKind == srcKind &&
                                (dstKind == FlattenedFunctionLayout.KIND_I32 || dstKind == FlattenedFunctionLayout.KIND_I64)
                            ) {
                                intRegs[regSlots[dst]] = intRegs[regSlots[srcA]]
                                pc++
                            } else {
                                execDataAndLoad(instr, pool)
                            }
                        }

                        DynamoOpcode.CONST_I64,
                        DynamoOpcode.CONST_BOOL,
                        DynamoOpcode.CONST_STR,
                        DynamoOpcode.CONST_BYTES,
                        DynamoOpcode.CONST_NULL,
                        DynamoOpcode.LOAD_PARAM,
                        DynamoOpcode.LOAD_THIS,
                        DynamoOpcode.LOAD_PRECOMPILED_REGEX,
                        DynamoOpcode.LOAD_FORMAT_TEMPLATE,
                        DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> execDataAndLoad(instr, pool)

                        DynamoOpcode.ADD_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = fpRegs[regSlots[srcA]] + fpRegs[regSlots[srcB]]
                                pc++
                            } else {
                                execNumericAndConvert(instr)
                            }
                        }

                        DynamoOpcode.SUB_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = fpRegs[regSlots[srcA]] - fpRegs[regSlots[srcB]]
                                pc++
                            } else {
                                execNumericAndConvert(instr)
                            }
                        }

                        DynamoOpcode.MUL_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = fpRegs[regSlots[srcA]] * fpRegs[regSlots[srcB]]
                                pc++
                            } else {
                                execNumericAndConvert(instr)
                            }
                        }

                        DynamoOpcode.DIV_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = fpRegs[regSlots[srcA]] / fpRegs[regSlots[srcB]]
                                pc++
                            } else {
                                execNumericAndConvert(instr)
                            }
                        }

                        DynamoOpcode.NEG_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = -fpRegs[regSlots[srcA]]
                                pc++
                            } else {
                                execNumericAndConvert(instr)
                            }
                        }

                        DynamoOpcode.CMP_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_BOOL &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                val res = evalCmpDouble(fpRegs[regSlots[srcA]], fpRegs[regSlots[srcB]], instr.predicate)
                                intRegs[regSlots[dst]] = if (res) 1L else 0L
                                pc++
                            } else {
                                execNumericAndConvert(instr)
                            }
                        }

                        DynamoOpcode.ADD_I64,
                        DynamoOpcode.SUB_I64,
                        DynamoOpcode.MUL_I64,
                        DynamoOpcode.DIV_I64,
                        DynamoOpcode.REM_I64,
                        DynamoOpcode.NEG_I64,
                        DynamoOpcode.AND_I64,
                        DynamoOpcode.OR_I64,
                        DynamoOpcode.XOR_I64,
                        DynamoOpcode.SHL_I64,
                        DynamoOpcode.SHR_I64,
                        DynamoOpcode.USHR_I64,
                        DynamoOpcode.CMP_I64,
                        DynamoOpcode.UDIV_I64,
                        DynamoOpcode.UREM_I64,
                        DynamoOpcode.CMP_U64,
                        DynamoOpcode.F64_TO_F32,
                        DynamoOpcode.F32_TO_F64,
                        DynamoOpcode.REM_F64,
                        DynamoOpcode.CONV_I64_F64,
                        DynamoOpcode.CONV_F64_I64,
                        DynamoOpcode.CONV_I32_I64,
                        DynamoOpcode.CONV_I64_I32,
                        DynamoOpcode.BOX,
                        DynamoOpcode.UNBOX -> execNumericAndConvert(instr)

                        DynamoOpcode.ADD_I32 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_I32 &&
                                regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                intRegs[regSlots[dst]] = (intRegs[regSlots[srcA]].toInt() + intRegs[regSlots[srcB]].toInt()).toLong()
                                pc++
                            } else {
                                execI32AndBitcast(instr)
                            }
                        }

                        DynamoOpcode.SUB_I32 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_I32 &&
                                regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                intRegs[regSlots[dst]] = (intRegs[regSlots[srcA]].toInt() - intRegs[regSlots[srcB]].toInt()).toLong()
                                pc++
                            } else {
                                execI32AndBitcast(instr)
                            }
                        }

                        DynamoOpcode.MUL_I32 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_I32 &&
                                regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                intRegs[regSlots[dst]] = (intRegs[regSlots[srcA]].toInt() * intRegs[regSlots[srcB]].toInt()).toLong()
                                pc++
                            } else {
                                execI32AndBitcast(instr)
                            }
                        }

                        DynamoOpcode.CMP_I32 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_BOOL &&
                                regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                val res = evalCmpInt(intRegs[regSlots[srcA]].toInt(), intRegs[regSlots[srcB]].toInt(), instr.predicate)
                                intRegs[regSlots[dst]] = if (res) 1L else 0L
                                pc++
                            } else {
                                execI32AndBitcast(instr)
                            }
                        }

                        DynamoOpcode.SELECT_I32 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            val srcC = instr.srcC
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_I32 &&
                                regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcC] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                val chosen = if (intRegs[regSlots[srcC]] != 0L) intRegs[regSlots[srcA]].toInt() else intRegs[regSlots[srcB]].toInt()
                                intRegs[regSlots[dst]] = chosen.toLong()
                                pc++
                            } else {
                                execI32AndBitcast(instr)
                            }
                        }

                        DynamoOpcode.SELECT_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            val srcC = instr.srcC
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcC] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                val chosen = if (intRegs[regSlots[srcC]] != 0L) fpRegs[regSlots[srcA]] else fpRegs[regSlots[srcB]]
                                fpRegs[regSlots[dst]] = chosen
                                pc++
                            } else {
                                execI32AndBitcast(instr)
                            }
                        }

                        DynamoOpcode.DIV_I32,
                        DynamoOpcode.REM_I32,
                        DynamoOpcode.UDIV_I32,
                        DynamoOpcode.UREM_I32,
                        DynamoOpcode.CMP_U32,
                        DynamoOpcode.NEG_I32,
                        DynamoOpcode.AND_I32,
                        DynamoOpcode.OR_I32,
                        DynamoOpcode.XOR_I32,
                        DynamoOpcode.SHL_I32,
                        DynamoOpcode.SHR_I32,
                        DynamoOpcode.USHR_I32,
                        DynamoOpcode.CONV_I32_F64,
                        DynamoOpcode.CONV_F64_I32,
                        DynamoOpcode.F64_TO_BITS_I64,
                        DynamoOpcode.I64_BITS_TO_F64,
                        DynamoOpcode.SELECT_I64 -> execI32AndBitcast(instr)

                        DynamoOpcode.ABS_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = abs(fpRegs[regSlots[srcA]])
                                pc++
                            } else {
                                execFpMath(instr)
                            }
                        }

                        DynamoOpcode.MIN_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = min(fpRegs[regSlots[srcA]], fpRegs[regSlots[srcB]])
                                pc++
                            } else {
                                execFpMath(instr)
                            }
                        }

                        DynamoOpcode.MAX_F64 -> {
                            val dst = instr.dst
                            val srcA = instr.srcA
                            val srcB = instr.srcB
                            if (regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcA] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                fpRegs[regSlots[dst]] = max(fpRegs[regSlots[srcA]], fpRegs[regSlots[srcB]])
                                pc++
                            } else {
                                execFpMath(instr)
                            }
                        }

                        DynamoOpcode.SQRT_F64,
                        DynamoOpcode.FLOOR_F64,
                        DynamoOpcode.CEIL_F64,
                        DynamoOpcode.TRUNC_F64,
                        DynamoOpcode.COPYSIGN_F64,
                        DynamoOpcode.FMA_F64,
                        DynamoOpcode.EXP_F64,
                        DynamoOpcode.EXPM1_F64,
                        DynamoOpcode.LOG_F64,
                        DynamoOpcode.LOG1P_F64,
                        DynamoOpcode.POW_F64,
                        DynamoOpcode.SIN_F64,
                        DynamoOpcode.COS_F64,
                        DynamoOpcode.TANH_F64,
                        DynamoOpcode.SINH_F64,
                        DynamoOpcode.COSH_F64,
                        DynamoOpcode.ATAN2_F64,
                        DynamoOpcode.ERF_F64,
                        DynamoOpcode.HYPOT_F64 -> execFpMath(instr)

                        DynamoOpcode.MEM_LOAD_F64 -> {
                            val arena = activeArena
                            val dst = instr.dst
                            val srcB = instr.srcB
                            if (arena != null &&
                                instr.srcA < 0 &&
                                instr.immLong == 0L &&
                                regKinds[dst] == FlattenedFunctionLayout.KIND_F64 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                val off = intRegs[regSlots[srcB]]
                                if (off in 0L..Int.MAX_VALUE.toLong()) {
                                    fpRegs[regSlots[dst]] = arena.readF64(off.toInt())
                                    pc++
                                } else {
                                    execMemoryOp(instr)
                                }
                            } else {
                                execMemoryOp(instr)
                                if (activeArena == null) activeArena = interpreter.currentArena()
                            }
                        }

                        DynamoOpcode.MEM_STORE_F64 -> {
                            val arena = activeArena
                            val srcB = instr.srcB
                            val srcC = instr.srcC
                            if (arena != null &&
                                instr.srcA < 0 &&
                                instr.immLong == 0L &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcC] == FlattenedFunctionLayout.KIND_F64
                            ) {
                                val off = intRegs[regSlots[srcB]]
                                if (off in 0L..Int.MAX_VALUE.toLong()) {
                                    arena.writeF64(off.toInt(), fpRegs[regSlots[srcC]])
                                    pc++
                                } else {
                                    execMemoryOp(instr)
                                }
                            } else {
                                execMemoryOp(instr)
                                if (activeArena == null) activeArena = interpreter.currentArena()
                            }
                        }

                        DynamoOpcode.MEM_LOAD_I32 -> {
                            val arena = activeArena
                            val dst = instr.dst
                            val srcB = instr.srcB
                            if (arena != null &&
                                instr.srcA < 0 &&
                                instr.immLong == 0L &&
                                regKinds[dst] == FlattenedFunctionLayout.KIND_I32 &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                val off = intRegs[regSlots[srcB]]
                                if (off in 0L..Int.MAX_VALUE.toLong()) {
                                    intRegs[regSlots[dst]] = arena.readI32(off.toInt()).toLong()
                                    pc++
                                } else {
                                    execMemoryOp(instr)
                                }
                            } else {
                                execMemoryOp(instr)
                                if (activeArena == null) activeArena = interpreter.currentArena()
                            }
                        }

                        DynamoOpcode.MEM_STORE_I32 -> {
                            val arena = activeArena
                            val srcB = instr.srcB
                            val srcC = instr.srcC
                            if (arena != null &&
                                instr.srcA < 0 &&
                                instr.immLong == 0L &&
                                regKinds[srcB] <= FlattenedFunctionLayout.KIND_I64 &&
                                regKinds[srcC] <= FlattenedFunctionLayout.KIND_I64
                            ) {
                                val off = intRegs[regSlots[srcB]]
                                if (off in 0L..Int.MAX_VALUE.toLong()) {
                                    arena.writeI32(off.toInt(), intRegs[regSlots[srcC]].toInt())
                                    pc++
                                } else {
                                    execMemoryOp(instr)
                                }
                            } else {
                                execMemoryOp(instr)
                                if (activeArena == null) activeArena = interpreter.currentArena()
                            }
                        }

                        DynamoOpcode.MEM_LOAD_I64,
                        DynamoOpcode.MEM_STORE_I64,
                        DynamoOpcode.MEM_LOAD_U8,
                        DynamoOpcode.MEM_STORE_U8,
                        DynamoOpcode.MEM_LOAD_I8,
                        DynamoOpcode.MEM_LOAD_I16,
                        DynamoOpcode.MEM_LOAD_U16,
                        DynamoOpcode.MEM_LOAD_F32,
                        DynamoOpcode.MEM_STORE_I16,
                        DynamoOpcode.MEM_STORE_F32,
                        DynamoOpcode.MEM_GROW,
                        DynamoOpcode.MEM_COPY,
                        DynamoOpcode.MEM_FILL,
                        DynamoOpcode.MEM_LEN -> {
                            execMemoryOp(instr)
                            if (activeArena == null) activeArena = interpreter.currentArena()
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
                        DynamoOpcode.DYN_USHR,
                        DynamoOpcode.DYN_CONCAT,
                        DynamoOpcode.STR_CONCAT_N,
                        DynamoOpcode.DYN_EQ,
                        DynamoOpcode.DYN_NE,
                        DynamoOpcode.DYN_STRICT_EQ,
                        DynamoOpcode.DYN_STRICT_NE,
                        DynamoOpcode.DYN_LT,
                        DynamoOpcode.DYN_LE,
                        DynamoOpcode.DYN_GT,
                        DynamoOpcode.DYN_GE,
                        DynamoOpcode.DYN_SPACESHIP,
                        DynamoOpcode.DYN_NEG,
                        DynamoOpcode.DYN_POS,
                        DynamoOpcode.DYN_BIT_NOT,
                        DynamoOpcode.DYN_NOT,
                        DynamoOpcode.DYN_TO_BOOL,
                        DynamoOpcode.DYN_TYPEOF,
                        DynamoOpcode.DYN_INSTANCEOF,
                        DynamoOpcode.DYN_CAST -> execDynamicOp(instr, symbols)

                        DynamoOpcode.NEW_OBJECT,
                        DynamoOpcode.NEW_ARRAY,
                        DynamoOpcode.NEW_INSTANCE,
                        DynamoOpcode.CONSTRUCT,
                        DynamoOpcode.GET_FIELD,
                        DynamoOpcode.SET_FIELD,
                        DynamoOpcode.GET_PROP_IC,
                        DynamoOpcode.SET_PROP_IC,
                        DynamoOpcode.GET_INDEX,
                        DynamoOpcode.SET_INDEX,
                        DynamoOpcode.DELETE_PROP,
                        DynamoOpcode.DELETE_INDEX,
                        DynamoOpcode.GET_STATIC,
                        DynamoOpcode.SET_STATIC,
                        DynamoOpcode.ALLOC_CELL,
                        DynamoOpcode.LOAD_CELL,
                        DynamoOpcode.STORE_CELL,
                        DynamoOpcode.LOAD_ENV,
                        DynamoOpcode.STORE_ENV,
                        DynamoOpcode.DEFINE_ENV -> execObjectAndEnv(instr, symbols)

                        DynamoOpcode.CALL_DIRECT,
                        DynamoOpcode.CALL_VIRTUAL,
                        DynamoOpcode.CALL_METHOD_IC,
                        DynamoOpcode.CALL_DYNAMIC,
                        DynamoOpcode.CALL_INDIRECT_TABLE,
                        DynamoOpcode.MAKE_CLOSURE -> {
                            flushBackEdges()
                            execCallAndClosure(instr, symbols, directTargets)
                            activeArena = interpreter.currentArena()
                        }

                        DynamoOpcode.HOST_SYSCALL -> {
                            flushBackEdges()
                            execHostSyscall(instr, symbols)
                            activeArena = interpreter.currentArena()
                        }

                        DynamoOpcode.JUMP -> {
                            if (!hasFinallyRegions) {
                                val curBlock = instrBlockIds[pc]
                                val nextBlock = instr.targetBlock
                                if (nextBlock <= curBlock) {
                                    pendingBackEdges++
                                    if (((++loopBackEdgeBudgetCounter and 0xFF) == 0) ||
                                        (backEdgeThreshold >= 0 && interpretedFn != null && !interpretedFn.isPromotionNotified)
                                    ) {
                                        flushBackEdges()
                                        if ((loopBackEdgeBudgetCounter and 0xFF) == 0) {
                                            hooks.onLoopBackEdge()
                                        }
                                    }
                                }
                                pc = blockStartPcs[nextBlock]
                            } else if (performBranchTransition(instr.targetBlock)) {
                                flushBackEdges()
                                return false
                            }
                        }

                        DynamoOpcode.BRANCH_IF_TRUE -> {
                            val srcA = instr.srcA
                            val cond = if (regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64) {
                                intRegs[regSlots[srcA]] != 0L
                            } else {
                                evalCondition(srcA)
                            }
                            if (!hasFinallyRegions) {
                                val curBlock = instrBlockIds[pc]
                                val nextBlock = if (cond) instr.targetBlock else instr.falseBlock
                                if (nextBlock <= curBlock) {
                                    pendingBackEdges++
                                    if (((++loopBackEdgeBudgetCounter and 0xFF) == 0) ||
                                        (backEdgeThreshold >= 0 && interpretedFn != null && !interpretedFn.isPromotionNotified)
                                    ) {
                                        flushBackEdges()
                                        if ((loopBackEdgeBudgetCounter and 0xFF) == 0) {
                                            hooks.onLoopBackEdge()
                                        }
                                    }
                                }
                                pc = blockStartPcs[nextBlock]
                            } else if (performBranchTransition(if (cond) instr.targetBlock else instr.falseBlock)) {
                                flushBackEdges()
                                return false
                            }
                        }

                        DynamoOpcode.BRANCH_IF_FALSE -> {
                            val srcA = instr.srcA
                            val cond = if (regKinds[srcA] <= FlattenedFunctionLayout.KIND_I64) {
                                intRegs[regSlots[srcA]] != 0L
                            } else {
                                evalCondition(srcA)
                            }
                            if (!hasFinallyRegions) {
                                val curBlock = instrBlockIds[pc]
                                val nextBlock = if (!cond) instr.targetBlock else instr.falseBlock
                                if (nextBlock <= curBlock) {
                                    pendingBackEdges++
                                    if (((++loopBackEdgeBudgetCounter and 0xFF) == 0) ||
                                        (backEdgeThreshold >= 0 && interpretedFn != null && !interpretedFn.isPromotionNotified)
                                    ) {
                                        flushBackEdges()
                                        if ((loopBackEdgeBudgetCounter and 0xFF) == 0) {
                                            hooks.onLoopBackEdge()
                                        }
                                    }
                                }
                                pc = blockStartPcs[nextBlock]
                            } else if (performBranchTransition(if (!cond) instr.targetBlock else instr.falseBlock)) {
                                flushBackEdges()
                                return false
                            }
                        }

                        DynamoOpcode.GUARD_TYPE -> {
                            val guardType = instr.typeArg
                                ?: throw DynamoException(null, "GUARD_TYPE requires typeArg")
                            val matched = hooks.matchesGuardType(readBoxed(instr.srcA), guardType)
                            if (performBranchTransition(if (matched) instr.targetBlock else instr.falseBlock)) {
                                flushBackEdges()
                                return false
                            }
                        }

                        DynamoOpcode.SWITCH_TABLE -> {
                            val key = readI64(instr.srcA)
                            val table = switchTables?.get(pc)
                            val chosen = table?.lookupTargetBlock(key, instr.targetBlock) ?: instr.targetBlock
                            if (!hasFinallyRegions) {
                                val curBlock = instrBlockIds[pc]
                                if (chosen <= curBlock) {
                                    pendingBackEdges++
                                    if (((++loopBackEdgeBudgetCounter and 0xFF) == 0) ||
                                        (backEdgeThreshold >= 0 && interpretedFn != null && !interpretedFn.isPromotionNotified)
                                    ) {
                                        flushBackEdges()
                                        if ((loopBackEdgeBudgetCounter and 0xFF) == 0) {
                                            hooks.onLoopBackEdge()
                                        }
                                    }
                                }
                                pc = blockStartPcs[chosen]
                            } else if (performBranchTransition(chosen)) {
                                flushBackEdges()
                                return false
                            }
                        }

                        DynamoOpcode.RETURN -> {
                            flushBackEdges()
                            val retVal = readBoxed(instr.srcA)
                            if (performReturnWithFinally(retVal, isVoid = false)) {
                                return false
                            }
                        }

                        DynamoOpcode.RETURN_VOID -> {
                            flushBackEdges()
                            if (performReturnWithFinally(Unit, isVoid = true)) {
                                return false
                            }
                        }

                        DynamoOpcode.THROW -> {
                            flushBackEdges()
                            val thrownPayload = readBoxed(instr.srcA)
                            val activeStack = interpreter.stackTrace
                            if (instr.line >= 0) activeStack.updateTopLine(instr.line)
                            val throwable = hooks.toThrowable(thrownPayload)
                            if (isNonCatchableFatal(throwable)) {
                                isDone = true
                                returnValue = Unit
                                propagateThrownDirectly = true
                                throw throwable
                            }
                            stats.recordExceptionThrown()
                            val curBlock = currentBlockId()
                            val searchFrom = consumePendingFinallyOnThrow(curBlock)
                            if (!dispatchException(thrownPayload, throwable, searchFrom)) {
                                isDone = true
                                returnValue = Unit
                                propagateThrownDirectly = true
                                throw attachStackTraceIfNeeded(t = throwable, line = instr.line, activeStack = activeStack)
                            }
                        }

                        DynamoOpcode.CATCH_EXCEPTION -> {
                            writeBoxed(instr.dst, pendingException)
                            pendingException = null
                            pc++
                        }

                        DynamoOpcode.YIELD -> {
                            flushBackEdges()
                            yieldedValue = readBoxed(instr.srcA)
                            yieldResultReg = instr.dst
                            pc++
                            return true
                        }

                        DynamoOpcode.AWAIT -> {
                            flushBackEdges()
                            val awaited = hooks.awaitValue(readBoxed(instr.srcA))
                            if (instr.dst >= 0) writeBoxed(instr.dst, awaited)
                            pc++
                            activeArena = interpreter.currentArena()
                        }
                    }
                }
                flushBackEdges()
                returnValue = Unit
                isDone = true
                return false
            } catch (t: Throwable) {
                flushBackEdges()
                if (isNonCatchableFatal(t)) {
                    isDone = true
                    returnValue = Unit
                    propagateThrownDirectly = false
                    throw t
                }
                if (propagateThrownDirectly || currentInstr?.opcode == DynamoOpcode.THROW) {
                    propagateThrownDirectly = false
                    throw t
                }
                stats.recordExceptionThrown()
                val line = currentInstr?.line ?: -1
                val activeStack = interpreter.stackTrace
                if (line >= 0) activeStack.updateTopLine(line)
                val searchFrom = consumePendingFinallyOnThrow(currentBlockId())
                val payload = hooks.wrapException(t)
                if (!dispatchException(payload, t, searchFrom)) {
                    isDone = true
                    returnValue = Unit
                    throw attachStackTraceIfNeeded(t, line, activeStack)
                }
            }
        }
    }

    private fun execDataAndLoad(instr: DynamoInstruction, pool: DynamoConstantPool) {
        when (instr.opcode) {
            DynamoOpcode.MOVE -> {
                val dstKind = regKinds[instr.dst]
                val srcKind = regKinds[instr.srcA]
                when {
                    dstKind <= FlattenedFunctionLayout.KIND_I64 &&
                        srcKind <= FlattenedFunctionLayout.KIND_I64 -> {
                        writeI64(instr.dst, intRegs[regSlots[instr.srcA]])
                    }
                    dstKind in FlattenedFunctionLayout.KIND_F32..FlattenedFunctionLayout.KIND_F64 &&
                        srcKind in FlattenedFunctionLayout.KIND_F32..FlattenedFunctionLayout.KIND_F64 -> {
                        writeF64(instr.dst, fpRegs[regSlots[instr.srcA]])
                    }
                    else -> writeBoxed(instr.dst, readBoxed(instr.srcA))
                }
            }
            DynamoOpcode.CONST_I32 -> {
                val raw = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                if (regKinds[instr.dst] <= FlattenedFunctionLayout.KIND_I64) {
                    writeI64(instr.dst, raw.toLong())
                } else {
                    writeBoxed(instr.dst, raw)
                }
            }
            DynamoOpcode.CONST_I64 -> {
                val raw = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                writeI64(instr.dst, raw)
            }
            DynamoOpcode.CONST_F64 -> {
                val raw = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                writeF64(instr.dst, raw)
            }
            DynamoOpcode.CONST_BOOL -> writeBool(instr.dst, instr.immBool)
            DynamoOpcode.CONST_STR -> writeBoxed(instr.dst, pool.strings[instr.constIndex])
            DynamoOpcode.CONST_BYTES -> writeBoxed(instr.dst, pool.byteBlobs[instr.constIndex].copyOf())
            DynamoOpcode.CONST_NULL -> writeBoxed(instr.dst, null)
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
            }
            DynamoOpcode.LOAD_THIS -> writeBoxed(instr.dst, receiver)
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
            }
            else -> {
                // LOAD_PRECOMPILED_OBJECT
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
            }
        }
        pc++
    }

    private fun execNumericAndConvert(instr: DynamoInstruction) {
        when (instr.opcode) {
            DynamoOpcode.ADD_I64 -> writeI64(instr.dst, readI64(instr.srcA) + readI64(instr.srcB))
            DynamoOpcode.SUB_I64 -> writeI64(instr.dst, readI64(instr.srcA) - readI64(instr.srcB))
            DynamoOpcode.MUL_I64 -> writeI64(instr.dst, readI64(instr.srcA) * readI64(instr.srcB))
            DynamoOpcode.DIV_I64 -> {
                val rhs = readI64(instr.srcB)
                if (rhs == 0L) throw ArithmeticException("/ by zero")
                writeI64(instr.dst, readI64(instr.srcA) / rhs)
            }
            DynamoOpcode.REM_I64 -> {
                val rhs = readI64(instr.srcB)
                if (rhs == 0L) throw ArithmeticException("/ by zero")
                writeI64(instr.dst, readI64(instr.srcA) % rhs)
            }
            DynamoOpcode.NEG_I64 -> writeI64(instr.dst, -readI64(instr.srcA))
            DynamoOpcode.AND_I64 -> writeI64(instr.dst, readI64(instr.srcA) and readI64(instr.srcB))
            DynamoOpcode.OR_I64 -> writeI64(instr.dst, readI64(instr.srcA) or readI64(instr.srcB))
            DynamoOpcode.XOR_I64 -> writeI64(instr.dst, readI64(instr.srcA) xor readI64(instr.srcB))
            DynamoOpcode.SHL_I64 -> writeI64(instr.dst, readI64(instr.srcA) shl readI64(instr.srcB).toInt())
            DynamoOpcode.SHR_I64 -> writeI64(instr.dst, readI64(instr.srcA) shr readI64(instr.srcB).toInt())
            DynamoOpcode.USHR_I64 -> writeI64(instr.dst, readI64(instr.srcA) ushr readI64(instr.srcB).toInt())
            DynamoOpcode.CMP_I64 -> writeBool(instr.dst, evalCmpLong(readI64(instr.srcA), readI64(instr.srcB), instr.predicate))
            DynamoOpcode.UDIV_I64 -> {
                val rhs = readI64(instr.srcB)
                if (rhs == 0L) throw ArithmeticException("/ by zero")
                writeI64(instr.dst, (readI64(instr.srcA).toULong() / rhs.toULong()).toLong())
            }
            DynamoOpcode.UREM_I64 -> {
                val rhs = readI64(instr.srcB)
                if (rhs == 0L) throw ArithmeticException("/ by zero")
                writeI64(instr.dst, (readI64(instr.srcA).toULong() % rhs.toULong()).toLong())
            }
            DynamoOpcode.CMP_U64 -> writeBool(instr.dst, evalCmpULong(readI64(instr.srcA).toULong(), readI64(instr.srcB).toULong(), instr.predicate))
            DynamoOpcode.F64_TO_F32 -> writeF64(instr.dst, readF64(instr.srcA).toFloat().toDouble())
            DynamoOpcode.F32_TO_F64 -> writeF64(instr.dst, readF64(instr.srcA).toFloat().toDouble())
            DynamoOpcode.ADD_F64 -> writeF64(instr.dst, readF64(instr.srcA) + readF64(instr.srcB))
            DynamoOpcode.SUB_F64 -> writeF64(instr.dst, readF64(instr.srcA) - readF64(instr.srcB))
            DynamoOpcode.MUL_F64 -> writeF64(instr.dst, readF64(instr.srcA) * readF64(instr.srcB))
            DynamoOpcode.DIV_F64 -> writeF64(instr.dst, readF64(instr.srcA) / readF64(instr.srcB))
            DynamoOpcode.REM_F64 -> writeF64(instr.dst, readF64(instr.srcA) % readF64(instr.srcB))
            DynamoOpcode.NEG_F64 -> writeF64(instr.dst, -readF64(instr.srcA))
            DynamoOpcode.CMP_F64 -> writeBool(instr.dst, evalCmpDouble(readF64(instr.srcA), readF64(instr.srcB), instr.predicate))
            DynamoOpcode.CONV_I64_F64 -> writeF64(instr.dst, readI64(instr.srcA).toDouble())
            DynamoOpcode.CONV_F64_I64 -> writeI64(instr.dst, readF64(instr.srcA).toLong())
            DynamoOpcode.CONV_I32_I64,
            DynamoOpcode.CONV_I64_I32 -> writeI64(instr.dst, readI64(instr.srcA).toInt().toLong())
            DynamoOpcode.BOX -> {
                val boxed = readBoxed(instr.srcA)
                val coerced = if (instr.typeArg != null) {
                    DynamoValueCodec.coerceToType(boxed, instr.typeArg!!)
                } else {
                    boxed
                }
                writeBoxed(instr.dst, coerced)
            }
            else -> {
                // UNBOX
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                writeBoxed(instr.dst, DynamoValueCodec.coerceToType(readBoxed(instr.srcA), targetType))
            }
        }
        pc++
    }

    private fun execI32AndBitcast(instr: DynamoInstruction) {
        when (instr.opcode) {
            DynamoOpcode.ADD_I32 -> writeI32(instr.dst, readI32(instr.srcA) + readI32(instr.srcB))
            DynamoOpcode.SUB_I32 -> writeI32(instr.dst, readI32(instr.srcA) - readI32(instr.srcB))
            DynamoOpcode.MUL_I32 -> writeI32(instr.dst, readI32(instr.srcA) * readI32(instr.srcB))
            DynamoOpcode.DIV_I32 -> {
                val rhs = readI32(instr.srcB)
                if (rhs == 0) throw ArithmeticException("/ by zero")
                writeI32(instr.dst, readI32(instr.srcA) / rhs)
            }
            DynamoOpcode.REM_I32 -> {
                val rhs = readI32(instr.srcB)
                if (rhs == 0) throw ArithmeticException("/ by zero")
                writeI32(instr.dst, readI32(instr.srcA) % rhs)
            }
            DynamoOpcode.NEG_I32 -> writeI32(instr.dst, -readI32(instr.srcA))
            DynamoOpcode.AND_I32 -> writeI32(instr.dst, readI32(instr.srcA) and readI32(instr.srcB))
            DynamoOpcode.OR_I32 -> writeI32(instr.dst, readI32(instr.srcA) or readI32(instr.srcB))
            DynamoOpcode.XOR_I32 -> writeI32(instr.dst, readI32(instr.srcA) xor readI32(instr.srcB))
            DynamoOpcode.SHL_I32 -> writeI32(instr.dst, readI32(instr.srcA) shl readI32(instr.srcB))
            DynamoOpcode.SHR_I32 -> writeI32(instr.dst, readI32(instr.srcA) shr readI32(instr.srcB))
            DynamoOpcode.USHR_I32 -> writeI32(instr.dst, readI32(instr.srcA) ushr readI32(instr.srcB))
            DynamoOpcode.CMP_I32 -> writeBool(instr.dst, evalCmpInt(readI32(instr.srcA), readI32(instr.srcB), instr.predicate))
            DynamoOpcode.UDIV_I32 -> {
                val rhs = readI32(instr.srcB)
                if (rhs == 0) throw ArithmeticException("/ by zero")
                writeI32(instr.dst, (readI32(instr.srcA).toUInt() / rhs.toUInt()).toInt())
            }
            DynamoOpcode.UREM_I32 -> {
                val rhs = readI32(instr.srcB)
                if (rhs == 0) throw ArithmeticException("/ by zero")
                writeI32(instr.dst, (readI32(instr.srcA).toUInt() % rhs.toUInt()).toInt())
            }
            DynamoOpcode.CMP_U32 -> writeBool(instr.dst, evalCmpUInt(readI32(instr.srcA).toUInt(), readI32(instr.srcB).toUInt(), instr.predicate))
            DynamoOpcode.CONV_I32_F64 -> writeF64(instr.dst, readI32(instr.srcA).toDouble())
            DynamoOpcode.CONV_F64_I32 -> writeI32(instr.dst, readF64(instr.srcA).toInt())
            DynamoOpcode.F64_TO_BITS_I64 -> writeI64(instr.dst, readF64(instr.srcA).toRawBits())
            DynamoOpcode.I64_BITS_TO_F64 -> writeF64(instr.dst, Double.fromBits(readI64(instr.srcA)))
            DynamoOpcode.SELECT_I32 -> {
                val chosen = if (evalCondition(instr.srcC)) readI32(instr.srcA) else readI32(instr.srcB)
                writeI32(instr.dst, chosen)
            }
            DynamoOpcode.SELECT_I64 -> {
                val chosen = if (evalCondition(instr.srcC)) readI64(instr.srcA) else readI64(instr.srcB)
                writeI64(instr.dst, chosen)
            }
            DynamoOpcode.SELECT_F64 -> {
                val chosen = if (evalCondition(instr.srcC)) readF64(instr.srcA) else readF64(instr.srcB)
                writeF64(instr.dst, chosen)
            }
            else -> Unit
        }
        pc++
    }

    private fun execFpMath(instr: DynamoInstruction) {
        val result = when (instr.opcode) {
            DynamoOpcode.SQRT_F64 -> sqrt(readF64(instr.srcA))
            DynamoOpcode.ABS_F64 -> abs(readF64(instr.srcA))
            DynamoOpcode.MIN_F64 -> min(readF64(instr.srcA), readF64(instr.srcB))
            DynamoOpcode.MAX_F64 -> max(readF64(instr.srcA), readF64(instr.srcB))
            DynamoOpcode.FLOOR_F64 -> floor(readF64(instr.srcA))
            DynamoOpcode.CEIL_F64 -> ceil(readF64(instr.srcA))
            DynamoOpcode.TRUNC_F64 -> truncate(readF64(instr.srcA))
            DynamoOpcode.COPYSIGN_F64 -> readF64(instr.srcA).withSign(readF64(instr.srcB))
            DynamoOpcode.FMA_F64 -> DynamoFma.fma(readF64(instr.srcA), readF64(instr.srcB), readF64(instr.srcC))
            DynamoOpcode.EXP_F64 -> exp(readF64(instr.srcA))
            DynamoOpcode.EXPM1_F64 -> expm1(readF64(instr.srcA))
            DynamoOpcode.LOG_F64 -> ln(readF64(instr.srcA))
            DynamoOpcode.LOG1P_F64 -> ln1p(readF64(instr.srcA))
            DynamoOpcode.POW_F64 -> readF64(instr.srcA).pow(readF64(instr.srcB))
            DynamoOpcode.SIN_F64 -> sin(readF64(instr.srcA))
            DynamoOpcode.COS_F64 -> cos(readF64(instr.srcA))
            DynamoOpcode.TANH_F64 -> tanh(readF64(instr.srcA))
            DynamoOpcode.SINH_F64 -> sinh(readF64(instr.srcA))
            DynamoOpcode.COSH_F64 -> cosh(readF64(instr.srcA))
            DynamoOpcode.ATAN2_F64 -> atan2(readF64(instr.srcA), readF64(instr.srcB))
            DynamoOpcode.ERF_F64 -> ErfApproximation.erf(readF64(instr.srcA))
            DynamoOpcode.HYPOT_F64 -> hypot(readF64(instr.srcA), readF64(instr.srcB))
            else -> 0.0
        }
        writeF64(instr.dst, result)
        pc++
    }

    private fun execMemoryOp(instr: DynamoInstruction) {
        when (instr.opcode) {
            DynamoOpcode.MEM_LOAD_F64 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readF64(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is DoubleArray -> target[computeArrayIndex(baseOff, idxOrOff, instr.immLong, 8)]
                    is ByteArray -> readF64FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    else -> throw DynamoException(target, "MEM_LOAD_F64 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeF64(instr.dst, value)
            }
            DynamoOpcode.MEM_STORE_F64 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = readF64(instr.srcC)
                when (target) {
                    is DynamoLinearArena -> target.writeF64(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    is DoubleArray -> target[computeArrayIndex(baseOff, idxOrOff, instr.immLong, 8)] = value
                    is ByteArray -> writeF64ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    else -> throw DynamoException(target, "MEM_STORE_F64 unsupported target: ${target?.let { it::class.simpleName }}")
                }
            }
            DynamoOpcode.MEM_LOAD_I32 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readI32(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is IntArray -> target[computeArrayIndex(baseOff, idxOrOff, instr.immLong, 4)]
                    is ByteArray -> readI32FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    else -> throw DynamoException(target, "MEM_LOAD_I32 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeI32(instr.dst, value)
            }
            DynamoOpcode.MEM_STORE_I32 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = readI32(instr.srcC)
                when (target) {
                    is DynamoLinearArena -> target.writeI32(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    is IntArray -> target[computeArrayIndex(baseOff, idxOrOff, instr.immLong, 4)] = value
                    is ByteArray -> writeI32ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    else -> throw DynamoException(target, "MEM_STORE_I32 unsupported target: ${target?.let { it::class.simpleName }}")
                }
            }
            DynamoOpcode.MEM_LOAD_I64 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readI64(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is LongArray -> target[computeArrayIndex(baseOff, idxOrOff, instr.immLong, 8)]
                    is ByteArray -> readI64FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    else -> throw DynamoException(target, "MEM_LOAD_I64 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeI64(instr.dst, value)
            }
            DynamoOpcode.MEM_STORE_I64 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = readI64(instr.srcC)
                when (target) {
                    is DynamoLinearArena -> target.writeI64(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    is LongArray -> target[computeArrayIndex(baseOff, idxOrOff, instr.immLong, 8)] = value
                    is ByteArray -> writeI64ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    else -> throw DynamoException(target, "MEM_STORE_I64 unsupported target: ${target?.let { it::class.simpleName }}")
                }
            }
            DynamoOpcode.MEM_LOAD_U8 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readU8(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is ByteArray -> target[computeArenaByteOffset(baseOff, idxOrOff, instr.immLong)].toInt() and 0xFF
                    else -> throw DynamoException(target, "MEM_LOAD_U8 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeI32(instr.dst, value)
            }
            DynamoOpcode.MEM_STORE_U8 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = readI32(instr.srcC)
                when (target) {
                    is DynamoLinearArena -> target.writeU8(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    is ByteArray -> target[computeArenaByteOffset(baseOff, idxOrOff, instr.immLong)] = (value and 0xFF).toByte()
                    else -> throw DynamoException(target, "MEM_STORE_U8 unsupported target: ${target?.let { it::class.simpleName }}")
                }
            }
            DynamoOpcode.MEM_LOAD_I8 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readI8(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is ByteArray -> {
                        val off = computeArenaByteOffset(baseOff, idxOrOff, instr.immLong)
                        checkByteRange(target, off, 1)
                        target[off].toInt()
                    }
                    else -> throw DynamoException(target, "MEM_LOAD_I8 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeI32(instr.dst, value)
            }
            DynamoOpcode.MEM_LOAD_I16 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readI16(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is ByteArray -> readI16FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    else -> throw DynamoException(target, "MEM_LOAD_I16 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeI32(instr.dst, value)
            }
            DynamoOpcode.MEM_LOAD_U16 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readU16(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    is ByteArray -> readU16FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))
                    else -> throw DynamoException(target, "MEM_LOAD_U16 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeI32(instr.dst, value)
            }
            DynamoOpcode.MEM_LOAD_F32 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = when (target) {
                    is DynamoLinearArena -> target.readF32(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong)).toDouble()
                    is ByteArray -> Float.fromBits(readI32FromBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong))).toDouble()
                    else -> throw DynamoException(target, "MEM_LOAD_F32 unsupported target: ${target?.let { it::class.simpleName }}")
                }
                writeF64(instr.dst, value)
            }
            DynamoOpcode.MEM_STORE_I16 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = readI32(instr.srcC)
                when (target) {
                    is DynamoLinearArena -> target.writeI16(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    is ByteArray -> writeI16ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    else -> throw DynamoException(target, "MEM_STORE_I16 unsupported target: ${target?.let { it::class.simpleName }}")
                }
            }
            DynamoOpcode.MEM_STORE_F32 -> {
                val (target, baseOff) = resolveMemoryTarget(instr.srcA)
                val idxOrOff = readI64(instr.srcB)
                val value = readF64(instr.srcC).toFloat()
                when (target) {
                    is DynamoLinearArena -> target.writeF32(computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value)
                    is ByteArray -> writeI32ToBytes(target, computeArenaByteOffset(baseOff, idxOrOff, instr.immLong), value.toRawBits())
                    else -> throw DynamoException(target, "MEM_STORE_F32 unsupported target: ${target?.let { it::class.simpleName }}")
                }
            }
            DynamoOpcode.MEM_GROW -> {
                val (target, _) = resolveMemoryTarget(instr.srcA)
                val deltaBytes = readI32(instr.srcB)
                val maxBytes = if (instr.srcC >= 0) readI32(instr.srcC) else if (instr.immLong > 0L) instr.immLong.toInt() else Int.MAX_VALUE
                val prev = when (target) {
                    is DynamoLinearArena -> target.growBounded(deltaBytes, maxBytes)
                    else -> throw DynamoException(target, "MEM_GROW unsupported target: ${target?.let { it::class.simpleName }}")
                }
                if (regKinds[instr.dst] == FlattenedFunctionLayout.KIND_I32) {
                    writeI32(instr.dst, prev)
                } else {
                    writeI64(instr.dst, prev.toLong())
                }
            }
            DynamoOpcode.MEM_COPY -> execMemCopy(instr)
            DynamoOpcode.MEM_FILL -> execMemFill(instr)
            DynamoOpcode.MEM_LEN -> {
                val (target, _) = resolveMemoryTarget(instr.srcA)
                val rawBytes: Long = when (target) {
                    is DynamoLinearArena -> target.byteLength.toLong()
                    is ByteArray -> target.size.toLong()
                    is DoubleArray -> target.size.toLong() * 8L
                    is IntArray -> target.size.toLong() * 4L
                    is LongArray -> target.size.toLong() * 8L
                    else -> throw DynamoException(target, "MEM_LEN unsupported target: ${target?.let { it::class.simpleName }}")
                }
                val scale = DynamoMemoryFlags.byteScale(instr.immLong)
                val outLen = if (scale > 1) rawBytes / scale else rawBytes
                if (regKinds[instr.dst] == FlattenedFunctionLayout.KIND_I32) {
                    writeI32(instr.dst, outLen.toInt())
                } else {
                    writeI64(instr.dst, outLen)
                }
            }
            else -> Unit
        }
        pc++
    }

    private fun execMemCopy(instr: DynamoInstruction) {
        val len = readI64(instr.srcC).toIntChecked("MEM_COPY length")
        if (instr.argRegs.isEmpty()) {
            val arena = interpreter.currentArena()
                ?: throw DynamoException(null, "MEM_COPY without arena base requires active DynamoLinearArena")
            val dstOff = readI64(instr.srcA).toIntChecked("MEM_COPY dstOffset")
            val srcOff = readI64(instr.srcB).toIntChecked("MEM_COPY srcOffset")
            arena.copyRange(dstOff, srcOff, len)
            return
        }
        val (dstTarget, dstBase) = resolveMemoryTarget(instr.srcA)
        val (srcTarget, srcBase) = resolveMemoryTarget(instr.srcB)
        val dstOff = (dstBase + readI64(instr.argRegs[0])).toIntChecked("MEM_COPY dstOffset")
        val srcOff = (srcBase + readI64(instr.argRegs[1])).toIntChecked("MEM_COPY srcOffset")
        when {
            dstTarget is DynamoLinearArena && srcTarget === dstTarget ->
                dstTarget.copyRange(dstOff, srcOff, len)
            dstTarget is ByteArray && srcTarget === dstTarget -> {
                checkByteRange(dstTarget, dstOff, len)
                checkByteRange(srcTarget, srcOff, len)
                srcTarget.copyInto(dstTarget, destinationOffset = dstOff, startIndex = srcOff, endIndex = srcOff + len)
            }
            dstTarget is DynamoLinearArena && srcTarget is DynamoLinearArena -> {
                for (i in 0 until len) {
                    dstTarget.writeU8(dstOff + i, srcTarget.readU8(srcOff + i))
                }
            }
            dstTarget is DynamoLinearArena && srcTarget is ByteArray -> {
                checkByteRange(srcTarget, srcOff, len)
                for (i in 0 until len) {
                    dstTarget.writeU8(dstOff + i, srcTarget[srcOff + i].toInt() and 0xFF)
                }
            }
            dstTarget is ByteArray && srcTarget is DynamoLinearArena -> {
                checkByteRange(dstTarget, dstOff, len)
                for (i in 0 until len) {
                    dstTarget[dstOff + i] = srcTarget.readU8(srcOff + i).toByte()
                }
            }
            dstTarget is ByteArray && srcTarget is ByteArray -> {
                checkByteRange(dstTarget, dstOff, len)
                checkByteRange(srcTarget, srcOff, len)
                srcTarget.copyInto(dstTarget, destinationOffset = dstOff, startIndex = srcOff, endIndex = srcOff + len)
            }
            else -> throw DynamoException(dstTarget, "MEM_COPY unsupported target combination")
        }
    }

    private fun execMemFill(instr: DynamoInstruction) {
        val (target, baseOff) = resolveMemoryTarget(instr.srcA)
        val off = (baseOff + readI64(instr.srcB)).toIntChecked("MEM_FILL offset")
        val len = readI64(instr.srcC).toIntChecked("MEM_FILL length")
        val fillByte = if (instr.argRegs.isNotEmpty()) {
            readI32(instr.argRegs[0]).toByte()
        } else {
            ((instr.immLong ushr 8) and 0xFFL).toByte()
        }
        when (target) {
            is DynamoLinearArena -> target.fillBytes(off, len, fillByte)
            is ByteArray -> {
                checkByteRange(target, off, len)
                if (len > 0) target.fill(fillByte, off, off + len)
            }
            else -> throw DynamoException(target, "MEM_FILL unsupported target: ${target?.let { it::class.simpleName }}")
        }
    }

    private fun resolveMemoryTarget(baseReg: Int): Pair<Any?, Long> {
        if (baseReg < 0) {
            val arena = interpreter.currentArena()
                ?: throw DynamoException(null, "Memory operation requires DynamoLinearArena or buffer in srcA")
            return arena to 0L
        }
        if (regKinds[baseReg] <= FlattenedFunctionLayout.KIND_I64) {
            val arena = interpreter.currentArena()
                ?: throw DynamoException(null, "Memory operation with integer base offset requires active DynamoLinearArena")
            return arena to readI64(baseReg)
        }
        val obj = readBoxed(baseReg)
        return when (obj) {
            is DynamoLinearArena, is DoubleArray, is IntArray, is LongArray, is ByteArray -> obj to 0L
            is Number -> {
                val arena = interpreter.currentArena()
                    ?: throw DynamoException(null, "Memory operation with numeric base offset requires active DynamoLinearArena")
                arena to obj.toLong()
            }
            null -> {
                val arena = interpreter.currentArena()
                    ?: throw DynamoException(null, "Memory operation base is null and no active DynamoLinearArena")
                arena to 0L
            }
            else -> throw DynamoException(obj, "Unsupported memory buffer type: ${obj::class.simpleName}")
        }
    }

    private fun computeArenaByteOffset(baseOff: Long, idxOrOff: Long, immLong: Long): Int {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val effectiveScale = if (scale > 0) scale.toLong() else 1L
        val off = baseOff + idxOrOff * effectiveScale
        return off.toIntChecked("Memory byte offset")
    }

    private fun computeArrayIndex(baseOff: Long, idxOrOff: Long, immLong: Long, elemBytes: Int): Int {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val idx = when (scale) {
            0, elemBytes -> baseOff / elemBytes + idxOrOff
            1 -> (baseOff + idxOrOff) / elemBytes
            else -> (baseOff + idxOrOff * scale) / elemBytes
        }
        return idx.toIntChecked("Array element index")
    }

    private fun Long.toIntChecked(label: String): Int {
        if (this < 0L || this > Int.MAX_VALUE.toLong()) {
            throw IndexOutOfBoundsException("$label out of bounds: $this")
        }
        return toInt()
    }

    private fun checkByteRange(bytes: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > bytes.size - length) {
            throw IndexOutOfBoundsException("ByteArray range out of bounds: offset=$offset, length=$length, size=${bytes.size}")
        }
    }

    private fun readI16FromBytes(b: ByteArray, off: Int): Int {
        checkByteRange(b, off, 2)
        return ((b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
    }

    private fun readU16FromBytes(b: ByteArray, off: Int): Int {
        checkByteRange(b, off, 2)
        return (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun writeI16ToBytes(b: ByteArray, off: Int, value: Int) {
        checkByteRange(b, off, 2)
        b[off] = (value and 0xFF).toByte()
        b[off + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun readI32FromBytes(b: ByteArray, off: Int): Int {
        checkByteRange(b, off, 4)
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun writeI32ToBytes(b: ByteArray, off: Int, value: Int) {
        checkByteRange(b, off, 4)
        b[off] = (value and 0xFF).toByte()
        b[off + 1] = ((value ushr 8) and 0xFF).toByte()
        b[off + 2] = ((value ushr 16) and 0xFF).toByte()
        b[off + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readI64FromBytes(b: ByteArray, off: Int): Long {
        checkByteRange(b, off, 8)
        return (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24) or
            ((b[off + 4].toLong() and 0xFFL) shl 32) or
            ((b[off + 5].toLong() and 0xFFL) shl 40) or
            ((b[off + 6].toLong() and 0xFFL) shl 48) or
            ((b[off + 7].toLong() and 0xFFL) shl 56)
    }

    private fun writeI64ToBytes(b: ByteArray, off: Int, value: Long) {
        checkByteRange(b, off, 8)
        b[off] = (value and 0xFFL).toByte()
        b[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        b[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        b[off + 3] = ((value ushr 24) and 0xFFL).toByte()
        b[off + 4] = ((value ushr 32) and 0xFFL).toByte()
        b[off + 5] = ((value ushr 40) and 0xFFL).toByte()
        b[off + 6] = ((value ushr 48) and 0xFFL).toByte()
        b[off + 7] = ((value ushr 56) and 0xFFL).toByte()
    }

    private fun readF64FromBytes(b: ByteArray, off: Int): Double = Double.fromBits(readI64FromBytes(b, off))

    private fun writeF64ToBytes(b: ByteArray, off: Int, value: Double) = writeI64ToBytes(b, off, value.toRawBits())

    private fun readI32(reg: Int): Int = readI64(reg).toInt()

    private fun writeI32(reg: Int, value: Int) {
        if (regKinds[reg] <= FlattenedFunctionLayout.KIND_I64) {
            writeI64(reg, value.toLong())
        } else if (regKinds[reg] <= FlattenedFunctionLayout.KIND_F64) {
            writeF64(reg, value.toDouble())
        } else {
            writeBoxed(reg, value)
        }
    }

    private fun evalCmpInt(a: Int, b: Int, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun evalCmpUInt(a: UInt, b: UInt, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun evalCmpULong(a: ULong, b: ULong, predicate: DynamoCmpPredicate): Boolean = when (predicate) {
        DynamoCmpPredicate.EQ -> a == b
        DynamoCmpPredicate.NE -> a != b
        DynamoCmpPredicate.LT -> a < b
        DynamoCmpPredicate.LE -> a <= b
        DynamoCmpPredicate.GT -> a > b
        DynamoCmpPredicate.GE -> a >= b
    }

    private fun execDynamicOp(instr: DynamoInstruction, symbols: Array<String>) {
        when (instr.opcode) {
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
            }
            DynamoOpcode.DYN_CONCAT -> {
                val res = hooks.dynamicConcat(readBoxed(instr.srcA), readBoxed(instr.srcB))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.STR_CONCAT_N -> {
                val parts = readArgs(instr.argRegs)
                val res = hooks.concatStrings(parts)
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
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
            }
            DynamoOpcode.DYN_NEG,
            DynamoOpcode.DYN_POS,
            DynamoOpcode.DYN_BIT_NOT,
            DynamoOpcode.DYN_NOT -> {
                val res = hooks.dynamicUnary(instr.opcode, readBoxed(instr.srcA))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.DYN_TO_BOOL -> writeBool(instr.dst, hooks.isTruthy(readBoxed(instr.srcA)))
            DynamoOpcode.DYN_TYPEOF -> writeBoxed(instr.dst, hooks.typeOf(readBoxed(instr.srcA)))
            DynamoOpcode.DYN_INSTANCEOF -> {
                val target = if (instr.srcB >= 0) readBoxed(instr.srcB) else null
                val typeName = if (instr.symbolIndex >= 0) symbols[instr.symbolIndex] else null
                writeBool(instr.dst, hooks.instanceOf(readBoxed(instr.srcA), target, typeName))
            }
            else -> {
                // DYN_CAST
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                writeBoxed(instr.dst, hooks.cast(readBoxed(instr.srcA), targetType))
            }
        }
        pc++
    }

    private fun runInternalClassConstructor(
        clsEntry: DynamoInterpreter.CompiledClassEntry,
        instance: Any,
        args: Array<Any?>
    ) {
        val (ctorDecl, ctorFn) = clsEntry.constructors.firstOrNull {
            it.first.function.params.size == args.size
        } ?: clsEntry.constructors.first()
        val superName = clsEntry.decl.superClass
        if (superName != null) {
            val superEntry = interpreter.findCompiledClass(superName)
            if (superEntry != null && !superEntry.decl.isExported && superEntry.constructors.isNotEmpty()) {
                val superArgCount = ctorDecl.superArgCount.coerceIn(0, args.size)
                runInternalClassConstructor(superEntry, instance, args.copyOfRange(0, superArgCount))
            }
        }
        ctorFn.invoke(args, instance)
    }

    private fun execObjectAndEnv(instr: DynamoInstruction, symbols: Array<String>) {
        when (instr.opcode) {
            DynamoOpcode.NEW_OBJECT -> {
                val className = if (instr.symbolIndex >= 0) symbols[instr.symbolIndex] else null
                val res = hooks.newObject(className)
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.NEW_ARRAY -> {
                val res = hooks.newArray(readArgs(instr.argRegs))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.NEW_INSTANCE -> {
                val className = symbols[instr.symbolIndex]
                val callArgs = readArgs(instr.argRegs)
                val clsEntry = interpreter.findCompiledClass(className)
                val res = if (clsEntry != null && !clsEntry.decl.isExported && clsEntry.constructors.isNotEmpty()) {
                    val instance = hooks.newObject(className)
                    runInternalClassConstructor(clsEntry, instance, callArgs)
                    instance
                } else {
                    hooks.newInstance(className, callArgs)
                }
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.CONSTRUCT -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val callee = readBoxed(instr.srcA)
                val res = hooks.construct(callee, readArgs(instr.argRegs))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.GET_FIELD -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val res = hooks.getProperty(readBoxed(instr.srcA), symbols[instr.symbolIndex])
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.SET_FIELD -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                hooks.setProperty(readBoxed(instr.srcA), symbols[instr.symbolIndex], readBoxed(instr.srcB))
            }
            DynamoOpcode.GET_PROP_IC -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val ic = icSlots[instr.icSlot]
                val prevH = ic.hitCount
                val res = ic.getProperty(readBoxed(instr.srcA), hooks)
                if (ic.hitCount > prevH) stats.recordIcHit() else stats.recordIcMiss()
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.SET_PROP_IC -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val ic = icSlots[instr.icSlot]
                val prevH = ic.hitCount
                ic.setProperty(readBoxed(instr.srcA), readBoxed(instr.srcB), hooks)
                if (ic.hitCount > prevH) stats.recordIcHit() else stats.recordIcMiss()
            }
            DynamoOpcode.GET_INDEX -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val res = hooks.getIndex(readBoxed(instr.srcA), readBoxed(instr.srcB))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.SET_INDEX -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                hooks.setIndex(readBoxed(instr.srcA), readBoxed(instr.srcB), readBoxed(instr.srcC))
            }
            DynamoOpcode.DELETE_PROP -> {
                val res = hooks.deleteProperty(readBoxed(instr.srcA), symbols[instr.symbolIndex])
                if (instr.dst >= 0) writeBool(instr.dst, res)
            }
            DynamoOpcode.DELETE_INDEX -> {
                val res = hooks.deleteIndex(readBoxed(instr.srcA), readBoxed(instr.srcB))
                if (instr.dst >= 0) writeBool(instr.dst, res)
            }
            DynamoOpcode.GET_STATIC -> {
                val res = hooks.getStatic(symbols[instr.symbolIndex])
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.SET_STATIC -> hooks.setStatic(symbols[instr.symbolIndex], readBoxed(instr.srcA))
            DynamoOpcode.ALLOC_CELL -> {
                val initVal = if (instr.srcA >= 0) readBoxed(instr.srcA) else null
                writeBoxed(instr.dst, hooks.allocCell(initVal))
            }
            DynamoOpcode.LOAD_CELL -> writeBoxed(instr.dst, hooks.loadCell(readBoxed(instr.srcA)))
            DynamoOpcode.STORE_CELL -> hooks.storeCell(readBoxed(instr.srcA), readBoxed(instr.srcB))
            DynamoOpcode.LOAD_ENV -> {
                val name = symbols[instr.symbolIndex]
                val capIdx = resolveCaptureSlot(instr.symbolIndex, name)
                val res = if (capIdx >= 0 && capIdx < captures.size) {
                    val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                    if (isByRef) hooks.loadCell(captures[capIdx]) else captures[capIdx]
                } else {
                    hooks.loadEnv(name)
                }
                writeBoxed(instr.dst, res)
            }
            DynamoOpcode.STORE_ENV -> {
                val name = symbols[instr.symbolIndex]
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
            }
            else -> {
                // DEFINE_ENV
                hooks.defineEnv(symbols[instr.symbolIndex], readBoxed(instr.srcA))
            }
        }
        pc++
    }

    private fun execCallAndClosure(
        instr: DynamoInstruction,
        symbols: Array<String>,
        directTargets: Array<DynamoInterpretedFunction?>?
    ) {
        when (instr.opcode) {
            DynamoOpcode.CALL_DIRECT -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val fnName = symbols[instr.symbolIndex]
                val callArgs = readArgs(instr.argRegs)
                val targetFn = directTargets?.get(pc)
                    ?: functionLookup[fnName]
                    ?: interpreter.findCompiledFunction(fnName)
                val res = if (targetFn != null) {
                    targetFn.invoke(callArgs, null)
                } else {
                    hooks.callDirect(fnName, callArgs)
                }
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.CALL_VIRTUAL -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val res = hooks.callMethod(readBoxed(instr.srcA), symbols[instr.symbolIndex], readArgs(instr.argRegs))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.CALL_METHOD_IC -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val res = executeCallMethodIc(instr, symbols[instr.symbolIndex])
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.CALL_DYNAMIC -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val callee = readBoxed(instr.srcA)
                val callReceiver = if (instr.srcB >= 0) readBoxed(instr.srcB) else null
                val res = hooks.callDynamic(callee, callReceiver, readArgs(instr.argRegs))
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            DynamoOpcode.CALL_INDIRECT_TABLE -> {
                if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
                val tableIndex = readI32(instr.srcA)
                val callArgs = readArgs(instr.argRegs)
                val tableName = if (instr.symbolIndex >= 0 && instr.symbolIndex < symbols.size) symbols[instr.symbolIndex] else ""
                val fnId = interpreter.resolveTableTarget(tableName, tableIndex)
                val targetFn = functionLookup[fnId] ?: interpreter.findCompiledFunction(fnId)
                val res = if (targetFn != null) {
                    targetFn.invoke(callArgs, null)
                } else {
                    hooks.callDirect(fnId, callArgs)
                }
                if (instr.dst >= 0) writeBoxed(instr.dst, res)
            }
            else -> {
                // MAKE_CLOSURE
                val fnId = symbols[instr.symbolIndex]
                val compiledTarget = functionLookup[fnId] ?: interpreter.findCompiledFunction(fnId)
                val closureDecl = nestedLookup[fnId]
                    ?: compiledTarget?.declaration
                    ?: throw DynamoException(fnId, "Closure target function '$fnId' not found")
                val closureCaptures = readArgs(instr.argRegs)
                val directCompiled = compiledTarget?.takeIf {
                    it.sourceDeclaration === closureDecl || it.declaration === closureDecl
                }
                val executor: (Array<Any?>) -> Any? = if (directCompiled != null) {
                    { callArgs -> directCompiled.invokeWithCaptures(callArgs, null, closureCaptures) }
                } else {
                    { callArgs ->
                        interpreter.executeFunction(
                            fn = closureDecl,
                            args = callArgs,
                            receiver = null,
                            captures = closureCaptures,
                            functionLookup = functionLookup
                        )
                    }
                }
                writeBoxed(instr.dst, hooks.createClosure(closureDecl, closureCaptures, executor))
            }
        }
        pc++
    }

    private fun execHostSyscall(instr: DynamoInstruction, symbols: Array<String>) {
        if (instr.line >= 0) interpreter.stackTrace.updateTopLine(instr.line)
        val target = symbols[instr.symbolIndex]
        if (!instr.immBool) {
            val argValues = readArgs(instr.argRegs)
            val res = hooks.hostSyscall(target, argValues)
            if (instr.dst >= 0) writeBoxed(instr.dst, res)
        } else {
            val capId = (instr.immLong ushr 32).toInt()
            val opId = instr.immLong.toInt()
            val arena = interpreter.currentArena()
                ?: throw DynamoException(target, "No active DynamoLinearArena for arena host syscall '$target'")
            val reqOff = readI32(instr.srcA)
            val reqLen = readI32(instr.srcB)
            val respOff = readI32(instr.srcC)
            val respCap = readI32(instr.argRegs[0])
            val replyLen = hooks.hostSyscallArena(target, capId, opId, arena, reqOff, reqLen, respOff, respCap)
            if (instr.dst >= 0) writeI32(instr.dst, replyLen)
        }
        pc++
    }

    fun resumeWithThrow(thrownPayload: Any?, throwable: Throwable): Boolean {
        if (isNonCatchableFatal(throwable)) {
            isDone = true
            returnValue = Unit
            throw throwable
        }
        if (isDone || !hasStarted) {
            isDone = true
            returnValue = Unit
            throw throwable
        }
        yieldResultReg = -1
        stats.recordExceptionThrown()
        val searchFrom = consumePendingFinallyOnThrow(currentBlockId())
        if (!dispatchException(thrownPayload, throwable, searchFrom)) {
            isDone = true
            returnValue = Unit
            throw throwable
        }
        return runUntilYieldOrReturn(null)
    }

    private fun consumePendingFinallyOnThrow(curBlock: Int): Int {
        if (!hasFinallyRegions) return curBlock
        val stack = finallyStack
        if (stack != null && stack.isNotEmpty() && curBlock == stack.last().region.finallyBlock) {
            val pending = stack.removeAt(stack.lastIndex)
            val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                completedFinallyRegions = it
            }
            completed.add(pending.region)
            return pending.originBlock
        }
        if (stack == null || stack.isEmpty()) {
            completedFinallyRegions?.clear()
        }
        return curBlock
    }

    private fun performReturnWithFinally(retVal: Any?, isVoid: Boolean): Boolean {
        if (hasFinallyRegions) {
            val curBlock = currentBlockId()
            val stack = finallyStack
            if (stack != null && stack.isNotEmpty() && curBlock == stack.last().region.finallyBlock) {
                val pending = stack.removeAt(stack.lastIndex)
                val completed = completedFinallyRegions ?: HashSet<DynamoTryRegion>(2).also {
                    completedFinallyRegions = it
                }
                completed.add(pending.region)
                if (isVoid) {
                    completePendingFinally(pending)
                    return isDone
                }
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
                    pc = blockStartPcs[outer.finallyBlock]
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
            val region = findReturnFinallyRegion(curBlock)
            if (region != null) {
                val activeStack = stack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                val origin = if (curBlock == region.catchBlock) region.tryStartBlock else curBlock
                activeStack.add(
                    PendingFinally(
                        region = region,
                        action = FinallyAction.RETURN_VALUE,
                        returnValue = retVal,
                        originBlock = origin
                    )
                )
                pc = blockStartPcs[region.finallyBlock]
                return false
            }
        }
        returnValue = retVal
        isDone = true
        return true
    }

    private fun performBranchTransition(nextBlock: Int): Boolean {
        val curBlock = currentBlockId()
        if (hasFinallyRegions) {
            val stack = finallyStack
            if (stack != null && stack.isNotEmpty() && curBlock == stack.last().region.finallyBlock) {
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
            val exitRegion = findExitingFinallyRegion(curBlock, nextBlock)
            if (exitRegion != null) {
                val activeStack = stack ?: ArrayList<PendingFinally>(2).also { finallyStack = it }
                val origin = if (curBlock == exitRegion.catchBlock) exitRegion.tryStartBlock else curBlock
                activeStack.add(
                    PendingFinally(
                        region = exitRegion,
                        action = FinallyAction.JUMP_TARGET,
                        targetBlock = nextBlock,
                        originBlock = origin
                    )
                )
                pc = blockStartPcs[exitRegion.finallyBlock]
                return false
            }
        }
        transitionTo(curBlock, nextBlock)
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
                    pc = blockStartPcs[outer.finallyBlock]
                } else {
                    completedFinallyRegions?.clear()
                    transitionTo(pending.originBlock, pending.targetBlock)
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
                    pc = blockStartPcs[outer.finallyBlock]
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
                    propagateThrownDirectly = true
                    throw attachStackTraceIfNeeded(t, -1, interpreter.stackTrace)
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

    private fun attachStackTraceIfNeeded(
        t: Throwable,
        line: Int,
        activeStack: DynamoStackTraceSupport
    ): Throwable {
        if (t is DynamoException && t.stackTraceLines.isEmpty()) {
            if (line >= 0) activeStack.updateTopLine(line)
            return t.withStackTrace(activeStack.snapshot())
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
                ic.recordHit()
                stats.recordIcHit()
                val member = receiverObj.readDynamoSlot(cachedSlot)
                return if (member != null) {
                    hooks.callDynamic(member, receiverObj, callArgs)
                } else {
                    hooks.callMethod(receiverObj, methodName, callArgs)
                }
            }
            ic.recordMiss()
            stats.recordIcMiss()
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

        ic.recordMiss()
        stats.recordIcMiss()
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
                pc = blockStartPcs[region.finallyBlock]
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
                pc = blockStartPcs[region.catchBlock]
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
                pc = blockStartPcs[region.finallyBlock]
                return true
            }
        }
        return false
    }

    private fun transitionTo(fromBlock: Int, nextBlock: Int) {
        if (nextBlock <= fromBlock) {
            interpretedFunction?.recordBackEdge() ?: stats.recordLoopBackEdge()
            if ((++loopBackEdgeBudgetCounter and 0xFF) == 0) {
                hooks.onLoopBackEdge()
            }
        }
        pc = blockStartPcs[nextBlock]
    }

    private fun evalCondition(reg: Int): Boolean {
        val kind = regKinds[reg]
        val slot = regSlots[reg]
        return when {
            kind <= FlattenedFunctionLayout.KIND_I64 -> intRegs[slot] != 0L
            kind <= FlattenedFunctionLayout.KIND_F64 -> {
                val v = fpRegs[slot]
                v != 0.0 && !v.isNaN()
            }
            else -> hooks.isTruthy(objRegs[slot])
        }
    }

    private fun readArgs(argRegs: IntArray): Array<Any?> =
        if (argRegs.isEmpty()) EMPTY_ARGS else Array(argRegs.size) { i -> readBoxed(argRegs[i]) }

    private fun readI64(reg: Int): Long {
        val kind = regKinds[reg]
        val slot = regSlots[reg]
        return when {
            kind <= FlattenedFunctionLayout.KIND_I64 -> intRegs[slot]
            kind <= FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot].toLong()
            else -> DynamoValueCodec.toLong(objRegs[slot])
        }
    }

    private fun writeI64(reg: Int, value: Long) {
        val kind = regKinds[reg]
        val slot = regSlots[reg]
        val normalized = when (kind) {
            FlattenedFunctionLayout.KIND_BOOL -> if (value != 0L) 1L else 0L
            FlattenedFunctionLayout.KIND_I8 -> value.toByte().toLong()
            FlattenedFunctionLayout.KIND_U8 -> value and 0xFFL
            FlattenedFunctionLayout.KIND_I16 -> value.toShort().toLong()
            FlattenedFunctionLayout.KIND_I32 -> value.toInt().toLong()
            else -> value
        }
        when (kind) {
            FlattenedFunctionLayout.KIND_BOOL,
            FlattenedFunctionLayout.KIND_I8,
            FlattenedFunctionLayout.KIND_U8,
            FlattenedFunctionLayout.KIND_I16,
            FlattenedFunctionLayout.KIND_I32,
            FlattenedFunctionLayout.KIND_I64 -> intRegs[slot] = normalized
            FlattenedFunctionLayout.KIND_F32 -> fpRegs[slot] = normalized.toFloat().toDouble()
            FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot] = normalized.toDouble()
            else -> objRegs[slot] = normalized
        }
    }

    private fun writeBool(reg: Int, value: Boolean) {
        val kind = regKinds[reg]
        val slot = regSlots[reg]
        when {
            kind <= FlattenedFunctionLayout.KIND_I64 -> intRegs[slot] = if (value) 1L else 0L
            kind <= FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot] = if (value) 1.0 else 0.0
            else -> objRegs[slot] = value
        }
    }

    private fun readF64(reg: Int): Double {
        val kind = regKinds[reg]
        val slot = regSlots[reg]
        return when {
            kind in FlattenedFunctionLayout.KIND_F32..FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot]
            kind <= FlattenedFunctionLayout.KIND_I64 -> intRegs[slot].toDouble()
            else -> DynamoValueCodec.toDouble(objRegs[slot])
        }
    }

    private fun writeF64(reg: Int, value: Double) {
        val kind = regKinds[reg]
        val slot = regSlots[reg]
        val normalized = if (kind == FlattenedFunctionLayout.KIND_F32) value.toFloat().toDouble() else value
        when {
            kind in FlattenedFunctionLayout.KIND_F32..FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot] = normalized
            kind <= FlattenedFunctionLayout.KIND_I64 -> intRegs[slot] = normalized.toLong()
            else -> objRegs[slot] = normalized
        }
    }

    private fun readBoxed(reg: Int): Any? {
        val slot = regSlots[reg]
        return when (regKinds[reg]) {
            FlattenedFunctionLayout.KIND_BOOL -> intRegs[slot] != 0L
            FlattenedFunctionLayout.KIND_I8 -> intRegs[slot].toByte()
            FlattenedFunctionLayout.KIND_U8 -> intRegs[slot].toInt() and 0xFF
            FlattenedFunctionLayout.KIND_I16 -> intRegs[slot].toShort()
            FlattenedFunctionLayout.KIND_I32 -> intRegs[slot].toInt()
            FlattenedFunctionLayout.KIND_I64 -> intRegs[slot]
            FlattenedFunctionLayout.KIND_F32 -> fpRegs[slot].toFloat()
            FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot]
            else -> objRegs[slot]
        }
    }

    private fun writeBoxed(reg: Int, value: Any?) {
        val slot = regSlots[reg]
        when (regKinds[reg]) {
            FlattenedFunctionLayout.KIND_BOOL -> intRegs[slot] = if (DynamoValueCodec.toBoolean(value)) 1L else 0L
            FlattenedFunctionLayout.KIND_I8 -> intRegs[slot] = DynamoValueCodec.toLong(value).toByte().toLong()
            FlattenedFunctionLayout.KIND_U8 -> intRegs[slot] = DynamoValueCodec.toLong(value) and 0xFFL
            FlattenedFunctionLayout.KIND_I16 -> intRegs[slot] = DynamoValueCodec.toLong(value).toShort().toLong()
            FlattenedFunctionLayout.KIND_I32 -> intRegs[slot] = DynamoValueCodec.toInt(value).toLong()
            FlattenedFunctionLayout.KIND_I64 -> intRegs[slot] = DynamoValueCodec.toLong(value)
            FlattenedFunctionLayout.KIND_F32 -> fpRegs[slot] = DynamoValueCodec.toDouble(value).toFloat().toDouble()
            FlattenedFunctionLayout.KIND_F64 -> fpRegs[slot] = DynamoValueCodec.toDouble(value)
            else -> objRegs[slot] = value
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
        private val EMPTY_LONG_ARRAY = LongArray(0)
        private val EMPTY_DOUBLE_ARRAY = DoubleArray(0)
        private val EMPTY_OBJ_ARRAY = emptyArray<Any?>()
    }
}
