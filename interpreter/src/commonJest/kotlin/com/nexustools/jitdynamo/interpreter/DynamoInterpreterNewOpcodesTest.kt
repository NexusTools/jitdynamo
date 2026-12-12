package com.nexustools.jitdynamo.interpreter

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoIrVerifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoSourceSpan
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class CountingNewOpcodeHooks : DynamoDefaultRuntimeHooks() {
    var regexResolveCount = 0
    var templateResolveCount = 0
    var artifactResolveCount = 0

    override fun resolvePrecompiledRegex(descriptor: DynamoRegexDescriptor): Any {
        regexResolveCount++
        return "compiled_regex:${descriptor.pattern}/${descriptor.flags}"
    }

    override fun resolveFormatTemplate(descriptor: DynamoFormatTemplateDescriptor): Any {
        templateResolveCount++
        return "compiled_tmpl:${descriptor.kind}:${descriptor.rawPattern}"
    }

    override fun resolvePrecompiledArtifact(descriptor: DynamoPrecompiledArtifactDescriptor): Any {
        artifactResolveCount++
        return super.resolvePrecompiledArtifact(descriptor)
    }
}

@JestSuite
val dynamoInterpreterNewOpcodesTestSuite = jestSuite("DynamoInterpreterNewOpcodesTest") {
    val verifier = DynamoIrVerifier()

    it("executesConstBytesPrecompiledRegexFormatTemplateStrConcatNAndGuardType") {
        val hooks = CountingNewOpcodeHooks()
        val interpreter = DynamoInterpreter(hooks)
        expect(interpreter.optimizationLevel).toBe(DynamoOptimizationLevel.O3)

        // 1. CONST_BYTES returns a defensive ByteArray copy
        val bytesFn = DynamoIrBuilder("bytes_fn", returnType = DynamoType.Dynamic).apply {
            val rBytes = allocReg(DynamoType.ArrayOf(DynamoType.U8))
            constBytes(rBytes, byteArrayOf(10, 20, 30))
            ret(rBytes)
        }.build()
        verifier.verify(bytesFn)
        val b1 = interpreter.execute(bytesFn) as ByteArray
        expect(b1).toEqual(byteArrayOf(10, 20, 30))
        b1[0] = 99
        val b2 = interpreter.execute(bytesFn) as ByteArray
        expect(b2).toEqual(byteArrayOf(10, 20, 30))

        // 2. LOAD_PRECOMPILED_REGEX & LOAD_FORMAT_TEMPLATE cache per function
        val cacheFn = DynamoIrBuilder("cache_fn", returnType = DynamoType.Str).apply {
            val rRx = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rSep = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            loadPrecompiledRegex(rRx, DynamoRegexDescriptor("^abc$", "i", DynamoRegexDialect.PCRE))
            loadFormatTemplate(rFmt, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s=%d"))
            constStr(rSep, "|")
            strConcatN(rOut, intArrayOf(rRx, rSep, rFmt))
            ret(rOut)
        }.build()
        verifier.verify(cacheFn)
        val compiledCacheFn = interpreter.compileFunction(cacheFn)
        val expectedStr = "compiled_regex:^abc$/i|compiled_tmpl:SPRINTF:%s=%d"
        expect(compiledCacheFn.invoke()).toBe(expectedStr)
        expect(compiledCacheFn.invoke()).toBe(expectedStr)
        expect(hooks.regexResolveCount).toBe(1)
        expect(hooks.templateResolveCount).toBe(1)

        // 3. GUARD_TYPE branches to targetBlock on match and falseBlock on mismatch
        val guardFn = DynamoIrBuilder(
            "guard_fn",
            params = listOf(DynamoParamDecl("v", DynamoType.Dynamic)),
            returnType = DynamoType.Str
        ).apply {
            val rV = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.Str)
            val bEntry = createBlock("entry")
            val bPass = createBlock("pass")
            val bFail = createBlock("fail")

            switchToBlock(bEntry)
            loadParam(rV, 0)
            guardType(rV, DynamoType.I64, bPass, bFail)

            switchToBlock(bPass)
            constStr(rRes, "is_i64")
            ret(rRes)

            switchToBlock(bFail)
            constStr(rRes, "not_i64")
            ret(rRes)
        }.build()
        verifier.verify(guardFn)
        expect(interpreter.execute(guardFn, arrayOf(42L))).toBe("is_i64")
        expect(interpreter.execute(guardFn, arrayOf("hello"))).toBe("not_i64")
    }

    it("executesFinallyBlocksOnNormalExitReturnCatchAndExceptionUnwind") {
        val hooks = CountingNewOpcodeHooks()
        val interpreter = DynamoInterpreter(hooks)

        // Mode 0: normal jump out of try -> finally runs -> after runs
        // Mode 1: return from inside try -> finally runs -> returns try's value
        // Mode 2: throw caught by catch -> finally runs -> returns catch's value
        // Mode 3: throw NOT caught by catch -> finally runs -> exception still propagates!
        val fn = DynamoIrBuilder(
            "finally_matrix",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val rMode = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rTwo = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rErr = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I64)
            val rCleaned = allocReg(DynamoType.Bool)

            val bEntry = createBlock("entry")
            val bTryJump = createBlock("try_jump")
            val bTryRet = createBlock("try_ret")
            val bTryThrowMatch = createBlock("try_throw_match")
            val bTryThrowMiss = createBlock("try_throw_miss")
            val bDispatch1 = createBlock("dispatch1")
            val bDispatch2 = createBlock("dispatch2")
            val bCatch = createBlock("catch_blk")
            val bFinally = createBlock("finally_blk")
            val bAfter = createBlock("after_blk")

            switchToBlock(bEntry)
            loadParam(rMode, 0)
            constI64(rZero, 0L)
            constI64(rOne, 1L)
            constI64(rTwo, 2L)
            cmpI64(rCond, rMode, rZero, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bTryJump, bDispatch1)

            switchToBlock(bDispatch1)
            cmpI64(rCond, rMode, rOne, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bTryRet, bDispatch2)

            switchToBlock(bDispatch2)
            cmpI64(rCond, rMode, rTwo, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bTryThrowMatch, bTryThrowMiss)

            switchToBlock(bTryJump)
            jump(bAfter)

            switchToBlock(bTryRet)
            constI64(rOut, 111L)
            ret(rOut)

            switchToBlock(bTryThrowMatch)
            constStr(rErr, "matched")
            throwEx(rErr)

            switchToBlock(bTryThrowMiss)
            constI64(rErr, 999L)
            throwEx(rErr)

            switchToBlock(bCatch)
            catchException(rErr)
            constI64(rOut, 222L)
            ret(rOut)

            switchToBlock(bFinally)
            constBool(rCleaned, true)
            defineEnv("finally_ran", rCleaned)
            jump(bAfter)

            switchToBlock(bAfter)
            constI64(rOut, 333L)
            ret(rOut)

            addTryRegion(
                tryStartBlock = bTryJump,
                tryEndBlock = bTryThrowMiss,
                catchBlock = bCatch,
                finallyBlock = bFinally,
                catchReg = rErr,
                catchTypeFqn = "String"
            )
        }.build()
        verifier.verify(fn)

        // Mode 0: normal exit
        hooks.defineEnv("finally_ran", false)
        expect(interpreter.execute(fn, arrayOf(0L))).toBe(333L)
        expect(hooks.loadEnv("finally_ran")).toBe(true)

        // Mode 1: early return from try
        hooks.defineEnv("finally_ran", false)
        expect(interpreter.execute(fn, arrayOf(1L))).toBe(111L)
        expect(hooks.loadEnv("finally_ran")).toBe(true)

        // Mode 2: caught throw -> catch returns -> finally still ran
        hooks.defineEnv("finally_ran", false)
        expect(interpreter.execute(fn, arrayOf(2L))).toBe(222L)
        expect(hooks.loadEnv("finally_ran")).toBe(true)

        // Mode 3: uncaught throw -> finally ran -> DynamoException still thrown
        hooks.defineEnv("finally_ran", false)
        var uncaught: DynamoException? = null
        try {
            interpreter.execute(fn, arrayOf(3L))
        } catch (e: DynamoException) {
            uncaught = e
        }
        expect(uncaught).toBeNotNull()
        expect(uncaught!!.payload).toBe(999L)
        expect(hooks.loadEnv("finally_ran")).toBe(true)
        expect(uncaught.stackTraceLines.isNotEmpty()).toBe(true)
    }

    it("poolsFramesSafelyAcrossRecursionAndAttachesStackTraceLinesOnThrow") {
        val hooks = CountingNewOpcodeHooks()
        val interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)

        val leaf = DynamoIrBuilder(
            id = "leaf",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64,
            sourceSpan = DynamoSourceSpan("Math.php", 10),
            frameDescriptor = DynamoStackFrameDescriptor(
                canonicalId = "App\\Math::leaf",
                originalClassName = "Math",
                originalFunctionName = "leaf",
                originalNamespace = "App",
                sourceFile = "Math.php",
                isStatic = true,
                callKind = "method"
            )
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rNext = allocReg(DynamoType.I64)
            val rRec = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rErr = allocReg(DynamoType.Str)

            val bEntry = createBlock("entry")
            val bThrow = createBlock("throw_blk")
            val bBase = createBlock("base_blk")
            val bRetZero = createBlock("ret_zero")
            val bRec = createBlock("rec_blk")

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rZero, 0L)
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bThrow, bBase)

            switchToBlock(bThrow)
            constStr(rErr, "negative", line = 15)
            throwEx(rErr, line = 16)

            switchToBlock(bBase)
            cmpI64(rCond, rN, rZero, DynamoCmpPredicate.EQ)
            branchIfTrue(rCond, bRetZero, bRec)

            switchToBlock(bRetZero)
            ret(rZero)

            switchToBlock(bRec)
            constI64(rOne, 1L)
            subI64(rNext, rN, rOne)
            callDirect(rRec, "leaf", intArrayOf(rNext), line = 22)
            addI64(rSum, rN, rRec)
            ret(rSum)
        }.build()
        verifier.verify(leaf)

        val caller = DynamoIrBuilder(
            id = "caller",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64,
            sourceSpan = DynamoSourceSpan("Main.php", 3),
            frameDescriptor = DynamoStackFrameDescriptor(
                canonicalId = "App\\Main::run",
                originalClassName = "Main",
                originalFunctionName = "run",
                originalNamespace = "App",
                sourceFile = "Main.php",
                isStatic = false,
                callKind = "method"
            )
        ).apply {
            val rN = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.I64)
            loadParam(rN, 0)
            callDirect(rRes, "leaf", intArrayOf(rN), line = 5)
            ret(rRes)
        }.build()
        verifier.verify(caller)

        val mod = interpreter.compileModule(DynamoModule("stack_mod", functions = listOf(leaf, caller)))
        expect(mod.invokeFunction("caller", arrayOf(5L))).toBe(15L)
        val compiledLeaf = mod.getFunction("leaf") as DynamoInterpretedFunction
        expect(compiledLeaf.pooledFrameCount).toBe(6)

        // Calling again reuses the pooled frames without growing pool
        expect(mod.invokeFunction("caller", arrayOf(5L))).toBe(15L)
        expect(compiledLeaf.pooledFrameCount).toBe(6)

        var thrown: DynamoException? = null
        try {
            mod.invokeFunction("caller", arrayOf(-1L))
        } catch (e: DynamoException) {
            thrown = e
        }
        expect(thrown).toBeNotNull()
        expect(thrown!!.payload).toBe("negative")
        expect(thrown.stackTraceLines.size).toBe(2)
        expect(thrown.stackTraceLines[0].functionName).toBe("leaf")
        expect(thrown.stackTraceLines[0].line).toBe(16)
        expect(thrown.stackTraceLines[1].functionName).toBe("run")
        expect(thrown.stackTraceLines[1].line).toBe(5)
        expect(interpreter.stackTrace.depth()).toBe(0)
    }

    it("supportsNarrowNumericRegistersAndFinallyOverrideReturn") {
        val hooks = CountingNewOpcodeHooks()
        val interpreter = DynamoInterpreter(hooks)

        val narrowFn = DynamoIrBuilder(
            "narrow_fn",
            params = listOf(
                DynamoParamDecl("u8", DynamoType.U8),
                DynamoParamDecl("f32", DynamoType.F32)
            ),
            returnType = DynamoType.Dynamic
        ).apply {
            val rU8 = allocReg(DynamoType.U8)
            val rI8 = allocReg(DynamoType.I8)
            val rI16 = allocReg(DynamoType.I16)
            val rF32 = allocReg(DynamoType.F32)
            val rTmp = allocReg(DynamoType.I64)
            val rArr = allocReg(DynamoType.Dynamic)

            loadParam(rU8, 0)
            loadParam(rF32, 1)
            constI64(rTmp, 300L)
            addI64(rI8, rU8, rTmp) // wrapped to signed Byte
            addI64(rI16, rU8, rTmp) // wrapped to Short
            newArray(rArr, intArrayOf(rU8, rI8, rI16, rF32))
            ret(rArr)
        }.build()
        verifier.verify(narrowFn)

        @Suppress("UNCHECKED_CAST")
        val narrowRes = interpreter.execute(narrowFn, arrayOf(200, 1.5f)) as List<Any?>
        expect(narrowRes[0]).toBe(200)
        expect(narrowRes[1]).toBe((500L).toByte())
        expect(narrowRes[2]).toBe((500L).toShort())
        expect(narrowRes[3]).toBe(1.5f)

        val overrideFn = DynamoIrBuilder("finally_override", returnType = DynamoType.I64).apply {
            val rOut = allocReg(DynamoType.I64)
            val bTry = createBlock("try_blk")
            val bFinally = createBlock("finally_blk")

            switchToBlock(bTry)
            constI64(rOut, 10L)
            ret(rOut)

            switchToBlock(bFinally)
            constI64(rOut, 99L)
            ret(rOut)

            addTryRegion(tryStartBlock = bTry, tryEndBlock = bTry, catchBlock = bFinally, finallyBlock = bFinally)
        }.build()
        verifier.verify(overrideFn)
        val o0Interpreter = DynamoInterpreter(hooks, optimizationLevel = DynamoOptimizationLevel.O0)
        expect(o0Interpreter.execute(overrideFn)).toBe(99L)
    }

    it("executesAndCachesLoadPrecompiledObjectViaHooks") {
        val hooks = CountingNewOpcodeHooks()
        val interpreter = DynamoInterpreter(hooks)
        expect(interpreter.optimizationLevel).toBe(DynamoOptimizationLevel.O3)

        val descriptor = DynamoPrecompiledArtifactDescriptor(
            kindTag = "table.lookup",
            key = "opcodes",
            payload = mapOf("add" to 1, "sub" to 2)
        )
        val artifactFn = DynamoFunctionDecl(
            id = "load_artifact_fn",
            name = "load_artifact_fn",
            returnType = DynamoType.Dynamic,
            blocks = listOf(
                DynamoBasicBlock(
                    id = 0,
                    label = "entry",
                    instructions = listOf(
                        DynamoInstruction(DynamoOpcode.LOAD_PRECOMPILED_OBJECT, dst = 0, constIndex = 0),
                        DynamoInstruction(DynamoOpcode.RETURN, srcA = 0)
                    )
                )
            ),
            registerCount = 1,
            registerTypes = listOf(DynamoType.Dynamic),
            constantPool = DynamoConstantPool(precompiledArtifacts = arrayOf(descriptor))
        )
        verifier.verify(artifactFn)

        val compiled = interpreter.compileFunction(artifactFn)
        val first = compiled.invoke()
        val second = compiled.invoke()
        expect(second).toBe(first)
        expect(first).toEqual(mapOf<String, Any?>("add" to 1, "sub" to 2))
        expect(hooks.artifactResolveCount).toBe(1)
    }
}
