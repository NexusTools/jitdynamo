package com.nexustools.jitdynamo.jvm

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val jvmWideBranchAndLimitSuite = jestSuite("JvmWideBranchAndLimitTest") {
    fun readS4(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    it("testWideForwardAndBackwardBranchesAndSwitchRealignmentPassVerificationAndExecute") {
        val internalName = "com/example/WideBranchAndSwitchHolder"
        val cp = JvmConstantPoolBuilder()
        val emitter = JvmMethodCodeEmitter(
            ownerInternalName = internalName,
            methodName = "dispatch",
            methodDescriptor = "(I)I",
            isStatic = true,
            constantPool = cp
        )
        emitter.ensureMinLocals(2)

        val farMode1 = emitter.newLabel()
        val setNullLbl = emitter.newLabel()
        val checkNullLbl = emitter.newLabel()
        val farMode3Null = emitter.newLabel()
        val afterSwitch1 = emitter.newLabel()
        val afterSwitch2 = emitter.newLabel()
        val sw10 = emitter.newLabel()
        val sw11 = emitter.newLabel()
        val lk20 = emitter.newLabel()
        val lk30 = emitter.newLabel()
        val backCondTarget = emitter.newLabel()
        val backCondSecondReturn = emitter.newLabel()
        val backGotoTarget = emitter.newLabel()
        val backGotoContinue = emitter.newLabel()
        val farMode5Fwd = emitter.newLabel()
        val farMode6Fwd = emitter.newLabel()
        val tryStart = emitter.newLabel()
        val tryEnd = emitter.newLabel()
        val catchHandler = emitter.newLabel()

        // slot 1 = visited (0 initially)
        emitter.recordLine(10)
        emitter.emitIconst(0)
        emitter.emitIstore(1)

        // 1. Forward if_icmpeq (0x9F) > 37KB -> widens to if_icmpne +8; goto_w
        emitter.emitIload(0)
        emitter.emitIconst(1)
        emitter.emitJump(0x9F, farMode1)

        // 2. Forward ifnull (0xC6) > 37KB -> widens to ifnonnull +8; goto_w
        emitter.emitIload(0)
        emitter.emitIconst(3)
        emitter.emitJump(0x9F, setNullLbl)
        emitter.emitLdcString("non-null")
        emitter.emitGoto(checkNullLbl)
        emitter.mark(setNullLbl)
        emitter.emitAconstNull()
        emitter.mark(checkNullLbl)
        emitter.emitIfnull(farMode3Null)

        // 3. tableswitch placed AFTER widened branches so alignment padding must be recalculated
        emitter.recordLine(20)
        emitter.emitIload(0)
        emitter.emitTableSwitch(afterSwitch1, 10, 11, listOf(sw10, sw11))
        emitter.mark(afterSwitch1)

        // 4. Another forward >37KB branch followed by lookupswitch to exercise cascading realignment
        emitter.emitIload(0)
        emitter.emitIconst(999)
        emitter.emitJump(0x9F, farMode1)
        emitter.emitIload(0)
        emitter.emitLookupSwitch(afterSwitch2, listOf(20 to lk20, 30 to lk30))
        emitter.mark(afterSwitch2)

        // 5. Mode 5: forward goto (>37KB) across sled -> backward if_icmpeq (-37KB) -> visited=1 -> 777
        emitter.mark(backCondTarget)
        emitter.emitIload(1)
        emitter.emitIfne(backCondSecondReturn)
        emitter.emitIload(0)
        emitter.emitIconst(5)
        emitter.emitJump(0xA0, backGotoTarget)
        emitter.emitIconst(1)
        emitter.emitIstore(1)
        emitter.emitGoto(farMode5Fwd)

        // 6. Mode 6: forward goto (>37KB) across sled -> backward goto (-37KB) -> visited=1 -> 888
        emitter.mark(backGotoTarget)
        emitter.emitIload(1)
        emitter.emitIfeq(backGotoContinue)
        emitter.emitIconst(888)
        emitter.emitOp(0xAC)
        emitter.mark(backGotoContinue)
        emitter.emitIload(0)
        emitter.emitIconst(6)
        emitter.emitJump(0xA0, tryStart)
        emitter.emitIconst(1)
        emitter.emitIstore(1)
        emitter.emitGoto(farMode6Fwd)

        // Sled > 32KB (keeps total method safely under 65535 bytes) wrapped in try/catch
        emitter.mark(tryStart)
        emitter.recordLine(30)
        repeat(37_000) { emitter.emitNop() }
        emitter.mark(tryEnd)
        emitter.emitIconst(42)
        emitter.emitOp(0xAC)

        emitter.mark(farMode1)
        emitter.emitIconst(111)
        emitter.emitOp(0xAC)

        emitter.mark(farMode3Null)
        emitter.emitIconst(333)
        emitter.emitOp(0xAC)

        emitter.mark(sw10)
        emitter.emitIconst(1010)
        emitter.emitOp(0xAC)

        emitter.mark(sw11)
        emitter.emitIconst(1111)
        emitter.emitOp(0xAC)

        emitter.mark(lk20)
        emitter.emitIconst(2020)
        emitter.emitOp(0xAC)

        emitter.mark(lk30)
        emitter.emitIconst(3030)
        emitter.emitOp(0xAC)

        emitter.mark(farMode5Fwd)
        emitter.emitIload(0)
        emitter.emitIconst(5)
        emitter.emitJump(0x9F, backCondTarget)
        emitter.emitIconst(-5)
        emitter.emitOp(0xAC)

        emitter.mark(farMode6Fwd)
        emitter.emitGoto(backGotoTarget)

        emitter.mark(backCondSecondReturn)
        emitter.emitIconst(777)
        emitter.emitOp(0xAC)

        emitter.mark(catchHandler)
        emitter.emitOp(0x57)
        emitter.emitIconst(-1)
        emitter.emitOp(0xAC)

        emitter.addTryCatch(tryStart, tryEnd, catchHandler, "java/lang/RuntimeException")

        val codeAttr = emitter.buildCodeAttributeBytes()
        val codeLen = readS4(codeAttr, 4)
        expect(codeLen in 37_000 until 65535).toBe(true)
        val rawCode = codeAttr.copyOfRange(8, 8 + codeLen)
        expect(rawCode.any { it == 0xC8.toByte() }).toBe(true)

        val writer = JvmClassFileWriter()
        val classBytes = writer.assembleClassFile(
            constantPool = cp,
            accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_SUPER,
            thisInternalName = internalName,
            superInternalName = "java/lang/Object",
            interfaces = emptyList(),
            fields = emptyList(),
            methods = listOf(
                JvmClassFileWriter.MethodSpec(
                    accessFlags = JvmClassFileWriter.ACC_PUBLIC or JvmClassFileWriter.ACC_STATIC,
                    name = "dispatch",
                    descriptor = "(I)I",
                    codeAttributeBytes = codeAttr
                )
            ),
            sourceFile = "WideBranchTest.kt"
        )

        DynamoClassLoader().use { loader ->
            val loaded = loader.defineAll(mapOf("com.example.WideBranchAndSwitchHolder" to classBytes))
            val cls = loaded.getValue("com.example.WideBranchAndSwitchHolder")
            val method = cls.getMethod("dispatch", Int::class.javaPrimitiveType)

            expect(method.invoke(null, 1)).toBe(111)
            expect(method.invoke(null, 3)).toBe(333)
            expect(method.invoke(null, 5)).toBe(777)
            expect(method.invoke(null, 6)).toBe(888)
            expect(method.invoke(null, 10)).toBe(1010)
            expect(method.invoke(null, 11)).toBe(1111)
            expect(method.invoke(null, 20)).toBe(2020)
            expect(method.invoke(null, 30)).toBe(3030)
            expect(method.invoke(null, 99)).toBe(42)
        }
    }

    it("testMethodExceeding65534BytesThrowsJvmMethodCodeTooLargeException") {
        // 1. Direct > 65535 bytecode size
        val cp1 = JvmConstantPoolBuilder()
        val emitter1 = JvmMethodCodeEmitter(
            ownerInternalName = "com/example/TooLargeDirect",
            methodName = "huge",
            methodDescriptor = "()V",
            isStatic = true,
            constantPool = cp1
        )
        repeat(65_540) { emitter1.emitNop() }
        emitter1.emitOp(0xB1)
        expect {
            emitter1.buildCodeAttributeBytes()
        }.toThrow(JvmMethodCodeTooLargeException::class)

        // 2. Method slightly under 65535 initially that crosses 65535 only after branch widening (+5 bytes)
        val cp2 = JvmConstantPoolBuilder()
        val emitter2 = JvmMethodCodeEmitter(
            ownerInternalName = "com/example/TooLargeAfterWiden",
            methodName = "hugeAfterWiden",
            methodDescriptor = "(I)V",
            isStatic = true,
            constantPool = cp2
        )
        val farEnd = emitter2.newLabel()
        emitter2.emitIload(0)
        emitter2.emitIfeq(farEnd) // 3 bytes initially -> 8 bytes after widening (+5)
        repeat(65_528) { emitter2.emitNop() }
        emitter2.mark(farEnd)
        emitter2.emitOp(0xB1) // orig size = 1 + 3 + 65528 + 1 = 65533 (< 65535); widened = 65538 (>= 65535)
        expect {
            emitter2.buildCodeAttributeBytes()
        }.toThrow(JvmMethodCodeTooLargeException::class)
    }
}
