package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoCfgStructurer
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val javaAotCoverageTestSuite = jestSuite("JavaAotCoverageTest") {
    it("typeMapperCoversAll21TypesRefAliasesDefaultsAndCoercions") {
        val types = listOf(
            DynamoType.Void,
            DynamoType.Bool,
            DynamoType.I8,
            DynamoType.U8,
            DynamoType.I16,
            DynamoType.I32,
            DynamoType.I64,
            DynamoType.F32,
            DynamoType.F64,
            DynamoType.Str,
            DynamoType.Dynamic,
            DynamoType.Ref("pkg.Item"),
            DynamoType.GenericRef("java.util.List", emptyList()),
            DynamoType.GenericRef("java.util.List", listOf(DynamoType.Void, DynamoType.I8)),
            DynamoType.Union(emptyList()),
            DynamoType.Union(listOf(DynamoType.Str)),
            DynamoType.Union(listOf(DynamoType.I16, DynamoType.Void)),
            DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)),
            DynamoType.ArrayOf(DynamoType.I8),
            DynamoType.ArrayOf(DynamoType.U8),
            DynamoType.ArrayOf(DynamoType.I16),
            DynamoType.ArrayOf(DynamoType.F32),
            DynamoType.MapOf(DynamoType.Void, DynamoType.Void),
            DynamoType.MapOf(DynamoType.Str, DynamoType.I64),
            DynamoType.Tuple(listOf(DynamoType.Str, DynamoType.Bool)),
            DynamoType.Nullable(DynamoType.F32),
            DynamoType.Nullable(DynamoType.I8),
            DynamoType.Nullable(DynamoType.I16),
            DynamoType.Nullable(DynamoType.U8),
            DynamoType.ByRef(DynamoType.I32),
            DynamoType.TypeVar("K", listOf(DynamoType.Ref("pkg.Comparable"))),
            DynamoType.FunctionType(listOf(DynamoType.I8, DynamoType.F32), DynamoType.Str)
        )
        for (t in types) {
            expect(JavaTypeMapper.mapType(t, boxed = false).isNotEmpty()).toBe(true)
            expect(JavaTypeMapper.mapType(t, boxed = true).isNotEmpty()).toBe(true)
            expect(JavaTypeMapper.mapVariableType(t).isNotEmpty()).toBe(true)
            expect(JavaTypeMapper.defaultLiteral(t).isNotEmpty()).toBe(true)
            expect(JavaTypeMapper.dynamoTypeExpr(t).isNotEmpty()).toBe(true)
        }

        val refAliases = listOf(
            "kotlin.Byte" to "byte",
            "kotlin.Short" to "short",
            "kotlin.Float" to "float",
            "kotlin.ByteArray" to "byte[]",
            "kotlin.IntArray" to "int[]",
            "kotlin.LongArray" to "long[]",
            "kotlin.DoubleArray" to "double[]",
            "kotlin.FloatArray" to "float[]",
            "kotlin.ShortArray" to "short[]",
            "kotlin.collections.List" to "java.util.List",
            "kotlin.collections.Map" to "java.util.Map",
            "kotlin.collections.Set" to "java.util.Set",
            "kotlin.Function1" to "kotlin.Function1"
        )
        for ((src, expected) in refAliases) {
            expect(JavaTypeMapper.mapRefType(src)).toBe(expected)
        }

        // Extensive coercion matrix across narrow ints, floats, nullables, collections, and type vars
        val narrowPairs = listOf(
            DynamoType.Bool to DynamoType.I8,
            DynamoType.Bool to DynamoType.U8,
            DynamoType.Bool to DynamoType.I16,
            DynamoType.Bool to DynamoType.F32,
            DynamoType.I8 to DynamoType.Bool,
            DynamoType.I8 to DynamoType.I64,
            DynamoType.U8 to DynamoType.I8,
            DynamoType.U8 to DynamoType.F64,
            DynamoType.I16 to DynamoType.I32,
            DynamoType.F32 to DynamoType.Bool,
            DynamoType.F32 to DynamoType.I64,
            DynamoType.F32 to DynamoType.F64,
            DynamoType.F64 to DynamoType.F32,
            DynamoType.F64 to DynamoType.I16,
            DynamoType.Dynamic to DynamoType.I8,
            DynamoType.Dynamic to DynamoType.U8,
            DynamoType.Dynamic to DynamoType.I16,
            DynamoType.Dynamic to DynamoType.F32,
            DynamoType.Dynamic to DynamoType.Nullable(DynamoType.I8),
            DynamoType.Dynamic to DynamoType.Nullable(DynamoType.I16),
            DynamoType.Dynamic to DynamoType.Nullable(DynamoType.F32),
            DynamoType.Dynamic to DynamoType.Nullable(DynamoType.U8),
            DynamoType.Dynamic to DynamoType.ArrayOf(DynamoType.I32),
            DynamoType.Dynamic to DynamoType.MapOf(DynamoType.Str, DynamoType.I32),
            DynamoType.Dynamic to DynamoType.Tuple(listOf(DynamoType.I32)),
            DynamoType.Dynamic to DynamoType.ByRef(DynamoType.I32),
            DynamoType.Dynamic to DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)),
            DynamoType.Dynamic to DynamoType.Union(listOf(DynamoType.Str, DynamoType.Void)),
            DynamoType.Dynamic to DynamoType.TypeVar("T"),
            DynamoType.Dynamic to DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str),
            DynamoType.I32 to DynamoType.Str,
            DynamoType.I8 to DynamoType.Nullable(DynamoType.I32),
            DynamoType.F32 to DynamoType.Nullable(DynamoType.F64),
            DynamoType.I64 to DynamoType.Nullable(DynamoType.Bool)
        )
        for ((from, to) in narrowPairs) {
            expect(JavaTypeMapper.coerceExpr("v", from, to).isNotEmpty()).toBe(true)
        }
        expect(JavaTypeMapper.coerceExpr("v", DynamoType.F32, DynamoType.Bool)).toBe("((v) != 0.0f && !Float.isNaN(v))")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("a-b*")).toBe("a_b_")
    }

    it("cfgStructurerCoversLoopsSwitchesBreakContinueNestedMultiCatchAndFallbacks") {
        val structurer = DynamoCfgStructurer()

        // Empty function -> null
        val emptyFn = DynamoFunctionDecl("empty", "empty", blocks = emptyList(), registerCount = 0, registerTypes = emptyList())
        expect(structurer.tryStructure(emptyFn)).toBeNull()

        // While with multi-statement header (inlineCondCheck = false), break, continue, and inverted if
        val complexLoopFn = DynamoIrBuilder("cLoop", "cLoop", listOf(DynamoParamDecl("n", DynamoType.I64)), DynamoType.I64).apply {
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bSkip = createBlock("skip")
            val bBreak = createBlock("brk")
            val bCont = createBlock("cont")
            val bTail = createBlock("tail")
            val bExit = createBlock("exit")

            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rAcc = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rTwo = allocReg(DynamoType.I64)
            val rMod = allocReg(DynamoType.I64)
            val rEq = allocReg(DynamoType.Bool)

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            constI64(rTwo, 2L)
            constI64(rAcc, 0L)
            jump(bHdr)

            // Header has 2 non-NOP instructions -> non-inline while(true) { ... if (!(rCmp)) break; }
            switchToBlock(bHdr)
            addI64(rI, rI, rOne)
            cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LE)
            branchIfTrue(rCmp, bBody, bExit)

            switchToBlock(bBody)
            remI64(rMod, rI, rTwo)
            constI64(rTwo, 0L)
            cmpI64(rEq, rMod, rTwo, DynamoCmpPredicate.EQ)
            // t == bHdr -> continue; f == bSkip
            branchIfTrue(rEq, bHdr, bSkip)

            switchToBlock(bCont)
            jump(bHdr)

            switchToBlock(bSkip)
            cmpI64(rEq, rI, rN, DynamoCmpPredicate.EQ)
            // f -> bExit -> break
            branchIfFalse(rEq, bTail, bExit)

            switchToBlock(bBreak)
            jump(bExit)

            switchToBlock(bTail)
            addI64(rAcc, rAcc, rI)
            jump(bHdr)

            switchToBlock(bExit)
            ret(rAcc)
        }.build()
        val loopNode = structurer.tryStructure(complexLoopFn)
        expect(loopNode).toBeNotNull()

        // While with BRANCH_IF_FALSE inverted header (targetBlock == loopExit)
        val invertedWhileFn = DynamoIrBuilder("invWhile", "invWhile", listOf(DynamoParamDecl("n", DynamoType.I64)), DynamoType.I64).apply {
            val bEntry = createBlock("entry")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bExit = createBlock("exit")
            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)

            switchToBlock(bEntry)
            loadParam(rN, 0)
            constI64(rI, 0L)
            constI64(rOne, 1L)
            jump(bHdr)

            switchToBlock(bHdr)
            cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
            branchIfFalse(rCmp, bExit, bBody)

            switchToBlock(bBody)
            addI64(rI, rI, rOne)
            jump(bHdr)

            switchToBlock(bExit)
            ret(rI)
        }.build()
        expect(structurer.tryStructure(invertedWhileFn)).toBeNotNull()

        // Switch with shared merge block and nested try/multi-catch/finally with afterTry block
        val switchAndMultiTryFn = DynamoIrBuilder("swTry", "swTry", listOf(DynamoParamDecl("k", DynamoType.I64)), DynamoType.I64).apply {
            val bEntry = createBlock("entry")
            val bTry = createBlock("tryBlk")
            val bArm1 = createBlock("arm1")
            val bArm2 = createBlock("arm2")
            val bDef = createBlock("def")
            val bCatch1 = createBlock("catch1")
            val bCatch2 = createBlock("catch2")
            val bFin = createBlock("fin")
            val bAfter = createBlock("after")

            val rK = allocReg(DynamoType.I64)
            val rRes = allocReg(DynamoType.I64)
            val rEx = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bDef, bCatch1, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = "CustomAppError")
            addTryRegion(bTry, bDef, bCatch2, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = null)

            switchToBlock(bEntry)
            loadParam(rK, 0)
            jump(bTry)

            switchToBlock(bTry)
            switchTable(rK, longArrayOf(1L, 2L, 3L), intArrayOf(bArm1, bArm1, bArm2), bDef)

            switchToBlock(bArm1)
            constI64(rRes, 10L)
            jump(bAfter)

            switchToBlock(bArm2)
            constI64(rRes, 20L)
            jump(bAfter)

            switchToBlock(bDef)
            constI64(rRes, 30L)
            jump(bAfter)

            switchToBlock(bCatch1)
            catchException(rEx)
            constI64(rRes, -1L)
            jump(bAfter)

            switchToBlock(bCatch2)
            catchException(rEx)
            constI64(rRes, -2L)
            jump(bAfter)

            switchToBlock(bFin)
            nop()
            retVoid()

            switchToBlock(bAfter)
            ret(rRes)
        }.build()
        expect(structurer.tryStructure(switchAndMultiTryFn)).toBeNotNull()

        // Infinite Loop (back-edge with unconditional jump) and multi-exit loop -> fallback
        val infiniteLoopFn = DynamoIrBuilder("inf", "inf", returnType = DynamoType.Void).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            switchToBlock(b0)
            jump(b1)
            switchToBlock(b1)
            jump(b1)
        }.build()
        expect(structurer.tryStructure(infiniteLoopFn)).toBeNotNull()

        val multiExitLoopFn = DynamoIrBuilder("multiExit", "multiExit", listOf(DynamoParamDecl("b", DynamoType.Bool)), DynamoType.I32).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bExit1 = createBlock("e1")
            val bExit2 = createBlock("e2")
            val rB = allocReg(DynamoType.Bool)
            val r0 = allocReg(DynamoType.I32)
            switchToBlock(b0)
            loadParam(rB, 0)
            constI32(r0, 1)
            jump(b1)
            switchToBlock(b1)
            branchIfTrue(rB, b2, bExit1)
            switchToBlock(b2)
            branchIfTrue(rB, b1, bExit2)
            switchToBlock(bExit1)
            ret(r0)
            switchToBlock(bExit2)
            ret(r0)
        }.build()
        expect(structurer.tryStructure(multiExitLoopFn)).toBeNull()

        val emitted = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0).emitModule(
            DynamoModule(
                name = "CfgCov",
                packageName = "com.example.cfgcov",
                functions = listOf(complexLoopFn, invertedWhileFn, switchAndMultiTryFn, infiniteLoopFn, multiExitLoopFn)
            )
        )
        val modJava = emitted.getValue("com/example/cfgcov/CfgCovModule.java")
        expect(modJava).toContain("while (true)")
        expect(modJava).toContain("break;")
        expect(modJava).toContain("continue;")
        expect(modJava).toContain("matchesExceptionType")
        expect(modJava).toContain("finally {")
        expect(modJava).toContain("switch (__bb)")
    }

    it("emitsEveryOpcodeGuardTypeEnumPrecisionTopLevelInitPropertyAndO0Branches") {
        val customExCls = DynamoClassDecl(
            name = "DomainError",
            packageName = "com.example.fullcov",
            superClass = "java.lang.IllegalStateException"
        )

        val propGetter = DynamoIrBuilder("Prop_get", "Prop_get", returnType = DynamoType.F32).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.F32)
            constF64(r, 1.5)
            ret(r)
        }.build()
        val propSetter = DynamoIrBuilder("Prop_set", "Prop_set", listOf(DynamoParamDecl("v", DynamoType.F32)), DynamoType.Void).apply {
            createBlock("entry")
            retVoid()
        }.build()

        val allOpsAndGuardsFn = DynamoIrBuilder(
            id = "allOpsAndGuards",
            name = "allOpsAndGuards",
            params = listOf(
                DynamoParamDecl("a", DynamoType.I64),
                DynamoParamDecl("b", DynamoType.F64),
                DynamoParamDecl("dyn", DynamoType.Dynamic),
                DynamoParamDecl("arr", DynamoType.ArrayOf(DynamoType.I32)),
                DynamoParamDecl("fnArg", DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str))
            ),
            returnType = DynamoType.I32,
            docComment = "Line 1\nLine 2 */ safe",
            annotations = listOf(
                DynamoAnnotation("com.example.fullcov.Ann", mapOf("label" to "hi", "count" to 2, "mask" to 3L, "flag" to true, "raw" to byteArrayOf(1, 2), "list" to listOf("x"), "map" to mapOf("k" to 1)))
            )
        ).apply {
            val b0 = createBlock("entry")
            val b1 = createBlock("g1")
            val b2 = createBlock("g2")
            val b3 = createBlock("g3")
            val b4 = createBlock("g4")
            val b5 = createBlock("g5")
            val bCatch = createBlock("catchBlk")

            val rA = allocReg(DynamoType.I64)
            val rB = allocReg(DynamoType.F64)
            val rDyn = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.ArrayOf(DynamoType.I32))
            val rFn = allocReg(DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str))
            val rOut = allocReg(DynamoType.I32)
            val rF64 = allocReg(DynamoType.F64)
            val rStr = allocReg(DynamoType.Str)
            val rBool = allocReg(DynamoType.Bool)
            val rThis = allocReg(DynamoType.Dynamic)
            val rEx = allocReg(DynamoType.Dynamic)

            addTryRegion(b0, b0, bCatch, catchReg = rEx, catchTypeFqn = "com.example.fullcov.DomainError")

            switchToBlock(b0)
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rDyn, 2)
            loadParam(rArr, 3)
            loadParam(rFn, 4)
            loadThis(rThis)
            mulF64(rF64, rB, rB)
            divF64(rF64, rF64, rB)
            remF64(rF64, rF64, rB)
            negF64(rF64, rF64)
            cmpF64(rBool, rF64, rB, DynamoCmpPredicate.GE)
            emit(DynamoInstruction(DynamoOpcode.CONV_I64_F64, dst = rF64, srcA = rA))
            emit(DynamoInstruction(DynamoOpcode.CONV_F64_I64, dst = rA, srcA = rF64))
            emit(DynamoInstruction(DynamoOpcode.CONV_I32_I64, dst = rA, srcA = rOut))
            emit(DynamoInstruction(DynamoOpcode.CONV_I64_I32, dst = rOut, srcA = rA))
            box(rDyn, rA, DynamoType.I64)
            box(rDyn, rA, null)
            unbox(rOut, rDyn, DynamoType.I32)
            dynBinary(DynamoOpcode.DYN_ADD, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_SUB, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_MUL, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_DIV, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_MOD, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_BIT_AND, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_BIT_OR, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_BIT_XOR, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_SHL, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_SHR, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_USHR, rDyn, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_EQ, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_NE, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_STRICT_EQ, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_STRICT_NE, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_LE, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_GT, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_GE, rBool, rDyn, rA)
            dynBinary(DynamoOpcode.DYN_SPACESHIP, rOut, rDyn, rA)
            dynUnary(DynamoOpcode.DYN_POS, rDyn, rDyn)
            dynUnary(DynamoOpcode.DYN_BIT_NOT, rDyn, rDyn)
            dynCast(rOut, rDyn, DynamoType.Ref("com.example.fullcov.DomainError"))
            getIndex(rOut, rArr, rOut)
            getIndex(rDyn, rDyn, rA)
            setIndex(rArr, rOut, rOut)
            callDynamic(rStr, rFn, intArrayOf(rOut))
            loadPrecompiledRegex(rDyn, DynamoRegexDescriptor("a", "i", DynamoRegexDialect.ECMASCRIPT, '/', mapOf("g" to 1)))
            loadFormatTemplate(rDyn, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.PACK, "C*", listOf("C*")))
            loadPrecompiledObject(rDyn, DynamoPrecompiledArtifactDescriptor("t", "k", mapOf("x" to 1), byteArrayOf(5)))
            guardType(rDyn, DynamoType.Union(listOf(DynamoType.I8, DynamoType.U8, DynamoType.I16, DynamoType.F32, DynamoType.Str)), b1, b2)

            switchToBlock(b1)
            guardType(rDyn, DynamoType.Nullable(DynamoType.ArrayOf(DynamoType.I32)), b3, b4)

            switchToBlock(b2)
            guardType(rDyn, DynamoType.MapOf(DynamoType.Str, DynamoType.I32), b3, b4)

            switchToBlock(b3)
            guardType(rDyn, DynamoType.Tuple(listOf(DynamoType.I32)), b5, b5)

            switchToBlock(b4)
            guardType(rDyn, DynamoType.ByRef(DynamoType.Void), b5, b5)

            switchToBlock(b5)
            ret(rOut)

            switchToBlock(bCatch)
            catchException(rEx)
            ret(rOut)
        }.build()

        val cls = DynamoClassDecl(
            name = "FullHost",
            packageName = "com.example.fullcov",
            superClass = "com.example.fullcov.GenericBase<java.util.List<String>, java.util.Map<String, Integer>>",
            modifiers = setOf(DynamoModifier.SEALED),
            constants = mapOf(
                "B" to 1.toByte(),
                "S" to 2.toShort(),
                "F" to Float.NaN,
                "PINF" to Float.POSITIVE_INFINITY,
                "NINF" to Float.NEGATIVE_INFINITY,
                "DINF" to Double.POSITIVE_INFINITY,
                "DNINF" to Double.NEGATIVE_INFINITY,
                "DNAN" to Double.NaN,
                "BYTES" to byteArrayOf(1, 2),
                "LIST" to listOf(1, "a"),
                "MAP" to mapOf("k" to 2L)
            ),
            fields = listOf(
                DynamoFieldDecl("roHooked", DynamoType.F32, modifiers = setOf(DynamoModifier.READONLY), getterFunctionId = "Prop_get", setterFunctionId = "Prop_set")
            ),
            staticFields = listOf(
                DynamoFieldDecl("STAT_DYN", DynamoType.Dynamic, initialValue = "v", hasExplicitInitializer = true),
                DynamoFieldDecl("STAT_F32_NAN", DynamoType.F32, initialValue = Float.NaN, hasExplicitInitializer = true)
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    superArgCount = 1,
                    function = DynamoIrBuilder(
                        "FullHost_ctor",
                        "<init>",
                        listOf(
                            DynamoParamDecl("p0", DynamoType.Str),
                            DynamoParamDecl("p1", DynamoType.I16, defaultValue = 4.toShort(), hasDefaultValue = true),
                            DynamoParamDecl("p2", DynamoType.F32, defaultValue = 1.5f, hasDefaultValue = true),
                            DynamoParamDecl("p3", DynamoType.Bool, defaultValue = false, hasDefaultValue = true)
                        ),
                        DynamoType.Void
                    ).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl("allOpsAndGuards", function = allOpsAndGuardsFn)
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "makeDefault",
                    function = DynamoIrBuilder("makeDefault", "makeDefault", listOf(DynamoParamDecl("x", DynamoType.I8, defaultValue = 1.toByte(), hasDefaultValue = true)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val f32Enum = DynamoEnumDecl(
            name = "FloatEnum",
            packageName = "com.example.fullcov",
            backingType = DynamoType.F32,
            entries = listOf(DynamoEnumEntryDecl("HALF", 0.5f))
        )

        val genericBase = DynamoClassDecl(
            name = "GenericBase",
            packageName = "com.example.fullcov",
            typeParameters = listOf("A", "B"),
            modifiers = setOf(DynamoModifier.ABSTRACT),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("GB_init", "<init>", listOf(DynamoParamDecl("a", DynamoType.Str)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val propIface = DynamoInterfaceDecl(
            name = "PropIface",
            packageName = "com.example.fullcov",
            typeParameters = listOf("T"),
            properties = listOf(
                DynamoFieldDecl("ro", DynamoType.I32, modifiers = setOf(DynamoModifier.READONLY)),
                DynamoFieldDecl("rw", DynamoType.Str)
            ),
            methods = listOf(
                DynamoMethodDecl(
                    "opt",
                    function = DynamoIrBuilder("opt", "opt", listOf(DynamoParamDecl("x", DynamoType.I32, defaultValue = 1, hasDefaultValue = true)), DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val ns = DynamoNamespaceDecl(
            name = "SubNs",
            properties = listOf(
                DynamoFieldDecl("nsProp", DynamoType.F32, getterFunctionId = "Prop_get", setterFunctionId = "Prop_set"),
                DynamoFieldDecl("nsPlain", DynamoType.I8, initialValue = 2.toByte(), hasExplicitInitializer = true)
            ),
            interfaces = listOf(propIface),
            enums = listOf(f32Enum),
            classes = listOf(DynamoClassDecl("NsCls", visibility = DynamoVisibility.INTERNAL)),
            constants = mapOf("C" to 1),
            functions = listOf(propGetter, propSetter)
        )

        val stateMachineGuardFn = DynamoIrBuilder("smGuard", "smGuard", listOf(DynamoParamDecl("x", DynamoType.Dynamic)), DynamoType.I32).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val rX = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.I32)
            switchToBlock(b0)
            loadParam(rX, 0)
            constI32(rOut, 1)
            branchIfTrue(rX, b1, b2)
            switchToBlock(b1)
            branchIfTrue(rX, b2, b3)
            switchToBlock(b2)
            guardType(rX, DynamoType.Ref("com.example.fullcov.DomainError"), b1, b3)
            switchToBlock(b3)
            ret(rOut)
        }.build()

        val module = DynamoModule(
            name = "FullCov",
            packageName = "com.example.fullcov",
            classes = listOf(customExCls, genericBase, cls),
            enums = listOf(f32Enum),
            interfaces = listOf(propIface),
            namespaces = listOf(ns),
            functions = listOf(propGetter, propSetter, stateMachineGuardFn),
            topLevelInit = DynamoIrBuilder("__init", "__init", returnType = DynamoType.I32).apply {
                createBlock("entry")
                val r = allocReg(DynamoType.I32)
                constI32(r, 1)
                ret(r)
            }.build(),
            constants = mapOf("TOP_C" to 42)
        )

        val o0Files = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0).emitModule(module)
        expect("com/example/fullcov/FullHost.java" in o0Files).toBe(true)
        expect("com/example/fullcov/FloatEnum.java" in o0Files).toBe(true)
        expect("com/example/fullcov/SubNs.java" in o0Files).toBe(true)
        expect(o0Files.getValue("com/example/fullcov/FloatEnum.java")).toContain("Float.compare")
        expect(o0Files.getValue("com/example/fullcov/PropIface.java")).toContain("default void opt()")
        expect(o0Files.getValue("com/example/fullcov/FullHost.java")).toContain("Float.NaN")
        expect(o0Files.getValue("com/example/fullcov/FullHost.java")).toContain("Double.NaN")
        expect(o0Files.getValue("com/example/fullcov/FullHost.java")).toContain("Double.POSITIVE_INFINITY")
        expect(o0Files.getValue("com/example/fullcov/FullHost.java")).toContain("catch (com.example.fullcov.DomainError __thrown)")
        expect(o0Files.getValue("com/example/fullcov/FullCovModule.java")).toContain("public static int topLevelInit()")
        expect(o0Files.getValue("com/example/fullcov/SubNs.java").isEmpty()).toBe(false)
    }

    it("coversGeneratorTryThisCaptureIfElseSwitchTryNestingHooksVariantsAndStateMachineCatch") {
        // Generator with tryRegion + loadThis + fallthrough (no retVoid) + branching
        val genWithTryAndThis = DynamoIrBuilder(
            id = "GenCls_genTry",
            name = "genTry",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool)),
            returnType = DynamoType.Void,
            isGenerator = true
        ).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val bCatch = createBlock("bCatch")
            val rFlag = allocReg(DynamoType.Bool)
            val rThis = allocReg(DynamoType.Dynamic)
            val rY = allocReg(DynamoType.Dynamic)
            val rEx = allocReg(DynamoType.Dynamic)
            addTryRegion(b0, b1, bCatch, catchReg = rEx, catchTypeFqn = null)

            switchToBlock(b0)
            loadParam(rFlag, 0)
            loadThis(rThis)
            yieldValue(rY, rThis)
            branchIfTrue(rFlag, b1, b2)

            switchToBlock(b1)
            throwEx(rThis)

            switchToBlock(b2)
            yieldValue(rY, rThis)
            nop() // Non-terminator fallthrough in generator

            switchToBlock(bCatch)
            catchException(rEx)
            retVoid()
        }.build()

        // Async nested closure reading captures & params + primitive async return + void async return
        val innerCapFn = DynamoIrBuilder(
            id = "capFn",
            name = "capFn",
            params = listOf(DynamoParamDecl("p", DynamoType.I32)),
            returnType = DynamoType.I32,
            captureNames = listOf("bias"),
            captureIsByRef = booleanArrayOf(true)
        ).apply {
            createBlock("entry")
            val rP = allocReg(DynamoType.I32)
            val rCap = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.I32)
            loadParam(rP, 0)
            loadParam(rCap, 1)
            addI64(rOut, rP, rCap)
            ret(rOut)
        }.build()

        val asyncVoidWithNested = DynamoIrBuilder(
            id = "asyncVoid",
            name = "asyncVoid",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.Void,
            isAsync = true
        ).apply {
            addNestedFunction(innerCapFn)
            createBlock("entry")
            val rX = allocReg(DynamoType.I32)
            val rClos = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rX, 0)
            makeClosure(rClos, "capFn", intArrayOf(rX))
            callDynamic(rOut, rClos, intArrayOf(rX))
            retVoid()
        }.build()

        val asyncIntFn = DynamoIrBuilder("asyncInt", "asyncInt", returnType = DynamoType.I32, isAsync = true).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I32)
            constI32(r, 7)
            ret(r)
        }.build()

        // Structured: inverted If (t == merge), full If/Else with merge, Switch with empty arms & arm->merge, Nested Try + finally jump->after
        val structEdgeFn = DynamoIrBuilder(
            id = "structEdge",
            name = "structEdge",
            params = listOf(DynamoParamDecl("b", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64), DynamoParamDecl("d", DynamoType.Dynamic)),
            returnType = DynamoType.I32
        ).apply {
            val b0 = createBlock("b0")
            val bElse = createBlock("bElse")
            val bJoin1 = createBlock("bJoin1")
            val bThen2 = createBlock("bThen2")
            val bElse2 = createBlock("bElse2")
            val bJoin2 = createBlock("bJoin2")
            val bSw1 = createBlock("bSw1")
            val bJoin3 = createBlock("bJoin3")
            val bOuterTry = createBlock("bOuterTry")
            val bInnerTry = createBlock("bInnerTry")
            val bInnerCatch = createBlock("bInnerCatch")
            val bOuterCatch = createBlock("bOuterCatch")
            val bFin = createBlock("bFin")
            val bAfter = createBlock("bAfter")

            val rB = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rD = allocReg(DynamoType.Dynamic)
            val rGuardDst = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.I32)
            val rEx = allocReg(DynamoType.Dynamic)

            addTryRegion(bOuterTry, bInnerCatch, bOuterCatch, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = null)
            addTryRegion(bInnerTry, bInnerTry, bInnerCatch, catchReg = rEx, catchTypeFqn = "UnknownInnerEx")

            switchToBlock(b0)
            loadParam(rB, 0)
            loadParam(rK, 1)
            loadParam(rD, 2)
            constI32(rOut, 0)
            // t == bJoin1 -> inverted single-arm If (!(rB))
            branchIfTrue(rB, bJoin1, bElse)

            switchToBlock(bElse)
            constI32(rOut, 1)
            jump(bJoin1)

            switchToBlock(bJoin1)
            // GUARD_TYPE with dst != srcA -> emitGuardDstAssignmentIfNeeded
            emit(DynamoInstruction(DynamoOpcode.GUARD_TYPE, dst = rGuardDst, srcA = rD, typeArg = DynamoType.Str, targetBlock = bThen2, falseBlock = bElse2))

            switchToBlock(bThen2)
            constI32(rOut, 2)
            jump(bJoin2)

            switchToBlock(bElse2)
            constI32(rOut, 3)
            jump(bJoin2)

            switchToBlock(bJoin2)
            // Switch where arm 1 -> bSw1, arm 2 -> bJoin3 (direct merge!), def -> bJoin3 (null defNode!)
            switchTable(rK, longArrayOf(1L, 2L), intArrayOf(bSw1, bJoin3), bJoin3)

            switchToBlock(bSw1)
            constI32(rOut, 4)
            jump(bJoin3)

            switchToBlock(bJoin3)
            jump(bOuterTry)

            switchToBlock(bOuterTry)
            jump(bInnerTry)

            switchToBlock(bInnerTry)
            throwEx(rD)

            switchToBlock(bInnerCatch)
            catchException(rEx)
            constI32(rOut, 5)
            jump(bAfter)

            switchToBlock(bOuterCatch)
            catchException(rEx)
            constI32(rOut, 6)
            jump(bAfter)

            switchToBlock(bFin)
            nop()
            jump(bAfter)

            switchToBlock(bAfter)
            ret(rOut)
        }.build()

        // Irreducible CFG with tryRegions -> emitStateMachineCatch
        val irrWithTry = DynamoIrBuilder("irrTry", "irrTry", listOf(DynamoParamDecl("b", DynamoType.Bool)), DynamoType.I32).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val bCatch = createBlock("bCatch")
            val rB = allocReg(DynamoType.Bool)
            val r0 = allocReg(DynamoType.I32)
            val rEx = allocReg(DynamoType.Dynamic)
            addTryRegion(b1, b2, bCatch, catchReg = rEx, catchTypeFqn = "UnknownEx")

            switchToBlock(b0)
            loadParam(rB, 0)
            constI32(r0, 1)
            branchIfTrue(rB, b1, b2)
            switchToBlock(b1)
            branchIfTrue(rB, b2, b3)
            switchToBlock(b2)
            throwEx(rEx)
            switchToBlock(b3)
            ret(r0)
            switchToBlock(bCatch)
            catchException(rEx)
            ret(r0)
        }.build()

        // Interface & Enum & Nested class & Nested Namespace virtual/static calls
        val callIface = DynamoInterfaceDecl(
            name = "CallApi",
            packageName = "com.example.maxj",
            methods = listOf(DynamoMethodDecl("apiCall", function = DynamoIrBuilder("apiCall", "apiCall", returnType = DynamoType.I32).apply { createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 1); ret(r) }.build()))
        )
        val genCls = DynamoClassDecl(
            name = "GenCls",
            packageName = "com.example.maxj",
            nestedClasses = listOf(
                DynamoClassDecl(
                    name = "Nested",
                    staticFields = listOf(DynamoFieldDecl("NSTAT", DynamoType.I32, initialValue = 3, hasExplicitInitializer = true)),
                    staticMethods = listOf(DynamoMethodDecl("nfn", function = DynamoIrBuilder("nfn", "nfn", returnType = DynamoType.Void).apply { createBlock("e"); retVoid() }.build()))
                )
            ),
            methods = listOf(
                DynamoMethodDecl("genTry", function = genWithTryAndThis),
                DynamoMethodDecl("asyncVoid", function = asyncVoidWithNested),
                DynamoMethodDecl("asyncInt", function = asyncIntFn)
            )
        )
        val ns = DynamoNamespaceDecl(
            name = "Outer",
            namespaces = listOf(
                DynamoNamespaceDecl(
                    name = "Inner",
                    interfaces = listOf(callIface),
                    enums = listOf(
                        DynamoEnumDecl(
                            name = "NestedEnum",
                            entries = listOf(DynamoEnumEntryDecl("A")),
                            methods = listOf(DynamoMethodDecl("em", function = DynamoIrBuilder("em", "em", returnType = DynamoType.I32).apply { createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 2); ret(r) }.build())),
                            staticMethods = listOf(DynamoMethodDecl("esm", function = DynamoIrBuilder("esm", "esm", returnType = DynamoType.I32).apply { createBlock("e"); val r = allocReg(DynamoType.I32); constI32(r, 3); ret(r) }.build()))
                        )
                    ),
                    functions = listOf(
                        DynamoIrBuilder("callUsers", "callUsers", listOf(DynamoParamDecl("i", DynamoType.Ref("CallApi")), DynamoParamDecl("e", DynamoType.Ref("NestedEnum"))), DynamoType.I32).apply {
                            createBlock("entry")
                            val rI = allocReg(DynamoType.Ref("CallApi"))
                            val rE = allocReg(DynamoType.Ref("NestedEnum"))
                            val rOut = allocReg(DynamoType.I32)
                            val rNull = allocReg(DynamoType.Dynamic)
                            loadParam(rI, 0)
                            loadParam(rE, 1)
                            callVirtual(rOut, rI, "apiCall", intArrayOf())
                            callVirtual(rOut, rE, "em", intArrayOf())
                            callDirect(rOut, "NestedEnum.esm", intArrayOf())
                            callDirect(rNull, "GenCls.Nested.nfn", intArrayOf())
                            getStatic(rOut, "GenCls.Nested.NSTAT")
                            setStatic("GenCls.Nested.NSTAT", rOut)
                            ret(rOut)
                        }.build()
                    )
                )
            )
        )

        val baseMod = DynamoModule(
            name = "MaxJ",
            packageName = "com.example.maxj",
            classes = listOf(genCls),
            namespaces = listOf(ns),
            functions = listOf(structEdgeFn, irrWithTry)
        )

        val noOpPass = object : com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass {
            override val id: String = "noop"
            override val phase: com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase = com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPhase.POST_IPSCCP
            override fun optimize(
                module: DynamoModule,
                context: com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPassContext
            ): DynamoModule = module
        }

        // Exercise all resolveDefaultHooksExpr forms
        for (factory in listOf("com.acme.Hooks.INSTANCE", "com.acme.hooksFactory", "com.acme.Hooks.create()", "com.acme.CustomHooksClass")) {
            val files = JavaSourceEmitter(
                optimizationLevel = DynamoOptimizationLevel.O0,
                customPasses = listOf(noOpPass)
            ).emitModule(baseMod.copy(defaultHooksFactoryFqn = factory))
            expect("com/example/maxj/GenCls.java" in files).toBe(true)
            expect("com/example/maxj/MaxJModule.java" in files).toBe(true)
            expect("com/example/maxj/Outer.java" in files).toBe(true)
        }
    }

    it("awaitFutureCatchRestoresInterruptedExceptionFlag") {
        val awaitFn = DynamoIrBuilder(
            id = "awaitFuture",
            name = "awaitFuture",
            params = listOf(DynamoParamDecl("f", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val rIn = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rIn, 0)
            awaitValue(rOut, rIn)
            ret(rOut)
        }.build()

        val files = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0).emitModule(
            DynamoModule(name = "AwaitMod", packageName = "com.example.await", functions = listOf(awaitFn))
        )
        val modJava = files.getValue("com/example/await/AwaitModModule.java")
        expect(modJava).toContain("if (__awaitEx instanceof InterruptedException) { Thread.currentThread().interrupt(); }")
        expect(modJava).toContain("throw new RuntimeException(__awaitEx);")
    }
}
