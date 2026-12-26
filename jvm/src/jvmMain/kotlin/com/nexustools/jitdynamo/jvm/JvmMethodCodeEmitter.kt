package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoLiveInterval
import com.nexustools.jitdynamo.ir.DynamoLivenessAnalyzer
import com.nexustools.jitdynamo.ir.DynamoMemoryFlags
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoTryRegion
import com.nexustools.jitdynamo.ir.DynamoType
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Emits real JVMS v55 method bytecode (`Code` attribute with `StackMapTable`, `LineNumberTable`,
 * `exception_table`, `tableswitch`/`lookupswitch`, unboxed primitive locals with live-interval slot reuse,
 * native `instanceof`/`checkcast`/catch lowering, `finally` lowering, and `invokedynamic` / DEX-compatible dispatch).
 */
class JvmMethodCodeEmitter @JvmOverloads constructor(
    private val ownerInternalName: String,
    private val methodName: String,
    private val methodDescriptor: String,
    private val isStatic: Boolean,
    private val constantPool: JvmConstantPoolBuilder,
    private val dexCompatible: Boolean = false,
    private val parentClassLoader: ClassLoader? = null,
    private val moduleSuperResolver: ((String) -> String?)? = null,
    private val requiresLoopHooks: Boolean = true
) {
    class Label {
        internal var pc: Int = -1
        val isBound: Boolean get() = pc >= 0
    }

    private data class BranchPatch(
        val patchPos: Int,
        val opcodePc: Int,
        val label: Label,
        val isWide: Boolean
    )

    private data class ExceptionEntry(
        val startLabel: Label,
        val endLabel: Label,
        val handlerLabel: Label,
        val catchClassInternalName: String?
    )

    private data class LineNumberEntry(
        val pc: Int,
        val line: Int
    )

    private sealed class ControlFlowItem(
        val origOpcodePc: Int,
        val origEnd: Int
    ) {
        var newOpcodePc: Int = origOpcodePc
    }

    private class JumpItem(
        origOpcodePc: Int,
        val opcode: Int,
        val target: Label,
        var widened: Boolean = false
    ) : ControlFlowItem(origOpcodePc, origOpcodePc + 3)

    private class TableSwitchItem(
        origOpcodePc: Int,
        origEnd: Int,
        val defaultLabel: Label,
        val low: Int,
        val high: Int,
        val caseLabels: List<Label>
    ) : ControlFlowItem(origOpcodePc, origEnd) {
        var newPad: Int = 0
    }

    private class LookupSwitchItem(
        origOpcodePc: Int,
        origEnd: Int,
        val defaultLabel: Label,
        val sortedPairs: List<Pair<Int, Label>>
    ) : ControlFlowItem(origOpcodePc, origEnd) {
        var newPad: Int = 0
    }

    internal data class ModuleCompileContext(
        val classesByName: Map<String, DynamoClassDecl> = emptyMap(),
        val interfacesByName: Map<String, DynamoInterfaceDecl> = emptyMap(),
        val enumsByName: Map<String, DynamoEnumDecl> = emptyMap(),
        val functionsByIdOrName: Map<String, JvmHooksContext.FunctionBinding> = emptyMap(),
        val knownInternalNames: Set<String> = emptySet(),
        val parentClassLoader: ClassLoader? = null,
        val requiresLoopHooks: Boolean = true
    ) {
        fun resolveSuperInternalName(internalName: String): String? {
            val cls = classesByName[internalName]
                ?: classesByName[JvmTypeDescriptor.toBinaryName(internalName)]
            if (cls != null) {
                return cls.superClass?.let { JvmTypeDescriptor.toInternalName(it) }
                    ?: JvmTypeDescriptor.OBJECT_INTERNAL
            }
            if (enumsByName.containsKey(internalName) ||
                enumsByName.containsKey(JvmTypeDescriptor.toBinaryName(internalName))
            ) {
                return "java/lang/Enum"
            }
            if (interfacesByName.containsKey(internalName) ||
                interfacesByName.containsKey(JvmTypeDescriptor.toBinaryName(internalName))
            ) {
                return JvmTypeDescriptor.OBJECT_INTERNAL
            }
            return null
        }
    }

    private sealed class SlotBucket {
        data object IntSlot : SlotBucket()
        data object LongSlot : SlotBucket()
        data object FloatSlot : SlotBucket()
        data object DoubleSlot : SlotBucket()
        data class RefSlot(val internalName: String) : SlotBucket()
    }

    private class FinallyRegionState(
        val regionIndex: Int,
        val region: DynamoTryRegion,
        val actionSlot: Int,
        val targetSlot: Int,
        val exSlot: Int,
        val epilogueLabel: Label,
        val exitTargets: MutableList<Int> = ArrayList(),
        val exitTargetIndexByBlock: HashMap<Int, Int> = HashMap(),
        var defaultDirectExitBlock: Int = -1
    ) {
        val jumpTrampolines = HashMap<Int, Label>()
        var returnTrampoline: Label? = null
        var epilogueReferenced: Boolean = false
    }

    private data class RethrowSpan(
        val startLabel: Label,
        val endLabel: Label,
        val enclosingRegions: List<Pair<Int, Boolean>>
    )

    private val code = ByteArrayOutputStream()
    private val boundLabels = ArrayList<Label>()
    private val patches = ArrayList<BranchPatch>()
    private val cfItems = ArrayList<ControlFlowItem>()
    private val exceptions = ArrayList<ExceptionEntry>()
    private val lineNumbers = ArrayList<LineNumberEntry>()
    private var lastRecordedLine = -1
    private var declaredMinLocals: Int = computeInitialParamSlots()

    val currentPc: Int
        get() = code.size()

    fun newLabel(): Label = Label()

    fun mark(label: Label) {
        require(!label.isBound) { "Label already bound at pc=${label.pc}" }
        label.pc = code.size()
        boundLabels.add(label)
    }

    fun recordLine(line: Int) {
        if (line > 0 && line != lastRecordedLine) {
            val pc = code.size()
            if (lineNumbers.isNotEmpty() && lineNumbers.last().pc == pc) {
                lineNumbers[lineNumbers.lastIndex] = LineNumberEntry(pc, line)
            } else {
                lineNumbers.add(LineNumberEntry(pc, line))
            }
            lastRecordedLine = line
        }
    }

    fun addTryCatch(start: Label, end: Label, handler: Label, catchClassInternalName: String? = null) {
        exceptions.add(ExceptionEntry(start, end, handler, catchClassInternalName))
    }

    fun ensureMinLocals(minLocals: Int) {
        if (minLocals > declaredMinLocals) {
            declaredMinLocals = minLocals
        }
    }

    // ---- Low-level JVM opcode emission ----

    fun emitOp(opcode: Int) {
        code.write(opcode)
    }

    fun emitNop() = emitOp(0x00)
    fun emitAconstNull() = emitOp(0x01)

    fun emitIconst(value: Int) {
        when (value) {
            -1 -> emitOp(0x02)
            0 -> emitOp(0x03)
            1 -> emitOp(0x04)
            2 -> emitOp(0x05)
            3 -> emitOp(0x06)
            4 -> emitOp(0x07)
            5 -> emitOp(0x08)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> {
                emitOp(0x10) // bipush
                code.write(value and 0xFF)
            }
            in Short.MIN_VALUE..Short.MAX_VALUE -> {
                emitOp(0x11) // sipush
                writeU2(value and 0xFFFF)
            }
            else -> emitLdc(constantPool.addInteger(value))
        }
    }

    fun emitLconst(value: Long) {
        when (value) {
            0L -> emitOp(0x09)
            1L -> emitOp(0x0A)
            else -> {
                emitOp(0x14) // ldc2_w
                writeU2(constantPool.addLong(value))
            }
        }
    }

    fun emitFconst(value: Float) {
        when (value) {
            0.0f -> emitOp(0x0B)
            1.0f -> emitOp(0x0C)
            2.0f -> emitOp(0x0D)
            else -> emitLdc(constantPool.addFloat(value))
        }
    }

    fun emitDconst(value: Double) {
        val bits = java.lang.Double.doubleToRawLongBits(value)
        when (bits) {
            0L -> emitOp(0x0E) // +0.0
            0x3FF0_0000_0000_0000L -> emitOp(0x0F) // 1.0
            else -> {
                emitOp(0x14) // ldc2_w
                writeU2(constantPool.addDouble(value))
            }
        }
    }

    fun emitLdc(cpIndex: Int) {
        if (cpIndex <= 0xFF) {
            emitOp(0x12)
            code.write(cpIndex)
        } else {
            emitOp(0x13)
            writeU2(cpIndex)
        }
    }

    fun emitLdcString(value: String) {
        emitLdc(constantPool.addString(value))
    }

    fun emitLdcClass(internalName: String) {
        emitLdc(constantPool.addClass(internalName))
    }

    fun emitIload(slot: Int) = emitVarInsn(0x15, 0x1A, slot)
    fun emitLload(slot: Int) = emitVarInsn(0x16, 0x1E, slot)
    fun emitFload(slot: Int) = emitVarInsn(0x17, 0x22, slot)
    fun emitDload(slot: Int) = emitVarInsn(0x18, 0x26, slot)
    fun emitAload(slot: Int) = emitVarInsn(0x19, 0x2A, slot)

    fun emitIstore(slot: Int) = emitVarInsn(0x36, 0x3B, slot)
    fun emitLstore(slot: Int) = emitVarInsn(0x37, 0x3F, slot)
    fun emitFstore(slot: Int) = emitVarInsn(0x38, 0x43, slot)
    fun emitDstore(slot: Int) = emitVarInsn(0x39, 0x47, slot)
    fun emitAstore(slot: Int) = emitVarInsn(0x3A, 0x4B, slot)

    fun emitIinc(slot: Int, increment: Int = 1) {
        if (slot in 0..0xFF && increment in Byte.MIN_VALUE..Byte.MAX_VALUE) {
            emitOp(0x84) // iinc
            code.write(slot)
            code.write(increment and 0xFF)
        } else {
            emitOp(0xC4) // wide
            emitOp(0x84)
            writeU2(slot)
            writeU2(increment and 0xFFFF)
        }
    }

    private fun emitVarInsn(baseOp: Int, shortBaseOp: Int, slot: Int) {
        if (slot in 0..3) {
            emitOp(shortBaseOp + slot)
        } else if (slot <= 0xFF) {
            emitOp(baseOp)
            code.write(slot)
        } else {
            emitOp(0xC4) // wide
            emitOp(baseOp)
            writeU2(slot)
        }
    }

    fun emitJump(opcode: Int, target: Label) {
        val opcodePc = code.size()
        emitOp(opcode)
        patches.add(BranchPatch(code.size(), opcodePc, target, isWide = false))
        cfItems.add(JumpItem(opcodePc, opcode, target))
        writeU2(0)
    }

    fun emitGoto(target: Label) = emitJump(0xA7, target)
    fun emitIfeq(target: Label) = emitJump(0x99, target)
    fun emitIfne(target: Label) = emitJump(0x9A, target)
    fun emitIflt(target: Label) = emitJump(0x9B, target)
    fun emitIfge(target: Label) = emitJump(0x9C, target)
    fun emitIfgt(target: Label) = emitJump(0x9D, target)
    fun emitIfle(target: Label) = emitJump(0x9E, target)
    fun emitIfnull(target: Label) = emitJump(0xC6, target)
    fun emitIfnonnull(target: Label) = emitJump(0xC7, target)

    fun emitTableSwitch(defaultLabel: Label, low: Int, high: Int, caseLabels: List<Label>) {
        require(caseLabels.size == high - low + 1) { "tableswitch label count mismatch" }
        val opcodePc = code.size()
        emitOp(0xAA)
        val pad = (4 - ((opcodePc + 1) % 4)) % 4
        repeat(pad) { code.write(0) }
        patches.add(BranchPatch(code.size(), opcodePc, defaultLabel, isWide = true))
        writeU4(0)
        writeU4(low)
        writeU4(high)
        for (lbl in caseLabels) {
            patches.add(BranchPatch(code.size(), opcodePc, lbl, isWide = true))
            writeU4(0)
        }
        cfItems.add(TableSwitchItem(opcodePc, code.size(), defaultLabel, low, high, caseLabels.toList()))
    }

    fun emitLookupSwitch(defaultLabel: Label, sortedPairs: List<Pair<Int, Label>>) {
        val opcodePc = code.size()
        emitOp(0xAB)
        val pad = (4 - ((opcodePc + 1) % 4)) % 4
        repeat(pad) { code.write(0) }
        patches.add(BranchPatch(code.size(), opcodePc, defaultLabel, isWide = true))
        writeU4(0)
        writeU4(sortedPairs.size)
        for ((key, lbl) in sortedPairs) {
            writeU4(key)
            patches.add(BranchPatch(code.size(), opcodePc, lbl, isWide = true))
            writeU4(0)
        }
        cfItems.add(LookupSwitchItem(opcodePc, code.size(), defaultLabel, sortedPairs.toList()))
    }

    fun emitGetStatic(ownerInternal: String, name: String, descriptor: String) {
        emitOp(0xB2)
        writeU2(constantPool.addFieldref(ownerInternal, name, descriptor))
    }

    fun emitPutStatic(ownerInternal: String, name: String, descriptor: String) {
        emitOp(0xB3)
        writeU2(constantPool.addFieldref(ownerInternal, name, descriptor))
    }

    fun emitGetField(ownerInternal: String, name: String, descriptor: String) {
        emitOp(0xB4)
        writeU2(constantPool.addFieldref(ownerInternal, name, descriptor))
    }

    fun emitPutField(ownerInternal: String, name: String, descriptor: String) {
        emitOp(0xB5)
        writeU2(constantPool.addFieldref(ownerInternal, name, descriptor))
    }

    fun emitInvokeVirtual(ownerInternal: String, name: String, descriptor: String) {
        emitOp(0xB6)
        writeU2(constantPool.addMethodref(ownerInternal, name, descriptor))
    }

    fun emitInvokeSpecial(ownerInternal: String, name: String, descriptor: String, isInterface: Boolean = false) {
        emitOp(0xB7)
        val idx = if (isInterface) {
            constantPool.addInterfaceMethodref(ownerInternal, name, descriptor)
        } else {
            constantPool.addMethodref(ownerInternal, name, descriptor)
        }
        writeU2(idx)
    }

    fun emitInvokeStatic(ownerInternal: String, name: String, descriptor: String, isInterface: Boolean = false) {
        emitOp(0xB8)
        val idx = if (isInterface) {
            constantPool.addInterfaceMethodref(ownerInternal, name, descriptor)
        } else {
            constantPool.addMethodref(ownerInternal, name, descriptor)
        }
        writeU2(idx)
    }

    fun emitInvokeInterface(ownerInternal: String, name: String, descriptor: String) {
        emitOp(0xB9)
        writeU2(constantPool.addInterfaceMethodref(ownerInternal, name, descriptor))
        val argSlots = JvmTypeDescriptor.parameterSlotCount(descriptor)
        code.write(1 + argSlots)
        code.write(0)
    }

    fun emitInvokeDynamic(
        bsmOwnerInternalName: String,
        bsmMethodName: String,
        bsmDescriptor: String,
        bsmArguments: List<Any>,
        callSiteName: String,
        callSiteDescriptor: String
    ) {
        emitOp(0xBA)
        val cpIdx = constantPool.addInvokeDynamic(
            bsmOwnerInternalName = bsmOwnerInternalName,
            bsmMethodName = bsmMethodName,
            bsmDescriptor = bsmDescriptor,
            bsmArguments = bsmArguments,
            callSiteName = callSiteName,
            callSiteDescriptor = callSiteDescriptor
        )
        writeU2(cpIdx)
        code.write(0)
        code.write(0)
    }

    fun emitNew(internalName: String) {
        emitOp(0xBB)
        writeU2(constantPool.addClass(internalName))
    }

    fun emitAnewarray(elemInternalName: String) {
        emitOp(0xBD)
        writeU2(constantPool.addClass(elemInternalName))
    }

    fun emitCheckcast(internalName: String) {
        emitOp(0xC0)
        writeU2(constantPool.addClass(internalName))
    }

    fun emitInstanceof(internalName: String) {
        emitOp(0xC1)
        writeU2(constantPool.addClass(internalName))
    }

    fun emitReturnForType(type: DynamoType) {
        when (type) {
            DynamoType.Void -> emitOp(0xB1) // return
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32 -> emitOp(0xAC) // ireturn
            DynamoType.I64 -> emitOp(0xAD) // lreturn
            DynamoType.F32 -> emitOp(0xAE) // freturn
            DynamoType.F64 -> emitOp(0xAF) // dreturn
            else -> emitOp(0xB0) // areturn
        }
    }

    // ---- IR Function Lowering ----

    internal fun emitFunctionBody(
        fn: DynamoFunctionDecl,
        moduleContext: ModuleCompileContext,
        constructorSuperClassInternal: String? = null,
        constructorSuperArgCount: Int = 0,
        constructorFieldInits: List<Triple<String, DynamoType, Any?>> = emptyList(),
        hasCapturesParam: Boolean = fn.captureNames.isNotEmpty(),
        isConstructor: Boolean = false
    ) {
        val paramSlots = computeParamSlots(fn, hasCapturesParam)
        val capturesSlot = if (hasCapturesParam) paramSlots.last() else -1

        var nextSlot = computeInitialParamSlots()
        val effectiveRegTypes = Array(fn.registerCount) { r ->
            effectiveLocalType(fn.registerTypes[r], moduleContext)
        }

        val hasFinallyRegions = fn.tryRegions.any { it.finallyBlock >= 0 }
        val (regSlots, allocatedSlots) = allocateLocalSlots(
            fn = fn,
            effectiveRegTypes = effectiveRegTypes,
            startSlot = nextSlot,
            allowSlotReuse = !hasFinallyRegions
        )
        nextSlot = allocatedSlots.nextFreeSlot

        val reachableBlocks = computeReachableBlocks(fn)
        val emittedBlockIds = fn.blocks.indices.filter { reachableBlocks[it] }
        val backEdgeTargetBlocks = if (requiresLoopHooks) {
            computeBackEdgeTargetBlocks(fn, emittedBlockIds)
        } else {
            emptySet()
        }

        val alwaysThisRegs = computeAlwaysThisRegisters(fn)
        val needsHooks = functionNeedsHooks(fn, moduleContext, alwaysThisRegs)
        val hooksSlot = if (needsHooks) nextSlot++ else -1
        val arenaSlot = if (functionUsesArenaSlot(fn, effectiveRegTypes)) nextSlot++ else -1
        val loopBackEdgeSlot = if (backEdgeTargetBlocks.isNotEmpty()) nextSlot++ else -1
        val pendingExSlot = if (fn.tryRegions.isNotEmpty()) nextSlot++ else -1
        val tempExSlot = if (fn.tryRegions.isNotEmpty()) nextSlot++ else -1

        val sortedRegions = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
        val finallyStates = ArrayList<FinallyRegionState>()
        val finallyByRegionIdx = HashMap<Int, FinallyRegionState>()
        val finallyByBlockId = HashMap<Int, FinallyRegionState>()
        val finallyRetSlot: Int = if (hasFinallyRegions && !isConstructor && fn.returnType != DynamoType.Void) {
            nextSlot.also { nextSlot += JvmTypeDescriptor.slotSize(effectiveLocalType(fn.returnType, moduleContext)) }
        } else {
            -1
        }
        val effectiveReturnType = if (!isConstructor && fn.returnType != DynamoType.Void) {
            effectiveLocalType(fn.returnType, moduleContext)
        } else {
            DynamoType.Void
        }

        if (hasFinallyRegions) {
            for (rIdx in sortedRegions.indices) {
                val region = sortedRegions[rIdx]
                if (region.finallyBlock >= 0) {
                    val actionSlot = nextSlot++
                    val targetSlot = nextSlot++
                    val exSlot = nextSlot++
                    val state = FinallyRegionState(
                        regionIndex = rIdx,
                        region = region,
                        actionSlot = actionSlot,
                        targetSlot = targetSlot,
                        exSlot = exSlot,
                        epilogueLabel = newLabel()
                    )
                    finallyStates.add(state)
                    finallyByRegionIdx[rIdx] = state
                    finallyByBlockId[region.finallyBlock] = state
                }
            }
        }
        ensureMinLocals(nextSlot)

        // 1. Constructor super.<init> and instance field initializers
        if (isConstructor && constructorSuperClassInternal != null) {
            emitAload(0)
            val superParams = fn.params.take(constructorSuperArgCount)
            for (i in superParams.indices) {
                loadParamSlot(paramSlots[i], superParams[i].type)
            }
            val superDesc = JvmTypeDescriptor.methodDescriptor(superParams.map { it.type }, DynamoType.Void)
            emitInvokeSpecial(constructorSuperClassInternal, "<init>", superDesc)

            for ((fieldName, fieldType, initialValue) in constructorFieldInits) {
                emitAload(0)
                emitConstantValue(initialValue, fieldType)
                emitPutField(ownerInternalName, fieldName, JvmTypeDescriptor.descriptorOf(fieldType))
            }
        }

        // 2. Prologue: resolve hooks (if needed), init exception & finally slots, zero-init allocated local slots
        if (hooksSlot >= 0) {
            emitLdcClass(ownerInternalName)
            emitInvokeStatic(
                JvmDynamoRuntimeSupport.INTERNAL_NAME,
                "resolveHooks",
                "(Ljava/lang/Class;)Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;"
            )
            emitAstore(hooksSlot)
        }
        if (arenaSlot >= 0) {
            emitInvokeStatic(
                JvmDynamoRuntimeSupport.INTERNAL_NAME,
                "currentArenaOrNull",
                "()Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;"
            )
            emitAstore(arenaSlot)
        }
        if (loopBackEdgeSlot >= 0) {
            emitIconst(0)
            emitIstore(loopBackEdgeSlot)
        }
        if (pendingExSlot >= 0) {
            emitAconstNull()
            emitAstore(pendingExSlot)
            emitAconstNull()
            emitAstore(tempExSlot)
        }
        if (finallyRetSlot >= 0) {
            emitZeroValue(effectiveReturnType)
            storeRegSlot(finallyRetSlot, effectiveReturnType)
        }
        for (state in finallyStates) {
            emitIconst(-1)
            emitIstore(state.actionSlot)
            emitIconst(0)
            emitIstore(state.targetSlot)
            emitAconstNull()
            emitAstore(state.exSlot)
        }
        for ((slot, slotType) in allocatedSlots.uniqueSlots) {
            emitZeroValue(slotType)
            storeRegSlot(slot, slotType)
        }
        // Guarantee bb0 starts at pc > 0 so back-edges to bb0 always have valid StackMapTable offsets
        if (currentPc == 0) {
            emitNop()
        }

        // 3. Determine reachable blocks and emit normal blocks
        val blockLabels = Array(fn.blocks.size) { newLabel() }
        val blockEndLabels = Array(fn.blocks.size) { newLabel() }

        fun findExitingFinally(fromBlock: Int, targetBlock: Int): FinallyRegionState? {
            for (state in finallyStates) {
                val region = state.region
                if (fromBlock == region.finallyBlock) continue
                val inTry = fromBlock in region.tryStartBlock..region.tryEndBlock
                val inCatch = fromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
                if (inTry) {
                    if (targetBlock !in region.tryStartBlock..region.tryEndBlock &&
                        targetBlock != region.catchBlock &&
                        targetBlock != region.finallyBlock
                    ) {
                        return state
                    }
                } else if (inCatch) {
                    if (targetBlock != region.catchBlock && targetBlock != region.finallyBlock) {
                        return state
                    }
                }
            }
            return null
        }

        fun findReturnFinally(fromBlock: Int): FinallyRegionState? {
            for (state in finallyStates) {
                val region = state.region
                if (fromBlock == region.finallyBlock) continue
                val inTry = fromBlock in region.tryStartBlock..region.tryEndBlock
                val inCatch = fromBlock == region.catchBlock && region.catchBlock != region.finallyBlock
                if (inTry || inCatch) {
                    return state
                }
            }
            return null
        }

        fun findEnclosingFinallyForRegion(inner: FinallyRegionState): FinallyRegionState? {
            for (outer in finallyStates) {
                if (outer.regionIndex <= inner.regionIndex) continue
                val outerReg = outer.region
                val innerReg = inner.region
                val inOuterTry = innerReg.tryStartBlock in outerReg.tryStartBlock..outerReg.tryEndBlock &&
                    innerReg.tryEndBlock in outerReg.tryStartBlock..outerReg.tryEndBlock
                val inOuterCatch = innerReg.tryStartBlock == outerReg.catchBlock &&
                    outerReg.catchBlock != outerReg.finallyBlock
                if (inOuterTry || inOuterCatch) {
                    return outer
                }
            }
            return null
        }

        fun resolveBranchLabel(fromBlock: Int, targetBlock: Int): Label {
            val owningFinally = finallyByBlockId[fromBlock]
            if (owningFinally != null) {
                if (targetBlock == fromBlock) {
                    return blockLabels[targetBlock]
                }
                owningFinally.defaultDirectExitBlock = targetBlock
                if (targetBlock !in owningFinally.exitTargetIndexByBlock) {
                    owningFinally.exitTargetIndexByBlock[targetBlock] = owningFinally.exitTargets.size
                    owningFinally.exitTargets.add(targetBlock)
                }
                owningFinally.epilogueReferenced = true
                return owningFinally.epilogueLabel
            }
            val exiting = findExitingFinally(fromBlock, targetBlock) ?: return blockLabels[targetBlock]
            return exiting.jumpTrampolines.getOrPut(targetBlock) {
                if (targetBlock !in exiting.exitTargetIndexByBlock) {
                    exiting.exitTargetIndexByBlock[targetBlock] = exiting.exitTargets.size
                    exiting.exitTargets.add(targetBlock)
                }
                newLabel()
            }
        }

        fun resolveReturnFinallyState(fromBlock: Int): FinallyRegionState? = findReturnFinally(fromBlock)

        for (idx in emittedBlockIds.indices) {
            val bId = emittedBlockIds[idx]
            val nextEmittedId = emittedBlockIds.getOrNull(idx + 1) ?: -1
            val block = fn.blocks[bId]
            val blockThisRegs = HashSet(alwaysThisRegs)
            val owningFinally = finallyByBlockId[bId]
            mark(blockLabels[bId])
            if (bId in backEdgeTargetBlocks) {
                emitLoopBackEdgeCheck(loopBackEdgeSlot, hooksSlot)
            }
            for (instr in block.instructions) {
                if (instr.line > 0) recordLine(instr.line)
                if (owningFinally != null && instr.opcode == DynamoOpcode.RETURN_VOID) {
                    owningFinally.epilogueReferenced = true
                    emitGoto(owningFinally.epilogueLabel)
                } else if (owningFinally != null && instr.opcode == DynamoOpcode.RETURN) {
                    val outerFinally = findEnclosingFinallyForRegion(owningFinally)
                    if (outerFinally != null) {
                        if (!isConstructor && fn.returnType != DynamoType.Void) {
                            loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                            emitConvert(effectiveRegTypes[instr.srcA], effectiveReturnType)
                            storeRegSlot(finallyRetSlot, effectiveReturnType)
                        }
                        val retTramp = outerFinally.returnTrampoline ?: newLabel().also { outerFinally.returnTrampoline = it }
                        emitGoto(retTramp)
                    } else {
                        emitInstruction(
                            fn = fn,
                            blockId = bId,
                            instr = instr,
                            nextEmittedBlockId = nextEmittedId,
                            blockLabels = blockLabels,
                            paramSlots = paramSlots,
                            capturesSlot = capturesSlot,
                            regSlots = regSlots,
                            effectiveRegTypes = effectiveRegTypes,
                            hooksSlot = hooksSlot,
                            arenaSlot = arenaSlot,
                            pendingExSlot = pendingExSlot,
                            isConstructor = isConstructor,
                            moduleContext = moduleContext,
                            knownThisRegs = blockThisRegs,
                            branchLabelResolver = ::resolveBranchLabel
                        )
                    }
                } else if (owningFinally == null &&
                    (instr.opcode == DynamoOpcode.RETURN || instr.opcode == DynamoOpcode.RETURN_VOID) &&
                    resolveReturnFinallyState(bId) != null
                ) {
                    val retFinally = resolveReturnFinallyState(bId)!!
                    if (finallyRetSlot >= 0) {
                        if (instr.opcode == DynamoOpcode.RETURN) {
                            loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                            emitConvert(effectiveRegTypes[instr.srcA], effectiveReturnType)
                        } else if (fn.returnType == DynamoType.Dynamic) {
                            emitGetStatic("kotlin/Unit", "INSTANCE", "Lkotlin/Unit;")
                        } else {
                            emitZeroValue(effectiveReturnType)
                        }
                        storeRegSlot(finallyRetSlot, effectiveReturnType)
                    }
                    val retTramp = retFinally.returnTrampoline ?: newLabel().also { retFinally.returnTrampoline = it }
                    emitGoto(retTramp)
                } else {
                    emitInstruction(
                        fn = fn,
                        blockId = bId,
                        instr = instr,
                        nextEmittedBlockId = nextEmittedId,
                        blockLabels = blockLabels,
                        paramSlots = paramSlots,
                        capturesSlot = capturesSlot,
                        regSlots = regSlots,
                        effectiveRegTypes = effectiveRegTypes,
                        hooksSlot = hooksSlot,
                        arenaSlot = arenaSlot,
                        pendingExSlot = pendingExSlot,
                        isConstructor = isConstructor,
                        moduleContext = moduleContext,
                        knownThisRegs = blockThisRegs,
                        branchLabelResolver = ::resolveBranchLabel
                    )
                }
                updateThisRegsForInstruction(instr, blockThisRegs)
            }
            mark(blockEndLabels[bId])
        }

        // 4. Emit finally trampolines and epilogues (plus nested rethrow tracking)
        val rethrowSpans = ArrayList<RethrowSpan>()

        for (state in finallyStates) {
            for ((targetBlock, trampLabel) in state.jumpTrampolines) {
                mark(trampLabel)
                emitIconst(0)
                emitIstore(state.actionSlot)
                emitIconst(state.exitTargetIndexByBlock.getValue(targetBlock))
                emitIstore(state.targetSlot)
                emitGoto(blockLabels[state.region.finallyBlock])
            }
            state.returnTrampoline?.let { retTramp ->
                mark(retTramp)
                emitIconst(1)
                emitIstore(state.actionSlot)
                emitGoto(blockLabels[state.region.finallyBlock])
            }

            // Epilogue for `state.region.finallyBlock` (only emit if referenced by RETURN_VOID so dead bytecode never breaks verification)
            if (!state.epilogueReferenced) continue
            mark(state.epilogueLabel)
            val notRethrowLbl = newLabel()
            val notReturnLbl = newLabel()
            emitIload(state.actionSlot)
            emitIconst(2)
            emitJump(0xA0, notRethrowLbl) // if_icmpne
            // Action 2: rethrow pending exception
            val rethrowStart = newLabel()
            val rethrowEnd = newLabel()
            mark(rethrowStart)
            emitAload(state.exSlot)
            emitOp(0xBF) // athrow
            mark(rethrowEnd)
            val enclosing = ArrayList<Pair<Int, Boolean>>()
            for (outerIdx in sortedRegions.indices) {
                if (outerIdx <= state.regionIndex) continue
                val outer = sortedRegions[outerIdx]
                val inner = state.region
                val inTry = inner.tryStartBlock in outer.tryStartBlock..outer.tryEndBlock &&
                    inner.tryEndBlock in outer.tryStartBlock..outer.tryEndBlock
                val inCatch = inner.tryStartBlock == outer.catchBlock && outer.catchBlock != outer.finallyBlock
                if (inTry || inCatch) {
                    enclosing.add(outerIdx to (!inTry && inCatch))
                }
            }
            if (enclosing.isNotEmpty()) {
                rethrowSpans.add(RethrowSpan(rethrowStart, rethrowEnd, enclosing))
            }

            // Action 1: return
            mark(notRethrowLbl)
            emitIload(state.actionSlot)
            emitIconst(1)
            emitJump(0xA0, notReturnLbl) // if_icmpne
            val outerForReturn = findEnclosingFinallyForRegion(state)
            if (outerForReturn != null) {
                val outerRetTramp = outerForReturn.returnTrampoline
                    ?: newLabel().also { outerForReturn.returnTrampoline = it }
                emitGoto(outerRetTramp)
            } else if (isConstructor || fn.returnType == DynamoType.Void) {
                emitOp(0xB1)
            } else {
                loadRegSlot(finallyRetSlot, effectiveReturnType)
                emitReturnForType(fn.returnType)
            }

            // Action 0 (or -1 direct exit)
            mark(notReturnLbl)
            if (state.exitTargets.isEmpty()) {
                if (isConstructor || fn.returnType == DynamoType.Void) {
                    emitOp(0xB1)
                } else {
                    emitZeroValue(fn.returnType)
                    emitReturnForType(fn.returnType)
                }
            } else if (state.exitTargets.size == 1) {
                val targetBlock = state.exitTargets[0]
                val outerExit = findExitingFinally(state.region.tryStartBlock, targetBlock)
                if (outerExit != null && outerExit.regionIndex > state.regionIndex) {
                    val outerTramp = outerExit.jumpTrampolines.getOrPut(targetBlock) {
                        if (targetBlock !in outerExit.exitTargetIndexByBlock) {
                            outerExit.exitTargetIndexByBlock[targetBlock] = outerExit.exitTargets.size
                            outerExit.exitTargets.add(targetBlock)
                        }
                        newLabel()
                    }
                    emitGoto(outerTramp)
                } else {
                    emitGoto(blockLabels[targetBlock])
                }
            } else {
                val caseLabels = ArrayList<Label>(state.exitTargets.size)
                val targetTrampolines = ArrayList<Pair<Label, Int>>()
                for (targetBlock in state.exitTargets) {
                    val outerExit = findExitingFinally(state.region.tryStartBlock, targetBlock)
                    if (outerExit != null && outerExit.regionIndex > state.regionIndex) {
                        val outerTramp = outerExit.jumpTrampolines.getOrPut(targetBlock) {
                            if (targetBlock !in outerExit.exitTargetIndexByBlock) {
                                outerExit.exitTargetIndexByBlock[targetBlock] = outerExit.exitTargets.size
                                outerExit.exitTargets.add(targetBlock)
                            }
                            newLabel()
                        }
                        caseLabels.add(outerTramp)
                    } else {
                        caseLabels.add(blockLabels[targetBlock])
                        targetTrampolines.add(blockLabels[targetBlock] to targetBlock)
                    }
                }
                val defaultLbl = if (state.defaultDirectExitBlock >= 0) {
                    caseLabels[state.exitTargetIndexByBlock.getValue(state.defaultDirectExitBlock)]
                } else {
                    caseLabels[0]
                }
                emitIload(state.targetSlot)
                emitTableSwitch(defaultLbl, 0, caseLabels.size - 1, caseLabels)
            }
        }

        // 5. Emit contiguous exception-handler dispatch chains (innermost-first) AFTER normal & finally blocks
        emitTryCatchDispatchChains(
            fn = fn,
            sortedRegions = sortedRegions,
            reachableBlocks = reachableBlocks,
            emittedBlockIds = emittedBlockIds,
            blockLabels = blockLabels,
            blockEndLabels = blockEndLabels,
            regSlots = regSlots,
            effectiveRegTypes = effectiveRegTypes,
            hooksSlot = hooksSlot,
            pendingExSlot = pendingExSlot,
            tempExSlot = tempExSlot,
            finallyByRegionIdx = finallyByRegionIdx,
            rethrowSpans = rethrowSpans,
            moduleContext = moduleContext
        )
    }

    private fun emitTryCatchDispatchChains(
        fn: DynamoFunctionDecl,
        sortedRegions: List<DynamoTryRegion>,
        reachableBlocks: BooleanArray,
        emittedBlockIds: List<Int>,
        blockLabels: Array<Label>,
        blockEndLabels: Array<Label>,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        hooksSlot: Int,
        arenaSlot: Int = -1,
        pendingExSlot: Int,
        tempExSlot: Int,
        finallyByRegionIdx: Map<Int, FinallyRegionState>,
        rethrowSpans: List<RethrowSpan>,
        moduleContext: ModuleCompileContext
    ) {
        if (fn.tryRegions.isNotEmpty()) {
            data class CatchRequirement(
                val regionIndex: Int,
                val fromCatchBody: Boolean
            )

            val nativeCatchHandlerCache = HashMap<Triple<Int, String, Int>, Label>()
            val chainLabelCache = HashMap<List<CatchRequirement>, Label>()

            fun emitRequirementsForSpan(startLbl: Label, endLbl: Label, reqs: List<CatchRequirement>) {
                if (reqs.isEmpty()) return

                // Emit leading pure native Throwable catches directly into exception_table
                var splitIdx = 0
                while (splitIdx < reqs.size) {
                    val req = reqs[splitIdx]
                    if (req.fromCatchBody) break
                    val region = sortedRegions[req.regionIndex]
                    if (region.finallyBlock >= 0) break
                    val nativeInternal = region.catchTypeFqn?.let {
                        resolveKnownThrowableInternalName(it, moduleContext)
                    } ?: break

                    val handlerLbl = nativeCatchHandlerCache.getOrPut(
                        Triple(req.regionIndex, nativeInternal, region.catchBlock)
                    ) {
                        val lbl = newLabel()
                        mark(lbl)
                        emitAstore(pendingExSlot)
                        if (region.catchReg >= 0) {
                            emitAload(pendingExSlot)
                            emitConvert(DynamoType.Dynamic, effectiveRegTypes[region.catchReg])
                            storeRegSlot(regSlots[region.catchReg], effectiveRegTypes[region.catchReg])
                        }
                        emitGoto(blockLabels[region.catchBlock])
                        lbl
                    }
                    addTryCatch(startLbl, endLbl, handlerLbl, nativeInternal)
                    splitIdx++
                }

                val remaining = reqs.subList(splitIdx, reqs.size)
                if (remaining.isEmpty()) return

                val chainLabel = chainLabelCache.getOrPut(remaining.toList()) {
                    val lbl = newLabel()
                    mark(lbl)
                    emitAstore(tempExSlot)

                    val needsUnwrap = remaining.any { req ->
                        if (req.fromCatchBody) return@any false
                        val region = sortedRegions[req.regionIndex]
                        val pureFin = region.finallyBlock >= 0 &&
                            region.catchBlock == region.finallyBlock &&
                            !blockHasCatchInstruction(fn, region.finallyBlock)
                        if (pureFin) return@any false
                        val nativeInternal = region.catchTypeFqn?.let {
                            resolveKnownThrowableInternalName(it, moduleContext)
                        }
                        nativeInternal == null
                    }
                    if (needsUnwrap) {
                        emitAload(hooksSlot)
                        emitAload(tempExSlot)
                        emitInvokeStatic(
                            JvmDynamoRuntimeSupport.INTERNAL_NAME,
                            "unwrapException",
                            "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/Throwable;)Ljava/lang/Object;"
                        )
                        emitAstore(pendingExSlot)
                    }

                    var chainTerminated = false
                    for (req in remaining) {
                        val region = sortedRegions[req.regionIndex]
                        val finState = finallyByRegionIdx[req.regionIndex]
                        if (req.fromCatchBody) {
                            // Any throw inside catchBlock must execute finallyBlock with RETHROW
                            if (finState != null) {
                                emitAload(tempExSlot)
                                emitAstore(finState.exSlot)
                                emitIconst(2)
                                emitIstore(finState.actionSlot)
                                emitGoto(blockLabels[finState.region.finallyBlock])
                                chainTerminated = true
                                break
                            }
                            continue
                        }

                        val pureFinally = region.finallyBlock >= 0 &&
                            region.catchBlock == region.finallyBlock &&
                            !blockHasCatchInstruction(fn, region.finallyBlock)
                        if (pureFinally && finState != null) {
                            emitAload(tempExSlot)
                            emitAstore(finState.exSlot)
                            emitIconst(2)
                            emitIstore(finState.actionSlot)
                            emitGoto(blockLabels[finState.region.finallyBlock])
                            chainTerminated = true
                            break
                        }

                        val nextCheckLabel = newLabel()
                        val nativeInternal = region.catchTypeFqn?.let {
                            resolveKnownThrowableInternalName(it, moduleContext)
                        }
                        if (nativeInternal != null) {
                            emitAload(tempExSlot)
                            emitInstanceof(nativeInternal)
                            emitIfeq(nextCheckLabel)
                            emitAload(tempExSlot)
                            emitAstore(pendingExSlot)
                        } else {
                            emitAload(hooksSlot)
                            emitAload(pendingExSlot)
                            if (region.catchTypeFqn != null) {
                                emitLdcString(region.catchTypeFqn!!)
                            } else {
                                emitAconstNull()
                            }
                            emitInvokeInterface(
                                HOOKS_INTERNAL,
                                "matchesExceptionType",
                                "(Ljava/lang/Object;Ljava/lang/String;)Z"
                            )
                            emitIfeq(nextCheckLabel)
                        }

                        if (region.catchReg >= 0) {
                            emitAload(pendingExSlot)
                            emitConvert(DynamoType.Dynamic, effectiveRegTypes[region.catchReg])
                            storeRegSlot(regSlots[region.catchReg], effectiveRegTypes[region.catchReg])
                        }
                        emitGoto(blockLabels[region.catchBlock])
                        mark(nextCheckLabel)

                        // If catch did not match and this region has a finally block, enter finally with RETHROW
                        if (finState != null) {
                            emitAload(tempExSlot)
                            emitAstore(finState.exSlot)
                            emitIconst(2)
                            emitIstore(finState.actionSlot)
                            emitGoto(blockLabels[finState.region.finallyBlock])
                            chainTerminated = true
                            break
                        }
                    }

                    // None of the covering regions matched (and no finally intercepted): rethrow original Throwable
                    if (!chainTerminated) {
                        emitAload(tempExSlot)
                        emitOp(0xBF) // athrow
                    }
                    lbl
                }
                addTryCatch(startLbl, endLbl, chainLabel, null)
            }

            var spanStartBlock = -1
            var spanEndBlock = -1
            var spanReqs: List<CatchRequirement> = emptyList()

            fun flushSpan() {
                if (spanStartBlock < 0 || spanReqs.isEmpty()) return
                if (blockLabels[spanStartBlock].pc >= blockEndLabels[spanEndBlock].pc) return
                emitRequirementsForSpan(blockLabels[spanStartBlock], blockEndLabels[spanEndBlock], spanReqs)
            }

            for (bId in emittedBlockIds) {
                val reqs = ArrayList<CatchRequirement>()
                for (rIdx in sortedRegions.indices) {
                    val region = sortedRegions[rIdx]
                    if (bId in region.tryStartBlock..region.tryEndBlock &&
                        reachableBlocks.getOrElse(region.catchBlock) { false }
                    ) {
                        reqs.add(CatchRequirement(rIdx, fromCatchBody = false))
                    } else if (region.finallyBlock >= 0 &&
                        bId == region.catchBlock &&
                        region.catchBlock != region.finallyBlock &&
                        reachableBlocks.getOrElse(region.finallyBlock) { false }
                    ) {
                        reqs.add(CatchRequirement(rIdx, fromCatchBody = true))
                    }
                }
                if (reqs == spanReqs && spanStartBlock >= 0) {
                    spanEndBlock = bId
                } else {
                    flushSpan()
                    spanStartBlock = bId
                    spanEndBlock = bId
                    spanReqs = reqs
                }
            }
            flushSpan()

            for (rSpan in rethrowSpans) {
                if (rSpan.startLabel.pc < rSpan.endLabel.pc) {
                    emitRequirementsForSpan(
                        rSpan.startLabel,
                        rSpan.endLabel,
                        rSpan.enclosingRegions.map { (idx, fromCatch) -> CatchRequirement(idx, fromCatchBody = fromCatch) }
                    )
                }
            }
        }
    }

    internal fun emitGeneratorWrapperAndStep(
        fn: DynamoFunctionDecl,
        stepMethodName: String,
        hasCapturesParam: Boolean = fn.captureNames.isNotEmpty()
    ) {
        val paramSlots = computeParamSlots(fn, hasCapturesParam)
        val capturesSlot = if (hasCapturesParam) paramSlots.last() else -1
        emitLdcClass(ownerInternalName)
        emitLdcString(stepMethodName)
        emitIconst(fn.registerCount)

        emitIconst(fn.params.size)
        emitAnewarray(JvmTypeDescriptor.OBJECT_INTERNAL)
        for (i in fn.params.indices) {
            emitOp(0x59) // dup
            emitIconst(i)
            loadParamSlot(paramSlots[i], fn.params[i].type)
            emitConvert(fn.params[i].type, DynamoType.Dynamic)
            emitOp(0x53) // aastore
        }

        if (capturesSlot >= 0) {
            emitAload(capturesSlot)
        } else {
            emitIconst(0)
            emitAnewarray(JvmTypeDescriptor.OBJECT_INTERNAL)
        }

        emitInvokeStatic(
            JvmDynamoRuntimeSupport.INTERNAL_NAME,
            "createGenerator",
            "(Ljava/lang/Class;Ljava/lang/String;I[Ljava/lang/Object;[Ljava/lang/Object;)Lcom/nexustools/jitdynamo/jvm/JvmGenerator;"
        )
        emitOp(0xB0) // areturn
    }

    internal fun emitGeneratorStepBody(
        fn: DynamoFunctionDecl,
        moduleContext: ModuleCompileContext
    ) {
        val stateSlot = 0
        val sentSlot = 1
        var nextSlot = 2
        val regTypes = fn.registerTypes
        val regSlots = IntArray(fn.registerCount)
        val effectiveRegTypes = Array(fn.registerCount) { r ->
            effectiveLocalType(regTypes[r], moduleContext)
        }
        for (r in 0 until fn.registerCount) {
            regSlots[r] = nextSlot
            nextSlot += JvmTypeDescriptor.slotSize(effectiveRegTypes[r])
        }

        val reachableBlocks = computeReachableBlocks(fn)
        val emittedBlockIds = fn.blocks.indices.filter { reachableBlocks[it] }
        val backEdgeTargetBlocks = if (requiresLoopHooks) {
            computeBackEdgeTargetBlocks(fn, emittedBlockIds)
        } else {
            emptySet()
        }

        val hooksSlot = nextSlot++
        val arenaSlot = if (functionUsesArenaSlot(fn, effectiveRegTypes)) nextSlot++ else -1
        val loopBackEdgeSlot = if (backEdgeTargetBlocks.isNotEmpty()) nextSlot++ else -1
        val pendingExSlot = if (fn.tryRegions.isNotEmpty()) nextSlot++ else -1
        val tempExSlot = if (fn.tryRegions.isNotEmpty()) nextSlot++ else -1
        ensureMinLocals(nextSlot)

        emitLdcClass(ownerInternalName)
        emitInvokeStatic(
            JvmDynamoRuntimeSupport.INTERNAL_NAME,
            "resolveHooks",
            "(Ljava/lang/Class;)Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;"
        )
        emitAstore(hooksSlot)
        if (arenaSlot >= 0) {
            emitInvokeStatic(
                JvmDynamoRuntimeSupport.INTERNAL_NAME,
                "currentArenaOrNull",
                "()Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;"
            )
            emitAstore(arenaSlot)
        }
        if (loopBackEdgeSlot >= 0) {
            emitIconst(0)
            emitIstore(loopBackEdgeSlot)
        }
        if (pendingExSlot >= 0) {
            emitAconstNull()
            emitAstore(pendingExSlot)
            emitAconstNull()
            emitAstore(tempExSlot)
        }

        for (r in 0 until fn.registerCount) {
            val t = effectiveRegTypes[r]
            if (JvmTypeDescriptor.isReferenceType(t)) {
                emitAload(stateSlot)
                emitIconst(r)
                emitOp(0x32) // aaload
                emitConvert(DynamoType.Dynamic, t)
                storeRegSlot(regSlots[r], t)
            } else {
                emitAload(stateSlot)
                emitIconst(r)
                emitOp(0x32) // aaload
                val nonNull = newLabel()
                val done = newLabel()
                emitOp(0x59) // dup
                emitIfnonnull(nonNull)
                emitOp(0x57) // pop
                emitZeroValue(t)
                emitGoto(done)
                mark(nonNull)
                emitConvert(DynamoType.Dynamic, t)
                mark(done)
                storeRegSlot(regSlots[r], t)
            }
        }

        val yieldIndices = HashMap<Pair<Int, Int>, Int>()
        val resumeLabels = ArrayList<Label>()
        val state0Label = newLabel()
        for (bId in fn.blocks.indices) {
            if (!reachableBlocks[bId]) continue
            val block = fn.blocks[bId]
            for (i in block.instructions.indices) {
                if (block.instructions[i].opcode == DynamoOpcode.YIELD) {
                    val yieldId = resumeLabels.size + 1
                    yieldIndices[bId to i] = yieldId
                    resumeLabels.add(newLabel())
                }
            }
        }

        emitAload(stateSlot)
        emitIconst(fn.registerCount)
        emitOp(0x32) // aaload
        emitCheckcast("java/lang/Integer")
        emitInvokeVirtual("java/lang/Integer", "intValue", "()I")
        val allStateLabels = listOf(state0Label) + resumeLabels
        emitTableSwitch(state0Label, 0, allStateLabels.size - 1, allStateLabels)

        mark(state0Label)
        val blockLabels = Array(fn.blocks.size) { newLabel() }
        val blockEndLabels = Array(fn.blocks.size) { newLabel() }

        for (idx in emittedBlockIds.indices) {
            val bId = emittedBlockIds[idx]
            val nextEmittedId = emittedBlockIds.getOrNull(idx + 1) ?: -1
            val block = fn.blocks[bId]
            mark(blockLabels[bId])
            if (bId in backEdgeTargetBlocks) {
                emitLoopBackEdgeCheck(loopBackEdgeSlot, hooksSlot)
            }
            for (i in block.instructions.indices) {
                val instr = block.instructions[i]
                if (instr.line > 0) recordLine(instr.line)
                when (instr.opcode) {
                    DynamoOpcode.LOAD_PARAM -> {
                        val pIdx = instr.immLong.toInt()
                        if (pIdx < fn.params.size) {
                            emitAload(stateSlot)
                            emitIconst(fn.registerCount + 1)
                            emitOp(0x32) // aaload
                            emitCheckcast("[Ljava/lang/Object;")
                            emitIconst(pIdx)
                            emitOp(0x32) // aaload
                            emitConvert(DynamoType.Dynamic, effectiveRegTypes[instr.dst])
                            storeRegSlot(regSlots[instr.dst], effectiveRegTypes[instr.dst])
                        } else if ((pIdx - fn.params.size) < fn.captureNames.size) {
                            emitAload(stateSlot)
                            emitIconst(fn.registerCount + 2)
                            emitOp(0x32)
                            emitCheckcast("[Ljava/lang/Object;")
                            emitIconst(pIdx - fn.params.size)
                            emitOp(0x32)
                            emitConvert(DynamoType.Dynamic, effectiveRegTypes[instr.dst])
                            storeRegSlot(regSlots[instr.dst], effectiveRegTypes[instr.dst])
                        } else {
                            emitZeroValue(effectiveRegTypes[instr.dst])
                            storeRegSlot(regSlots[instr.dst], effectiveRegTypes[instr.dst])
                        }
                    }
                    DynamoOpcode.YIELD -> {
                        val yieldId = yieldIndices.getValue(bId to i)
                        for (r in 0 until fn.registerCount) {
                            emitAload(stateSlot)
                            emitIconst(r)
                            loadRegSlot(regSlots[r], effectiveRegTypes[r])
                            emitConvert(effectiveRegTypes[r], DynamoType.Dynamic)
                            emitOp(0x53) // aastore
                        }
                        emitAload(stateSlot)
                        emitIconst(fn.registerCount)
                        emitIconst(yieldId)
                        emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
                        emitOp(0x53) // aastore
                        if (instr.srcA >= 0) {
                            loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                            emitConvert(effectiveRegTypes[instr.srcA], DynamoType.Dynamic)
                        } else {
                            emitAconstNull()
                        }
                        emitOp(0xB0) // areturn
                        mark(resumeLabels[yieldId - 1])
                        if (instr.dst >= 0) {
                            emitAload(sentSlot)
                            emitConvert(DynamoType.Dynamic, effectiveRegTypes[instr.dst])
                            storeRegSlot(regSlots[instr.dst], effectiveRegTypes[instr.dst])
                        }
                    }
                    DynamoOpcode.RETURN -> {
                        emitAload(stateSlot)
                        emitIconst(fn.registerCount + 3)
                        emitIconst(1)
                        emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
                        emitOp(0x53)
                        loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                        emitConvert(effectiveRegTypes[instr.srcA], DynamoType.Dynamic)
                        emitOp(0xB0)
                    }
                    DynamoOpcode.RETURN_VOID -> {
                        emitAload(stateSlot)
                        emitIconst(fn.registerCount + 3)
                        emitIconst(1)
                        emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
                        emitOp(0x53)
                        emitGetStatic("kotlin/Unit", "INSTANCE", "Lkotlin/Unit;")
                        emitOp(0xB0)
                    }
                    else -> {
                        emitInstruction(
                            fn = fn,
                            blockId = bId,
                            instr = instr,
                            nextEmittedBlockId = nextEmittedId,
                            blockLabels = blockLabels,
                            paramSlots = emptyList(),
                            capturesSlot = -1,
                            regSlots = regSlots,
                            effectiveRegTypes = effectiveRegTypes,
                            hooksSlot = hooksSlot,
                            arenaSlot = arenaSlot,
                            pendingExSlot = pendingExSlot,
                            isConstructor = false,
                            moduleContext = moduleContext,
                            stateCapturesLoader = {
                                emitAload(stateSlot)
                                emitIconst(fn.registerCount + 2)
                                emitOp(0x32)
                                emitCheckcast("[Ljava/lang/Object;")
                            },
                            branchLabelResolver = { _, target -> blockLabels[target] }
                        )
                    }
                }
            }
            mark(blockEndLabels[bId])
        }

        if (fn.tryRegions.isNotEmpty()) {
            val sortedRegions = fn.tryRegions.sortedBy { it.tryEndBlock - it.tryStartBlock }
            emitTryCatchDispatchChains(
                fn = fn,
                sortedRegions = sortedRegions,
                reachableBlocks = reachableBlocks,
                emittedBlockIds = emittedBlockIds,
                blockLabels = blockLabels,
                blockEndLabels = blockEndLabels,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                hooksSlot = hooksSlot,
                pendingExSlot = pendingExSlot,
                tempExSlot = tempExSlot,
                finallyByRegionIdx = emptyMap(),
                rethrowSpans = emptyList(),
                moduleContext = moduleContext
            )
        }
    }

    private fun emitInstruction(
        fn: DynamoFunctionDecl,
        blockId: Int,
        instr: DynamoInstruction,
        nextEmittedBlockId: Int,
        blockLabels: Array<Label>,
        paramSlots: List<Int>,
        capturesSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        hooksSlot: Int,
        arenaSlot: Int = -1,
        pendingExSlot: Int,
        isConstructor: Boolean,
        moduleContext: ModuleCompileContext,
        knownThisRegs: Set<Int> = emptySet(),
        stateCapturesLoader: (() -> Unit)? = null,
        branchLabelResolver: (Int, Int) -> Label
    ) {
        val pool = fn.constantPool
        fun loadHooks() {
            require(hooksSlot >= 0) {
                "Internal compiler error: hooksSlot requested for ${instr.opcode} in '${fn.id}' when functionNeedsHooks=false"
            }
            emitAload(hooksSlot)
        }
        fun loadBoxed(reg: Int) {
            loadRegSlot(regSlots[reg], effectiveRegTypes[reg])
            emitConvert(effectiveRegTypes[reg], DynamoType.Dynamic)
        }
        fun storeBoxed(dst: Int) {
            if (dst >= 0) {
                emitConvert(DynamoType.Dynamic, effectiveRegTypes[dst])
                storeRegSlot(regSlots[dst], effectiveRegTypes[dst])
            } else {
                emitOp(0x57) // pop
            }
        }
        fun loadAsI64(reg: Int) {
            loadRegSlot(regSlots[reg], effectiveRegTypes[reg])
            emitConvert(effectiveRegTypes[reg], DynamoType.I64)
        }
        fun loadAsI32(reg: Int) {
            loadRegSlot(regSlots[reg], effectiveRegTypes[reg])
            emitConvert(effectiveRegTypes[reg], DynamoType.I32)
        }
        fun loadAsF64(reg: Int) {
            loadRegSlot(regSlots[reg], effectiveRegTypes[reg])
            emitConvert(effectiveRegTypes[reg], DynamoType.F64)
        }
        fun storeFromType(dst: Int, fromType: DynamoType) {
            if (dst >= 0) {
                emitConvert(fromType, effectiveRegTypes[dst])
                storeRegSlot(regSlots[dst], effectiveRegTypes[dst])
            } else {
                when (JvmTypeDescriptor.slotSize(fromType)) {
                    2 -> emitOp(0x58) // pop2
                    1 -> emitOp(0x57) // pop
                }
            }
        }
        fun pushArgsArray(argRegs: IntArray) {
            emitIconst(argRegs.size)
            emitAnewarray(JvmTypeDescriptor.OBJECT_INTERNAL)
            for (i in argRegs.indices) {
                emitOp(0x59) // dup
                emitIconst(i)
                loadBoxed(argRegs[i])
                emitOp(0x53) // aastore
            }
        }
        fun jumpToBlock(targetBlock: Int) {
            val lbl = branchLabelResolver(blockId, targetBlock)
            if (lbl !== blockLabels[targetBlock] || targetBlock != nextEmittedBlockId) {
                emitGoto(lbl)
            }
        }

        when (instr.opcode) {
            DynamoOpcode.NOP -> emitNop()

            DynamoOpcode.MOVE -> {
                loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                storeFromType(instr.dst, effectiveRegTypes[instr.srcA])
            }

            DynamoOpcode.CONST_I32 -> {
                val raw = (if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong).toInt()
                emitIconst(raw)
                storeFromType(instr.dst, DynamoType.I32)
            }

            DynamoOpcode.CONST_I64 -> {
                val raw = if (instr.constIndex >= 0) pool.ints[instr.constIndex] else instr.immLong
                emitLconst(raw)
                storeFromType(instr.dst, DynamoType.I64)
            }

            DynamoOpcode.CONST_F64 -> {
                val raw = if (instr.constIndex >= 0) pool.doubles[instr.constIndex] else instr.immDouble
                emitDconst(raw)
                storeFromType(instr.dst, DynamoType.F64)
            }

            DynamoOpcode.CONST_BOOL -> {
                emitIconst(if (instr.immBool) 1 else 0)
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.CONST_STR -> {
                emitLdcString(pool.strings[instr.constIndex])
                storeFromType(instr.dst, DynamoType.Str)
            }

            DynamoOpcode.CONST_BYTES -> {
                val blob = pool.byteBlobs[instr.constIndex]
                if (blob.size <= 512) {
                    emitIconst(blob.size)
                    emitOp(0xBC) // newarray
                    code.write(8) // T_BYTE
                    for (i in blob.indices) {
                        val b = blob[i].toInt()
                        if (b != 0) {
                            emitOp(0x59) // dup
                            emitIconst(i)
                            emitIconst(b)
                            emitOp(0x54) // bastore
                        }
                    }
                } else {
                    emitLdcClass(ownerInternalName)
                    emitLdcString(fn.id)
                    emitIconst(instr.constIndex)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "copyByteBlob",
                        "(Ljava/lang/Class;Ljava/lang/String;I)[B"
                    )
                }
                storeFromType(instr.dst, DynamoType.ArrayOf(DynamoType.I8))
            }

            DynamoOpcode.CONST_NULL -> {
                val dstType = effectiveRegTypes[instr.dst]
                emitZeroValue(dstType)
                storeRegSlot(regSlots[instr.dst], dstType)
            }

            DynamoOpcode.LOAD_PARAM -> {
                val idx = instr.immLong.toInt()
                if (idx in fn.params.indices && idx in paramSlots.indices) {
                    val pType = fn.params[idx].type
                    loadParamSlot(paramSlots[idx], pType)
                    storeFromType(instr.dst, pType)
                } else if (idx >= fn.params.size && (idx - fn.params.size) in fn.captureNames.indices && capturesSlot >= 0) {
                    emitAload(capturesSlot)
                    emitIconst(idx - fn.params.size)
                    emitOp(0x32) // aaload
                    storeBoxed(instr.dst)
                } else {
                    val dstType = effectiveRegTypes[instr.dst]
                    emitZeroValue(dstType)
                    storeRegSlot(regSlots[instr.dst], dstType)
                }
            }

            DynamoOpcode.LOAD_THIS -> {
                if (!isStatic) {
                    emitAload(0)
                    storeFromType(instr.dst, DynamoType.Ref(ownerInternalName))
                } else {
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "currentReceiver",
                        "()Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                emitLdcClass(ownerInternalName)
                emitLdcString(fn.id)
                emitIconst(instr.constIndex)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "loadPrecompiledRegex",
                    "(Ljava/lang/Class;Ljava/lang/String;I)Ljava/lang/Object;"
                )
                storeBoxed(instr.dst)
            }

            DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                emitLdcClass(ownerInternalName)
                emitLdcString(fn.id)
                emitIconst(instr.constIndex)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "loadFormatTemplate",
                    "(Ljava/lang/Class;Ljava/lang/String;I)Ljava/lang/Object;"
                )
                storeBoxed(instr.dst)
            }

            DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                emitLdcClass(ownerInternalName)
                emitLdcString(fn.id)
                emitIconst(instr.constIndex)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "loadPrecompiledObject",
                    "(Ljava/lang/Class;Ljava/lang/String;I)Ljava/lang/Object;"
                )
                storeBoxed(instr.dst)
            }

            DynamoOpcode.ADD_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x61); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.SUB_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x65); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.MUL_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x69); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.DIV_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x6D); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.REM_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x71); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.NEG_I64 -> { loadAsI64(instr.srcA); emitOp(0x75); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.AND_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x7F); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.OR_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x81); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.XOR_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x83); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.SHL_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x88); emitOp(0x79); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.SHR_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x88); emitOp(0x7B); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.USHR_I64 -> { loadAsI64(instr.srcA); loadAsI64(instr.srcB); emitOp(0x88); emitOp(0x7D); storeFromType(instr.dst, DynamoType.I64) }

            DynamoOpcode.CMP_I64 -> {
                loadAsI64(instr.srcA)
                loadAsI64(instr.srcB)
                emitOp(0x94) // lcmp
                emitCmpBranchResult(instr.predicate)
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.UDIV_I64 -> {
                loadAsI64(instr.srcA)
                loadAsI64(instr.srcB)
                emitInvokeStatic("java/lang/Long", "divideUnsigned", "(JJ)J")
                storeFromType(instr.dst, DynamoType.I64)
            }
            DynamoOpcode.UREM_I64 -> {
                loadAsI64(instr.srcA)
                loadAsI64(instr.srcB)
                emitInvokeStatic("java/lang/Long", "remainderUnsigned", "(JJ)J")
                storeFromType(instr.dst, DynamoType.I64)
            }
            DynamoOpcode.CMP_U64 -> {
                loadAsI64(instr.srcA)
                loadAsI64(instr.srcB)
                emitInvokeStatic("java/lang/Long", "compareUnsigned", "(JJ)I")
                emitCmpBranchResult(instr.predicate)
                storeFromType(instr.dst, DynamoType.Bool)
            }
            DynamoOpcode.F64_TO_F32 -> {
                loadAsF64(instr.srcA)
                emitOp(0x90) // d2f
                emitOp(0x8D) // f2d
                storeFromType(instr.dst, DynamoType.F64)
            }
            DynamoOpcode.F32_TO_F64 -> {
                loadAsF64(instr.srcA)
                emitOp(0x90) // d2f
                emitOp(0x8D) // f2d
                storeFromType(instr.dst, DynamoType.F64)
            }

            DynamoOpcode.ADD_F64 -> { loadAsF64(instr.srcA); loadAsF64(instr.srcB); emitOp(0x63); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.SUB_F64 -> { loadAsF64(instr.srcA); loadAsF64(instr.srcB); emitOp(0x67); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.MUL_F64 -> { loadAsF64(instr.srcA); loadAsF64(instr.srcB); emitOp(0x6B); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.DIV_F64 -> { loadAsF64(instr.srcA); loadAsF64(instr.srcB); emitOp(0x6F); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.REM_F64 -> { loadAsF64(instr.srcA); loadAsF64(instr.srcB); emitOp(0x73); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.NEG_F64 -> { loadAsF64(instr.srcA); emitOp(0x77); storeFromType(instr.dst, DynamoType.F64) }

            DynamoOpcode.CMP_F64 -> {
                loadAsF64(instr.srcA)
                loadAsF64(instr.srcB)
                val cmpOp = when (instr.predicate) {
                    DynamoCmpPredicate.LT, DynamoCmpPredicate.LE -> 0x98 // dcmpg (NaN -> +1)
                    else -> 0x97 // dcmpl (NaN -> -1)
                }
                emitOp(cmpOp)
                emitCmpBranchResult(instr.predicate)
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.CONV_I64_F64 -> { loadAsI64(instr.srcA); emitOp(0x8A); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.CONV_F64_I64 -> { loadAsF64(instr.srcA); emitOp(0x8F); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.CONV_I32_I64 -> { loadAsI32(instr.srcA); emitOp(0x85); storeFromType(instr.dst, DynamoType.I64) }
            DynamoOpcode.CONV_I64_I32 -> { loadAsI64(instr.srcA); emitOp(0x88); storeFromType(instr.dst, DynamoType.I32) }

            DynamoOpcode.BOX -> {
                val targetType = instr.typeArg
                if (targetType == null || targetType == DynamoType.Dynamic || targetType == effectiveRegTypes[instr.srcA]) {
                    loadBoxed(instr.srcA)
                    storeBoxed(instr.dst)
                } else if (!JvmTypeDescriptor.isReferenceType(targetType) && targetType != DynamoType.Void) {
                    loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                    emitConvert(effectiveRegTypes[instr.srcA], targetType)
                    emitBoxPrim(targetType)
                    storeBoxed(instr.dst)
                } else if (targetType == DynamoType.Str) {
                    loadBoxed(instr.srcA)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "unboxStr",
                        "(Ljava/lang/Object;)Ljava/lang/String;"
                    )
                    storeFromType(instr.dst, DynamoType.Str)
                } else {
                    loadBoxed(instr.srcA)
                    emitLdcString(JvmDynamoRuntimeSupport.serializeType(targetType))
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "coerceByTypeSpec",
                        "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.UNBOX -> {
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                val srcType = effectiveRegTypes[instr.srcA]
                if (!JvmTypeDescriptor.isReferenceType(targetType) && targetType != DynamoType.Void) {
                    if (!JvmTypeDescriptor.isReferenceType(srcType) && srcType != DynamoType.Void) {
                        loadRegSlot(regSlots[instr.srcA], srcType)
                        emitConvert(srcType, targetType)
                    } else {
                        loadBoxed(instr.srcA)
                        emitUnboxToPrim(targetType)
                    }
                    storeFromType(instr.dst, targetType)
                } else if (targetType == DynamoType.Str) {
                    loadBoxed(instr.srcA)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "unboxStr",
                        "(Ljava/lang/Object;)Ljava/lang/String;"
                    )
                    storeFromType(instr.dst, DynamoType.Str)
                } else {
                    loadBoxed(instr.srcA)
                    emitLdcString(JvmDynamoRuntimeSupport.serializeType(targetType))
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "coerceByTypeSpec",
                        "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.STR_CONCAT_N -> {
                loadHooks()
                pushArgsArray(instr.argRegs)
                emitInvokeInterface(HOOKS_INTERNAL, "concatStrings", "([Ljava/lang/Object;)Ljava/lang/Object;")
                storeBoxed(instr.dst)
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
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    emitIconst(instr.opcode.ordinal)
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "dexDynBinary",
                        "(Ljava/lang/Class;ILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                } else {
                    val dstType = if (instr.dst >= 0) effectiveRegTypes[instr.dst] else DynamoType.Dynamic
                    val (callDesc, resultType) = emitSpecializedDynBinaryOperands(
                        opcode = instr.opcode,
                        srcA = instr.srcA,
                        srcB = instr.srcB,
                        dstType = dstType,
                        effectiveRegTypes = effectiveRegTypes,
                        regSlots = regSlots,
                        loadBoxed = ::loadBoxed
                    )
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = callDesc
                    )
                    storeFromType(instr.dst, resultType)
                }
            }

            DynamoOpcode.DYN_CONCAT -> {
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitInvokeStatic(
                        JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        "execDynConcat",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                }
                storeBoxed(instr.dst)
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
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    emitIconst(instr.opcode.ordinal)
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "dexDynCompare",
                        "(Ljava/lang/Class;ILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                } else {
                    val dstType = if (instr.dst >= 0) effectiveRegTypes[instr.dst] else DynamoType.Dynamic
                    val (callDesc, resultType) = emitSpecializedDynCompareOperands(
                        opcode = instr.opcode,
                        srcA = instr.srcA,
                        srcB = instr.srcB,
                        dstType = dstType,
                        effectiveRegTypes = effectiveRegTypes,
                        regSlots = regSlots,
                        loadBoxed = ::loadBoxed
                    )
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = callDesc
                    )
                    storeFromType(instr.dst, resultType)
                }
            }

            DynamoOpcode.DYN_NEG,
            DynamoOpcode.DYN_POS,
            DynamoOpcode.DYN_BIT_NOT,
            DynamoOpcode.DYN_NOT -> {
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    emitIconst(instr.opcode.ordinal)
                    loadBoxed(instr.srcA)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "dexDynUnary",
                        "(Ljava/lang/Class;ILjava/lang/Object;)Ljava/lang/Object;"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = "(Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                }
                storeBoxed(instr.dst)
            }

            DynamoOpcode.DYN_TO_BOOL -> {
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    emitInvokeStatic(
                        JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        "execDynToBool",
                        "(Ljava/lang/Class;Ljava/lang/Object;)Z"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = "(Ljava/lang/Object;)Z"
                    )
                }
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.DYN_TYPEOF -> {
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    emitInvokeStatic(
                        JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        "execDynTypeOf",
                        "(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/String;"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = "(Ljava/lang/Object;)Ljava/lang/String;"
                    )
                }
                storeFromType(instr.dst, DynamoType.Str)
            }

            DynamoOpcode.DYN_INSTANCEOF -> {
                val staticInternal = if (instr.srcB < 0 && instr.symbolIndex >= 0) {
                    resolveKnownJvmInternalName(pool.symbols[instr.symbolIndex], moduleContext)
                } else {
                    null
                }
                if (staticInternal != null) {
                    loadBoxed(instr.srcA)
                    emitInstanceof(staticInternal)
                } else if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    if (instr.srcB >= 0) loadBoxed(instr.srcB) else emitAconstNull()
                    if (instr.symbolIndex >= 0) emitLdcString(pool.symbols[instr.symbolIndex]) else emitAconstNull()
                    emitInvokeStatic(
                        JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        "execDynInstanceOf",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)Z"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    if (instr.srcB >= 0) loadBoxed(instr.srcB) else emitAconstNull()
                    if (instr.symbolIndex >= 0) emitLdcString(pool.symbols[instr.symbolIndex]) else emitAconstNull()
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapDynOp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(instr.opcode.name),
                        callSiteName = instr.opcode.name,
                        callSiteDescriptor = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)Z"
                    )
                }
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.DYN_CAST -> {
                val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                val nativeInternal = resolveKnownRefInternalName(targetType, moduleContext)
                if (nativeInternal != null) {
                    loadBoxed(instr.srcA)
                    if (nativeInternal != JvmTypeDescriptor.OBJECT_INTERNAL) {
                        emitCheckcast(nativeInternal)
                    }
                    storeFromType(instr.dst, DynamoType.Ref(nativeInternal))
                } else {
                    loadHooks()
                    loadBoxed(instr.srcA)
                    emitLdcString(JvmDynamoRuntimeSupport.serializeType(targetType))
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "castByTypeSpec",
                        "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.NEW_OBJECT -> {
                loadHooks()
                if (instr.symbolIndex >= 0) emitLdcString(pool.symbols[instr.symbolIndex]) else emitAconstNull()
                emitInvokeInterface(HOOKS_INTERNAL, "newObject", "(Ljava/lang/String;)Ljava/lang/Object;")
                storeBoxed(instr.dst)
            }

            DynamoOpcode.NEW_ARRAY -> {
                val dstType = effectiveRegTypes[instr.dst]
                val primAtype = (dstType as? DynamoType.ArrayOf)?.let { primitiveArrayTypeCode(it.elementType) }
                if (dstType is DynamoType.ArrayOf && primAtype != null) {
                    val elemType = dstType.elementType
                    emitIconst(instr.argRegs.size)
                    emitOp(0xBC) // newarray
                    code.write(primAtype)
                    val storeOp = primitiveArrayStoreOpcode(elemType)
                    for (i in instr.argRegs.indices) {
                        emitOp(0x59) // dup
                        emitIconst(i)
                        val argReg = instr.argRegs[i]
                        loadRegSlot(regSlots[argReg], effectiveRegTypes[argReg])
                        emitConvert(effectiveRegTypes[argReg], elemType)
                        emitOp(storeOp)
                    }
                    storeFromType(instr.dst, dstType)
                } else {
                    loadHooks()
                    pushArgsArray(instr.argRegs)
                    emitInvokeInterface(HOOKS_INTERNAL, "newArray", "([Ljava/lang/Object;)Ljava/lang/Object;")
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.NEW_INSTANCE -> {
                val className = pool.symbols[instr.symbolIndex]
                val resolvedCtor = resolveConstructor(className, instr.argRegs.size, moduleContext)
                if (resolvedCtor != null) {
                    val (internal, ctorParams) = resolvedCtor
                    emitNew(internal)
                    emitOp(0x59) // dup
                    for (i in ctorParams.indices) {
                        val argReg = instr.argRegs[i]
                        loadRegSlot(regSlots[argReg], effectiveRegTypes[argReg])
                        emitConvert(effectiveRegTypes[argReg], ctorParams[i].type)
                    }
                    val ctorDesc = JvmTypeDescriptor.methodDescriptor(ctorParams.map { it.type }, DynamoType.Void)
                    emitInvokeSpecial(internal, "<init>", ctorDesc)
                    storeFromType(instr.dst, DynamoType.Ref(internal))
                } else {
                    emitLdcClass(ownerInternalName)
                    loadHooks()
                    emitLdcString(className)
                    pushArgsArray(instr.argRegs)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "newInstance",
                        "(Ljava/lang/Class;Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.CONSTRUCT -> {
                loadHooks()
                loadBoxed(instr.srcA)
                pushArgsArray(instr.argRegs)
                emitInvokeInterface(HOOKS_INTERNAL, "construct", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;")
                storeBoxed(instr.dst)
            }

            DynamoOpcode.GET_FIELD -> {
                val fieldName = pool.symbols[instr.symbolIndex]
                val resolved = resolveGetFieldAccess(fn, instr, fieldName, moduleContext, knownThisRegs)
                if (resolved != null) {
                    val (declOwnerInternal, fieldNameResolved, fieldType) = resolved
                    loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                    emitConvert(effectiveRegTypes[instr.srcA], DynamoType.Ref(declOwnerInternal))
                    emitGetField(declOwnerInternal, fieldNameResolved, JvmTypeDescriptor.descriptorOf(fieldType))
                    storeFromType(instr.dst, fieldType)
                } else {
                    loadHooks()
                    loadBoxed(instr.srcA)
                    emitLdcString(fieldName)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "getFieldOrProperty",
                        "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.SET_FIELD -> {
                val fieldName = pool.symbols[instr.symbolIndex]
                val resolved = resolveSetFieldAccess(fn, instr, fieldName, moduleContext, knownThisRegs)
                if (resolved != null) {
                    val (declOwnerInternal, fieldDecl) = resolved
                    loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                    emitConvert(effectiveRegTypes[instr.srcA], DynamoType.Ref(declOwnerInternal))
                    loadRegSlot(regSlots[instr.srcB], effectiveRegTypes[instr.srcB])
                    emitConvert(effectiveRegTypes[instr.srcB], fieldDecl.type)
                    emitPutField(declOwnerInternal, fieldDecl.name, JvmTypeDescriptor.descriptorOf(fieldDecl.type))
                } else {
                    loadHooks()
                    loadBoxed(instr.srcA)
                    emitLdcString(fieldName)
                    loadBoxed(instr.srcB)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "setFieldOrProperty",
                        "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)V"
                    )
                }
            }

            DynamoOpcode.GET_PROP_IC -> {
                val propName = pool.symbols[instr.symbolIndex]
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    emitLdcString(propName)
                    emitLdcString(fn.id)
                    emitIconst(instr.icSlot)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "dexGetPropIc",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/Object;"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapGetProp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(propName, fn.id, instr.icSlot),
                        callSiteName = sanitizeCallSiteName(propName, "getProp"),
                        callSiteDescriptor = "(Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                }
                storeBoxed(instr.dst)
            }

            DynamoOpcode.SET_PROP_IC -> {
                val propName = pool.symbols[instr.symbolIndex]
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitLdcString(propName)
                    emitLdcString(fn.id)
                    emitIconst(instr.icSlot)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "dexSetPropIc",
                        "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;I)V"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapSetProp",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(propName, fn.id, instr.icSlot),
                        callSiteName = sanitizeCallSiteName(propName, "setProp"),
                        callSiteDescriptor = "(Ljava/lang/Object;Ljava/lang/Object;)V"
                    )
                }
            }

            DynamoOpcode.GET_INDEX -> {
                val arrType = effectiveRegTypes[instr.srcA]
                if (arrType is DynamoType.ArrayOf) {
                    loadRegSlot(regSlots[instr.srcA], arrType)
                    loadAsI32(instr.srcB)
                    emitTypedArrayLoadOp(arrType.elementType, instr.dst, ::storeFromType)
                } else {
                    loadHooks()
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    emitInvokeInterface(HOOKS_INTERNAL, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.SET_INDEX -> {
                val arrType = effectiveRegTypes[instr.srcA]
                if (arrType is DynamoType.ArrayOf) {
                    loadRegSlot(regSlots[instr.srcA], arrType)
                    loadAsI32(instr.srcB)
                    loadRegSlot(regSlots[instr.srcC], effectiveRegTypes[instr.srcC])
                    emitConvert(effectiveRegTypes[instr.srcC], arrType.elementType)
                    emitOp(primitiveArrayStoreOpcode(arrType.elementType))
                } else {
                    loadHooks()
                    loadBoxed(instr.srcA)
                    loadBoxed(instr.srcB)
                    loadBoxed(instr.srcC)
                    emitInvokeInterface(HOOKS_INTERNAL, "setIndex", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                }
            }

            DynamoOpcode.DELETE_PROP -> {
                loadHooks()
                loadBoxed(instr.srcA)
                emitLdcString(pool.symbols[instr.symbolIndex])
                emitInvokeInterface(HOOKS_INTERNAL, "deleteProperty", "(Ljava/lang/Object;Ljava/lang/String;)Z")
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.DELETE_INDEX -> {
                loadHooks()
                loadBoxed(instr.srcA)
                loadBoxed(instr.srcB)
                emitInvokeInterface(HOOKS_INTERNAL, "deleteIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Z")
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.GET_STATIC -> {
                val sym = pool.symbols[instr.symbolIndex]
                val resolvedStatic = resolveStaticMember(sym, moduleContext)
                if (resolvedStatic != null) {
                    val (clsInternal, fieldName, fieldType) = resolvedStatic
                    emitGetStatic(clsInternal, fieldName, JvmTypeDescriptor.descriptorOf(fieldType))
                    storeFromType(instr.dst, fieldType)
                } else {
                    loadHooks()
                    emitLdcString(sym)
                    emitInvokeInterface(HOOKS_INTERNAL, "getStatic", "(Ljava/lang/String;)Ljava/lang/Object;")
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.SET_STATIC -> {
                val sym = pool.symbols[instr.symbolIndex]
                val resolvedStatic = resolveStaticMember(sym, moduleContext)
                if (resolvedStatic != null) {
                    val (clsInternal, fieldName, fieldType) = resolvedStatic
                    loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                    emitConvert(effectiveRegTypes[instr.srcA], fieldType)
                    emitPutStatic(clsInternal, fieldName, JvmTypeDescriptor.descriptorOf(fieldType))
                } else {
                    loadHooks()
                    emitLdcString(sym)
                    loadBoxed(instr.srcA)
                    emitInvokeInterface(HOOKS_INTERNAL, "setStatic", "(Ljava/lang/String;Ljava/lang/Object;)V")
                }
            }

            DynamoOpcode.CALL_DIRECT -> {
                val fnName = pool.symbols[instr.symbolIndex]
                val targetBinding = resolveDirectStaticBinding(fnName, moduleContext)
                if (targetBinding != null) {
                    val targetParams = targetBinding.declaration.params
                    for (i in targetParams.indices) {
                        val pType = targetParams[i].type
                        if (i < instr.argRegs.size) {
                            val argReg = instr.argRegs[i]
                            loadRegSlot(regSlots[argReg], effectiveRegTypes[argReg])
                            emitConvert(effectiveRegTypes[argReg], pType)
                        } else {
                            emitZeroValue(pType)
                        }
                    }
                    val targetOwner = JvmTypeDescriptor.toInternalName(targetBinding.ownerBinaryName)
                    emitInvokeStatic(targetOwner, targetBinding.jvmMethodName, targetBinding.descriptor)
                    val retType = targetBinding.declaration.returnType
                    if (retType == DynamoType.Void) {
                        if (instr.dst >= 0) {
                            emitGetStatic("kotlin/Unit", "INSTANCE", "Lkotlin/Unit;")
                            storeBoxed(instr.dst)
                        }
                    } else {
                        storeFromType(instr.dst, retType)
                    }
                } else {
                    emitLdcClass(ownerInternalName)
                    loadHooks()
                    emitLdcString(fnName)
                    pushArgsArray(instr.argRegs)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "callDirect",
                        "(Ljava/lang/Class;Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.CALL_VIRTUAL -> {
                val methodName = pool.symbols[instr.symbolIndex]
                val isThisReg = !isStatic && instr.srcA in knownThisRegs
                val resolvedCall = resolveVirtualMethod(
                    fn.registerTypes[instr.srcA],
                    methodName,
                    instr.argRegs.size,
                    moduleContext,
                    isKnownThis = isThisReg
                )
                if (resolvedCall != null) {
                    val (targetOwnerInternal, isIface, methodDecl) = resolvedCall
                    loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                    emitConvert(effectiveRegTypes[instr.srcA], DynamoType.Ref(targetOwnerInternal))
                    val targetParams = methodDecl.function.params
                    for (i in targetParams.indices) {
                        val pType = targetParams[i].type
                        if (i < instr.argRegs.size) {
                            val argReg = instr.argRegs[i]
                            loadRegSlot(regSlots[argReg], effectiveRegTypes[argReg])
                            emitConvert(effectiveRegTypes[argReg], pType)
                        } else {
                            emitZeroValue(pType)
                        }
                    }
                    val desc = JvmTypeDescriptor.methodDescriptor(targetParams.map { it.type }, methodDecl.function.returnType)
                    if (isIface) {
                        emitInvokeInterface(targetOwnerInternal, methodDecl.name, desc)
                    } else {
                        emitInvokeVirtual(targetOwnerInternal, methodDecl.name, desc)
                    }
                    val retType = methodDecl.function.returnType
                    if (retType == DynamoType.Void) {
                        if (instr.dst >= 0) {
                            emitGetStatic("kotlin/Unit", "INSTANCE", "Lkotlin/Unit;")
                            storeBoxed(instr.dst)
                        }
                    } else {
                        storeFromType(instr.dst, retType)
                    }
                } else {
                    loadHooks()
                    loadBoxed(instr.srcA)
                    emitLdcString(methodName)
                    pushArgsArray(instr.argRegs)
                    emitInvokeInterface(
                        HOOKS_INTERNAL,
                        "callMethod",
                        "(Ljava/lang/Object;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.CALL_METHOD_IC -> {
                val methodName = pool.symbols[instr.symbolIndex]
                if (dexCompatible) {
                    emitLdcClass(ownerInternalName)
                    loadBoxed(instr.srcA)
                    pushArgsArray(instr.argRegs)
                    emitLdcString(methodName)
                    emitLdcString(fn.id)
                    emitIconst(instr.icSlot)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "dexCallMethodIc",
                        "(Ljava/lang/Class;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/Object;"
                    )
                } else {
                    loadBoxed(instr.srcA)
                    pushArgsArray(instr.argRegs)
                    emitInvokeDynamic(
                        bsmOwnerInternalName = JvmDynamoBootstrapMethods.INTERNAL_NAME,
                        bsmMethodName = "bootstrapCallMethod",
                        bsmDescriptor = "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/invoke/CallSite;",
                        bsmArguments = listOf(methodName, fn.id, instr.icSlot),
                        callSiteName = sanitizeCallSiteName(methodName, "callMethod"),
                        callSiteDescriptor = "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                }
                storeBoxed(instr.dst)
            }

            DynamoOpcode.CALL_DYNAMIC -> {
                loadHooks()
                loadBoxed(instr.srcA)
                if (instr.srcB >= 0) loadBoxed(instr.srcB) else emitAconstNull()
                pushArgsArray(instr.argRegs)
                emitInvokeInterface(
                    HOOKS_INTERNAL,
                    "callDynamic",
                    "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"
                )
                storeBoxed(instr.dst)
            }

            DynamoOpcode.CALL_INDIRECT_TABLE -> {
                val tableName = if (instr.symbolIndex >= 0 && instr.symbolIndex < pool.symbols.size) {
                    pool.symbols[instr.symbolIndex]
                } else {
                    ""
                }
                emitLdcClass(ownerInternalName)
                loadHooks()
                emitLdcString(tableName)
                loadAsI32(instr.srcA)
                pushArgsArray(instr.argRegs)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "callIndirectTable",
                    "(Ljava/lang/Class;Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/String;I[Ljava/lang/Object;)Ljava/lang/Object;"
                )
                storeBoxed(instr.dst)
            }

            DynamoOpcode.MAKE_CLOSURE -> {
                val fnId = pool.symbols[instr.symbolIndex]
                emitLdcClass(ownerInternalName)
                loadHooks()
                emitLdcString(fnId)
                pushArgsArray(instr.argRegs)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "makeClosure",
                    "(Ljava/lang/Class;Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"
                )
                storeBoxed(instr.dst)
            }

            DynamoOpcode.ALLOC_CELL -> {
                loadHooks()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                emitInvokeInterface(HOOKS_INTERNAL, "allocCell", "(Ljava/lang/Object;)Ljava/lang/Object;")
                storeBoxed(instr.dst)
            }

            DynamoOpcode.LOAD_CELL -> {
                loadHooks()
                loadBoxed(instr.srcA)
                emitInvokeInterface(HOOKS_INTERNAL, "loadCell", "(Ljava/lang/Object;)Ljava/lang/Object;")
                storeBoxed(instr.dst)
            }

            DynamoOpcode.STORE_CELL -> {
                loadHooks()
                loadBoxed(instr.srcA)
                loadBoxed(instr.srcB)
                emitInvokeInterface(HOOKS_INTERNAL, "storeCell", "(Ljava/lang/Object;Ljava/lang/Object;)V")
            }

            DynamoOpcode.LOAD_ENV -> {
                val name = pool.symbols[instr.symbolIndex]
                val capIdx = fn.captureNames.indexOf(name)
                if (capIdx >= 0 && (capturesSlot >= 0 || stateCapturesLoader != null)) {
                    val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                    if (isByRef) {
                        loadHooks()
                        if (capturesSlot >= 0) emitAload(capturesSlot) else stateCapturesLoader!!.invoke()
                        emitIconst(capIdx)
                        emitOp(0x32) // aaload
                        emitInvokeInterface(HOOKS_INTERNAL, "loadCell", "(Ljava/lang/Object;)Ljava/lang/Object;")
                    } else {
                        if (capturesSlot >= 0) emitAload(capturesSlot) else stateCapturesLoader!!.invoke()
                        emitIconst(capIdx)
                        emitOp(0x32) // aaload
                    }
                    storeBoxed(instr.dst)
                } else {
                    loadHooks()
                    emitLdcString(name)
                    emitInvokeInterface(HOOKS_INTERNAL, "loadEnv", "(Ljava/lang/String;)Ljava/lang/Object;")
                    storeBoxed(instr.dst)
                }
            }

            DynamoOpcode.STORE_ENV -> {
                val name = pool.symbols[instr.symbolIndex]
                val capIdx = fn.captureNames.indexOf(name)
                if (capIdx >= 0 && (capturesSlot >= 0 || stateCapturesLoader != null)) {
                    val isByRef = fn.captureIsByRef.getOrNull(capIdx) ?: false
                    if (isByRef) {
                        loadHooks()
                        if (capturesSlot >= 0) emitAload(capturesSlot) else stateCapturesLoader!!.invoke()
                        emitIconst(capIdx)
                        emitOp(0x32) // aaload
                        loadBoxed(instr.srcA)
                        emitInvokeInterface(HOOKS_INTERNAL, "storeCell", "(Ljava/lang/Object;Ljava/lang/Object;)V")
                    } else {
                        if (capturesSlot >= 0) emitAload(capturesSlot) else stateCapturesLoader!!.invoke()
                        emitIconst(capIdx)
                        loadBoxed(instr.srcA)
                        emitOp(0x53) // aastore
                    }
                } else {
                    loadHooks()
                    emitLdcString(name)
                    loadBoxed(instr.srcA)
                    emitInvokeInterface(HOOKS_INTERNAL, "storeEnv", "(Ljava/lang/String;Ljava/lang/Object;)V")
                }
            }

            DynamoOpcode.DEFINE_ENV -> {
                loadHooks()
                emitLdcString(pool.symbols[instr.symbolIndex])
                loadBoxed(instr.srcA)
                emitInvokeInterface(HOOKS_INTERNAL, "defineEnv", "(Ljava/lang/String;Ljava/lang/Object;)V")
            }

            DynamoOpcode.JUMP -> jumpToBlock(instr.targetBlock)

            DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                val branchTrue = instr.opcode == DynamoOpcode.BRANCH_IF_TRUE
                emitLoadConditionAsInt(
                    condReg = instr.srcA,
                    regSlots = regSlots,
                    effectiveRegTypes = effectiveRegTypes,
                    loadHooks = ::loadHooks
                )
                val targetLbl = branchLabelResolver(blockId, instr.targetBlock)
                emitJump(if (branchTrue) 0x9A else 0x99, targetLbl) // ifne / ifeq
                jumpToBlock(instr.falseBlock)
            }

            DynamoOpcode.GUARD_TYPE -> {
                val targetType = instr.typeArg
                    ?: throw IllegalStateException("GUARD_TYPE requires typeArg in '${fn.id}'")
                val passLbl = branchLabelResolver(blockId, instr.targetBlock)
                val resolvedInternal = resolveKnownRefInternalName(targetType, moduleContext)
                if (resolvedInternal != null) {
                    loadBoxed(instr.srcA)
                    emitInstanceof(resolvedInternal)
                    emitIfne(passLbl)
                } else {
                    val nullableInnerInternal = if (targetType is DynamoType.Nullable) {
                        resolveKnownRefInternalName(targetType.inner, moduleContext)
                    } else {
                        null
                    }
                    if (nullableInnerInternal != null) {
                        loadBoxed(instr.srcA)
                        emitOp(0x59) // dup
                        val notNullLbl = newLabel()
                        emitIfnonnull(notNullLbl)
                        emitOp(0x57) // pop
                        emitGoto(passLbl)
                        mark(notNullLbl)
                        emitInstanceof(nullableInnerInternal)
                        emitIfne(passLbl)
                    } else {
                        loadHooks()
                        loadBoxed(instr.srcA)
                        emitLdcString(JvmDynamoRuntimeSupport.serializeType(targetType))
                        emitInvokeStatic(
                            JvmDynamoRuntimeSupport.INTERNAL_NAME,
                            "matchesGuardType",
                            "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/Object;Ljava/lang/String;)Z"
                        )
                        emitIfne(passLbl)
                    }
                }
                jumpToBlock(instr.falseBlock)
            }

            DynamoOpcode.SWITCH_TABLE -> {
                val defaultLabel = branchLabelResolver(blockId, instr.targetBlock)
                if (instr.switchKeys.isEmpty()) {
                    emitGoto(defaultLabel)
                } else {
                    loadAsI64(instr.srcA)
                    val sortedCases = LinkedHashMap<Long, Int>()
                    for (i in instr.switchKeys.indices) {
                        val k = instr.switchKeys[i]
                        if (k !in sortedCases) {
                            sortedCases[k] = instr.switchTargets[i]
                        }
                    }
                    val allFitInInt = sortedCases.keys.all { it.toInt().toLong() == it }
                    if (allFitInInt) {
                        emitOp(0x5C) // dup2 -> [J, J]
                        emitOp(0x88) // l2i  -> [J, I]
                        emitOp(0x5B) // dup_x2 -> [I, J, I]
                        emitOp(0x85) // i2l  -> [I, J, J]
                        emitOp(0x94) // lcmp -> [I, I]
                        val fitsIntLabel = newLabel()
                        emitIfeq(fitsIntLabel) // -> [I]
                        emitOp(0x57) // pop  -> []
                        emitGoto(defaultLabel)
                        mark(fitsIntLabel) // -> [I]

                        val intEntries = sortedCases.entries
                            .map { it.key.toInt() to branchLabelResolver(blockId, it.value) }
                            .sortedBy { it.first }
                        val minKey = intEntries.first().first
                        val maxKey = intEntries.last().first
                        val span = maxKey.toLong() - minKey.toLong() + 1L
                        if (intEntries.size >= 2 && span in 2L..256L && span <= intEntries.size * 2L + 4L) {
                            val byKey = intEntries.toMap()
                            val tableLabels = ArrayList<Label>(span.toInt())
                            for (k in minKey..maxKey) {
                                tableLabels.add(byKey[k] ?: defaultLabel)
                            }
                            emitTableSwitch(defaultLabel, minKey, maxKey, tableLabels)
                        } else {
                            emitLookupSwitch(defaultLabel, intEntries)
                        }
                    } else {
                        val keySlot = regSlots[instr.srcA]
                        val i64Key = effectiveRegTypes[instr.srcA] == DynamoType.I64
                        emitOp(0x58) // pop2
                        for ((k, targetB) in sortedCases) {
                            if (i64Key) loadRegSlot(keySlot, DynamoType.I64) else loadAsI64(instr.srcA)
                            emitLconst(k)
                            emitOp(0x94) // lcmp
                            emitIfeq(branchLabelResolver(blockId, targetB))
                        }
                        emitGoto(defaultLabel)
                    }
                }
            }

            DynamoOpcode.RETURN -> {
                if (isConstructor || fn.returnType == DynamoType.Void) {
                    emitOp(0xB1) // return
                } else {
                    loadRegSlot(regSlots[instr.srcA], effectiveRegTypes[instr.srcA])
                    emitConvert(effectiveRegTypes[instr.srcA], fn.returnType)
                    emitReturnForType(fn.returnType)
                }
            }

            DynamoOpcode.RETURN_VOID -> {
                if (isConstructor || fn.returnType == DynamoType.Void) {
                    emitOp(0xB1)
                } else if (fn.returnType == DynamoType.Dynamic) {
                    emitGetStatic("kotlin/Unit", "INSTANCE", "Lkotlin/Unit;")
                    emitOp(0xB0)
                } else {
                    emitZeroValue(fn.returnType)
                    emitReturnForType(fn.returnType)
                }
            }

            DynamoOpcode.THROW -> {
                loadHooks()
                loadBoxed(instr.srcA)
                emitInvokeInterface(HOOKS_INTERNAL, "toThrowable", "(Ljava/lang/Object;)Ljava/lang/Throwable;")
                emitOp(0xBF) // athrow
            }

            DynamoOpcode.CATCH_EXCEPTION -> {
                if (pendingExSlot >= 0) {
                    if (instr.dst >= 0) {
                        emitAload(pendingExSlot)
                        storeBoxed(instr.dst)
                    }
                    emitAconstNull()
                    emitAstore(pendingExSlot)
                } else if (instr.dst >= 0) {
                    emitZeroValue(effectiveRegTypes[instr.dst])
                    storeRegSlot(regSlots[instr.dst], effectiveRegTypes[instr.dst])
                }
            }

            DynamoOpcode.YIELD -> {
                throw IllegalStateException("YIELD encountered outside generator lowering in function '${fn.id}'")
            }

            DynamoOpcode.AWAIT -> {
                loadHooks()
                loadBoxed(instr.srcA)
                emitInvokeInterface(HOOKS_INTERNAL, "awaitValue", "(Ljava/lang/Object;)Ljava/lang/Object;")
                storeBoxed(instr.dst)
            }

            // ---- Typed 32-bit integer arithmetic, bitwise, comparison & F64 conversions ----
            DynamoOpcode.ADD_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x60); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.SUB_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x64); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.MUL_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x68); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.DIV_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x6C); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.REM_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x70); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.NEG_I32 -> { loadAsI32(instr.srcA); emitOp(0x74); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.AND_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x7E); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.OR_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x80); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.XOR_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x82); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.SHL_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x78); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.SHR_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x7A); storeFromType(instr.dst, DynamoType.I32) }
            DynamoOpcode.USHR_I32 -> { loadAsI32(instr.srcA); loadAsI32(instr.srcB); emitOp(0x7C); storeFromType(instr.dst, DynamoType.I32) }

            DynamoOpcode.CMP_I32 -> {
                loadAsI32(instr.srcA)
                loadAsI32(instr.srcB)
                val trueLbl = newLabel()
                val endLbl = newLabel()
                val branchOp = when (instr.predicate) {
                    DynamoCmpPredicate.EQ -> 0x9F // if_icmpeq
                    DynamoCmpPredicate.NE -> 0xA0 // if_icmpne
                    DynamoCmpPredicate.LT -> 0xA1 // if_icmplt
                    DynamoCmpPredicate.GE -> 0xA2 // if_icmpge
                    DynamoCmpPredicate.GT -> 0xA3 // if_icmpgt
                    DynamoCmpPredicate.LE -> 0xA4 // if_icmple
                }
                emitJump(branchOp, trueLbl)
                emitIconst(0)
                emitGoto(endLbl)
                mark(trueLbl)
                emitIconst(1)
                mark(endLbl)
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.UDIV_I32 -> {
                loadAsI32(instr.srcA)
                loadAsI32(instr.srcB)
                emitInvokeStatic("java/lang/Integer", "divideUnsigned", "(II)I")
                storeFromType(instr.dst, DynamoType.I32)
            }
            DynamoOpcode.UREM_I32 -> {
                loadAsI32(instr.srcA)
                loadAsI32(instr.srcB)
                emitInvokeStatic("java/lang/Integer", "remainderUnsigned", "(II)I")
                storeFromType(instr.dst, DynamoType.I32)
            }
            DynamoOpcode.CMP_U32 -> {
                loadAsI32(instr.srcA)
                loadAsI32(instr.srcB)
                emitInvokeStatic("java/lang/Integer", "compareUnsigned", "(II)I")
                emitCmpBranchResult(instr.predicate)
                storeFromType(instr.dst, DynamoType.Bool)
            }

            DynamoOpcode.CONV_I32_F64 -> { loadAsI32(instr.srcA); emitOp(0x87); storeFromType(instr.dst, DynamoType.F64) }
            DynamoOpcode.CONV_F64_I32 -> { loadAsF64(instr.srcA); emitOp(0x8E); storeFromType(instr.dst, DynamoType.I32) }

            // ---- Bitcasts & branchless select ----
            DynamoOpcode.F64_TO_BITS_I64 -> {
                loadAsF64(instr.srcA)
                emitInvokeStatic("java/lang/Double", "doubleToRawLongBits", "(D)J")
                storeFromType(instr.dst, DynamoType.I64)
            }
            DynamoOpcode.I64_BITS_TO_F64 -> {
                loadAsI64(instr.srcA)
                emitInvokeStatic("java/lang/Double", "longBitsToDouble", "(J)D")
                storeFromType(instr.dst, DynamoType.F64)
            }
            DynamoOpcode.SELECT_I32 -> {
                emitSelect(instr, DynamoType.I32, regSlots, effectiveRegTypes, ::loadHooks, ::loadAsI32, ::storeFromType)
            }
            DynamoOpcode.SELECT_I64 -> {
                emitSelect(instr, DynamoType.I64, regSlots, effectiveRegTypes, ::loadHooks, ::loadAsI64, ::storeFromType)
            }
            DynamoOpcode.SELECT_F64 -> {
                emitSelect(instr, DynamoType.F64, regSlots, effectiveRegTypes, ::loadHooks, ::loadAsF64, ::storeFromType)
            }

            // ---- Hardware & transcendental FP math ----
            DynamoOpcode.SQRT_F64 -> emitMathUnary("java/lang/Math", "sqrt", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.ABS_F64 -> emitMathUnary("java/lang/Math", "abs", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.MIN_F64 -> emitMathBinary("java/lang/Math", "min", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.MAX_F64 -> emitMathBinary("java/lang/Math", "max", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.FLOOR_F64 -> emitMathUnary("java/lang/Math", "floor", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.CEIL_F64 -> emitMathUnary("java/lang/Math", "ceil", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.TRUNC_F64 -> emitMathUnary(JvmMathSupport.INTERNAL_NAME, "trunc", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.COPYSIGN_F64 -> emitMathBinary("java/lang/Math", "copySign", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.FMA_F64 -> {
                loadAsF64(instr.srcA)
                loadAsF64(instr.srcB)
                loadAsF64(instr.srcC)
                emitInvokeStatic("java/lang/Math", "fma", "(DDD)D")
                storeFromType(instr.dst, DynamoType.F64)
            }
            DynamoOpcode.EXP_F64 -> emitMathUnary("java/lang/Math", "exp", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.EXPM1_F64 -> emitMathUnary("java/lang/Math", "expm1", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.LOG_F64 -> emitMathUnary("java/lang/Math", "log", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.LOG1P_F64 -> emitMathUnary("java/lang/Math", "log1p", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.POW_F64 -> emitMathBinary("java/lang/Math", "pow", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.SIN_F64 -> emitMathUnary("java/lang/Math", "sin", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.COS_F64 -> emitMathUnary("java/lang/Math", "cos", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.TANH_F64 -> emitMathUnary("java/lang/Math", "tanh", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.SINH_F64 -> emitMathUnary("java/lang/Math", "sinh", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.COSH_F64 -> emitMathUnary("java/lang/Math", "cosh", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.ATAN2_F64 -> emitMathBinary("java/lang/Math", "atan2", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.ERF_F64 -> emitMathUnary(JvmMathSupport.INTERNAL_NAME, "erf", instr, ::loadAsF64, ::storeFromType)
            DynamoOpcode.HYPOT_F64 -> emitMathBinary("java/lang/Math", "hypot", instr, ::loadAsF64, ::storeFromType)

            // ---- Typed buffer / linear arena memory operations ----
            DynamoOpcode.MEM_LOAD_F64 -> emitMemLoad(
                instr = instr,
                elemType = DynamoType.F64,
                elemBytes = 8,
                arenaMethod = "readF64",
                arenaDesc = "(I)D",
                bytesHelper = "readF64Bytes",
                bytesDesc = "([BI)D",
                dynHelper = "memLoadF64",
                dynDesc = "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)D",
                arrayLoadOp = 0x31,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                storeFromType = ::storeFromType
            )
            DynamoOpcode.MEM_STORE_F64 -> emitMemStore(
                instr = instr,
                elemType = DynamoType.F64,
                elemBytes = 8,
                arenaMethod = "writeF64",
                arenaDesc = "(ID)V",
                bytesHelper = "writeF64Bytes",
                bytesDesc = "([BID)V",
                dynHelper = "memStoreF64",
                dynDesc = "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJD)V",
                arrayStoreOp = 0x52,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                loadVal = ::loadAsF64
            )
            DynamoOpcode.MEM_LOAD_I32 -> emitMemLoad(
                instr = instr,
                elemType = DynamoType.I32,
                elemBytes = 4,
                arenaMethod = "readI32",
                arenaDesc = "(I)I",
                bytesHelper = "readI32Bytes",
                bytesDesc = "([BI)I",
                dynHelper = "memLoadI32",
                dynDesc = "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)I",
                arrayLoadOp = 0x2E,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                storeFromType = ::storeFromType
            )
            DynamoOpcode.MEM_STORE_I32 -> emitMemStore(
                instr = instr,
                elemType = DynamoType.I32,
                elemBytes = 4,
                arenaMethod = "writeI32",
                arenaDesc = "(II)V",
                bytesHelper = "writeI32Bytes",
                bytesDesc = "([BII)V",
                dynHelper = "memStoreI32",
                dynDesc = "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJI)V",
                arrayStoreOp = 0x4F,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                loadVal = ::loadAsI32
            )
            DynamoOpcode.MEM_LOAD_I64 -> emitMemLoad(
                instr = instr,
                elemType = DynamoType.I64,
                elemBytes = 8,
                arenaMethod = "readI64",
                arenaDesc = "(I)J",
                bytesHelper = "readI64Bytes",
                bytesDesc = "([BI)J",
                dynHelper = "memLoadI64",
                dynDesc = "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)J",
                arrayLoadOp = 0x2F,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                storeFromType = ::storeFromType
            )
            DynamoOpcode.MEM_STORE_I64 -> emitMemStore(
                instr = instr,
                elemType = DynamoType.I64,
                elemBytes = 8,
                arenaMethod = "writeI64",
                arenaDesc = "(IJ)V",
                bytesHelper = "writeI64Bytes",
                bytesDesc = "([BIJ)V",
                dynHelper = "memStoreI64",
                dynDesc = "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJJ)V",
                arrayStoreOp = 0x50,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                loadVal = ::loadAsI64
            )
            DynamoOpcode.MEM_LOAD_U8 -> emitMemLoadU8(
                instr = instr,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed,
                storeFromType = ::storeFromType
            )
            DynamoOpcode.MEM_STORE_U8 -> emitMemStoreU8(
                instr = instr,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed
            )
            DynamoOpcode.MEM_LOAD_I8 -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memLoadI8",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)I"
                )
                storeFromType(instr.dst, DynamoType.I32)
            }
            DynamoOpcode.MEM_LOAD_I16 -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memLoadI16",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)I"
                )
                storeFromType(instr.dst, DynamoType.I32)
            }
            DynamoOpcode.MEM_LOAD_U16 -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memLoadU16",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)I"
                )
                storeFromType(instr.dst, DynamoType.I32)
            }
            DynamoOpcode.MEM_STORE_I16 -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                loadAsI32(instr.srcC)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memStoreI16",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJI)V"
                )
            }
            DynamoOpcode.MEM_LOAD_F32 -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memLoadF32",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)D"
                )
                storeFromType(instr.dst, DynamoType.F64)
            }
            DynamoOpcode.MEM_STORE_F32 -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                loadAsF64(instr.srcC)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memStoreF32",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJD)V"
                )
            }
            DynamoOpcode.MEM_GROW -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
                loadAsI32(instr.srcB)
                if (instr.srcC >= 0) loadAsI32(instr.srcC)
                else if (instr.immLong > 0L) emitIconst(instr.immLong.toInt())
                else emitIconst(Int.MAX_VALUE)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memGrow",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;II)I"
                )
                storeFromType(instr.dst, DynamoType.I32)
            }
            DynamoOpcode.MEM_COPY -> emitMemCopy(
                instr = instr,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed
            )
            DynamoOpcode.MEM_FILL -> emitMemFill(
                instr = instr,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadAsI32 = ::loadAsI32,
                loadAsI64 = ::loadAsI64,
                loadBoxed = ::loadBoxed
            )
            DynamoOpcode.MEM_LEN -> emitMemLen(
                instr = instr,
                arenaSlot = arenaSlot,
                regSlots = regSlots,
                effectiveRegTypes = effectiveRegTypes,
                loadBoxed = ::loadBoxed,
                storeFromType = ::storeFromType
            )

            DynamoOpcode.HOST_SYSCALL -> {
                val target = pool.symbols[instr.symbolIndex]
                if (!instr.immBool) {
                    loadHooks()
                    emitLdcString(target)
                    pushArgsArray(instr.argRegs)
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "hostSyscall",
                        "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    storeBoxed(instr.dst)
                } else {
                    val capId = (instr.immLong ushr 32).toInt()
                    val opId = instr.immLong.toInt()
                    loadHooks()
                    emitLdcString(target)
                    emitIconst(capId)
                    emitIconst(opId)
                    loadAsI32(instr.srcA)
                    loadAsI32(instr.srcB)
                    loadAsI32(instr.srcC)
                    loadAsI32(instr.argRegs[0])
                    emitInvokeStatic(
                        JvmDynamoRuntimeSupport.INTERNAL_NAME,
                        "hostSyscallArena",
                        "(Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;Ljava/lang/String;IIIIII)I"
                    )
                    storeFromType(instr.dst, DynamoType.I32)
                }
            }
        }
    }

    private inline fun emitSpecializedDynBinaryOperands(
        opcode: DynamoOpcode,
        srcA: Int,
        srcB: Int,
        dstType: DynamoType,
        effectiveRegTypes: Array<DynamoType>,
        regSlots: IntArray,
        loadBoxed: (Int) -> Unit
    ): Pair<String, DynamoType> {
        val typeA = effectiveRegTypes[srcA]
        val typeB = effectiveRegTypes[srcB]
        return if (typeA == DynamoType.I64 && typeB == DynamoType.I64) {
            loadRegSlot(regSlots[srcA], DynamoType.I64)
            loadRegSlot(regSlots[srcB], DynamoType.I64)
            when {
                opcode == DynamoOpcode.DYN_POW && dstType == DynamoType.F64 -> "(JJ)D" to DynamoType.F64
                opcode != DynamoOpcode.DYN_POW && dstType == DynamoType.I64 -> "(JJ)J" to DynamoType.I64
                else -> "(JJ)Ljava/lang/Object;" to DynamoType.Dynamic
            }
        } else if (typeA == DynamoType.F64 && typeB == DynamoType.F64) {
            loadRegSlot(regSlots[srcA], DynamoType.F64)
            loadRegSlot(regSlots[srcB], DynamoType.F64)
            if (dstType == DynamoType.F64 && opcode in FLOAT_BINARY_OPCODES) {
                "(DD)D" to DynamoType.F64
            } else {
                "(DD)Ljava/lang/Object;" to DynamoType.Dynamic
            }
        } else {
            loadBoxed(srcA)
            loadBoxed(srcB)
            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" to DynamoType.Dynamic
        }
    }

    private inline fun emitSpecializedDynCompareOperands(
        opcode: DynamoOpcode,
        srcA: Int,
        srcB: Int,
        dstType: DynamoType,
        effectiveRegTypes: Array<DynamoType>,
        regSlots: IntArray,
        loadBoxed: (Int) -> Unit
    ): Pair<String, DynamoType> {
        val typeA = effectiveRegTypes[srcA]
        val typeB = effectiveRegTypes[srcB]
        val isSpaceship = opcode == DynamoOpcode.DYN_SPACESHIP
        return if (typeA == DynamoType.I64 && typeB == DynamoType.I64) {
            loadRegSlot(regSlots[srcA], DynamoType.I64)
            loadRegSlot(regSlots[srcB], DynamoType.I64)
            if (!isSpaceship && dstType == DynamoType.Bool) {
                "(JJ)Z" to DynamoType.Bool
            } else {
                "(JJ)Ljava/lang/Object;" to DynamoType.Dynamic
            }
        } else if (typeA == DynamoType.F64 && typeB == DynamoType.F64) {
            loadRegSlot(regSlots[srcA], DynamoType.F64)
            loadRegSlot(regSlots[srcB], DynamoType.F64)
            if (!isSpaceship && dstType == DynamoType.Bool) {
                "(DD)Z" to DynamoType.Bool
            } else {
                "(DD)Ljava/lang/Object;" to DynamoType.Dynamic
            }
        } else {
            loadBoxed(srcA)
            loadBoxed(srcB)
            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" to DynamoType.Dynamic
        }
    }

    fun emitConstantValue(value: Any?, targetType: DynamoType) {
        when (targetType) {
            DynamoType.Bool -> emitIconst(if (value as? Boolean == true) 1 else 0)
            DynamoType.I8 -> emitIconst(((value as? Number)?.toInt() ?: 0).toByte().toInt())
            DynamoType.U8 -> emitIconst(((value as? Number)?.toInt() ?: 0) and 0xFF)
            DynamoType.I16 -> emitIconst(((value as? Number)?.toInt() ?: 0).toShort().toInt())
            DynamoType.I32 -> emitIconst((value as? Number)?.toInt() ?: 0)
            DynamoType.I64 -> emitLconst((value as? Number)?.toLong() ?: 0L)
            DynamoType.F32 -> emitFconst((value as? Number)?.toFloat() ?: 0.0f)
            DynamoType.F64 -> emitDconst((value as? Number)?.toDouble() ?: 0.0)
            DynamoType.Str -> if (value is String) emitLdcString(value) else emitAconstNull()
            else -> when (value) {
                null -> emitAconstNull()
                is Boolean -> {
                    emitIconst(if (value) 1 else 0)
                    emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
                }
                is Byte -> {
                    emitIconst(value.toInt())
                    emitInvokeStatic("java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;")
                }
                is Short -> {
                    emitIconst(value.toInt())
                    emitInvokeStatic("java/lang/Short", "valueOf", "(S)Ljava/lang/Short;")
                }
                is Int -> {
                    emitIconst(value)
                    emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
                }
                is Long -> {
                    emitLconst(value)
                    emitInvokeStatic("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;")
                }
                is Float -> {
                    emitFconst(value)
                    emitInvokeStatic("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;")
                }
                is Double -> {
                    emitDconst(value)
                    emitInvokeStatic("java/lang/Double", "valueOf", "(D)Ljava/lang/Double;")
                }
                is String -> emitLdcString(value)
                else -> emitAconstNull()
            }
        }
    }

    fun emitZeroValue(type: DynamoType) {
        when (type) {
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32 -> emitIconst(0)
            DynamoType.I64 -> emitLconst(0L)
            DynamoType.F32 -> emitFconst(0.0f)
            DynamoType.F64 -> emitDconst(0.0)
            else -> emitAconstNull()
        }
    }

    fun emitConvert(from: DynamoType, to: DynamoType) {
        if (from == to) return
        val fromPrim = !JvmTypeDescriptor.isReferenceType(from) && from != DynamoType.Void
        val toPrim = !JvmTypeDescriptor.isReferenceType(to) && to != DynamoType.Void
        when {
            fromPrim && toPrim -> emitPrimToPrim(from, to)
            fromPrim && !toPrim -> {
                emitBoxPrim(from)
                castIfSpecificRef(to)
            }
            !fromPrim && toPrim -> emitUnboxToPrim(to)
            else -> castIfSpecificRef(to)
        }
    }

    private enum class JvmPrimKind { INT, LONG, FLOAT, DOUBLE }

    private fun jvmPrimKind(type: DynamoType): JvmPrimKind = when (type) {
        DynamoType.I64 -> JvmPrimKind.LONG
        DynamoType.F32 -> JvmPrimKind.FLOAT
        DynamoType.F64 -> JvmPrimKind.DOUBLE
        else -> JvmPrimKind.INT
    }

    private fun emitPrimToPrim(from: DynamoType, to: DynamoType) {
        val fromKind = jvmPrimKind(from)
        val toKind = jvmPrimKind(to)
        if (to == DynamoType.Bool) {
            when (fromKind) {
                JvmPrimKind.INT -> {
                    if (from != DynamoType.Bool) {
                        val zeroLbl = newLabel()
                        val endLbl = newLabel()
                        emitIfeq(zeroLbl)
                        emitIconst(1)
                        emitGoto(endLbl)
                        mark(zeroLbl)
                        emitIconst(0)
                        mark(endLbl)
                    }
                }
                JvmPrimKind.LONG -> {
                    emitLconst(0L)
                    emitOp(0x94) // lcmp
                    emitCmpBranchResult(DynamoCmpPredicate.NE)
                }
                JvmPrimKind.FLOAT -> {
                    emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "isF32Truthy", "(F)Z")
                }
                JvmPrimKind.DOUBLE -> {
                    emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "isF64Truthy", "(D)Z")
                }
            }
            return
        }

        when (fromKind to toKind) {
            JvmPrimKind.INT to JvmPrimKind.LONG -> emitOp(0x85) // i2l
            JvmPrimKind.INT to JvmPrimKind.FLOAT -> emitOp(0x86) // i2f
            JvmPrimKind.INT to JvmPrimKind.DOUBLE -> emitOp(0x87) // i2d
            JvmPrimKind.LONG to JvmPrimKind.INT -> emitOp(0x88) // l2i
            JvmPrimKind.LONG to JvmPrimKind.FLOAT -> emitOp(0x89) // l2f
            JvmPrimKind.LONG to JvmPrimKind.DOUBLE -> emitOp(0x8A) // l2d
            JvmPrimKind.FLOAT to JvmPrimKind.INT -> emitOp(0x8B) // f2i
            JvmPrimKind.FLOAT to JvmPrimKind.LONG -> emitOp(0x8C) // f2l
            JvmPrimKind.FLOAT to JvmPrimKind.DOUBLE -> emitOp(0x8D) // f2d
            JvmPrimKind.DOUBLE to JvmPrimKind.INT -> emitOp(0x8E) // d2i
            JvmPrimKind.DOUBLE to JvmPrimKind.LONG -> emitOp(0x8F) // d2l
            JvmPrimKind.DOUBLE to JvmPrimKind.FLOAT -> emitOp(0x90) // d2f
            else -> Unit
        }

        when (to) {
            DynamoType.I8 -> emitOp(0x91) // i2b
            DynamoType.U8 -> {
                emitIconst(0xFF)
                emitOp(0x7E) // iand
            }
            DynamoType.I16 -> emitOp(0x93) // i2s
            else -> Unit
        }
    }

    private fun emitBoxPrim(type: DynamoType) {
        when (type) {
            DynamoType.Bool -> emitInvokeStatic("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;")
            DynamoType.I8 -> emitInvokeStatic("java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;")
            DynamoType.U8 -> emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
            DynamoType.I16 -> emitInvokeStatic("java/lang/Short", "valueOf", "(S)Ljava/lang/Short;")
            DynamoType.I32 -> emitInvokeStatic("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;")
            DynamoType.I64 -> emitInvokeStatic("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;")
            DynamoType.F32 -> emitInvokeStatic("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;")
            DynamoType.F64 -> emitInvokeStatic("java/lang/Double", "valueOf", "(D)Ljava/lang/Double;")
            else -> Unit
        }
    }

    private fun emitUnboxToPrim(type: DynamoType) {
        when (type) {
            DynamoType.Bool -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxBool", "(Ljava/lang/Object;)Z")
            DynamoType.I8 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxI8", "(Ljava/lang/Object;)B")
            DynamoType.U8 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxU8", "(Ljava/lang/Object;)I")
            DynamoType.I16 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxI16", "(Ljava/lang/Object;)S")
            DynamoType.I32 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxI32", "(Ljava/lang/Object;)I")
            DynamoType.I64 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxI64", "(Ljava/lang/Object;)J")
            DynamoType.F32 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxF32", "(Ljava/lang/Object;)F")
            DynamoType.F64 -> emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "unboxF64", "(Ljava/lang/Object;)D")
            else -> Unit
        }
    }

    private fun castIfSpecificRef(target: DynamoType) {
        when (target) {
            DynamoType.Str -> emitCheckcast(JvmTypeDescriptor.STRING_INTERNAL)
            is DynamoType.Ref -> {
                val internal = JvmTypeDescriptor.toInternalName(target.fqn)
                if (internal != JvmTypeDescriptor.OBJECT_INTERNAL) {
                    emitCheckcast(internal)
                }
            }
            is DynamoType.GenericRef -> {
                val internal = JvmTypeDescriptor.toInternalName(target.fqn)
                if (internal != JvmTypeDescriptor.OBJECT_INTERNAL) {
                    emitCheckcast(internal)
                }
            }
            is DynamoType.ArrayOf -> {
                emitCheckcast(JvmTypeDescriptor.descriptorOf(target))
            }
            is DynamoType.MapOf -> {
                emitCheckcast(JvmTypeDescriptor.MAP_INTERNAL)
            }
            else -> Unit
        }
    }

    private fun emitCmpBranchResult(predicate: DynamoCmpPredicate) {
        val trueLbl = newLabel()
        val endLbl = newLabel()
        val branchOp = when (predicate) {
            DynamoCmpPredicate.EQ -> 0x99 // ifeq
            DynamoCmpPredicate.NE -> 0x9A // ifne
            DynamoCmpPredicate.LT -> 0x9B // iflt
            DynamoCmpPredicate.GE -> 0x9C // ifge
            DynamoCmpPredicate.GT -> 0x9D // ifgt
            DynamoCmpPredicate.LE -> 0x9E // ifle
        }
        emitJump(branchOp, trueLbl)
        emitIconst(0)
        emitGoto(endLbl)
        mark(trueLbl)
        emitIconst(1)
        mark(endLbl)
    }

    private fun loadParamSlot(slot: Int, type: DynamoType) {
        when (type) {
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32 -> emitIload(slot)
            DynamoType.I64 -> emitLload(slot)
            DynamoType.F32 -> emitFload(slot)
            DynamoType.F64 -> emitDload(slot)
            else -> emitAload(slot)
        }
    }

    private fun loadRegSlot(slot: Int, type: DynamoType) = loadParamSlot(slot, type)

    private fun storeRegSlot(slot: Int, type: DynamoType) {
        when (type) {
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32 -> emitIstore(slot)
            DynamoType.I64 -> emitLstore(slot)
            DynamoType.F32 -> emitFstore(slot)
            DynamoType.F64 -> emitDstore(slot)
            else -> emitAstore(slot)
        }
    }

    private fun computeInitialParamSlots(): Int {
        var slots = if (isStatic) 0 else 1
        slots += JvmTypeDescriptor.parameterSlotCount(methodDescriptor)
        return slots
    }

    private fun computeParamSlots(fn: DynamoFunctionDecl, hasCapturesParam: Boolean): List<Int> {
        val slots = ArrayList<Int>(fn.params.size + 1)
        var cur = if (isStatic) 0 else 1
        for (p in fn.params) {
            slots.add(cur)
            cur += JvmTypeDescriptor.slotSize(if (p.type == DynamoType.Void) DynamoType.Dynamic else p.type)
        }
        if (hasCapturesParam) {
            slots.add(cur)
        }
        return slots
    }

    private data class SlotAllocationResult(
        val nextFreeSlot: Int,
        val uniqueSlots: List<Pair<Int, DynamoType>>
    )

    private fun slotBucketOf(type: DynamoType): SlotBucket = when (type) {
        DynamoType.Bool,
        DynamoType.I8,
        DynamoType.U8,
        DynamoType.I16,
        DynamoType.I32 -> SlotBucket.IntSlot
        DynamoType.I64 -> SlotBucket.LongSlot
        DynamoType.F32 -> SlotBucket.FloatSlot
        DynamoType.F64 -> SlotBucket.DoubleSlot
        DynamoType.Str -> SlotBucket.RefSlot(JvmTypeDescriptor.STRING_INTERNAL)
        is DynamoType.Ref -> SlotBucket.RefSlot(JvmTypeDescriptor.toInternalName(type.fqn))
        is DynamoType.GenericRef -> SlotBucket.RefSlot(JvmTypeDescriptor.toInternalName(type.fqn))
        is DynamoType.ArrayOf -> SlotBucket.RefSlot(JvmTypeDescriptor.descriptorOf(type))
        else -> SlotBucket.RefSlot(JvmTypeDescriptor.OBJECT_INTERNAL)
    }

    private fun bucketCanonicalType(bucket: SlotBucket): DynamoType = when (bucket) {
        SlotBucket.IntSlot -> DynamoType.I32
        SlotBucket.LongSlot -> DynamoType.I64
        SlotBucket.FloatSlot -> DynamoType.F32
        SlotBucket.DoubleSlot -> DynamoType.F64
        is SlotBucket.RefSlot -> if (bucket.internalName == JvmTypeDescriptor.OBJECT_INTERNAL) {
            DynamoType.Dynamic
        } else if (bucket.internalName == JvmTypeDescriptor.STRING_INTERNAL) {
            DynamoType.Str
        } else {
            DynamoType.Ref(bucket.internalName)
        }
    }

    private fun allocateLocalSlots(
        fn: DynamoFunctionDecl,
        effectiveRegTypes: Array<DynamoType>,
        startSlot: Int,
        allowSlotReuse: Boolean
    ): Pair<IntArray, SlotAllocationResult> {
        val regSlots = IntArray(fn.registerCount) { -1 }
        val uniqueSlots = ArrayList<Pair<Int, DynamoType>>()
        var nextSlot = startSlot

        if (!allowSlotReuse) {
            for (r in 0 until fn.registerCount) {
                val t = effectiveRegTypes[r]
                regSlots[r] = nextSlot
                uniqueSlots.add(nextSlot to t)
                nextSlot += JvmTypeDescriptor.slotSize(t)
            }
            return regSlots to SlotAllocationResult(nextSlot, uniqueSlots)
        }

        val intervals = DynamoLivenessAnalyzer().analyze(fn)
        val intervalByReg = HashMap<Int, DynamoLiveInterval>(intervals.size)
        for (iv in intervals) {
            intervalByReg[iv.virtualReg] = iv
        }

        // Partition intervals by identical JVM VerificationType bucket and reuse slots across non-overlapping ranges
        val intervalsByBucket = LinkedHashMap<SlotBucket, MutableList<DynamoLiveInterval>>()
        for (r in 0 until fn.registerCount) {
            val iv = intervalByReg[r] ?: continue
            val bucket = slotBucketOf(effectiveRegTypes[r])
            intervalsByBucket.getOrPut(bucket) { ArrayList() }.add(iv)
        }

        for ((bucket, bucketIntervals) in intervalsByBucket) {
            val canonicalType = bucketCanonicalType(bucket)
            val width = JvmTypeDescriptor.slotSize(canonicalType)
            val sorted = bucketIntervals.sorted()
            val active = ArrayList<Pair<Int, Int>>() // (endPos, slot)
            val freeSlots = ArrayList<Int>()

            for (iv in sorted) {
                val iter = active.iterator()
                while (iter.hasNext()) {
                    val (endPos, slot) = iter.next()
                    if (endPos < iv.startPos) {
                        iter.remove()
                        freeSlots.add(slot)
                    }
                }
                val chosenSlot = if (freeSlots.isNotEmpty()) {
                    freeSlots.removeAt(0)
                } else {
                    val s = nextSlot
                    nextSlot += width
                    uniqueSlots.add(s to canonicalType)
                    s
                }
                regSlots[iv.virtualReg] = chosenSlot
                active.add(iv.endPos to chosenSlot)
            }
        }

        return regSlots to SlotAllocationResult(nextSlot, uniqueSlots)
    }

    private fun effectiveLocalType(type: DynamoType, context: ModuleCompileContext): DynamoType = when (type) {
        DynamoType.Bool,
        DynamoType.I8,
        DynamoType.U8,
        DynamoType.I16,
        DynamoType.I32,
        DynamoType.I64,
        DynamoType.F32,
        DynamoType.F64,
        DynamoType.Str -> type
        is DynamoType.Ref -> {
            val resolved = resolveKnownJvmInternalName(type.fqn, context)
            if (resolved != null) DynamoType.Ref(resolved) else DynamoType.Dynamic
        }
        is DynamoType.GenericRef -> {
            val resolved = resolveKnownJvmInternalName(type.fqn, context)
            if (resolved != null) DynamoType.Ref(resolved) else DynamoType.Dynamic
        }
        is DynamoType.ArrayOf -> when (type.elementType) {
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32,
            DynamoType.I64,
            DynamoType.F32,
            DynamoType.F64 -> type
            else -> DynamoType.Dynamic
        }
        else -> DynamoType.Dynamic
    }

    private fun resolveKnownRefInternalName(type: DynamoType, context: ModuleCompileContext): String? = when (type) {
        is DynamoType.Ref -> resolveKnownJvmInternalName(type.fqn, context)
        is DynamoType.GenericRef -> resolveKnownJvmInternalName(type.fqn, context)
        else -> null
    }

    private fun resolveKnownJvmInternalName(rawName: String, context: ModuleCompileContext): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        context.classesByName[trimmed]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.interfacesByName[trimmed]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.enumsByName[trimmed]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }

        val internal = JvmTypeDescriptor.toInternalName(trimmed)
        val binary = JvmTypeDescriptor.toBinaryName(internal)
        context.classesByName[internal]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.classesByName[binary]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.interfacesByName[internal]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.interfacesByName[binary]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.enumsByName[internal]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        context.enumsByName[binary]?.let { return JvmTypeDescriptor.toInternalName(it.qualifiedName) }
        if (internal in context.knownInternalNames) return internal

        if (internal.startsWith("[")) {
            return internal
        }
        val cls = loadClasspathClassOrNull(binary, context.parentClassLoader ?: parentClassLoader) ?: return null
        if (cls.isPrimitive) return null
        return cls.name.replace('.', '/')
    }

    private fun isKnownThrowableInternalName(rawFqn: String, context: ModuleCompileContext): String? {
        val internal = resolveKnownJvmInternalName(rawFqn, context) ?: return null
        var cur: String? = internal
        val visited = HashSet<String>()
        while (cur != null && visited.add(cur)) {
            if (cur == JvmTypeDescriptor.THROWABLE_INTERNAL) return internal
            val clsDecl = context.classesByName[cur]
                ?: context.classesByName[JvmTypeDescriptor.toBinaryName(cur)]
            if (clsDecl != null) {
                cur = clsDecl.superClass?.let { JvmTypeDescriptor.toInternalName(it) }
                continue
            }
            val loaded = loadClasspathClassOrNull(
                JvmTypeDescriptor.toBinaryName(cur),
                context.parentClassLoader ?: parentClassLoader
            )
            if (loaded != null && Throwable::class.java.isAssignableFrom(loaded)) {
                return internal
            }
            return null
        }
        return null
    }

    private fun resolveKnownThrowableInternalName(rawFqn: String, context: ModuleCompileContext): String? =
        isKnownThrowableInternalName(rawFqn, context)

    private fun loadClasspathClassOrNull(binaryName: String, customParent: ClassLoader?): Class<*>? {
        if (customParent != null) {
            try {
                return Class.forName(binaryName, false, customParent)
            } catch (_: ClassNotFoundException) {
                // Fall back to emitter classloader
            } catch (_: LinkageError) {
                // Fall back to emitter classloader
            }
        }
        return try {
            Class.forName(binaryName, false, JvmMethodCodeEmitter::class.java.classLoader)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun resolveModuleClassForReg(type: DynamoType, context: ModuleCompileContext): DynamoClassDecl? {
        val fqn = when (type) {
            is DynamoType.Ref -> type.fqn
            is DynamoType.GenericRef -> type.fqn
            else -> return null
        }
        return context.classesByName[fqn]
            ?: context.classesByName[JvmTypeDescriptor.toInternalName(fqn)]
            ?: context.classesByName[JvmTypeDescriptor.toBinaryName(fqn)]
    }

    private fun resolveModuleEnumForReg(type: DynamoType, context: ModuleCompileContext): DynamoEnumDecl? {
        val fqn = when (type) {
            is DynamoType.Ref -> type.fqn
            is DynamoType.GenericRef -> type.fqn
            else -> return null
        }
        return context.enumsByName[fqn]
            ?: context.enumsByName[JvmTypeDescriptor.toInternalName(fqn)]
            ?: context.enumsByName[JvmTypeDescriptor.toBinaryName(fqn)]
    }

    private fun resolveConstructor(
        className: String,
        argCount: Int,
        context: ModuleCompileContext
    ): Pair<String, List<com.nexustools.jitdynamo.ir.DynamoParamDecl>>? {
        val clsDecl = context.classesByName[className]
            ?: context.classesByName[JvmTypeDescriptor.toInternalName(className)]
            ?: context.classesByName[JvmTypeDescriptor.toBinaryName(className)]
            ?: return null
        val matchingCtor = clsDecl.constructors.firstOrNull { it.function.params.size == argCount }
        if (matchingCtor != null) {
            return JvmTypeDescriptor.toInternalName(clsDecl.qualifiedName) to matchingCtor.function.params
        }
        if (clsDecl.constructors.isEmpty() && argCount == 0) {
            return JvmTypeDescriptor.toInternalName(clsDecl.qualifiedName) to emptyList()
        }
        return null
    }

    private fun resolveGetFieldAccess(
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        fieldName: String,
        moduleContext: ModuleCompileContext,
        knownThisRegs: Set<Int>
    ): Triple<String, String, DynamoType>? {
        val isThisReg = !isStatic && instr.srcA in knownThisRegs
        val recvDecl = resolveModuleClassForReg(fn.registerTypes[instr.srcA], moduleContext)
            ?: if (isThisReg) moduleContext.classesByName[ownerInternalName] else null
        val resolvedField = recvDecl?.let { resolveFieldInClassHierarchy(it, fieldName, moduleContext) }
        if (resolvedField != null) {
            return Triple(resolvedField.first, resolvedField.second.name, resolvedField.second.type)
        }
        val enumDecl = resolveModuleEnumForReg(fn.registerTypes[instr.srcA], moduleContext)
            ?: if (isThisReg) moduleContext.enumsByName[ownerInternalName] else null
        val enumBackingType = if (enumDecl != null && fieldName == "value") {
            enumDecl.backingType ?: enumDecl.entries.firstNotNullOfOrNull { e ->
                e.backingValue?.let { JvmTypeDescriptor.inferConstantType(it) }
            }
        } else null
        if (enumDecl != null && enumBackingType != null) {
            return Triple(JvmTypeDescriptor.toInternalName(enumDecl.qualifiedName), "value", enumBackingType)
        }
        return null
    }

    private fun resolveSetFieldAccess(
        fn: DynamoFunctionDecl,
        instr: DynamoInstruction,
        fieldName: String,
        moduleContext: ModuleCompileContext,
        knownThisRegs: Set<Int>
    ): Pair<String, DynamoFieldDecl>? {
        val isThisReg = !isStatic && instr.srcA in knownThisRegs
        val recvDecl = resolveModuleClassForReg(fn.registerTypes[instr.srcA], moduleContext)
            ?: if (isThisReg) moduleContext.classesByName[ownerInternalName] else null
        return recvDecl?.let { resolveFieldInClassHierarchy(it, fieldName, moduleContext) }
    }

    private fun resolveDirectStaticBinding(
        fnName: String,
        moduleContext: ModuleCompileContext
    ): JvmHooksContext.FunctionBinding? {
        val targetBinding = moduleContext.functionsByIdOrName[fnName] ?: return null
        return if (targetBinding.isStatic &&
            !targetBinding.hasCapturesParam &&
            !targetBinding.declaration.isGenerator &&
            !targetBinding.declaration.isAsync
        ) {
            targetBinding
        } else {
            null
        }
    }

    private fun resolveStaticMember(
        symbol: String,
        context: ModuleCompileContext
    ): Triple<String, String, DynamoType>? {
        val dotIdx = symbol.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx >= symbol.lastIndex) return null
        val ownerName = symbol.substring(0, dotIdx)
        val memberName = symbol.substring(dotIdx + 1)

        val cls = context.classesByName[ownerName]
            ?: context.classesByName[JvmTypeDescriptor.toInternalName(ownerName)]
        if (cls != null) {
            val internal = JvmTypeDescriptor.toInternalName(cls.qualifiedName)
            cls.staticFields.firstOrNull { it.name == memberName }?.let { f ->
                return Triple(internal, f.name, f.type)
            }
            if (memberName in cls.constants) {
                val cType = JvmTypeDescriptor.inferConstantType(cls.constants[memberName])
                return Triple(internal, memberName, cType)
            }
        }

        val en = context.enumsByName[ownerName]
            ?: context.enumsByName[JvmTypeDescriptor.toInternalName(ownerName)]
        if (en != null) {
            val internal = JvmTypeDescriptor.toInternalName(en.qualifiedName)
            if (en.entries.any { it.name == memberName }) {
                return Triple(internal, memberName, DynamoType.Ref(internal))
            }
            if (memberName in en.constants) {
                val cType = JvmTypeDescriptor.inferConstantType(en.constants[memberName])
                return Triple(internal, memberName, cType)
            }
        }

        val iface = context.interfacesByName[ownerName]
            ?: context.interfacesByName[JvmTypeDescriptor.toInternalName(ownerName)]
        if (iface != null && memberName in iface.constants) {
            val internal = JvmTypeDescriptor.toInternalName(iface.qualifiedName)
            val cType = JvmTypeDescriptor.inferConstantType(iface.constants[memberName])
            return Triple(internal, memberName, cType)
        }
        return null
    }

    private fun computeAlwaysThisRegisters(fn: DynamoFunctionDecl): Set<Int> {
        if (isStatic || fn.registerCount <= 0) return emptySet()
        val writers = Array(fn.registerCount) { ArrayList<DynamoInstruction>() }
        for (block in fn.blocks) {
            for (instr in block.instructions) {
                if (instr.dst in 0 until fn.registerCount) {
                    writers[instr.dst].add(instr)
                }
            }
        }
        val catchRegBlocked = BooleanArray(fn.registerCount)
        for (tr in fn.tryRegions) {
            if (tr.catchReg in 0 until fn.registerCount) {
                catchRegBlocked[tr.catchReg] = true
            }
        }
        val alwaysThis = HashSet<Int>()
        var changed = true
        while (changed) {
            changed = false
            for (r in 0 until fn.registerCount) {
                if (r in alwaysThis || catchRegBlocked[r]) continue
                val w = writers[r]
                if (w.isEmpty()) continue
                val allThis = w.all { instr ->
                    instr.opcode == DynamoOpcode.LOAD_THIS ||
                        (instr.opcode == DynamoOpcode.MOVE && instr.srcA in alwaysThis)
                }
                if (allThis) {
                    alwaysThis.add(r)
                    changed = true
                }
            }
        }
        return alwaysThis
    }

    private fun updateThisRegsForInstruction(instr: DynamoInstruction, blockThisRegs: MutableSet<Int>) {
        if (isStatic || instr.dst < 0) return
        when (instr.opcode) {
            DynamoOpcode.LOAD_THIS -> blockThisRegs.add(instr.dst)
            DynamoOpcode.MOVE -> {
                if (instr.srcA in blockThisRegs) {
                    blockThisRegs.add(instr.dst)
                } else {
                    blockThisRegs.remove(instr.dst)
                }
            }
            else -> blockThisRegs.remove(instr.dst)
        }
    }

    private fun resolveFieldInClassHierarchy(
        startDecl: DynamoClassDecl,
        fieldName: String,
        context: ModuleCompileContext
    ): Pair<String, DynamoFieldDecl>? {
        val visited = HashSet<String>()
        var cur: DynamoClassDecl? = startDecl
        while (cur != null && visited.add(cur.qualifiedName)) {
            val fieldDecl = cur.fields.firstOrNull { it.name == fieldName }
            if (fieldDecl != null) {
                return JvmTypeDescriptor.toInternalName(cur.qualifiedName) to fieldDecl
            }
            val superName = cur.superClass ?: break
            cur = context.classesByName[superName]
                ?: context.classesByName[JvmTypeDescriptor.toInternalName(superName)]
        }
        return null
    }

    private fun resolveVirtualMethod(
        receiverType: DynamoType,
        methodName: String,
        argCount: Int,
        context: ModuleCompileContext,
        isKnownThis: Boolean = false
    ): Triple<String, Boolean, DynamoMethodDecl>? {
        val fqn = when (receiverType) {
            is DynamoType.Ref -> receiverType.fqn
            is DynamoType.GenericRef -> receiverType.fqn
            else -> null
        }
        var curCls = if (fqn != null) {
            context.classesByName[fqn]
                ?: context.classesByName[JvmTypeDescriptor.toInternalName(fqn)]
        } else if (isKnownThis) {
            context.classesByName[ownerInternalName]
        } else {
            null
        }
        val visited = HashSet<String>()
        while (curCls != null && visited.add(curCls.qualifiedName)) {
            val m = curCls.methods.firstOrNull { it.name == methodName && it.function.params.size == argCount }
            if (m != null) {
                return Triple(JvmTypeDescriptor.toInternalName(curCls.qualifiedName), false, m)
            }
            val superName = curCls.superClass ?: break
            curCls = context.classesByName[superName]
                ?: context.classesByName[JvmTypeDescriptor.toInternalName(superName)]
        }
        if (fqn != null) {
            val iface = context.interfacesByName[fqn]
                ?: context.interfacesByName[JvmTypeDescriptor.toInternalName(fqn)]
            if (iface != null) {
                val m = iface.methods.firstOrNull { it.name == methodName && it.function.params.size == argCount }
                if (m != null) {
                    return Triple(JvmTypeDescriptor.toInternalName(iface.qualifiedName), true, m)
                }
            }
        }
        val en = if (fqn != null) {
            context.enumsByName[fqn]
                ?: context.enumsByName[JvmTypeDescriptor.toInternalName(fqn)]
        } else if (isKnownThis) {
            context.enumsByName[ownerInternalName]
        } else {
            null
        }
        if (en != null) {
            val m = en.methods.firstOrNull { it.name == methodName && it.function.params.size == argCount }
            if (m != null) {
                return Triple(JvmTypeDescriptor.toInternalName(en.qualifiedName), false, m)
            }
        }
        return null
    }

    private fun computeReachableBlocks(fn: DynamoFunctionDecl): BooleanArray {
        val reachable = BooleanArray(fn.blocks.size)
        if (fn.blocks.isEmpty()) return reachable
        val queue = ArrayDeque<Int>()
        reachable[0] = true
        queue.addLast(0)
        while (queue.isNotEmpty()) {
            val b = queue.removeFirst()
            for (succ in fn.blocks[b].successorIds()) {
                if (succ in fn.blocks.indices && !reachable[succ]) {
                    reachable[succ] = true
                    queue.addLast(succ)
                }
            }
            for (region in fn.tryRegions) {
                if (b in region.tryStartBlock..region.tryEndBlock) {
                    if (region.catchBlock in fn.blocks.indices && !reachable[region.catchBlock]) {
                        reachable[region.catchBlock] = true
                        queue.addLast(region.catchBlock)
                    }
                    if (region.finallyBlock in fn.blocks.indices && !reachable[region.finallyBlock]) {
                        reachable[region.finallyBlock] = true
                        queue.addLast(region.finallyBlock)
                    }
                }
            }
        }
        return reachable
    }

    private fun blockHasCatchInstruction(fn: DynamoFunctionDecl, blockId: Int): Boolean {
        val instrs = fn.blocks.getOrNull(blockId)?.instructions ?: return false
        for (i in instrs.indices) {
            if (instrs[i].opcode == DynamoOpcode.CATCH_EXCEPTION) return true
        }
        return false
    }

    private fun computeBackEdgeTargetBlocks(fn: DynamoFunctionDecl, emittedBlockIds: List<Int>): Set<Int> {
        val targets = HashSet<Int>()
        for (bId in emittedBlockIds) {
            val instrs = fn.blocks[bId].instructions
            for (instr in instrs) {
                when (instr.opcode) {
                    DynamoOpcode.JUMP -> {
                        if (instr.targetBlock in 0..bId) targets.add(instr.targetBlock)
                    }
                    DynamoOpcode.BRANCH_IF_TRUE,
                    DynamoOpcode.BRANCH_IF_FALSE,
                    DynamoOpcode.GUARD_TYPE -> {
                        if (instr.targetBlock in 0..bId) targets.add(instr.targetBlock)
                        if (instr.falseBlock in 0..bId) targets.add(instr.falseBlock)
                    }
                    DynamoOpcode.SWITCH_TABLE -> {
                        if (instr.targetBlock in 0..bId) targets.add(instr.targetBlock)
                        for (target in instr.switchTargets) {
                            if (target in 0..bId) targets.add(target)
                        }
                    }
                    else -> Unit
                }
            }
        }
        if (targets.isEmpty()) return emptySet()
        targets.removeAll { target ->
            fn.blocks[target].instructions.firstOrNull()?.opcode == DynamoOpcode.CATCH_EXCEPTION
        }
        return targets
    }

    private fun emitLoopBackEdgeCheck(counterSlot: Int, hooksSlot: Int) {
        emitIinc(counterSlot, 1)
        emitIload(counterSlot)
        emitIconst(0xFF)
        emitOp(0x7E) // iand
        val skipLbl = newLabel()
        emitIfne(skipLbl)
        if (hooksSlot >= 0) {
            emitAload(hooksSlot)
        } else {
            emitLdcClass(ownerInternalName)
            emitInvokeStatic(
                JvmDynamoRuntimeSupport.INTERNAL_NAME,
                "resolveHooks",
                "(Ljava/lang/Class;)Lcom/nexustools/jitdynamo/spi/DynamoRuntimeHooks;"
            )
        }
        emitInvokeInterface(HOOKS_INTERNAL, "onLoopBackEdge", "()V")
        mark(skipLbl)
    }

    private fun functionNeedsHooks(
        fn: DynamoFunctionDecl,
        moduleContext: ModuleCompileContext,
        alwaysThisRegs: Set<Int>
    ): Boolean {
        for (region in fn.tryRegions) {
            val isPureFinally = region.finallyBlock >= 0 &&
                region.catchBlock == region.finallyBlock &&
                !blockHasCatchInstruction(fn, region.finallyBlock)
            if (!isPureFinally) {
                val nativeThrowable = region.catchTypeFqn?.let {
                    resolveKnownThrowableInternalName(it, moduleContext)
                }
                if (nativeThrowable == null) {
                    return true
                }
            }
        }

        val reachable = computeReachableBlocks(fn)
        val hasCapturesSlot = fn.captureNames.isNotEmpty()
        val pool = fn.constantPool

        for (bId in fn.blocks.indices) {
            if (!reachable[bId]) continue
            val block = fn.blocks[bId]
            val blockThisRegs = HashSet(alwaysThisRegs)
            for (instr in block.instructions) {
                when (instr.opcode) {
                    DynamoOpcode.STR_CONCAT_N,
                    DynamoOpcode.NEW_OBJECT,
                    DynamoOpcode.CONSTRUCT,
                    DynamoOpcode.DELETE_PROP,
                    DynamoOpcode.DELETE_INDEX,
                    DynamoOpcode.CALL_DYNAMIC,
                    DynamoOpcode.MAKE_CLOSURE,
                    DynamoOpcode.ALLOC_CELL,
                    DynamoOpcode.LOAD_CELL,
                    DynamoOpcode.STORE_CELL,
                    DynamoOpcode.DEFINE_ENV,
                    DynamoOpcode.THROW,
                    DynamoOpcode.AWAIT,
                    DynamoOpcode.HOST_SYSCALL -> return true

                    DynamoOpcode.NEW_ARRAY -> {
                        val dstType = effectiveLocalType(fn.registerTypes[instr.dst], moduleContext)
                        if (dstType !is DynamoType.ArrayOf || primitiveArrayTypeCode(dstType.elementType) == null) {
                            return true
                        }
                    }

                    DynamoOpcode.GET_INDEX, DynamoOpcode.SET_INDEX -> {
                        val arrType = effectiveLocalType(fn.registerTypes[instr.srcA], moduleContext)
                        if (arrType !is DynamoType.ArrayOf) return true
                    }

                    DynamoOpcode.DYN_CAST -> {
                        val targetType = instr.typeArg ?: fn.registerTypes[instr.dst]
                        if (resolveKnownRefInternalName(targetType, moduleContext) == null) return true
                    }

                    DynamoOpcode.GUARD_TYPE -> {
                        val targetType = instr.typeArg
                        val resolved = if (targetType != null) {
                            resolveKnownRefInternalName(targetType, moduleContext)
                                ?: (targetType as? DynamoType.Nullable)?.let {
                                    resolveKnownRefInternalName(it.inner, moduleContext)
                                }
                        } else null
                        if (resolved == null) return true
                    }

                    DynamoOpcode.NEW_INSTANCE -> {
                        val className = pool.symbols[instr.symbolIndex]
                        if (resolveConstructor(className, instr.argRegs.size, moduleContext) == null) return true
                    }

                    DynamoOpcode.GET_FIELD -> {
                        val fieldName = pool.symbols[instr.symbolIndex]
                        if (resolveGetFieldAccess(fn, instr, fieldName, moduleContext, blockThisRegs) == null) return true
                    }

                    DynamoOpcode.SET_FIELD -> {
                        val fieldName = pool.symbols[instr.symbolIndex]
                        if (resolveSetFieldAccess(fn, instr, fieldName, moduleContext, blockThisRegs) == null) return true
                    }

                    DynamoOpcode.GET_STATIC, DynamoOpcode.SET_STATIC -> {
                        val sym = pool.symbols[instr.symbolIndex]
                        if (resolveStaticMember(sym, moduleContext) == null) return true
                    }

                    DynamoOpcode.CALL_DIRECT -> {
                        val fnName = pool.symbols[instr.symbolIndex]
                        if (resolveDirectStaticBinding(fnName, moduleContext) == null) return true
                    }

                    DynamoOpcode.CALL_VIRTUAL -> {
                        val methodName = pool.symbols[instr.symbolIndex]
                        val isThisReg = !isStatic && instr.srcA in blockThisRegs
                        if (resolveVirtualMethod(
                                fn.registerTypes[instr.srcA],
                                methodName,
                                instr.argRegs.size,
                                moduleContext,
                                isKnownThis = isThisReg
                            ) == null
                        ) {
                            return true
                        }
                    }

                    DynamoOpcode.LOAD_ENV, DynamoOpcode.STORE_ENV -> {
                        val name = pool.symbols[instr.symbolIndex]
                        val capIdx = fn.captureNames.indexOf(name)
                        if (capIdx < 0 || !hasCapturesSlot) {
                            return true
                        }
                        if (fn.captureIsByRef.getOrNull(capIdx) == true) {
                            return true
                        }
                    }

                    DynamoOpcode.BRANCH_IF_TRUE, DynamoOpcode.BRANCH_IF_FALSE -> {
                        val condType = effectiveLocalType(fn.registerTypes[instr.srcA], moduleContext)
                        if (!condType.isPrimitiveNumeric()) {
                            return true
                        }
                    }

                    DynamoOpcode.SELECT_I32, DynamoOpcode.SELECT_I64, DynamoOpcode.SELECT_F64 -> {
                        val condType = effectiveLocalType(fn.registerTypes[instr.srcC], moduleContext)
                        if (!condType.isPrimitiveNumeric()) {
                            return true
                        }
                    }

                    else -> Unit
                }
                updateThisRegsForInstruction(instr, blockThisRegs)
            }
        }
        return false
    }

    private inline fun emitLoadConditionAsInt(
        condReg: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadHooks: () -> Unit
    ) {
        val condType = effectiveRegTypes[condReg]
        when (condType) {
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32 -> loadRegSlot(regSlots[condReg], condType)
            DynamoType.I64 -> {
                loadRegSlot(regSlots[condReg], condType)
                emitLconst(0L)
                emitOp(0x94) // lcmp
            }
            DynamoType.F32 -> {
                loadRegSlot(regSlots[condReg], condType)
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "isF32Truthy", "(F)Z")
            }
            DynamoType.F64 -> {
                loadRegSlot(regSlots[condReg], condType)
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "isF64Truthy", "(D)Z")
            }
            else -> {
                loadHooks()
                loadRegSlot(regSlots[condReg], condType)
                emitConvert(condType, DynamoType.Dynamic)
                emitInvokeInterface(HOOKS_INTERNAL, "isTruthy", "(Ljava/lang/Object;)Z")
            }
        }
    }

    private inline fun emitSelect(
        instr: DynamoInstruction,
        resultType: DynamoType,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadHooks: () -> Unit,
        loadVal: (Int) -> Unit,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        emitLoadConditionAsInt(instr.srcC, regSlots, effectiveRegTypes, loadHooks)
        val falseLbl = newLabel()
        val endLbl = newLabel()
        emitIfeq(falseLbl)
        loadVal(instr.srcA)
        emitGoto(endLbl)
        mark(falseLbl)
        loadVal(instr.srcB)
        mark(endLbl)
        storeFromType(instr.dst, resultType)
    }

    private inline fun emitMathUnary(
        ownerInternal: String,
        methodName: String,
        instr: DynamoInstruction,
        loadAsF64: (Int) -> Unit,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        loadAsF64(instr.srcA)
        emitInvokeStatic(ownerInternal, methodName, "(D)D")
        storeFromType(instr.dst, DynamoType.F64)
    }

    private inline fun emitMathBinary(
        ownerInternal: String,
        methodName: String,
        instr: DynamoInstruction,
        loadAsF64: (Int) -> Unit,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        loadAsF64(instr.srcA)
        loadAsF64(instr.srcB)
        emitInvokeStatic(ownerInternal, methodName, "(DD)D")
        storeFromType(instr.dst, DynamoType.F64)
    }

    private fun primitiveArrayTypeCode(elemType: DynamoType): Int? = when (elemType) {
        DynamoType.Bool -> 4
        DynamoType.F32 -> 6
        DynamoType.F64 -> 7
        DynamoType.I8, DynamoType.U8 -> 8
        DynamoType.I16 -> 9
        DynamoType.I32 -> 10
        DynamoType.I64 -> 11
        else -> null
    }

    private fun primitiveArrayStoreOpcode(elemType: DynamoType): Int = when (elemType) {
        DynamoType.F64 -> 0x52 // dastore
        DynamoType.I32 -> 0x4F // iastore
        DynamoType.I64 -> 0x50 // lastore
        DynamoType.F32 -> 0x51 // fastore
        DynamoType.I8, DynamoType.U8, DynamoType.Bool -> 0x54 // bastore
        DynamoType.I16 -> 0x56 // sastore
        else -> 0x53 // aastore
    }

    private inline fun emitTypedArrayLoadOp(
        elemType: DynamoType,
        dst: Int,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        when (elemType) {
            DynamoType.F64 -> { emitOp(0x31); storeFromType(dst, DynamoType.F64) }
            DynamoType.I32 -> { emitOp(0x2E); storeFromType(dst, DynamoType.I32) }
            DynamoType.I64 -> { emitOp(0x2F); storeFromType(dst, DynamoType.I64) }
            DynamoType.F32 -> { emitOp(0x30); storeFromType(dst, DynamoType.F32) }
            DynamoType.I8 -> { emitOp(0x33); storeFromType(dst, DynamoType.I8) }
            DynamoType.U8 -> { emitOp(0x33); emitIconst(0xFF); emitOp(0x7E); storeFromType(dst, DynamoType.U8) }
            DynamoType.I16 -> { emitOp(0x35); storeFromType(dst, DynamoType.I16) }
            DynamoType.Bool -> { emitOp(0x33); storeFromType(dst, DynamoType.Bool) }
            else -> { emitOp(0x32); storeFromType(dst, elemType) }
        }
    }

    private fun functionUsesArenaSlot(fn: DynamoFunctionDecl, effectiveRegTypes: Array<DynamoType>): Boolean {
        for (b in fn.blocks) {
            for (ins in b.instructions) {
                when (ins.opcode) {
                    DynamoOpcode.MEM_LOAD_F64,
                    DynamoOpcode.MEM_STORE_F64,
                    DynamoOpcode.MEM_LOAD_I32,
                    DynamoOpcode.MEM_STORE_I32,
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
                    DynamoOpcode.MEM_FILL,
                    DynamoOpcode.MEM_LEN -> {
                        val baseType = if (ins.srcA >= 0) effectiveRegTypes[ins.srcA] else null
                        if (baseType == null || baseType.isIntegerLike() || baseType == DynamoType.Dynamic) {
                            return true
                        }
                    }
                    DynamoOpcode.MEM_COPY -> {
                        if (ins.argRegs.isEmpty()) return true
                        val dstType = if (ins.srcA >= 0) effectiveRegTypes[ins.srcA] else null
                        val srcType = if (ins.srcB >= 0) effectiveRegTypes[ins.srcB] else null
                        if (dstType == null || dstType.isIntegerLike() || dstType == DynamoType.Dynamic ||
                            srcType == null || srcType.isIntegerLike() || srcType == DynamoType.Dynamic
                        ) {
                            return true
                        }
                    }
                    else -> Unit
                }
            }
        }
        return false
    }

    private inline fun emitArenaByteOffset(
        offsetReg: Int,
        immLong: Long,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit
    ) {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        val effectiveScale = if (scale > 0) scale else 1
        if (effectiveScale == 1 && effectiveRegTypes[offsetReg] == DynamoType.I32) {
            loadAsI32(offsetReg)
        } else {
            loadAsI64(offsetReg)
            if (effectiveScale > 1) {
                emitLconst(effectiveScale.toLong())
                emitOp(0x69) // lmul
            }
            emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "checkedOffset", "(J)I")
        }
    }

    private inline fun emitArrayIndexFromOffset(
        offsetReg: Int,
        immLong: Long,
        elemBytes: Int,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit
    ) {
        val scale = DynamoMemoryFlags.byteScale(immLong)
        if ((scale == 0 || scale == elemBytes) && effectiveRegTypes[offsetReg] == DynamoType.I32) {
            loadAsI32(offsetReg)
        } else if (scale == 0 || scale == elemBytes) {
            loadAsI64(offsetReg)
            emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "checkedOffset", "(J)I")
        } else if (scale == 1 && effectiveRegTypes[offsetReg] == DynamoType.I32) {
            loadAsI32(offsetReg)
            emitIconst(elemBytes)
            emitOp(0x6C) // idiv
        } else {
            loadAsI64(offsetReg)
            if (scale > 1) {
                emitLconst(scale.toLong())
                emitOp(0x69) // lmul
            }
            emitLconst(elemBytes.toLong())
            emitOp(0x6D) // ldiv
            emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "checkedOffset", "(J)I")
        }
    }

    private inline fun emitCheckedArenaIntArg(
        reg: Int,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit
    ) {
        if (effectiveRegTypes[reg] == DynamoType.I32) {
            loadAsI32(reg)
        } else {
            loadAsI64(reg)
            emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "checkedOffset", "(J)I")
        }
    }

    private fun emitRequireArena(arenaSlot: Int) {
        if (arenaSlot >= 0) {
            emitAload(arenaSlot)
        } else {
            emitAconstNull()
        }
        emitInvokeStatic(
            JvmDynamoRuntimeSupport.INTERNAL_NAME,
            "requireArena",
            "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;)Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;"
        )
    }

    private fun isDirectArenaType(type: DynamoType): Boolean =
        type is DynamoType.Ref && JvmTypeDescriptor.toInternalName(type.fqn) == ARENA_INTERNAL

    private inline fun emitMemLoad(
        instr: DynamoInstruction,
        elemType: DynamoType,
        elemBytes: Int,
        arenaMethod: String,
        arenaDesc: String,
        bytesHelper: String,
        bytesDesc: String,
        dynHelper: String,
        dynDesc: String,
        arrayLoadOp: Int,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit,
        loadBoxed: (Int) -> Unit,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        val baseType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        when {
            baseType == null -> {
                emitRequireArena(arenaSlot)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                emitInvokeVirtual(ARENA_INTERNAL, arenaMethod, arenaDesc)
                storeFromType(instr.dst, elemType)
            }
            isDirectArenaType(baseType) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                emitInvokeVirtual(ARENA_INTERNAL, arenaMethod, arenaDesc)
                storeFromType(instr.dst, elemType)
            }
            baseType is DynamoType.ArrayOf && baseType.elementType == elemType -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArrayIndexFromOffset(instr.srcB, instr.immLong, elemBytes, effectiveRegTypes, loadAsI32, loadAsI64)
                emitOp(arrayLoadOp)
                storeFromType(instr.dst, elemType)
            }
            baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, bytesHelper, bytesDesc)
                storeFromType(instr.dst, elemType)
            }
            else -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                loadBoxed(instr.srcA)
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, dynHelper, dynDesc)
                storeFromType(instr.dst, elemType)
            }
        }
    }

    private inline fun emitMemStore(
        instr: DynamoInstruction,
        elemType: DynamoType,
        elemBytes: Int,
        arenaMethod: String,
        arenaDesc: String,
        bytesHelper: String,
        bytesDesc: String,
        dynHelper: String,
        dynDesc: String,
        arrayStoreOp: Int,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit,
        loadBoxed: (Int) -> Unit,
        loadVal: (Int) -> Unit
    ) {
        val baseType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        when {
            baseType == null -> {
                emitRequireArena(arenaSlot)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                loadVal(instr.srcC)
                emitInvokeVirtual(ARENA_INTERNAL, arenaMethod, arenaDesc)
            }
            isDirectArenaType(baseType) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                loadVal(instr.srcC)
                emitInvokeVirtual(ARENA_INTERNAL, arenaMethod, arenaDesc)
            }
            baseType is DynamoType.ArrayOf && baseType.elementType == elemType -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArrayIndexFromOffset(instr.srcB, instr.immLong, elemBytes, effectiveRegTypes, loadAsI32, loadAsI64)
                loadVal(instr.srcC)
                emitOp(arrayStoreOp)
            }
            baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                loadVal(instr.srcC)
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, bytesHelper, bytesDesc)
            }
            else -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                loadBoxed(instr.srcA)
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                loadVal(instr.srcC)
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, dynHelper, dynDesc)
            }
        }
    }

    private inline fun emitMemLoadU8(
        instr: DynamoInstruction,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit,
        loadBoxed: (Int) -> Unit,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        val baseType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        when {
            baseType == null -> {
                emitRequireArena(arenaSlot)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                emitInvokeVirtual(ARENA_INTERNAL, "readU8", "(I)I")
                storeFromType(instr.dst, DynamoType.I32)
            }
            isDirectArenaType(baseType) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                emitInvokeVirtual(ARENA_INTERNAL, "readU8", "(I)I")
                storeFromType(instr.dst, DynamoType.I32)
            }
            baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                emitOp(0x33) // baload
                emitIconst(0xFF)
                emitOp(0x7E) // iand
                storeFromType(instr.dst, DynamoType.I32)
            }
            else -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                loadBoxed(instr.srcA)
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memLoadU8",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJ)I"
                )
                storeFromType(instr.dst, DynamoType.I32)
            }
        }
    }

    private inline fun emitMemStoreU8(
        instr: DynamoInstruction,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit,
        loadBoxed: (Int) -> Unit
    ) {
        val baseType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        when {
            baseType == null -> {
                emitRequireArena(arenaSlot)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                loadAsI32(instr.srcC)
                emitInvokeVirtual(ARENA_INTERNAL, "writeU8", "(II)V")
            }
            isDirectArenaType(baseType) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                loadAsI32(instr.srcC)
                emitInvokeVirtual(ARENA_INTERNAL, "writeU8", "(II)V")
            }
            baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitArenaByteOffset(instr.srcB, instr.immLong, effectiveRegTypes, loadAsI32, loadAsI64)
                loadAsI32(instr.srcC)
                emitOp(0x54) // bastore
            }
            else -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                loadBoxed(instr.srcA)
                loadAsI64(instr.srcB)
                emitLconst(instr.immLong)
                loadAsI32(instr.srcC)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memStoreU8",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJI)V"
                )
            }
        }
    }

    private inline fun emitMemCopy(
        instr: DynamoInstruction,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit,
        loadBoxed: (Int) -> Unit
    ) {
        if (instr.argRegs.isEmpty()) {
            emitRequireArena(arenaSlot)
            emitCheckedArenaIntArg(instr.srcA, effectiveRegTypes, loadAsI32, loadAsI64)
            emitCheckedArenaIntArg(instr.srcB, effectiveRegTypes, loadAsI32, loadAsI64)
            emitCheckedArenaIntArg(instr.srcC, effectiveRegTypes, loadAsI32, loadAsI64)
            emitInvokeVirtual(ARENA_INTERNAL, "copyRange", "(III)V")
            return
        }
        val dstType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        val srcType = if (instr.srcB >= 0) effectiveRegTypes[instr.srcB] else null
        val isDstBytes = dstType is DynamoType.ArrayOf && (dstType.elementType == DynamoType.I8 || dstType.elementType == DynamoType.U8)
        val isSrcBytes = srcType is DynamoType.ArrayOf && (srcType.elementType == DynamoType.I8 || srcType.elementType == DynamoType.U8)
        if (isDstBytes && isSrcBytes) {
            loadRegSlot(regSlots[instr.srcA], dstType!!)
            emitCheckedArenaIntArg(instr.argRegs[0], effectiveRegTypes, loadAsI32, loadAsI64)
            loadRegSlot(regSlots[instr.srcB], srcType!!)
            emitCheckedArenaIntArg(instr.argRegs[1], effectiveRegTypes, loadAsI32, loadAsI64)
            emitCheckedArenaIntArg(instr.srcC, effectiveRegTypes, loadAsI32, loadAsI64)
            emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "copyBytesRange", "([BI[BII)V")
            return
        }
        if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
        if (instr.srcA >= 0) loadBoxed(instr.srcA) else emitAconstNull()
        loadAsI64(instr.argRegs[0])
        if (instr.srcB >= 0) loadBoxed(instr.srcB) else emitAconstNull()
        loadAsI64(instr.argRegs[1])
        loadAsI64(instr.srcC)
        emitInvokeStatic(
            JvmDynamoRuntimeSupport.INTERNAL_NAME,
            "memCopy",
            "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JLjava/lang/Object;JJ)V"
        )
    }

    private fun emitMemFill(
        instr: DynamoInstruction,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadAsI32: (Int) -> Unit,
        loadAsI64: (Int) -> Unit,
        loadBoxed: (Int) -> Unit
    ) {
        val baseType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        fun pushFillByte() {
            if (instr.argRegs.isNotEmpty()) {
                loadAsI32(instr.argRegs[0])
                emitOp(0x91) // i2b
            } else {
                emitIconst(((instr.immLong ushr 8) and 0xFFL).toByte().toInt())
            }
        }
        when {
            baseType == null -> {
                emitRequireArena(arenaSlot)
                emitCheckedArenaIntArg(instr.srcB, effectiveRegTypes, loadAsI32, loadAsI64)
                emitCheckedArenaIntArg(instr.srcC, effectiveRegTypes, loadAsI32, loadAsI64)
                pushFillByte()
                emitInvokeVirtual(ARENA_INTERNAL, "fillBytes", "(IIB)V")
            }
            isDirectArenaType(baseType) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitCheckedArenaIntArg(instr.srcB, effectiveRegTypes, loadAsI32, loadAsI64)
                emitCheckedArenaIntArg(instr.srcC, effectiveRegTypes, loadAsI32, loadAsI64)
                pushFillByte()
                emitInvokeVirtual(ARENA_INTERNAL, "fillBytes", "(IIB)V")
            }
            baseType is DynamoType.ArrayOf && (baseType.elementType == DynamoType.I8 || baseType.elementType == DynamoType.U8) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitCheckedArenaIntArg(instr.srcB, effectiveRegTypes, loadAsI32, loadAsI64)
                emitCheckedArenaIntArg(instr.srcC, effectiveRegTypes, loadAsI32, loadAsI64)
                pushFillByte()
                emitInvokeStatic(JvmDynamoRuntimeSupport.INTERNAL_NAME, "fillBytesRange", "([BIIB)V")
            }
            else -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                loadBoxed(instr.srcA)
                loadAsI64(instr.srcB)
                loadAsI64(instr.srcC)
                pushFillByte()
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memFill",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;JJB)V"
                )
            }
        }
    }

    private inline fun emitMemLen(
        instr: DynamoInstruction,
        arenaSlot: Int,
        regSlots: IntArray,
        effectiveRegTypes: Array<DynamoType>,
        loadBoxed: (Int) -> Unit,
        storeFromType: (Int, DynamoType) -> Unit
    ) {
        val baseType = if (instr.srcA >= 0) effectiveRegTypes[instr.srcA] else null
        val scale = DynamoMemoryFlags.byteScale(instr.immLong)
        when {
            baseType == null -> {
                emitRequireArena(arenaSlot)
                emitInvokeVirtual(ARENA_INTERNAL, "getByteLength", "()I")
                if (scale > 1) {
                    emitIconst(scale)
                    emitOp(0x6C) // idiv
                }
                storeFromType(instr.dst, DynamoType.I32)
            }
            isDirectArenaType(baseType) -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitInvokeVirtual(ARENA_INTERNAL, "getByteLength", "()I")
                if (scale > 1) {
                    emitIconst(scale)
                    emitOp(0x6C) // idiv
                }
                storeFromType(instr.dst, DynamoType.I32)
            }
            baseType is DynamoType.ArrayOf -> {
                loadRegSlot(regSlots[instr.srcA], baseType)
                emitOp(0xBE) // arraylength
                val elemBytes = when (baseType.elementType) {
                    DynamoType.F64, DynamoType.I64 -> 8
                    DynamoType.I32, DynamoType.F32 -> 4
                    DynamoType.I16 -> 2
                    else -> 1
                }
                if (scale == elemBytes) {
                    storeFromType(instr.dst, DynamoType.I32)
                } else {
                    emitOp(0x85) // i2l
                    if (elemBytes > 1) {
                        emitLconst(elemBytes.toLong())
                        emitOp(0x69) // lmul
                    }
                    if (scale > 1) {
                        emitLconst(scale.toLong())
                        emitOp(0x6D) // ldiv
                    }
                    storeFromType(instr.dst, DynamoType.I64)
                }
            }
            else -> {
                if (arenaSlot >= 0) emitAload(arenaSlot) else emitAconstNull()
                loadBoxed(instr.srcA)
                emitLconst(instr.immLong)
                emitInvokeStatic(
                    JvmDynamoRuntimeSupport.INTERNAL_NAME,
                    "memLen",
                    "(Lcom/nexustools/jitdynamo/spi/DynamoLinearArena;Ljava/lang/Object;J)J"
                )
                storeFromType(instr.dst, DynamoType.I64)
            }
        }
    }

    private fun sanitizeCallSiteName(raw: String, fallback: String): String {
        val cleaned = buildString {
            for (ch in raw) {
                if (ch != '.' && ch != ';' && ch != '[' && ch != '/' && ch != '<' && ch != '>') {
                    append(ch)
                } else {
                    append('_')
                }
            }
        }
        return cleaned.ifEmpty { fallback }
    }

    private fun invertBranchOpcode(opcode: Int): Int = when (opcode) {
        0x99 -> 0x9A
        0x9A -> 0x99
        0x9B -> 0x9C
        0x9C -> 0x9B
        0x9D -> 0x9E
        0x9E -> 0x9D
        0x9F -> 0xA0
        0xA0 -> 0x9F
        0xA1 -> 0xA2
        0xA2 -> 0xA1
        0xA3 -> 0xA4
        0xA4 -> 0xA3
        0xA5 -> 0xA6
        0xA6 -> 0xA5
        0xC6 -> 0xC7
        0xC7 -> 0xC6
        else -> error("Unsupported conditional branch opcode 0x${opcode.toString(16)} in $ownerInternalName.$methodName")
    }

    private fun layoutAndPatchCode(origCode: ByteArray): Pair<ByteArray, List<LineNumberEntry>> {
        for (p in patches) {
            require(p.label.isBound) { "Unbound branch label in $ownerInternalName.$methodName" }
        }

        if (origCode.size <= Short.MAX_VALUE) {
            for (p in patches) {
                val delta = p.label.pc - p.opcodePc
                if (p.isWide) {
                    origCode[p.patchPos] = ((delta ushr 24) and 0xFF).toByte()
                    origCode[p.patchPos + 1] = ((delta ushr 16) and 0xFF).toByte()
                    origCode[p.patchPos + 2] = ((delta ushr 8) and 0xFF).toByte()
                    origCode[p.patchPos + 3] = (delta and 0xFF).toByte()
                } else {
                    require(delta in Short.MIN_VALUE..Short.MAX_VALUE) {
                        "Branch offset $delta out of 16-bit range in $ownerInternalName.$methodName"
                    }
                    origCode[p.patchPos] = ((delta ushr 8) and 0xFF).toByte()
                    origCode[p.patchPos + 1] = (delta and 0xFF).toByte()
                }
            }
            return origCode to lineNumbers
        }

        for (item in cfItems) {
            if (item is JumpItem) {
                item.widened = false
            }
        }
        val origLabelPcs = IntArray(boundLabels.size) { boundLabels[it].pc }
        val origToNewPc = IntArray(origCode.size + 1)
        var finalNewSize = origCode.size

        while (true) {
            var changed = false
            var cursorOrig = 0
            var cursorNew = 0

            for (item in cfItems) {
                for (p in cursorOrig until item.origOpcodePc) {
                    origToNewPc[p] = cursorNew++
                }
                origToNewPc[item.origOpcodePc] = cursorNew
                item.newOpcodePc = cursorNew
                val newLen = when (item) {
                    is JumpItem -> {
                        if (!item.widened) {
                            3
                        } else if (item.opcode == 0xA7) {
                            5
                        } else {
                            8
                        }
                    }
                    is TableSwitchItem -> {
                        val pad = (4 - ((cursorNew + 1) % 4)) % 4
                        item.newPad = pad
                        1 + pad + 12 + item.caseLabels.size * 4
                    }
                    is LookupSwitchItem -> {
                        val pad = (4 - ((cursorNew + 1) % 4)) % 4
                        item.newPad = pad
                        1 + pad + 8 + item.sortedPairs.size * 8
                    }
                }
                cursorNew += newLen
                cursorOrig = item.origEnd
            }

            for (p in cursorOrig..origCode.size) {
                origToNewPc[p] = cursorNew + (p - cursorOrig)
            }
            finalNewSize = cursorNew + (origCode.size - cursorOrig)

            for (i in boundLabels.indices) {
                boundLabels[i].pc = origToNewPc[origLabelPcs[i]]
            }

            for (item in cfItems) {
                if (item is JumpItem && !item.widened) {
                    val delta = item.target.pc - item.newOpcodePc
                    if (delta < Short.MIN_VALUE || delta > Short.MAX_VALUE) {
                        item.widened = true
                        changed = true
                    }
                }
            }

            if (!changed) break
        }

        if (finalNewSize >= 65535) {
            throw JvmMethodCodeTooLargeException(
                "Method $ownerInternalName.$methodName$methodDescriptor bytecode size $finalNewSize exceeds JVMS 64KB limit"
            )
        }

        val outBytes = ByteArray(finalNewSize)
        var cursorOrig = 0
        var outPos = 0

        fun writeByte(v: Int) {
            outBytes[outPos++] = (v and 0xFF).toByte()
        }

        fun writeS2(v: Int) {
            outBytes[outPos++] = ((v ushr 8) and 0xFF).toByte()
            outBytes[outPos++] = (v and 0xFF).toByte()
        }

        fun writeS4(v: Int) {
            outBytes[outPos++] = ((v ushr 24) and 0xFF).toByte()
            outBytes[outPos++] = ((v ushr 16) and 0xFF).toByte()
            outBytes[outPos++] = ((v ushr 8) and 0xFF).toByte()
            outBytes[outPos++] = (v and 0xFF).toByte()
        }

        for (item in cfItems) {
            val litLen = item.origOpcodePc - cursorOrig
            if (litLen > 0) {
                origCode.copyInto(outBytes, destinationOffset = outPos, startIndex = cursorOrig, endIndex = item.origOpcodePc)
                outPos += litLen
            }
            when (item) {
                is JumpItem -> {
                    if (!item.widened) {
                        val delta = item.target.pc - item.newOpcodePc
                        require(delta in Short.MIN_VALUE..Short.MAX_VALUE) {
                            "Branch offset $delta out of 16-bit range in $ownerInternalName.$methodName"
                        }
                        writeByte(item.opcode)
                        writeS2(delta)
                    } else if (item.opcode == 0xA7) {
                        val delta = item.target.pc - item.newOpcodePc
                        writeByte(0xC8) // goto_w
                        writeS4(delta)
                    } else {
                        writeByte(invertBranchOpcode(item.opcode))
                        writeS2(8) // skip the 5-byte goto_w
                        val gotoOpcodePc = item.newOpcodePc + 3
                        val delta = item.target.pc - gotoOpcodePc
                        writeByte(0xC8) // goto_w
                        writeS4(delta)
                    }
                }
                is TableSwitchItem -> {
                    writeByte(0xAA)
                    repeat(item.newPad) { writeByte(0) }
                    writeS4(item.defaultLabel.pc - item.newOpcodePc)
                    writeS4(item.low)
                    writeS4(item.high)
                    for (lbl in item.caseLabels) {
                        writeS4(lbl.pc - item.newOpcodePc)
                    }
                }
                is LookupSwitchItem -> {
                    writeByte(0xAB)
                    repeat(item.newPad) { writeByte(0) }
                    writeS4(item.defaultLabel.pc - item.newOpcodePc)
                    writeS4(item.sortedPairs.size)
                    for ((key, lbl) in item.sortedPairs) {
                        writeS4(key)
                        writeS4(lbl.pc - item.newOpcodePc)
                    }
                }
            }
            cursorOrig = item.origEnd
        }

        val tailLen = origCode.size - cursorOrig
        if (tailLen > 0) {
            origCode.copyInto(outBytes, destinationOffset = outPos, startIndex = cursorOrig, endIndex = origCode.size)
            outPos += tailLen
        }
        check(outPos == finalNewSize) { "Emitted code size mismatch ($outPos != $finalNewSize) in $ownerInternalName.$methodName" }

        val resolvedLines = lineNumbers.map { ln ->
            val mappedPc = if (ln.pc in origToNewPc.indices) origToNewPc[ln.pc] else ln.pc
            LineNumberEntry(mappedPc, ln.line)
        }
        return outBytes to resolvedLines
    }

    fun buildCodeAttributeBytes(): ByteArray {
        val (codeBytes, resolvedLineNumbers) = layoutAndPatchCode(code.toByteArray())

        val exceptionRanges = exceptions.map { ex ->
            require(ex.startLabel.isBound && ex.endLabel.isBound && ex.handlerLabel.isBound) {
                "Unbound exception label in $ownerInternalName.$methodName"
            }
            JvmStackMapFrameGenerator.ExceptionRange(
                startPc = ex.startLabel.pc,
                endPc = ex.endLabel.pc,
                handlerPc = ex.handlerLabel.pc,
                catchClassInternalName = ex.catchClassInternalName
            )
        }

        val stackMapGen = JvmStackMapFrameGenerator(
            ownerInternalName = ownerInternalName,
            methodName = methodName,
            methodDescriptor = methodDescriptor,
            isStatic = isStatic,
            constantPool = constantPool,
            moduleSuperResolver = moduleSuperResolver,
            parentClassLoader = parentClassLoader
        )
        val analysis = stackMapGen.analyze(codeBytes, exceptionRanges, declaredMinLocals)
        val stackMapBytes = analysis.encodeStackMapTable(constantPool)

        val subAttrs = ArrayList<Pair<Int, ByteArray>>()
        if (resolvedLineNumbers.isNotEmpty()) {
            val lntBaos = ByteArrayOutputStream()
            val lntOut = DataOutputStream(lntBaos)
            lntOut.writeShort(resolvedLineNumbers.size)
            for (ln in resolvedLineNumbers) {
                lntOut.writeShort(ln.pc)
                lntOut.writeShort(ln.line)
            }
            lntOut.flush()
            subAttrs.add(constantPool.addUtf8("LineNumberTable") to lntBaos.toByteArray())
        }
        if (stackMapBytes.isNotEmpty()) {
            subAttrs.add(constantPool.addUtf8("StackMapTable") to stackMapBytes)
        }

        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        out.writeShort(analysis.maxStack)
        out.writeShort(analysis.maxLocals)
        out.writeInt(codeBytes.size)
        out.write(codeBytes)

        out.writeShort(exceptionRanges.size)
        for (ex in exceptionRanges) {
            out.writeShort(ex.startPc)
            out.writeShort(ex.endPc)
            out.writeShort(ex.handlerPc)
            val catchIdx = if (ex.catchClassInternalName != null) constantPool.addClass(ex.catchClassInternalName) else 0
            out.writeShort(catchIdx)
        }

        out.writeShort(subAttrs.size)
        for ((nameIdx, attrBytes) in subAttrs) {
            out.writeShort(nameIdx)
            out.writeInt(attrBytes.size)
            out.write(attrBytes)
        }
        out.flush()
        return baos.toByteArray()
    }

    private fun writeU2(v: Int) {
        code.write((v ushr 8) and 0xFF)
        code.write(v and 0xFF)
    }

    private fun writeU4(v: Int) {
        code.write((v ushr 24) and 0xFF)
        code.write((v ushr 16) and 0xFF)
        code.write((v ushr 8) and 0xFF)
        code.write(v and 0xFF)
    }

    companion object {
        private const val HOOKS_INTERNAL = "com/nexustools/jitdynamo/spi/DynamoRuntimeHooks"
        private const val ARENA_INTERNAL = "com/nexustools/jitdynamo/spi/DynamoLinearArena"
        private val FLOAT_BINARY_OPCODES = setOf(
            DynamoOpcode.DYN_ADD,
            DynamoOpcode.DYN_SUB,
            DynamoOpcode.DYN_MUL,
            DynamoOpcode.DYN_DIV,
            DynamoOpcode.DYN_MOD,
            DynamoOpcode.DYN_POW
        )
    }
}
