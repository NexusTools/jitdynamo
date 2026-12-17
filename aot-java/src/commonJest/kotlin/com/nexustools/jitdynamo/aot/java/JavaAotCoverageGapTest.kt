package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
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
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val javaAotCoverageGapTestSuite = jestSuite("JavaAotCoverageGapTest") {
    it("sanitizerCoversPackageBlankSegmentsDollarStartAndPartChars") {
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("")).toBe("_unnamed")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("\$alpha0Z_")).toBe("\$alpha0Z_")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("9abc")).toBe("_9abc")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("a-b#c")).toBe("a_b_c")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("@")).toBe("__")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("class")).toBe("class_")
        expect(JavaIdentifierSanitizer.sanitizePackageName("")).toBe("")
        expect(JavaIdentifierSanitizer.sanitizePackageName("   ")).toBe("")
        expect(JavaIdentifierSanitizer.sanitizePackageName("com..example.class..v1")).toBe("com.example.class_.v1")
        expect(JavaIdentifierSanitizer.sanitizeQualifiedTypeName("..")).toBe("_Unnamed")
        expect(JavaIdentifierSanitizer.sanitizeQualifiedTypeName("Single")).toBe("Single")
        expect(JavaIdentifierSanitizer.sanitizeQualifiedTypeName("com.pkg.Type")).toBe("com.pkg.Type")
    }

    it("typeMapperCoversBooleanArrayAllRefAliasesAndFullCoercionMatrix") {
        val allRefAliases = listOf(
            "java.lang.Object" to "Object",
            "kotlin.Any" to "Object",
            "Any" to "Object",
            "java.lang.String" to "String",
            "kotlin.String" to "String",
            "String" to "String",
            "kotlin.Byte" to "byte",
            "java.lang.Byte" to "byte",
            "kotlin.Short" to "short",
            "java.lang.Short" to "short",
            "kotlin.Int" to "int",
            "java.lang.Integer" to "int",
            "kotlin.Long" to "long",
            "java.lang.Long" to "long",
            "kotlin.Float" to "float",
            "java.lang.Float" to "float",
            "kotlin.Double" to "double",
            "java.lang.Double" to "double",
            "kotlin.Boolean" to "boolean",
            "java.lang.Boolean" to "boolean",
            "kotlin.Unit" to "Void",
            "java.lang.Void" to "Void",
            "kotlin.ByteArray" to "byte[]",
            "kotlin.IntArray" to "int[]",
            "kotlin.LongArray" to "long[]",
            "kotlin.DoubleArray" to "double[]",
            "kotlin.FloatArray" to "float[]",
            "kotlin.ShortArray" to "short[]",
            "kotlin.BooleanArray" to "boolean[]",
            "kotlin.collections.List" to "java.util.List",
            "kotlin.collections.MutableList" to "java.util.List",
            "java.util.List" to "java.util.List",
            "kotlin.collections.Map" to "java.util.Map",
            "kotlin.collections.MutableMap" to "java.util.Map",
            "java.util.Map" to "java.util.Map",
            "kotlin.collections.Set" to "java.util.Set",
            "kotlin.collections.MutableSet" to "java.util.Set",
            "java.util.Set" to "java.util.Set",
            "com.acme.Widget" to "com.acme.Widget"
        )
        for ((src, expected) in allRefAliases) {
            expect(JavaTypeMapper.mapRefType(src)).toBe(expected)
        }

        val fromTypes = listOf(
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
            DynamoType.Ref("com.acme.Custom")
        )
        val toTypes = listOf(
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
            DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)),
            DynamoType.Nullable(DynamoType.Void),
            DynamoType.Nullable(DynamoType.Bool),
            DynamoType.Nullable(DynamoType.I8),
            DynamoType.Nullable(DynamoType.U8),
            DynamoType.Nullable(DynamoType.I16),
            DynamoType.Nullable(DynamoType.I32),
            DynamoType.Nullable(DynamoType.I64),
            DynamoType.Nullable(DynamoType.F32),
            DynamoType.Nullable(DynamoType.F64),
            DynamoType.Nullable(DynamoType.Str),
            DynamoType.Nullable(DynamoType.Ref("com.acme.Custom")),
            DynamoType.Ref("java.lang.Object"),
            DynamoType.Ref("com.acme.Custom"),
            DynamoType.ArrayOf(DynamoType.I32)
        )
        for (from in fromTypes) {
            for (to in toTypes) {
                expect(JavaTypeMapper.coerceExpr("v", from, to).isNotEmpty()).toBe(true)
            }
        }
        expect(JavaTypeMapper.coerceExpr("v", DynamoType.I32, DynamoType.Ref("java.lang.Object"))).toBe("Integer.valueOf(v)")
        expect(JavaTypeMapper.mapType(DynamoType.Nullable(DynamoType.Void), boxed = false)).toBe("Void")
        expect(JavaTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Void), boxed = false)).toBe("Object[]")
        expect(JavaTypeMapper.mapType(DynamoType.ByRef(DynamoType.Void), boxed = false)).toBe("java.util.concurrent.atomic.AtomicReference<Object>")
    }

    it("emitsTypeParamsAnnotationsVisibilitiesLiteralsAndStructurerForms") {
        val emitter = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0)
        expect(emitter.optimizationLevel).toBe(DynamoOptimizationLevel.O0)
        expect(emitter.customPasses.isEmpty()).toBe(true)
        expect(emitter.intrinsicRegistry != null).toBe(true)

        val apiIface = DynamoInterfaceDecl(
            name = "GapIface",
            packageName = "com.example.jgap",
            visibility = DynamoVisibility.PROTECTED,
            typeParameters = listOf("T"),
            constants = mapOf("FLAG" to true),
            methods = listOf(
                DynamoMethodDecl(
                    name = "ping",
                    function = DynamoIrBuilder("ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            )
        )

        val statusEnum = DynamoEnumDecl(
            name = "GapEnum",
            packageName = "com.example.jgap",
            visibility = DynamoVisibility.PRIVATE,
            entries = listOf(DynamoEnumEntryDecl("OK")),
            methods = listOf(
                DynamoMethodDecl(
                    name = "doVoid",
                    function = DynamoIrBuilder("doVoid", "doVoid", returnType = DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            )
        )

        // Custom exception hierarchy: LeafEx -> MidEx -> Exception; DeadEx -> DeadBase
        val midEx = DynamoClassDecl(name = "MidEx", packageName = "com.example.jgap", superClass = "Exception")
        val leafEx = DynamoClassDecl(name = "LeafEx", packageName = "com.example.jgap", superClass = "com.example.jgap.MidEx")
        val deadBase = DynamoClassDecl(name = "DeadBase", packageName = "com.example.jgap")
        val deadEx = DynamoClassDecl(name = "DeadEx", packageName = "com.example.jgap", superClass = "com.example.jgap.DeadBase")

        // Class with constructors of arity 1 and 2 for NEW_INSTANCE hook checks + field + method
        val boxCls = DynamoClassDecl(
            name = "Box",
            packageName = "com.example.jgap",
            modifiers = setOf(DynamoModifier.FINAL, DynamoModifier.OPEN),
            fields = listOf(
                DynamoFieldDecl("value", DynamoType.I32, initialValue = "12", hasExplicitInitializer = true),
                DynamoFieldDecl("bStr", DynamoType.Bool, initialValue = "true", hasExplicitInitializer = true),
                DynamoFieldDecl("i8Str", DynamoType.I8, initialValue = "bad", hasExplicitInitializer = true),
                DynamoFieldDecl("u8Str", DynamoType.U8, initialValue = "7", hasExplicitInitializer = true),
                DynamoFieldDecl("i16Str", DynamoType.I16, initialValue = "bad", hasExplicitInitializer = true),
                DynamoFieldDecl("i64Str", DynamoType.I64, initialValue = "99", hasExplicitInitializer = true),
                DynamoFieldDecl("f32Str", DynamoType.F32, initialValue = "1.5", hasExplicitInitializer = true),
                DynamoFieldDecl("f64Str", DynamoType.F64, initialValue = "bad", hasExplicitInitializer = true)
            ),
            constants = mapOf(
                "MIXED" to listOf(null, 1.toByte(), 2.toShort(), emptyMap<Any?, Any?>(), mapOf(null to "ignored", "k" to "v"))
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("Box_init1", "Box", listOf(DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    name = "voidOp",
                    modifiers = setOf(DynamoModifier.FINAL),
                    function = DynamoIrBuilder(
                        id = "Box_voidOp",
                        name = "voidOp",
                        params = listOf(
                            DynamoParamDecl("p", DynamoType.I32, annotations = listOf(DynamoAnnotation("Deprecated")))
                        ),
                        returnType = DynamoType.Void,
                        typeParameters = listOf("T", "U")
                    ).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Str) // non-Dynamic, non-Ref LOAD_THIS target
                        val rAlias = allocReg(DynamoType.Dynamic)
                        val rField = allocReg(DynamoType.I32)
                        val rNullInt = allocReg(DynamoType.I32)
                        val rNullDyn = allocReg(DynamoType.Dynamic)
                        val rBool = allocReg(DynamoType.Bool)
                        val rOutOfRange = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        move(rAlias, rThis)
                        getField(rField, rAlias, "value")
                        constNull(rNullInt)
                        constNull(rNullDyn)
                        constBool(rBool, true)
                        loadParam(rOutOfRange, 9)
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "callSelfAlias",
                    function = DynamoIrBuilder("Box_callSelfAlias", "callSelfAlias", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.jgap.Box"))
                        val rAlias = allocReg(DynamoType.Dynamic)
                        val rMissing = allocReg(DynamoType.Dynamic)
                        loadThis(rThis)
                        move(rAlias, rThis)
                        callVirtual(rMissing, rAlias, "voidOp", intArrayOf(allocReg(DynamoType.I32)))
                        retVoid()
                    }.build()
                )
            ),
            nestedClasses = listOf(
                DynamoClassDecl(name = "ProtNested", visibility = DynamoVisibility.PROTECTED),
                DynamoClassDecl(name = "PrivNested", visibility = DynamoVisibility.PRIVATE)
            )
        )

        // Function calling void interface method & missing method on Box (triggers findMethodOnType -> null)
        val virtualCallFn = DynamoIrBuilder(
            id = "virtualCallFn",
            name = "virtualCallFn",
            params = listOf(
                DynamoParamDecl("iface", DynamoType.Ref("com.example.jgap.GapIface")),
                DynamoParamDecl("en", DynamoType.Ref("com.example.jgap.GapEnum")),
                DynamoParamDecl("box", DynamoType.Ref("com.example.jgap.Box"))
            ),
            returnType = DynamoType.Void,
            typeParameters = listOf("E")
        ).apply {
            createBlock("entry")
            val rI = allocReg(DynamoType.Ref("com.example.jgap.GapIface"))
            val rE = allocReg(DynamoType.Ref("com.example.jgap.GapEnum"))
            val rB = allocReg(DynamoType.Ref("com.example.jgap.Box"))
            val rTmp = allocReg(DynamoType.Dynamic)
            loadParam(rI, 0)
            loadParam(rE, 1)
            loadParam(rB, 2)
            callVirtual(rTmp, rI, "ping")
            callVirtual(rTmp, rE, "doVoid")
            callVirtual(rTmp, rB, "missingMethod")
            retVoid()
        }.build()

        // Hook-free NEW_INSTANCE (1-arg matches Box) vs hook-needing NEW_INSTANCE (wrong arity & unknown)
        val directCtorFn = DynamoIrBuilder("directCtorFn", "directCtorFn", returnType = DynamoType.Ref("com.example.jgap.Box")).apply {
            createBlock("e")
            val rArg = allocReg(DynamoType.I32)
            val rDst = allocReg(DynamoType.Ref("com.example.jgap.Box"))
            constI32(rArg, 5)
            newInstance(rDst, "com.example.jgap.Box", intArrayOf(rArg))
            ret(rDst)
        }.build()

        val wrongArityCtorFn = DynamoIrBuilder("wrongArityCtorFn", "wrongArityCtorFn", returnType = DynamoType.Dynamic).apply {
            createBlock("e")
            val rDst = allocReg(DynamoType.Dynamic)
            newInstance(rDst, "com.example.jgap.Box", intArrayOf())
            ret(rDst)
        }.build()

        val unknownCtorFn = DynamoIrBuilder("unknownCtorFn", "unknownCtorFn", returnType = DynamoType.Dynamic).apply {
            createBlock("e")
            val rDst = allocReg(DynamoType.Dynamic)
            newInstance(rDst, "com.example.UnknownBox", intArrayOf())
            ret(rDst)
        }.build()

        // Opcodes: ADD_F64, SUB_F64, CMP(NE, GT), NEW_OBJECT(null), NEW_ARRAY(Dynamic), MAKE_CLOSURE(FunctionType), ALLOC/LOAD/STORE_CELL, YIELD outside generator, regex delimiters
        val opcodesFn = DynamoIrBuilder(
            id = "opcodesFn",
            name = "opcodesFn",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.Dynamic
        ).apply {
            val nested = DynamoIrBuilder("nestedFn", "nestedFn", returnType = DynamoType.Dynamic).apply {
                createBlock("e")
                val r = allocReg(DynamoType.Dynamic)
                constNull(r)
                ret(r)
            }.build()
            addNestedFunction(nested)

            createBlock("entry")
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rAdd = allocReg(DynamoType.F64)
            val rSub = allocReg(DynamoType.F64)
            val rNe = allocReg(DynamoType.Bool)
            val rGt = allocReg(DynamoType.Bool)
            val rObj = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.Dynamic)
            val rFn = allocReg(DynamoType.FunctionType(listOf(DynamoType.Dynamic), DynamoType.Dynamic))
            val rCell0 = allocReg(DynamoType.Dynamic)
            val rCell1 = allocReg(DynamoType.Dynamic)
            val rCellVal = allocReg(DynamoType.Dynamic)
            val rYieldRes = allocReg(DynamoType.Dynamic)
            loadParam(rX, 0)
            loadParam(rY, 1)
            addF64(rAdd, rX, rY)
            subF64(rSub, rAdd, rY)
            cmpF64(rNe, rX, rY, DynamoCmpPredicate.NE)
            cmpF64(rGt, rX, rY, DynamoCmpPredicate.GT)
            newObject(rObj, null)
            newArray(rArr, intArrayOf(rObj))
            makeClosure(rFn, "nestedFn", intArrayOf())
            allocCell(rCell0, -1)
            allocCell(rCell1, rObj)
            storeCell(rCell1, rFn)
            loadCell(rCellVal, rCell1)
            yieldValue(rYieldRes, rCellVal)
            for (delim in listOf('\'', '\\', '\n', '\r', '\t', '/')) {
                val rRx = allocReg(DynamoType.Dynamic)
                loadPrecompiledRegex(rRx, DynamoRegexDescriptor("a", delimiter = delim))
            }
            ret(rYieldRes)
        }.build()

        // While with inlineCondCheck=true & empty header (nonNops=0), While with CMP_F64 + BRANCH_IF_FALSE, Switch with 0 arms, Try with finally RETURN + finally RETURN_VOID
        val structurerEdgesFn = DynamoIrBuilder(
            id = "structurerEdgesFn",
            name = "structurerEdgesFn",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool), DynamoParamDecl("limit", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val bInit = createBlock("init")
            val bWhile1Hdr = createBlock("w1Hdr")
            val bWhile1Body = createBlock("w1Body")
            val bWhile2Hdr = createBlock("w2Hdr")
            val bWhile2Body = createBlock("w2Body")
            val bSw = createBlock("sw")
            val bSwDef = createBlock("swDef")
            val bTry1 = createBlock("try1")
            val bFin1 = createBlock("fin1")
            val bTry2 = createBlock("try2")
            val bFin2 = createBlock("fin2")

            val rFlag = allocReg(DynamoType.Bool)
            val rLimit = allocReg(DynamoType.F64)
            val rCur = allocReg(DynamoType.F64)
            val rStep = allocReg(DynamoType.F64)
            val rCmp = allocReg(DynamoType.Bool)
            val rKey = allocReg(DynamoType.I64)
            val rRet = allocReg(DynamoType.I64)

            switchToBlock(bInit)
            loadParam(rFlag, 0)
            loadParam(rLimit, 1)
            constF64(rCur, 0.0)
            constF64(rStep, 1.0)
            constI64(rKey, 42L)
            constI64(rRet, 7L)
            jump(bWhile1Hdr)

            // Header has ONLY BRANCH_IF_TRUE -> inlineCondCheck=true & nonNops.size == 0
            switchToBlock(bWhile1Hdr)
            branchIfTrue(rFlag, bWhile1Body, bWhile2Hdr)

            switchToBlock(bWhile1Body)
            constBool(rFlag, false)
            jump(bWhile1Hdr)

            // Header has CMP_F64 + BRANCH_IF_FALSE -> inlineCmpExpr CMP_F64 + inverted BRANCH_IF_FALSE
            switchToBlock(bWhile2Hdr)
            cmpF64(rCmp, rCur, rLimit, DynamoCmpPredicate.GE)
            branchIfFalse(rCmp, bWhile2Body, bSw)

            switchToBlock(bWhile2Body)
            addF64(rCur, rCur, rStep)
            jump(bWhile2Hdr)

            // Switch with 0 arms and non-empty default
            switchToBlock(bSw)
            switchTable(rKey, LongArray(0), IntArray(0), bSwDef)

            switchToBlock(bSwDef)
            branchIfTrue(rCmp, bTry1, bTry2)

            // Try with finally containing RETURN_VOID
            addTryRegion(bTry1, bTry1, catchBlock = -1, finallyBlock = bFin1)
            switchToBlock(bTry1)
            jump(bFin1)
            switchToBlock(bFin1)
            retVoid()

            // Try with finally containing RETURN (non-RETURN_VOID in finally)
            addTryRegion(bTry2, bTry2, catchBlock = -1, finallyBlock = bFin2)
            switchToBlock(bTry2)
            jump(bFin2)
            switchToBlock(bFin2)
            ret(rRet)
        }.build()

        // Try-finally with non-RETURN_VOID in finally + all throwable catch types + LeafEx + DeadEx
        val tryCatchTypesFn = DynamoIrBuilder(
            id = "tryCatchTypesFn",
            name = "tryCatchTypesFn",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val throwableFqns = listOf(
                "Throwable",
                "Exception",
                "RuntimeException",
                "IllegalStateException",
                "IllegalArgumentException",
                "NullPointerException",
                "IndexOutOfBoundsException",
                "UnsupportedOperationException",
                "ArithmeticException",
                "Error",
                "java.io.IOException",
                "com.example.jgap.LeafEx"
            )
            val bEntry = createBlock("entry")
            val bAfter = createBlock("after")
            val bFin = createBlock("fin")
            val rRes = allocReg(DynamoType.I32)
            val rEx = allocReg(DynamoType.Dynamic)
            val rThrown = allocReg(DynamoType.Dynamic)

            switchToBlock(bEntry)
            constI32(rRes, 1)
            throwEx(rThrown)

            for ((idx, fqn) in throwableFqns.withIndex()) {
                val bCatch = createBlock("c$idx")
                switchToBlock(bCatch)
                catchException(rEx)
                constI32(rRes, idx + 10)
                jump(bAfter)
                addTryRegion(bEntry, bEntry, bCatch, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = fqn)
            }

            switchToBlock(bFin)
            ret(rRes)

            switchToBlock(bAfter)
            ret(rRes)
        }.build()

        val deadExTryFn = DynamoIrBuilder(
            id = "deadExTryFn",
            name = "deadExTryFn",
            returnType = DynamoType.I32
        ).apply {
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")
            val rRes = allocReg(DynamoType.I32)
            val rEx = allocReg(DynamoType.Dynamic)
            val rThrown = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bTry, bCatch, catchReg = rEx, catchTypeFqn = "com.example.jgap.DeadEx")
            switchToBlock(bTry)
            throwEx(rThrown)
            switchToBlock(bCatch)
            catchException(rEx)
            constI32(rRes, 99)
            ret(rRes)
        }.build()

        val leafExTryFn = DynamoIrBuilder(
            id = "leafExTryFn",
            name = "leafExTryFn",
            returnType = DynamoType.I32
        ).apply {
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")
            val rRes = allocReg(DynamoType.I32)
            val rEx = allocReg(DynamoType.Dynamic)
            val rThrown = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bTry, bCatch, catchReg = rEx, catchTypeFqn = "com.example.jgap.LeafEx")
            switchToBlock(bTry)
            throwEx(rThrown)
            switchToBlock(bCatch)
            catchException(rEx)
            constI32(rRes, 77)
            ret(rRes)
        }.build()

        // DYN_INSTANCEOF, DYN_CAST, GUARD_TYPE across all known/unknown types
        val typeChecksFn = DynamoIrBuilder(
            id = "typeChecksFn",
            name = "typeChecksFn",
            params = listOf(DynamoParamDecl("v", DynamoType.Dynamic), DynamoParamDecl("ctor", DynamoType.Dynamic)),
            returnType = DynamoType.Bool
        ).apply {
            val bEntry = createBlock("entry")
            val rV = allocReg(DynamoType.Dynamic)
            val rCtor = allocReg(DynamoType.Dynamic)
            val rBool = allocReg(DynamoType.Bool)
            val rCastOut = allocReg(DynamoType.Dynamic)

            switchToBlock(bEntry)
            loadParam(rV, 0)
            loadParam(rCtor, 1)

            val instanceOfFqns = listOf(
                "com.example.jgap.GapIface",
                "com.example.jgap.GapEnum",
                "String", "Int", "Long", "Double", "Float", "Short", "Byte", "Boolean",
                "Throwable", "Exception", "RuntimeException", "IllegalStateException",
                "IllegalArgumentException", "NullPointerException", "IndexOutOfBoundsException",
                "UnsupportedOperationException", "ArithmeticException", "Error",
                "java.io.IOException", "java.io.Serializable",
                "java.util.List", "java.util.Map", "java.util.Set",
                "com.unknown.Ghost"
            )
            for (fqn in instanceOfFqns) {
                dynInstanceOf(rBool, rV, targetReg = -1, typeName = fqn)
            }
            dynInstanceOf(rBool, rV, targetReg = rCtor, typeName = "com.unknown.Dynamic")
            dynInstanceOf(rBool, rV, targetReg = rCtor, typeName = null)
            dynInstanceOf(rBool, rV, targetReg = -1, typeName = null)

            dynCast(rCastOut, rV, DynamoType.Ref("String"))
            dynCast(rCastOut, rV, DynamoType.Ref("com.unknown.Ghost"))
            dynCast(rCastOut, rV, DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)))
            dynCast(rCastOut, rV, DynamoType.GenericRef("com.unknown.Box", listOf(DynamoType.Str)))
            dynCast(rCastOut, rV, DynamoType.I32)

            // GUARD_TYPE chain covering all DynamoType branches + dst >= 0 && dst != srcA
            val guardTypes = listOf(
                DynamoType.Void,
                DynamoType.Dynamic,
                DynamoType.Bool,
                DynamoType.I8,
                DynamoType.U8,
                DynamoType.I16,
                DynamoType.I32,
                DynamoType.I64,
                DynamoType.F32,
                DynamoType.F64,
                DynamoType.Str,
                DynamoType.ArrayOf(DynamoType.I32),
                DynamoType.MapOf(DynamoType.Str, DynamoType.I32),
                DynamoType.ByRef(DynamoType.I32),
                DynamoType.Nullable(DynamoType.I32),
                DynamoType.Nullable(DynamoType.TypeVar("T")),
                DynamoType.Union(emptyList()),
                DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)),
                DynamoType.Union(listOf(DynamoType.I32, DynamoType.TypeVar("T"))),
                DynamoType.Ref("String"),
                DynamoType.Ref("com.unknown.Ghost"),
                DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)),
                DynamoType.GenericRef("com.unknown.Box", listOf(DynamoType.Str)),
                DynamoType.Tuple(listOf(DynamoType.Str, DynamoType.I32)),
                DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str),
                DynamoType.TypeVar("K")
            )
            var curBlock = bEntry
            for ((idx, gType) in guardTypes.withIndex()) {
                val bPass = createBlock("gp$idx")
                val bFail = createBlock("gf$idx")
                switchToBlock(curBlock)
                val rGuardDst = if (idx % 2 == 0) allocReg(DynamoType.Dynamic) else -1
                emit(
                    DynamoInstruction(
                        DynamoOpcode.GUARD_TYPE,
                        dst = rGuardDst,
                        srcA = rV,
                        targetBlock = bPass,
                        falseBlock = bFail,
                        typeArg = gType
                    )
                )
                switchToBlock(bFail)
                constBool(rBool, false)
                ret(rBool)
                curBlock = bPass
            }
            switchToBlock(curBlock)
            constBool(rBool, true)
            ret(rBool)
        }.build()

        // Separate single-instruction DYN_CAST & GUARD_TYPE functions for functionNeedsHooks branches
        val hookCheckFns = listOf(
            DynamoIrBuilder("castKnownRef", "castKnownRef", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Ref("String")).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.Ref("String"))
                loadParam(r0, 0); dynCast(r1, r0, DynamoType.Ref("String")); ret(r1)
            }.build(),
            DynamoIrBuilder("castKnownGen", "castKnownGen", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Dynamic).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.Dynamic)
                loadParam(r0, 0); dynCast(r1, r0, DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str))); ret(r1)
            }.build(),
            DynamoIrBuilder("castPrimitive", "castPrimitive", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.I32).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.I32)
                loadParam(r0, 0); dynCast(r1, r0, DynamoType.I32); ret(r1)
            }.build(),
            DynamoIrBuilder("guardNoHooks", "guardNoHooks", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Bool).apply {
                val b0 = createBlock("b0"); val b1 = createBlock("b1"); val b2 = createBlock("b2")
                val r0 = allocReg(DynamoType.Dynamic); val rRes = allocReg(DynamoType.Bool)
                switchToBlock(b0); loadParam(r0, 0); guardType(r0, DynamoType.Nullable(DynamoType.I32), b1, b2)
                switchToBlock(b1); constBool(rRes, true); ret(rRes)
                switchToBlock(b2); constBool(rRes, false); ret(rRes)
            }.build(),
            DynamoIrBuilder("guardNeedsHooksUnion", "guardNeedsHooksUnion", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Bool).apply {
                val b0 = createBlock("b0"); val b1 = createBlock("b1"); val b2 = createBlock("b2")
                val r0 = allocReg(DynamoType.Dynamic); val rRes = allocReg(DynamoType.Bool)
                switchToBlock(b0); loadParam(r0, 0); guardType(r0, DynamoType.Union(listOf(DynamoType.I32, DynamoType.Tuple(listOf(DynamoType.Str)))), b1, b2)
                switchToBlock(b1); constBool(rRes, true); ret(rRes)
                switchToBlock(b2); constBool(rRes, false); ret(rRes)
            }.build(),
            DynamoIrBuilder("guardNeedsHooksGen", "guardNeedsHooksGen", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Bool).apply {
                val b0 = createBlock("b0"); val b1 = createBlock("b1"); val b2 = createBlock("b2")
                val r0 = allocReg(DynamoType.Dynamic); val rRes = allocReg(DynamoType.Bool)
                switchToBlock(b0); loadParam(r0, 0); guardType(r0, DynamoType.GenericRef("com.unknown.Gen", listOf(DynamoType.Str)), b1, b2)
                switchToBlock(b1); constBool(rRes, true); ret(rRes)
                switchToBlock(b2); constBool(rRes, false); ret(rRes)
            }.build(),
            DynamoIrBuilder("guardKnownGen", "guardKnownGen", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Bool).apply {
                val b0 = createBlock("b0"); val b1 = createBlock("b1"); val b2 = createBlock("b2")
                val r0 = allocReg(DynamoType.Dynamic); val rRes = allocReg(DynamoType.Bool)
                switchToBlock(b0); loadParam(r0, 0); guardType(r0, DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)), b1, b2)
                switchToBlock(b1); constBool(rRes, true); ret(rRes)
                switchToBlock(b2); constBool(rRes, false); ret(rRes)
            }.build()
        )

        // Generator with IC slots, BRANCH_IF_FALSE, SWITCH_TABLE (2 arms + default), RETURN, and non-yield trailing block
        val genFullFn = DynamoIrBuilder(
            id = "genFullFn",
            name = "genFullFn",
            params = listOf(DynamoParamDecl("b", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I32,
            isGenerator = true
        ).apply {
            allocIcSlot("slotA")
            allocIcSlot("slotB")
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val bDef = createBlock("bDef")
            val rB = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rV = allocReg(DynamoType.I32)
            val rY = allocReg(DynamoType.I32)

            switchToBlock(b0)
            loadParam(rB, 0)
            loadParam(rK, 1)
            branchIfFalse(rB, b1, b2)

            switchToBlock(b1)
            constI32(rV, 10)
            yieldValue(rY, rV)
            ret(rV)

            switchToBlock(b2)
            switchTable(rK, longArrayOf(1L, 2L), intArrayOf(b1, b3), bDef)

            switchToBlock(b3)
            constI32(rV, 30)
            yieldValue(rY, rV)
            // No terminator after YIELD -> hits non-yield non-terminator fallback if another instr follows
            constI32(rV, 31)

            switchToBlock(bDef)
            constI32(rV, 99)
            yieldValue(rY, rV)
            retVoid()
        }.build()

        // Empty-blocks generator
        val emptyGenFn = DynamoFunctionDecl(
            id = "emptyGenFn",
            name = "emptyGenFn",
            isGenerator = true,
            returnType = DynamoType.Void,
            blocks = emptyList(),
            registerCount = 0,
            registerTypes = emptyList()
        )

        // Irreducible CFGs:
        // 1) non-async Void returning via RETURN
        val irrVoidRetFn = DynamoIrBuilder(
            id = "irrVoidRetFn",
            name = "irrVoidRetFn",
            params = listOf(DynamoParamDecl("b", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val b4 = createBlock("b4")
            val rB = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rDummy = allocReg(DynamoType.I32)
            switchToBlock(b0); loadParam(rB, 0); loadParam(rK, 1); constI32(rDummy, 0); branchIfFalse(rB, b1, b2)
            switchToBlock(b1); branchIfTrue(rB, b2, b3)
            switchToBlock(b2); switchTable(rK, longArrayOf(1L, 2L), intArrayOf(b1, b3), b4)
            switchToBlock(b3); ret(rDummy)
            switchToBlock(b4); retVoid()
        }.build()

        // 2) async Void returning via RETURN (hits forceNullForVoidReturn) + async Str returning via RETURN (non-primitive)
        val irrAsyncVoidRetFn = DynamoIrBuilder(
            id = "irrAsyncVoidRetFn",
            name = "irrAsyncVoidRetFn",
            params = listOf(DynamoParamDecl("b", DynamoType.Bool)),
            returnType = DynamoType.Void,
            isAsync = true
        ).apply {
            val b0 = createBlock("b0"); val b1 = createBlock("b1"); val b2 = createBlock("b2"); val b3 = createBlock("b3")
            val rB = allocReg(DynamoType.Bool); val rDummy = allocReg(DynamoType.Dynamic)
            switchToBlock(b0); loadParam(rB, 0); constNull(rDummy); branchIfTrue(rB, b1, b2)
            switchToBlock(b1); branchIfTrue(rB, b2, b3)
            switchToBlock(b2); jump(b1)
            switchToBlock(b3); ret(rDummy)
        }.build()

        val asyncStrRetFn = DynamoIrBuilder(
            id = "asyncStrRetFn",
            name = "asyncStrRetFn",
            params = listOf(DynamoParamDecl("s", DynamoType.Str)),
            returnType = DynamoType.Str,
            isAsync = true
        ).apply {
            createBlock("e"); val r = allocReg(DynamoType.Str); loadParam(r, 0); ret(r)
        }.build()

        val ns = DynamoNamespaceDecl(
            name = "GapNs",
            interfaces = listOf(
                DynamoInterfaceDecl(name = "ProtNsIface", visibility = DynamoVisibility.PROTECTED),
                DynamoInterfaceDecl(name = "PrivNsIface", visibility = DynamoVisibility.PRIVATE)
            ),
            enums = listOf(
                DynamoEnumDecl(name = "ProtNsEnum", visibility = DynamoVisibility.PROTECTED, entries = listOf(DynamoEnumEntryDecl("A")))
            )
        )

        val mod = DynamoModule(
            name = "JavaGapMod",
            packageName = "com.example.jgap",
            interfaces = listOf(apiIface),
            enums = listOf(statusEnum),
            classes = listOf(midEx, leafEx, deadBase, deadEx, boxCls),
            namespaces = listOf(ns),
            functions = listOf(
                virtualCallFn,
                directCtorFn,
                wrongArityCtorFn,
                unknownCtorFn,
                opcodesFn,
                structurerEdgesFn,
                tryCatchTypesFn,
                deadExTryFn,
                leafExTryFn,
                typeChecksFn,
                genFullFn,
                emptyGenFn,
                irrVoidRetFn,
                irrAsyncVoidRetFn,
                asyncStrRetFn
            ) + hookCheckFns
        )

        val files = emitter.emitModule(mod)
        val modJava = files.getValue("com/example/jgap/JavaGapModModule.java")
        val boxJava = files.getValue("com/example/jgap/Box.java")
        val ifaceJava = files.getValue("com/example/jgap/GapIface.java")
        val enumJava = files.getValue("com/example/jgap/GapEnum.java")

        expect(ifaceJava).toContain("public interface GapIface<T>")
        expect(enumJava).toContain("enum GapEnum")
        expect(boxJava).toContain("public final <T, U> void voidOp(@Deprecated int p)")
        expect(boxJava).toContain("protected static class ProtNested")
        expect(boxJava).toContain("private static class PrivNested")
        expect(modJava).toContain("private final com.nexustools.jitdynamo.spi.DynamoPolymorphicIC[] __icSlots = new com.nexustools.jitdynamo.spi.DynamoPolymorphicIC[]")
        expect(modJava).toContain("__hooks.allocCell(")
        expect(modJava).toContain("__hooks.loadCell(")
        expect(modJava).toContain("__hooks.storeCell(")
        expect(modJava).toContain("__hooks.newObject(null)")
        expect(modJava).toContain("__hooks.newArray(")
        expect(modJava).toContain("java.util.function.Function<Object[], Object>")
        expect(modJava).toContain("instanceof com.example.jgap.GapIface")
        expect(modJava).toContain("instanceof com.example.jgap.GapEnum")
        expect(modJava).toContain("catch (com.example.jgap.LeafEx __thrown)")
        expect(modJava).toContain("return null;")
        expect(modJava).toContain("'\\''")
        expect(modJava).toContain("'\\\\'")
        expect(modJava).toContain("'\\n'")
        expect(modJava).toContain("'\\r'")
        expect(modJava).toContain("'\\t'")
    }
}
