package com.nexustools.jitdynamo.jvm

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Computes JVMS v55 `StackMapTable` frames, `max_stack`, and `max_locals` via
 * abstract bytecode dataflow analysis so emitted methods pass strict `-Xverify:all`.
 */
internal class JvmStackMapFrameGenerator @JvmOverloads constructor(
    private val ownerInternalName: String,
    private val methodName: String,
    private val methodDescriptor: String,
    private val isStatic: Boolean,
    private val constantPool: JvmConstantPoolBuilder,
    private val moduleSuperResolver: ((String) -> String?)? = null,
    private val parentClassLoader: ClassLoader? = null
) {
    sealed class VerificationType {
        abstract val tag: Int
        abstract val slots: Int

        data object Top : VerificationType() {
            override val tag: Int = 0
            override val slots: Int = 1
        }

        data object Integer : VerificationType() {
            override val tag: Int = 1
            override val slots: Int = 1
        }

        data object Float : VerificationType() {
            override val tag: Int = 2
            override val slots: Int = 1
        }

        data object Double : VerificationType() {
            override val tag: Int = 3
            override val slots: Int = 2
        }

        data object Long : VerificationType() {
            override val tag: Int = 4
            override val slots: Int = 2
        }

        data object Null : VerificationType() {
            override val tag: Int = 5
            override val slots: Int = 1
        }

        data object UninitializedThis : VerificationType() {
            override val tag: Int = 6
            override val slots: Int = 1
        }

        data class Object(val internalName: String) : VerificationType() {
            override val tag: Int = 7
            override val slots: Int = 1
        }

        data class Uninitialized(val newPc: Int) : VerificationType() {
            override val tag: Int = 8
            override val slots: Int = 1
        }
    }

    data class ExceptionRange(
        val startPc: Int,
        val endPc: Int,
        val handlerPc: Int,
        val catchClassInternalName: String?
    )

    data class StackMapEntry(
        val pc: Int,
        val locals: List<VerificationType>,
        val stack: List<VerificationType>
    )

    data class AnalysisResult(
        val maxStack: Int,
        val maxLocals: Int,
        val frames: List<StackMapEntry>
    ) {
        fun encodeStackMapTable(constantPool: JvmConstantPoolBuilder): ByteArray {
            if (frames.isEmpty()) return ByteArray(0)
            val baos = ByteArrayOutputStream()
            val out = DataOutputStream(baos)
            out.writeShort(frames.size)
            var prevOffset = -1
            var prevLocals = initialFrameLocals
            for (frame in frames) {
                val offsetDelta = if (prevOffset < 0) frame.pc else frame.pc - prevOffset - 1
                require(offsetDelta >= 0) { "Invalid StackMapTable offset order at pc=${frame.pc}, prev=$prevOffset" }
                writeFrame(out, offsetDelta, prevLocals, frame.locals, frame.stack, constantPool)
                prevOffset = frame.pc
                prevLocals = frame.locals
            }
            out.flush()
            return baos.toByteArray()
        }

        internal var initialFrameLocals: List<VerificationType> = emptyList()
    }

    private class AbstractFrame(
        val locals: MutableList<VerificationType>,
        val stack: MutableList<VerificationType>
    ) {
        fun copy(): AbstractFrame = AbstractFrame(ArrayList(locals), ArrayList(stack))

        fun push(type: VerificationType) {
            stack.add(type)
        }

        fun pop(): VerificationType {
            check(stack.isNotEmpty()) { "Operand stack underflow during StackMap verification" }
            return stack.removeAt(stack.lastIndex)
        }

        fun popSlots(count: Int) {
            var remaining = count
            while (remaining > 0) {
                val top = pop()
                remaining -= top.slots
                check(remaining >= 0) { "Category-2 stack misalignment during popSlots" }
            }
        }

        fun getLocal(slot: Int): VerificationType = locals.getOrElse(slot) { VerificationType.Top }

        fun setLocal(slot: Int, type: VerificationType) {
            val needed = slot + type.slots
            while (locals.size < needed) {
                locals.add(VerificationType.Top)
            }
            if (slot > 0) {
                val prev = locals[slot - 1]
                if (prev == VerificationType.Long || prev == VerificationType.Double) {
                    locals[slot - 1] = VerificationType.Top
                }
            }
            if (type.slots == 2) {
                if (slot + 2 < locals.size) {
                    val next = locals[slot + 1]
                    if (next == VerificationType.Long || next == VerificationType.Double) {
                        locals[slot + 2] = VerificationType.Top
                    }
                }
                locals[slot] = type
                locals[slot + 1] = VerificationType.Top
            } else {
                val existing = locals[slot]
                if (existing == VerificationType.Long || existing == VerificationType.Double) {
                    if (slot + 1 < locals.size) {
                        locals[slot + 1] = VerificationType.Top
                    }
                }
                locals[slot] = type
            }
        }

        fun replaceUninitialized(target: VerificationType, replacement: VerificationType.Object) {
            for (i in locals.indices) {
                if (locals[i] == target) locals[i] = replacement
            }
            for (i in stack.indices) {
                if (stack[i] == target) stack[i] = replacement
            }
        }

        fun stackSlotCount(): Int = stack.sumOf { it.slots }

        fun toJvmLocals(): List<VerificationType> {
            var lastNonTop = -1
            var i = 0
            while (i < locals.size) {
                val t = locals[i]
                if (t != VerificationType.Top) {
                    lastNonTop = i
                }
                i += t.slots
            }
            if (lastNonTop < 0) return emptyList()
            val out = ArrayList<VerificationType>()
            var s = 0
            while (s <= lastNonTop) {
                val t = locals[s]
                out.add(t)
                s += t.slots
            }
            return out
        }
    }

    fun analyze(
        code: ByteArray,
        exceptionHandlers: List<ExceptionRange>,
        declaredMinLocals: Int = 0
    ): AnalysisResult {
        val initialFrame = buildInitialFrame()
        val initialJvmLocals = initialFrame.toJvmLocals()
        var maxLocals = maxOf(declaredMinLocals, initialFrame.locals.size)
        var maxStack = 0

        if (code.isEmpty()) {
            return AnalysisResult(0, maxLocals, emptyList()).also {
                it.initialFrameLocals = initialJvmLocals
            }
        }

        val frameTargets = collectFrameTargets(code, exceptionHandlers)
        val newClassByPc = HashMap<Int, String>()
        val inFrames = HashMap<Int, AbstractFrame>()
        inFrames[0] = initialFrame

        val worklist = ArrayDeque<Int>()
        val inWorklist = HashSet<Int>()
        fun enqueue(pc: Int) {
            if (inWorklist.add(pc)) {
                worklist.addLast(pc)
            }
        }
        enqueue(0)

        fun mergeInto(targetPc: Int, candidate: AbstractFrame) {
            val existing = inFrames[targetPc]
            if (existing == null) {
                inFrames[targetPc] = candidate.copy()
                enqueue(targetPc)
            } else {
                if (mergeFrameInPlace(existing, candidate)) {
                    enqueue(targetPc)
                }
            }
        }

        while (worklist.isNotEmpty()) {
            val startPc = worklist.removeFirst()
            inWorklist.remove(startPc)
            val frame = inFrames.getValue(startPc).copy()
            var pc = startPc

            while (pc < code.size) {
                if (pc != startPc && pc in frameTargets) {
                    mergeInto(pc, frame)
                    break
                }

                maxStack = maxOf(maxStack, frame.stackSlotCount())
                maxLocals = maxOf(maxLocals, frame.locals.size)

                // Propagate current frame locals to every covering exception handler
                for (handler in exceptionHandlers) {
                    if (pc in handler.startPc until handler.endPc) {
                        val catchInternal = handler.catchClassInternalName ?: JvmTypeDescriptor.THROWABLE_INTERNAL
                        val exFrame = AbstractFrame(
                            locals = ArrayList(frame.locals),
                            stack = mutableListOf(VerificationType.Object(catchInternal))
                        )
                        maxStack = maxOf(maxStack, 1)
                        mergeInto(handler.handlerPc, exFrame)
                    }
                }

                val op = code[pc].toInt() and 0xFF
                val nextPc = stepInstruction(pc, op, code, frame, newClassByPc, ::mergeInto) { writtenSlot, width ->
                    maxLocals = maxOf(maxLocals, writtenSlot + width)
                }
                maxStack = maxOf(maxStack, frame.stackSlotCount())

                if (nextPc < 0) {
                    break
                }
                pc = nextPc
            }
        }

        val sortedTargets = frameTargets.filter { it > 0 && it in inFrames }.sorted()
        val entries = sortedTargets.map { targetPc ->
            val f = inFrames.getValue(targetPc)
            StackMapEntry(
                pc = targetPc,
                locals = f.toJvmLocals(),
                stack = ArrayList(f.stack)
            )
        }

        return AnalysisResult(
            maxStack = maxStack,
            maxLocals = maxLocals,
            frames = entries
        ).also {
            it.initialFrameLocals = initialJvmLocals
        }
    }

    private fun buildInitialFrame(): AbstractFrame {
        val locals = ArrayList<VerificationType>()
        if (!isStatic) {
            if (methodName == "<init>") {
                locals.add(VerificationType.UninitializedThis)
            } else {
                locals.add(VerificationType.Object(ownerInternalName))
            }
        }
        val (paramDescs, _) = JvmTypeDescriptor.parseMethodDescriptor(methodDescriptor)
        for (desc in paramDescs) {
            val vt = descriptorToVerificationType(desc)
            locals.add(vt)
            if (vt.slots == 2) {
                locals.add(VerificationType.Top)
            }
        }
        return AbstractFrame(locals, ArrayList())
    }

    private fun collectFrameTargets(code: ByteArray, exceptionHandlers: List<ExceptionRange>): Set<Int> {
        val targets = HashSet<Int>()
        for (h in exceptionHandlers) {
            targets.add(h.handlerPc)
        }
        var pc = 0
        while (pc < code.size) {
            val op = code[pc].toInt() and 0xFF
            when (op) {
                in 0x99..0xA7, 0xC6, 0xC7 -> { // if*, goto
                    targets.add(pc + readS2(code, pc + 1))
                }
                0xC8 -> { // goto_w
                    targets.add(pc + readS4(code, pc + 1))
                }
                0xAA -> { // tableswitch
                    val pad = (4 - ((pc + 1) % 4)) % 4
                    val base = pc + 1 + pad
                    targets.add(pc + readS4(code, base))
                    val low = readS4(code, base + 4)
                    val high = readS4(code, base + 8)
                    val count = high - low + 1
                    for (i in 0 until count) {
                        targets.add(pc + readS4(code, base + 12 + i * 4))
                    }
                }
                0xAB -> { // lookupswitch
                    val pad = (4 - ((pc + 1) % 4)) % 4
                    val base = pc + 1 + pad
                    targets.add(pc + readS4(code, base))
                    val npairs = readS4(code, base + 4)
                    for (i in 0 until npairs) {
                        targets.add(pc + readS4(code, base + 8 + i * 8 + 4))
                    }
                }
            }
            pc += instructionLength(code, pc)
        }
        return targets
    }

    private fun stepInstruction(
        pc: Int,
        op: Int,
        code: ByteArray,
        frame: AbstractFrame,
        newClassByPc: MutableMap<Int, String>,
        mergeInto: (Int, AbstractFrame) -> Unit,
        recordLocalWrite: (Int, Int) -> Unit
    ): Int {
        val len = instructionLength(code, pc)
        when (op) {
            0x00 -> Unit // nop
            0x01 -> frame.push(VerificationType.Null) // aconst_null
            in 0x02..0x08 -> frame.push(VerificationType.Integer) // iconst_*
            0x09, 0x0A -> frame.push(VerificationType.Long) // lconst_*
            in 0x0B..0x0D -> frame.push(VerificationType.Float) // fconst_*
            0x0E, 0x0F -> frame.push(VerificationType.Double) // dconst_*
            0x10, 0x11 -> frame.push(VerificationType.Integer) // bipush, sipush
            0x12 -> frame.push(constantPoolEntryType(readU1(code, pc + 1))) // ldc
            0x13 -> frame.push(constantPoolEntryType(readU2(code, pc + 1))) // ldc_w
            0x14 -> frame.push(constantPoolEntryType(readU2(code, pc + 1))) // ldc2_w

            0x15 -> frame.push(VerificationType.Integer) // iload
            0x16 -> frame.push(VerificationType.Long) // lload
            0x17 -> frame.push(VerificationType.Float) // fload
            0x18 -> frame.push(VerificationType.Double) // dload
            0x19 -> frame.push(frame.getLocal(readU1(code, pc + 1))) // aload

            in 0x1A..0x1D -> frame.push(VerificationType.Integer) // iload_0..3
            in 0x1E..0x21 -> frame.push(VerificationType.Long) // lload_0..3
            in 0x22..0x25 -> frame.push(VerificationType.Float) // fload_0..3
            in 0x26..0x29 -> frame.push(VerificationType.Double) // dload_0..3
            in 0x2A..0x2D -> frame.push(frame.getLocal(op - 0x2A)) // aload_0..3

            0x2E, 0x33, 0x34, 0x35 -> { // iaload, baload, caload, saload
                frame.pop(); frame.pop(); frame.push(VerificationType.Integer)
            }
            0x2F -> { frame.pop(); frame.pop(); frame.push(VerificationType.Long) } // laload
            0x30 -> { frame.pop(); frame.pop(); frame.push(VerificationType.Float) } // faload
            0x31 -> { frame.pop(); frame.pop(); frame.push(VerificationType.Double) } // daload
            0x32 -> { // aaload
                frame.pop()
                val arrType = frame.pop()
                val elemType = when (arrType) {
                    is VerificationType.Object -> {
                        val desc = arrType.internalName
                        if (desc.startsWith("[")) descriptorToVerificationType(desc.substring(1))
                        else VerificationType.Object(JvmTypeDescriptor.OBJECT_INTERNAL)
                    }
                    VerificationType.Null -> VerificationType.Null
                    else -> VerificationType.Object(JvmTypeDescriptor.OBJECT_INTERNAL)
                }
                frame.push(elemType)
            }

            0x36 -> { val s = readU1(code, pc + 1); frame.pop(); frame.setLocal(s, VerificationType.Integer); recordLocalWrite(s, 1) }
            0x37 -> { val s = readU1(code, pc + 1); frame.pop(); frame.setLocal(s, VerificationType.Long); recordLocalWrite(s, 2) }
            0x38 -> { val s = readU1(code, pc + 1); frame.pop(); frame.setLocal(s, VerificationType.Float); recordLocalWrite(s, 1) }
            0x39 -> { val s = readU1(code, pc + 1); frame.pop(); frame.setLocal(s, VerificationType.Double); recordLocalWrite(s, 2) }
            0x3A -> { val s = readU1(code, pc + 1); val t = frame.pop(); frame.setLocal(s, t); recordLocalWrite(s, 1) }

            in 0x3B..0x3E -> { val s = op - 0x3B; frame.pop(); frame.setLocal(s, VerificationType.Integer); recordLocalWrite(s, 1) }
            in 0x3F..0x42 -> { val s = op - 0x3F; frame.pop(); frame.setLocal(s, VerificationType.Long); recordLocalWrite(s, 2) }
            in 0x43..0x46 -> { val s = op - 0x43; frame.pop(); frame.setLocal(s, VerificationType.Float); recordLocalWrite(s, 1) }
            in 0x47..0x4A -> { val s = op - 0x47; frame.pop(); frame.setLocal(s, VerificationType.Double); recordLocalWrite(s, 2) }
            in 0x4B..0x4E -> { val s = op - 0x4B; val t = frame.pop(); frame.setLocal(s, t); recordLocalWrite(s, 1) }

            in 0x4F..0x56 -> { frame.pop(); frame.pop(); frame.pop() } // *astore

            0x57 -> frame.pop() // pop
            0x58 -> frame.popSlots(2) // pop2
            0x59 -> { val t = frame.pop(); frame.push(t); frame.push(t) } // dup
            0x5A -> { // dup_x1
                val v1 = frame.pop(); val v2 = frame.pop()
                frame.push(v1); frame.push(v2); frame.push(v1)
            }
            0x5B -> { // dup_x2
                val v1 = frame.pop(); val v2 = frame.pop()
                if (v2.slots == 2) {
                    frame.push(v1); frame.push(v2); frame.push(v1)
                } else {
                    val v3 = frame.pop()
                    frame.push(v1); frame.push(v3); frame.push(v2); frame.push(v1)
                }
            }
            0x5C -> { // dup2
                val v1 = frame.pop()
                if (v1.slots == 2) {
                    frame.push(v1); frame.push(v1)
                } else {
                    val v2 = frame.pop()
                    frame.push(v2); frame.push(v1); frame.push(v2); frame.push(v1)
                }
            }
            0x5D -> { // dup2_x1
                val v1 = frame.pop()
                if (v1.slots == 2) {
                    val v2 = frame.pop()
                    frame.push(v1); frame.push(v2); frame.push(v1)
                } else {
                    val v2 = frame.pop(); val v3 = frame.pop()
                    frame.push(v2); frame.push(v1); frame.push(v3); frame.push(v2); frame.push(v1)
                }
            }
            0x5E -> { // dup2_x2
                val v1 = frame.pop()
                if (v1.slots == 2) {
                    val v2 = frame.pop()
                    if (v2.slots == 2) {
                        frame.push(v1); frame.push(v2); frame.push(v1)
                    } else {
                        val v3 = frame.pop()
                        frame.push(v1); frame.push(v3); frame.push(v2); frame.push(v1)
                    }
                } else {
                    val v2 = frame.pop(); val v3 = frame.pop()
                    if (v3.slots == 2) {
                        frame.push(v2); frame.push(v1); frame.push(v3); frame.push(v2); frame.push(v1)
                    } else {
                        val v4 = frame.pop()
                        frame.push(v2); frame.push(v1); frame.push(v4); frame.push(v3); frame.push(v2); frame.push(v1)
                    }
                }
            }
            0x5F -> { // swap
                val v1 = frame.pop(); val v2 = frame.pop()
                frame.push(v1); frame.push(v2)
            }

            // Arithmetic / bitwise
            0x60, 0x64, 0x68, 0x6C, 0x70, 0x78, 0x7A, 0x7C, 0x7E, 0x80, 0x82 -> {
                frame.pop(); frame.pop(); frame.push(VerificationType.Integer)
            }
            0x61, 0x65, 0x69, 0x6D, 0x71, 0x79, 0x7B, 0x7D, 0x7F, 0x81, 0x83 -> {
                frame.pop(); frame.pop(); frame.push(VerificationType.Long)
            }
            0x62, 0x66, 0x6A, 0x6E, 0x72 -> { frame.pop(); frame.pop(); frame.push(VerificationType.Float) }
            0x63, 0x67, 0x6B, 0x6F, 0x73 -> { frame.pop(); frame.pop(); frame.push(VerificationType.Double) }
            0x74 -> { frame.pop(); frame.push(VerificationType.Integer) } // ineg
            0x75 -> { frame.pop(); frame.push(VerificationType.Long) } // lneg
            0x76 -> { frame.pop(); frame.push(VerificationType.Float) } // fneg
            0x77 -> { frame.pop(); frame.push(VerificationType.Double) } // dneg
            0x84 -> Unit // iinc

            // Conversions
            0x85 -> { frame.pop(); frame.push(VerificationType.Long) } // i2l
            0x86 -> { frame.pop(); frame.push(VerificationType.Float) } // i2f
            0x87 -> { frame.pop(); frame.push(VerificationType.Double) } // i2d
            0x88 -> { frame.pop(); frame.push(VerificationType.Integer) } // l2i
            0x89 -> { frame.pop(); frame.push(VerificationType.Float) } // l2f
            0x8A -> { frame.pop(); frame.push(VerificationType.Double) } // l2d
            0x8B -> { frame.pop(); frame.push(VerificationType.Integer) } // f2i
            0x8C -> { frame.pop(); frame.push(VerificationType.Long) } // f2l
            0x8D -> { frame.pop(); frame.push(VerificationType.Double) } // f2d
            0x8E -> { frame.pop(); frame.push(VerificationType.Integer) } // d2i
            0x8F -> { frame.pop(); frame.push(VerificationType.Long) } // d2l
            0x90 -> { frame.pop(); frame.push(VerificationType.Float) } // d2f
            0x91, 0x92, 0x93 -> { frame.pop(); frame.push(VerificationType.Integer) } // i2b, i2c, i2s

            0x94, 0x95, 0x96, 0x97, 0x98 -> { frame.pop(); frame.pop(); frame.push(VerificationType.Integer) } // lcmp, fcmp*, dcmp*

            in 0x99..0x9E, 0xC6, 0xC7 -> { // ifeq..ifle, ifnull, ifnonnull
                frame.pop()
                mergeInto(pc + readS2(code, pc + 1), frame)
            }
            in 0x9F..0xA6 -> { // if_icmp*, if_acmp*
                frame.pop(); frame.pop()
                mergeInto(pc + readS2(code, pc + 1), frame)
            }
            0xA7 -> { // goto
                mergeInto(pc + readS2(code, pc + 1), frame)
                return -1
            }
            0xC8 -> { // goto_w
                mergeInto(pc + readS4(code, pc + 1), frame)
                return -1
            }
            0xAA -> { // tableswitch
                frame.pop()
                val pad = (4 - ((pc + 1) % 4)) % 4
                val base = pc + 1 + pad
                mergeInto(pc + readS4(code, base), frame)
                val low = readS4(code, base + 4)
                val high = readS4(code, base + 8)
                val count = high - low + 1
                for (i in 0 until count) {
                    mergeInto(pc + readS4(code, base + 12 + i * 4), frame)
                }
                return -1
            }
            0xAB -> { // lookupswitch
                frame.pop()
                val pad = (4 - ((pc + 1) % 4)) % 4
                val base = pc + 1 + pad
                mergeInto(pc + readS4(code, base), frame)
                val npairs = readS4(code, base + 4)
                for (i in 0 until npairs) {
                    mergeInto(pc + readS4(code, base + 8 + i * 8 + 4), frame)
                }
                return -1
            }
            in 0xAC..0xB1, 0xBF -> { // *return, athrow
                if (op != 0xB1) frame.pop()
                return -1
            }
            0xB2 -> { // getstatic
                val (_, _, desc) = constantPool.resolveMemberInfo(readU2(code, pc + 1))
                    ?: error("Missing Fieldref at cp=${readU2(code, pc + 1)}")
                frame.push(descriptorToVerificationType(desc))
            }
            0xB3 -> { // putstatic
                frame.pop()
            }
            0xB4 -> { // getfield
                val (_, _, desc) = constantPool.resolveMemberInfo(readU2(code, pc + 1))
                    ?: error("Missing Fieldref at cp=${readU2(code, pc + 1)}")
                frame.pop()
                frame.push(descriptorToVerificationType(desc))
            }
            0xB5 -> { // putfield
                frame.pop()
                frame.pop()
            }
            0xB6, 0xB7, 0xB8, 0xB9 -> { // invokevirtual, invokespecial, invokestatic, invokeinterface
                val (owner, mName, desc) = constantPool.resolveMemberInfo(readU2(code, pc + 1))
                    ?: error("Missing Methodref at cp=${readU2(code, pc + 1)}")
                val (params, ret) = JvmTypeDescriptor.parseMethodDescriptor(desc)
                for (i in params.indices.reversed()) {
                    frame.pop()
                }
                if (op != 0xB8) { // non-static pops receiver
                    val receiver = frame.pop()
                    if (op == 0xB7 && mName == "<init>") {
                        when (receiver) {
                            VerificationType.UninitializedThis -> {
                                frame.replaceUninitialized(VerificationType.UninitializedThis, VerificationType.Object(ownerInternalName))
                            }
                            is VerificationType.Uninitialized -> {
                                val cls = newClassByPc[receiver.newPc] ?: owner
                                frame.replaceUninitialized(receiver, VerificationType.Object(cls))
                            }
                            else -> Unit
                        }
                    }
                }
                if (ret != "V") {
                    frame.push(descriptorToVerificationType(ret))
                }
            }
            0xBA -> { // invokedynamic
                val (_, desc) = constantPool.resolveInvokeDynamicInfo(readU2(code, pc + 1))
                    ?: error("Missing InvokeDynamic at cp=${readU2(code, pc + 1)}")
                val (params, ret) = JvmTypeDescriptor.parseMethodDescriptor(desc)
                for (i in params.indices.reversed()) {
                    frame.pop()
                }
                if (ret != "V") {
                    frame.push(descriptorToVerificationType(ret))
                }
            }
            0xBB -> { // new
                val cls = constantPool.resolveClassInternalName(readU2(code, pc + 1))
                    ?: error("Missing Class at cp=${readU2(code, pc + 1)}")
                newClassByPc[pc] = cls
                frame.push(VerificationType.Uninitialized(pc))
            }
            0xBC -> { // newarray
                frame.pop()
                val atype = readU1(code, pc + 1)
                val arrInternal = when (atype) {
                    4 -> "[Z"
                    5 -> "[C"
                    6 -> "[F"
                    7 -> "[D"
                    8 -> "[B"
                    9 -> "[S"
                    10 -> "[I"
                    11 -> "[J"
                    else -> "[Ljava/lang/Object;"
                }
                frame.push(VerificationType.Object(arrInternal))
            }
            0xBD -> { // anewarray
                frame.pop()
                val elem = constantPool.resolveClassInternalName(readU2(code, pc + 1))
                    ?: JvmTypeDescriptor.OBJECT_INTERNAL
                val arrInternal = if (elem.startsWith("[")) "[$elem" else "[L$elem;"
                frame.push(VerificationType.Object(arrInternal))
            }
            0xBE -> { frame.pop(); frame.push(VerificationType.Integer) } // arraylength
            0xC0 -> { // checkcast
                frame.pop()
                val cls = constantPool.resolveClassInternalName(readU2(code, pc + 1))
                    ?: JvmTypeDescriptor.OBJECT_INTERNAL
                frame.push(VerificationType.Object(cls))
            }
            0xC1 -> { frame.pop(); frame.push(VerificationType.Integer) } // instanceof
            0xC2, 0xC3 -> { frame.pop() } // monitorenter, monitorexit
            0xC4 -> { // wide
                val subOp = code[pc + 1].toInt() and 0xFF
                val slot = readU2(code, pc + 2)
                when (subOp) {
                    0x15 -> frame.push(VerificationType.Integer)
                    0x16 -> frame.push(VerificationType.Long)
                    0x17 -> frame.push(VerificationType.Float)
                    0x18 -> frame.push(VerificationType.Double)
                    0x19 -> frame.push(frame.getLocal(slot))
                    0x36 -> { frame.pop(); frame.setLocal(slot, VerificationType.Integer); recordLocalWrite(slot, 1) }
                    0x37 -> { frame.pop(); frame.setLocal(slot, VerificationType.Long); recordLocalWrite(slot, 2) }
                    0x38 -> { frame.pop(); frame.setLocal(slot, VerificationType.Float); recordLocalWrite(slot, 1) }
                    0x39 -> { frame.pop(); frame.setLocal(slot, VerificationType.Double); recordLocalWrite(slot, 2) }
                    0x3A -> { val t = frame.pop(); frame.setLocal(slot, t); recordLocalWrite(slot, 1) }
                    0x84 -> Unit // iinc
                }
            }
            else -> throw IllegalStateException("Unsupported JVM opcode 0x${op.toString(16)} at pc=$pc")
        }
        return pc + len
    }

    private fun constantPoolEntryType(cpIndex: Int): VerificationType =
        when (constantPool.entryAt(cpIndex)) {
            is JvmConstantPoolBuilder.Entry.Integer -> VerificationType.Integer
            is JvmConstantPoolBuilder.Entry.Float -> VerificationType.Float
            is JvmConstantPoolBuilder.Entry.Long -> VerificationType.Long
            is JvmConstantPoolBuilder.Entry.Double -> VerificationType.Double
            is JvmConstantPoolBuilder.Entry.StringRef -> VerificationType.Object(JvmTypeDescriptor.STRING_INTERNAL)
            is JvmConstantPoolBuilder.Entry.ClassRef -> VerificationType.Object("java/lang/Class")
            is JvmConstantPoolBuilder.Entry.MethodType -> VerificationType.Object("java/lang/invoke/MethodType")
            is JvmConstantPoolBuilder.Entry.MethodHandle -> VerificationType.Object("java/lang/invoke/MethodHandle")
            else -> VerificationType.Object(JvmTypeDescriptor.OBJECT_INTERNAL)
        }

    private fun mergeFrameInPlace(target: AbstractFrame, incoming: AbstractFrame): Boolean {
        var changed = false
        val maxSize = maxOf(target.locals.size, incoming.locals.size)
        while (target.locals.size < maxSize) {
            target.locals.add(VerificationType.Top)
            changed = true
        }
        for (i in 0 until maxSize) {
            val a = target.locals[i]
            val b = incoming.locals.getOrElse(i) { VerificationType.Top }
            val merged = mergeVerificationType(a, b)
            if (merged != a) {
                target.locals[i] = merged
                changed = true
            }
        }
        check(target.stack.size == incoming.stack.size) {
            "Stack depth mismatch at merge: ${target.stack.size} vs ${incoming.stack.size}"
        }
        for (i in target.stack.indices) {
            val a = target.stack[i]
            val b = incoming.stack[i]
            val merged = mergeVerificationType(a, b)
            if (merged != a) {
                target.stack[i] = merged
                changed = true
            }
        }
        return changed
    }

    private fun mergeVerificationType(a: VerificationType, b: VerificationType): VerificationType {
        if (a == b) return a
        if (a == VerificationType.Top || b == VerificationType.Top) return VerificationType.Top
        if (a == VerificationType.Null && (b is VerificationType.Object || b is VerificationType.Uninitialized || b == VerificationType.UninitializedThis)) {
            return b
        }
        if (b == VerificationType.Null && (a is VerificationType.Object || a is VerificationType.Uninitialized || a == VerificationType.UninitializedThis)) {
            return a
        }
        if (a is VerificationType.Object && b is VerificationType.Object) {
            return VerificationType.Object(commonSuperInternalName(a.internalName, b.internalName))
        }
        return VerificationType.Top
    }

    private fun commonSuperInternalName(a: String, b: String): String {
        if (a == b) return a
        if (a == JvmTypeDescriptor.OBJECT_INTERNAL || b == JvmTypeDescriptor.OBJECT_INTERNAL) {
            return JvmTypeDescriptor.OBJECT_INTERNAL
        }
        if (a.startsWith("[") || b.startsWith("[")) {
            return JvmTypeDescriptor.OBJECT_INTERNAL
        }
        if (moduleSuperResolver != null) {
            val ancestorsA = LinkedHashSet<String>()
            var curA: String? = a
            while (curA != null && ancestorsA.add(curA)) {
                if (curA == JvmTypeDescriptor.OBJECT_INTERNAL) break
                val next = moduleSuperResolver.invoke(curA)
                    ?: loadClassOrNull(curA)?.superclass?.name?.replace('.', '/')
                curA = next
            }
            ancestorsA.add(JvmTypeDescriptor.OBJECT_INTERNAL)
            var curB: String? = b
            val visitedB = HashSet<String>()
            while (curB != null && visitedB.add(curB)) {
                if (curB in ancestorsA) return curB
                if (curB == JvmTypeDescriptor.OBJECT_INTERNAL) break
                curB = moduleSuperResolver.invoke(curB)
                    ?: loadClassOrNull(curB)?.superclass?.name?.replace('.', '/')
            }
        }
        val clsA = loadClassOrNull(a) ?: return JvmTypeDescriptor.OBJECT_INTERNAL
        val clsB = loadClassOrNull(b) ?: return JvmTypeDescriptor.OBJECT_INTERNAL
        if (clsA.isInterface || clsB.isInterface) return JvmTypeDescriptor.OBJECT_INTERNAL
        if (clsA.isAssignableFrom(clsB)) return a
        if (clsB.isAssignableFrom(clsA)) return b
        var cur = clsA.superclass
        while (cur != null) {
            if (cur.isAssignableFrom(clsB)) {
                return cur.name.replace('.', '/')
            }
            cur = cur.superclass
        }
        return JvmTypeDescriptor.OBJECT_INTERNAL
    }

    private fun loadClassOrNull(internalName: String): Class<*>? {
        val binaryName = internalName.replace('/', '.')
        if (parentClassLoader != null) {
            try {
                return Class.forName(binaryName, false, parentClassLoader)
            } catch (_: ClassNotFoundException) {
                // Fall back to engine class loader.
            } catch (_: LinkageError) {
                // Fall back to engine class loader.
            }
        }
        return try {
            Class.forName(binaryName, false, JvmStackMapFrameGenerator::class.java.classLoader)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun descriptorToVerificationType(descriptor: String): VerificationType = when {
        descriptor == "Z" || descriptor == "B" || descriptor == "C" || descriptor == "S" || descriptor == "I" ->
            VerificationType.Integer
        descriptor == "F" -> VerificationType.Float
        descriptor == "J" -> VerificationType.Long
        descriptor == "D" -> VerificationType.Double
        descriptor.startsWith("[") -> VerificationType.Object(descriptor)
        descriptor.startsWith("L") && descriptor.endsWith(";") ->
            VerificationType.Object(descriptor.substring(1, descriptor.length - 1))
        else -> VerificationType.Object(JvmTypeDescriptor.OBJECT_INTERNAL)
    }

    private fun instructionLength(code: ByteArray, pc: Int): Int {
        val op = code[pc].toInt() and 0xFF
        return when (op) {
            0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19,
            0x36, 0x37, 0x38, 0x39, 0x3A, 0xA9, 0xBC -> 2

            0x11, 0x13, 0x14, 0x84,
            in 0x99..0xA8,
            in 0xB2..0xB8,
            0xBB, 0xBD, 0xC0, 0xC1, 0xC6, 0xC7 -> 3

            0xB9, 0xBA, 0xC8, 0xC9 -> 5

            0xC4 -> {
                val subOp = code[pc + 1].toInt() and 0xFF
                if (subOp == 0x84) 6 else 4
            }

            0xAA -> { // tableswitch
                val pad = (4 - ((pc + 1) % 4)) % 4
                val base = pc + 1 + pad
                val low = readS4(code, base + 4)
                val high = readS4(code, base + 8)
                1 + pad + 12 + (high - low + 1) * 4
            }

            0xAB -> { // lookupswitch
                val pad = (4 - ((pc + 1) % 4)) % 4
                val base = pc + 1 + pad
                val npairs = readS4(code, base + 4)
                1 + pad + 8 + npairs * 8
            }

            else -> 1
        }
    }

    private fun readU1(code: ByteArray, idx: Int): Int = code[idx].toInt() and 0xFF

    private fun readU2(code: ByteArray, idx: Int): Int =
        ((code[idx].toInt() and 0xFF) shl 8) or (code[idx + 1].toInt() and 0xFF)

    private fun readS2(code: ByteArray, idx: Int): Int = readU2(code, idx).toShort().toInt()

    private fun readS4(code: ByteArray, idx: Int): Int =
        ((code[idx].toInt() and 0xFF) shl 24) or
            ((code[idx + 1].toInt() and 0xFF) shl 16) or
            ((code[idx + 2].toInt() and 0xFF) shl 8) or
            (code[idx + 3].toInt() and 0xFF)

    companion object {
        private fun writeFrame(
            out: DataOutputStream,
            offsetDelta: Int,
            prevLocals: List<VerificationType>,
            curLocals: List<VerificationType>,
            curStack: List<VerificationType>,
            cp: JvmConstantPoolBuilder
        ) {
            if (curStack.isEmpty() && curLocals == prevLocals) {
                if (offsetDelta <= 63) {
                    out.writeByte(offsetDelta)
                } else {
                    out.writeByte(251)
                    out.writeShort(offsetDelta)
                }
                return
            }

            if (curStack.size == 1 && curLocals == prevLocals) {
                if (offsetDelta <= 63) {
                    out.writeByte(64 + offsetDelta)
                } else {
                    out.writeByte(247)
                    out.writeShort(offsetDelta)
                }
                writeVerificationType(out, curStack[0], cp)
                return
            }

            if (curStack.isEmpty() && curLocals.size < prevLocals.size) {
                val k = prevLocals.size - curLocals.size
                if (k in 1..3 && prevLocals.subList(0, curLocals.size) == curLocals) {
                    out.writeByte(251 - k)
                    out.writeShort(offsetDelta)
                    return
                }
            }

            if (curStack.isEmpty() && curLocals.size > prevLocals.size) {
                val k = curLocals.size - prevLocals.size
                if (k in 1..3 && curLocals.subList(0, prevLocals.size) == prevLocals) {
                    out.writeByte(251 + k)
                    out.writeShort(offsetDelta)
                    for (i in prevLocals.size until curLocals.size) {
                        writeVerificationType(out, curLocals[i], cp)
                    }
                    return
                }
            }

            out.writeByte(255)
            out.writeShort(offsetDelta)
            out.writeShort(curLocals.size)
            for (loc in curLocals) {
                writeVerificationType(out, loc, cp)
            }
            out.writeShort(curStack.size)
            for (st in curStack) {
                writeVerificationType(out, st, cp)
            }
        }

        private fun writeVerificationType(
            out: DataOutputStream,
            type: VerificationType,
            cp: JvmConstantPoolBuilder
        ) {
            out.writeByte(type.tag)
            when (type) {
                is VerificationType.Object -> out.writeShort(cp.addClass(type.internalName))
                is VerificationType.Uninitialized -> out.writeShort(type.newPc)
                else -> Unit
            }
        }
    }
}
