package com.nexustools.jitdynamo.aot.kotlin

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
val kotlinAotCoverageGapTestSuite = jestSuite("KotlinAotCoverageGapTest") {
    it("sanitizerCoversDigitBoundsKeywordsRawIdsAndBlankPackages") {
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("")).toBe("_unnamed")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("0abc")).toBe("_0abc")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("9abc")).toBe("_9abc")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier(":abc")).toBe("_abc")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier(" abc")).toBe("_abc")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("a_Z09")).toBe("a_Z09")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("a-b#c")).toBe("a_b_c")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("class")).toBe("`class`")
        expect(KotlinIdentifierSanitizer.sanitizeRawIdentifier("class")).toBe("class_")
        expect(KotlinIdentifierSanitizer.sanitizeRawIdentifier("plainName")).toBe("plainName")
        expect(KotlinIdentifierSanitizer.sanitizePackageName("")).toBe("")
        expect(KotlinIdentifierSanitizer.sanitizePackageName("   ")).toBe("")
        expect(KotlinIdentifierSanitizer.sanitizePackageName("com..example.class..v1")).toBe("com.example.`class`.v1")
        expect(KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("..")).toBe("_Unnamed")
        expect(KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("Single")).toBe("Single")
        expect(KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("com.pkg.class")).toBe("com.pkg.class_")
    }

    it("typeMapperCoversBooleanArrayMutableCollectionsNullableUnionAndFullCoercionMatrix") {
        val allRefAliases = listOf(
            "java.lang.Object" to "Any",
            "kotlin.Any" to "Any",
            "Any" to "Any",
            "java.lang.String" to "String",
            "kotlin.String" to "String",
            "String" to "String",
            "kotlin.Byte" to "Byte",
            "java.lang.Byte" to "Byte",
            "kotlin.UByte" to "UByte",
            "kotlin.Short" to "Short",
            "java.lang.Short" to "Short",
            "kotlin.Int" to "Int",
            "java.lang.Integer" to "Int",
            "kotlin.Long" to "Long",
            "java.lang.Long" to "Long",
            "kotlin.Float" to "Float",
            "java.lang.Float" to "Float",
            "kotlin.Double" to "Double",
            "java.lang.Double" to "Double",
            "kotlin.Boolean" to "Boolean",
            "java.lang.Boolean" to "Boolean",
            "kotlin.Unit" to "Unit",
            "java.lang.Void" to "Unit",
            "kotlin.ByteArray" to "ByteArray",
            "kotlin.IntArray" to "IntArray",
            "kotlin.LongArray" to "LongArray",
            "kotlin.DoubleArray" to "DoubleArray",
            "kotlin.FloatArray" to "FloatArray",
            "kotlin.ShortArray" to "ShortArray",
            "kotlin.BooleanArray" to "BooleanArray",
            "java.util.List" to "List",
            "kotlin.collections.List" to "List",
            "kotlin.collections.MutableList" to "MutableList",
            "java.util.Map" to "Map",
            "kotlin.collections.Map" to "Map",
            "kotlin.collections.MutableMap" to "MutableMap",
            "java.util.Set" to "Set",
            "kotlin.collections.Set" to "Set",
            "kotlin.collections.MutableSet" to "MutableSet",
            "com.acme.Widget" to "com.acme.Widget"
        )
        for ((src, expected) in allRefAliases) {
            expect(KotlinTypeMapper.mapRefType(src)).toBe(expected)
        }

        expect(KotlinTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Void, DynamoType.Dynamic)))).toBe("Any?")
        expect(KotlinTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Void, DynamoType.Nullable(DynamoType.I32))))).toBe("Int?")
        expect(KotlinTypeMapper.mapType(DynamoType.Union(emptyList()))).toBe("Any?")
        expect(KotlinTypeMapper.mapType(DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str, isAsync = true))).toBe("suspend (Int) -> String")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Void))).toBe("Array<Any?>")
        expect(KotlinTypeMapper.mapType(DynamoType.ByRef(DynamoType.Void))).toBe("Array<Any?>")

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
            DynamoType.Ref("Any"),
            DynamoType.Ref("com.acme.Custom"),
            DynamoType.ArrayOf(DynamoType.I32)
        )
        for (from in fromTypes) {
            for (to in toTypes) {
                expect(KotlinTypeMapper.coerceExpr("v", from, to).isNotEmpty()).toBe(true)
            }
        }
    }

    it("emitsTypeParamsAnnotationsVisibilitiesVariadicsGuardsAndStateMachineEdges") {
        val emitter = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0)
        expect(emitter.optimizationLevel).toBe(DynamoOptimizationLevel.O0)
        expect(emitter.customPasses.isEmpty()).toBe(true)
        expect(emitter.intrinsicRegistry != null).toBe(true)

        val apiIface = DynamoInterfaceDecl(
            name = "KtGapIface",
            packageName = "com.example.ktgap",
            visibility = DynamoVisibility.PROTECTED,
            typeParameters = listOf("T"),
            methods = listOf(
                DynamoMethodDecl(
                    name = "genericPing",
                    function = DynamoIrBuilder("genericPing", "genericPing", returnType = DynamoType.Void, typeParameters = listOf("M")).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            )
        )

        val modeEnum = DynamoEnumDecl(
            name = "KtGapEnum",
            packageName = "com.example.ktgap",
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

        val midEx = DynamoClassDecl(name = "MidEx", packageName = "com.example.ktgap", superClass = "Exception")
        val leafEx = DynamoClassDecl(name = "LeafEx", packageName = "com.example.ktgap", superClass = "com.example.ktgap.MidEx")
        val deadBase = DynamoClassDecl(name = "DeadBase", packageName = "com.example.ktgap")
        val deadEx = DynamoClassDecl(name = "DeadEx", packageName = "com.example.ktgap", superClass = "com.example.ktgap.DeadBase")

        val boxCls = DynamoClassDecl(
            name = "KtBox",
            packageName = "com.example.ktgap",
            modifiers = setOf(DynamoModifier.OPEN),
            fields = listOf(
                DynamoFieldDecl("value", DynamoType.I32, initialValue = "12", hasExplicitInitializer = true),
                DynamoFieldDecl("nullableRef", DynamoType.Ref("com.example.ktgap.KtGapIface")), // initExpr=="null" -> KtGapIface?
                DynamoFieldDecl("bStr", DynamoType.Bool, initialValue = "true", hasExplicitInitializer = true),
                DynamoFieldDecl("i8Str", DynamoType.I8, initialValue = "bad", hasExplicitInitializer = true),
                DynamoFieldDecl("u8Str", DynamoType.U8, initialValue = "bad", hasExplicitInitializer = true),
                DynamoFieldDecl("i16Str", DynamoType.I16, initialValue = "bad", hasExplicitInitializer = true),
                DynamoFieldDecl("i64Str", DynamoType.I64, initialValue = "99", hasExplicitInitializer = true),
                DynamoFieldDecl("f32Str", DynamoType.F32, initialValue = "1.5", hasExplicitInitializer = true),
                DynamoFieldDecl("f64Str", DynamoType.F64, initialValue = "bad", hasExplicitInitializer = true)
            ),
            constants = mapOf(
                "MIXED" to listOf(null, 1.toByte(), 2.toShort(), emptyMap<Any?, Any?>(), mapOf(null to "skip", "k" to "v"))
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("KtBox_init1", "KtBox", listOf(DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    name = "voidOp",
                    modifiers = setOf(DynamoModifier.FINAL, DynamoModifier.OVERRIDE),
                    function = DynamoIrBuilder(
                        id = "KtBox_voidOp",
                        name = "voidOp",
                        params = listOf(
                            DynamoParamDecl("p", DynamoType.I32, annotations = listOf(DynamoAnnotation("Deprecated"))),
                            DynamoParamDecl("restDyn", DynamoType.ArrayOf(DynamoType.Str), isVariadic = true)
                        ),
                        returnType = DynamoType.Void,
                        typeParameters = listOf("T", "U")
                    ).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("com.example.ktgap.KtBox"))
                        val rAlias = allocReg(DynamoType.Dynamic)
                        val rField = allocReg(DynamoType.I32)
                        val rMoved = allocReg(DynamoType.I32)
                        val rBool = allocReg(DynamoType.Bool)
                        val rOutOfRange = allocReg(DynamoType.I32)
                        val rVarDyn = allocReg(DynamoType.Dynamic)
                        val rVarTyped = allocReg(DynamoType.ArrayOf(DynamoType.Str))
                        loadThis(rThis)
                        move(rAlias, rThis)
                        getField(rField, rAlias, "value")
                        move(rMoved, rField)
                        constBool(rBool, true)
                        loadParam(rOutOfRange, 9)
                        loadParam(rVarDyn, 1)
                        loadParam(rVarTyped, 1)
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "finalOnly",
                    modifiers = setOf(DynamoModifier.FINAL),
                    function = DynamoIrBuilder("KtBox_finalOnly", "finalOnly", returnType = DynamoType.Void).apply {
                        createBlock("e")
                        val rThis = allocReg(DynamoType.Ref("com.example.ktgap.KtBox"))
                        val rAlias = allocReg(DynamoType.Dynamic)
                        val rTmp = allocReg(DynamoType.Dynamic)
                        loadThis(rThis)
                        move(rAlias, rThis)
                        callVirtual(rTmp, rAlias, "voidOp", intArrayOf(allocReg(DynamoType.I32)))
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "privMethod",
                    visibility = DynamoVisibility.PRIVATE,
                    function = DynamoIrBuilder("KtBox_priv", "privMethod", returnType = DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "extMethod",
                    modifiers = setOf(DynamoModifier.EXTERN),
                    function = DynamoIrBuilder("KtBox_ext", "extMethod", returnType = DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            ),
            nestedClasses = listOf(
                DynamoClassDecl(name = "ProtNested", visibility = DynamoVisibility.PROTECTED),
                DynamoClassDecl(name = "PrivNested", visibility = DynamoVisibility.PRIVATE)
            )
        )

        val ns = DynamoNamespaceDecl(
            name = "KtGapNs",
            interfaces = listOf(
                DynamoInterfaceDecl(name = "ProtNsIface", visibility = DynamoVisibility.PROTECTED),
                DynamoInterfaceDecl(name = "PrivNsIface", visibility = DynamoVisibility.PRIVATE)
            ),
            enums = listOf(
                DynamoEnumDecl(name = "ProtNsEnum", visibility = DynamoVisibility.PROTECTED, entries = listOf(DynamoEnumEntryDecl("A")))
            )
        )

        val virtualCallFn = DynamoIrBuilder(
            id = "virtualCallFn",
            name = "virtualCallFn",
            params = listOf(
                DynamoParamDecl("iface", DynamoType.Ref("com.example.ktgap.KtGapIface")),
                DynamoParamDecl("en", DynamoType.Ref("com.example.ktgap.KtGapEnum")),
                DynamoParamDecl("box", DynamoType.Ref("com.example.ktgap.KtBox"))
            ),
            returnType = DynamoType.Void,
            typeParameters = listOf("E")
        ).apply {
            createBlock("entry")
            val rI = allocReg(DynamoType.Ref("com.example.ktgap.KtGapIface"))
            val rE = allocReg(DynamoType.Ref("com.example.ktgap.KtGapEnum"))
            val rB = allocReg(DynamoType.Ref("com.example.ktgap.KtBox"))
            val rTmp = allocReg(DynamoType.Dynamic)
            loadParam(rI, 0)
            loadParam(rE, 1)
            loadParam(rB, 2)
            callVirtual(rTmp, rI, "genericPing")
            callVirtual(rTmp, rE, "doVoid")
            callVirtual(rTmp, rB, "missingMethod")
            retVoid()
        }.build()

        val staticLoadThisAndOpcodesFn = DynamoIrBuilder(
            id = "staticLoadThisAndOpcodes",
            name = "staticLoadThisAndOpcodes",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("y", DynamoType.F64)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Dynamic)
            val rX = allocReg(DynamoType.F64)
            val rY = allocReg(DynamoType.F64)
            val rAdd = allocReg(DynamoType.F64)
            val rSub = allocReg(DynamoType.F64)
            val rNe = allocReg(DynamoType.Bool)
            val rGt = allocReg(DynamoType.Bool)
            val rObj = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.Dynamic)
            val rCell0 = allocReg(DynamoType.Dynamic)
            val rCell1 = allocReg(DynamoType.Dynamic)
            val rCellVal = allocReg(DynamoType.Dynamic)
            loadThis(rThis)
            loadParam(rX, 0)
            loadParam(rY, 1)
            addF64(rAdd, rX, rY)
            subF64(rSub, rAdd, rY)
            cmpF64(rNe, rX, rY, DynamoCmpPredicate.NE)
            cmpF64(rGt, rX, rY, DynamoCmpPredicate.GT)
            newObject(rObj, null)
            newArray(rArr, intArrayOf(rObj))
            allocCell(rCell0, -1)
            allocCell(rCell1, rObj)
            storeCell(rCell1, rArr)
            loadCell(rCellVal, rCell1)
            for (delim in listOf('\'', '\\', '\n', '\r', '\t', '/')) {
                val rRx = allocReg(DynamoType.Dynamic)
                loadPrecompiledRegex(rRx, DynamoRegexDescriptor("a", delimiter = delim))
            }
            ret(rCellVal)
        }.build()

        val structurerEdgesFn = DynamoIrBuilder(
            id = "structurerEdges",
            name = "structurerEdges",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool), DynamoParamDecl("limit", DynamoType.F64)),
            returnType = DynamoType.I64
        ).apply {
            val bInit = createBlock("init")
            val bW1Hdr = createBlock("w1Hdr")
            val bW1Body = createBlock("w1Body")
            val bW2Hdr = createBlock("w2Hdr")
            val bW2Body = createBlock("w2Body")
            val bTry1 = createBlock("try1")
            val bFin1 = createBlock("fin1")
            val bTry2 = createBlock("try2")
            val bFin2 = createBlock("fin2")

            val rFlag = allocReg(DynamoType.Bool)
            val rLimit = allocReg(DynamoType.F64)
            val rCur = allocReg(DynamoType.F64)
            val rStep = allocReg(DynamoType.F64)
            val rCmp = allocReg(DynamoType.Bool)
            val rRet = allocReg(DynamoType.I64)

            switchToBlock(bInit)
            loadParam(rFlag, 0)
            loadParam(rLimit, 1)
            constF64(rCur, 0.0)
            constF64(rStep, 1.0)
            constI64(rRet, 7L)
            jump(bW1Hdr)

            switchToBlock(bW1Hdr)
            branchIfTrue(rFlag, bW1Body, bW2Hdr)
            switchToBlock(bW1Body)
            constBool(rFlag, false)
            jump(bW1Hdr)

            switchToBlock(bW2Hdr)
            cmpF64(rCmp, rCur, rLimit, DynamoCmpPredicate.GE)
            branchIfFalse(rCmp, bW2Body, bTry1)
            switchToBlock(bW2Body)
            addF64(rCur, rCur, rStep)
            jump(bW2Hdr)

            addTryRegion(bTry1, bTry1, catchBlock = -1, finallyBlock = bFin1)
            switchToBlock(bTry1)
            branchIfTrue(rCmp, bFin1, bTry2)
            switchToBlock(bFin1)
            retVoid()

            addTryRegion(bTry2, bTry2, catchBlock = -1, finallyBlock = bFin2)
            switchToBlock(bTry2)
            jump(bFin2)
            switchToBlock(bFin2)
            ret(rRet)
        }.build()

        // Suspend try/catch with non-cancellation catch type (IllegalArgumentException) + all throwable types + LeafEx + DeadEx
        val suspendCatchNonCancelFn = DynamoIrBuilder(
            id = "suspCatchNonCancel",
            name = "suspCatchNonCancel",
            returnType = DynamoType.I32,
            isAsync = true
        ).apply {
            val bTry = createBlock("try")
            val bCatch = createBlock("catch")
            val rEx = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.I32)
            addTryRegion(bTry, bTry, bCatch, catchReg = rEx, catchTypeFqn = "IllegalArgumentException")
            switchToBlock(bTry); constI32(rRes, 1); ret(rRes)
            switchToBlock(bCatch); catchException(rEx); constI32(rRes, -1); ret(rRes)
        }.build()

        val tryCatchTypesFn = DynamoIrBuilder(
            id = "tryCatchTypes",
            name = "tryCatchTypes",
            returnType = DynamoType.I32
        ).apply {
            val throwableFqns = listOf(
                "Throwable", "Exception", "RuntimeException", "IllegalStateException",
                "IllegalArgumentException", "NullPointerException", "IndexOutOfBoundsException",
                "UnsupportedOperationException", "NoSuchElementException", "Error", "AssertionError",
                "com.example.ktgap.LeafEx"
            )
            val bEntry = createBlock("entry")
            val bAfter = createBlock("after")
            val rRes = allocReg(DynamoType.I32)
            val rEx = allocReg(DynamoType.Dynamic)
            val rThrown = allocReg(DynamoType.Dynamic)

            switchToBlock(bEntry); constI32(rRes, 1); throwEx(rThrown)
            for ((idx, fqn) in throwableFqns.withIndex()) {
                val bCatch = createBlock("c$idx")
                switchToBlock(bCatch); catchException(rEx); constI32(rRes, idx + 10); jump(bAfter)
                addTryRegion(bEntry, bEntry, bCatch, catchReg = rEx, catchTypeFqn = fqn)
            }
            switchToBlock(bAfter); ret(rRes)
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
            addTryRegion(bTry, bTry, bCatch, catchReg = rEx, catchTypeFqn = "com.example.ktgap.DeadEx")
            switchToBlock(bTry); throwEx(rThrown)
            switchToBlock(bCatch); catchException(rEx); constI32(rRes, 99); ret(rRes)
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
            addTryRegion(bTry, bTry, bCatch, catchReg = rEx, catchTypeFqn = "com.example.ktgap.LeafEx")
            switchToBlock(bTry); throwEx(rThrown)
            switchToBlock(bCatch); catchException(rEx); constI32(rRes, 77); ret(rRes)
        }.build()

        val typeChecksFn = DynamoIrBuilder(
            id = "typeChecks",
            name = "typeChecks",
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
                "com.example.ktgap.KtGapIface",
                "com.example.ktgap.KtGapEnum",
                "String", "Int", "Long", "Double", "Float", "Short", "Byte", "UByte", "Boolean",
                "Throwable", "Exception", "RuntimeException", "IllegalStateException",
                "IllegalArgumentException", "NullPointerException", "IndexOutOfBoundsException",
                "UnsupportedOperationException", "NoSuchElementException", "Error", "AssertionError",
                "Number", "CharSequence", "List", "Map", "Set",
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
            dynCast(rCastOut, rV, DynamoType.GenericRef("List", listOf(DynamoType.Str)))
            dynCast(rCastOut, rV, DynamoType.GenericRef("com.unknown.Box", listOf(DynamoType.Str)))
            dynCast(rCastOut, rV, DynamoType.I32)

            val guardTypes = listOf(
                DynamoType.Void, DynamoType.Dynamic, DynamoType.Bool, DynamoType.I8, DynamoType.U8,
                DynamoType.I16, DynamoType.I32, DynamoType.I64, DynamoType.F32, DynamoType.F64,
                DynamoType.Str, DynamoType.ArrayOf(DynamoType.I32), DynamoType.MapOf(DynamoType.Str, DynamoType.I32),
                DynamoType.ByRef(DynamoType.I32), DynamoType.Nullable(DynamoType.I32),
                DynamoType.Nullable(DynamoType.TypeVar("T")), DynamoType.Union(emptyList()),
                DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)),
                DynamoType.Union(listOf(DynamoType.I32, DynamoType.TypeVar("T"))),
                DynamoType.Ref("String"), DynamoType.Ref("com.unknown.Ghost"),
                DynamoType.GenericRef("List", listOf(DynamoType.Str)),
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
                switchToBlock(bFail); constBool(rBool, false); ret(rBool)
                curBlock = bPass
            }
            switchToBlock(curBlock); constBool(rBool, true); ret(rBool)
        }.build()

        // Isolated functions for functionNeedsHooks checks
        val hookCheckFns = listOf(
            DynamoIrBuilder("instKnown", "instKnown", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Bool).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.Bool)
                loadParam(r0, 0); dynInstanceOf(r1, r0, -1, "String"); ret(r1)
            }.build(),
            DynamoIrBuilder("instNullSym", "instNullSym", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Bool).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.Bool)
                loadParam(r0, 0); dynInstanceOf(r1, r0, -1, null); ret(r1)
            }.build(),
            DynamoIrBuilder("castKnownRef", "castKnownRef", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Ref("String")).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.Ref("String"))
                loadParam(r0, 0); dynCast(r1, r0, DynamoType.Ref("String")); ret(r1)
            }.build(),
            DynamoIrBuilder("castKnownGen", "castKnownGen", listOf(DynamoParamDecl("v", DynamoType.Dynamic)), DynamoType.Dynamic).apply {
                createBlock("e"); val r0 = allocReg(DynamoType.Dynamic); val r1 = allocReg(DynamoType.Dynamic)
                loadParam(r0, 0); dynCast(r1, r0, DynamoType.GenericRef("List", listOf(DynamoType.Str))); ret(r1)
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
                switchToBlock(b0); loadParam(r0, 0); guardType(r0, DynamoType.GenericRef("List", listOf(DynamoType.Str)), b1, b2)
                switchToBlock(b1); constBool(rRes, true); ret(rRes)
                switchToBlock(b2); constBool(rRes, false); ret(rRes)
            }.build(),
            DynamoIrBuilder("directCtor", "directCtor", returnType = DynamoType.Ref("com.example.ktgap.KtBox")).apply {
                createBlock("e"); val rA = allocReg(DynamoType.I32); val rD = allocReg(DynamoType.Ref("com.example.ktgap.KtBox"))
                constI32(rA, 1); newInstance(rD, "com.example.ktgap.KtBox", intArrayOf(rA)); ret(rD)
            }.build(),
            DynamoIrBuilder("wrongArityCtor", "wrongArityCtor", returnType = DynamoType.Dynamic).apply {
                createBlock("e"); val rD = allocReg(DynamoType.Dynamic)
                newInstance(rD, "com.example.ktgap.KtBox", intArrayOf()); ret(rD)
            }.build(),
            DynamoIrBuilder("unknownCtor", "unknownCtor", returnType = DynamoType.Dynamic).apply {
                createBlock("e"); val rD = allocReg(DynamoType.Dynamic)
                newInstance(rD, "com.unknown.KtBox", intArrayOf()); ret(rD)
            }.build()
        )

        // Generator with RETURN (emits return@sequence) + Irreducible CFG with BRANCH_IF_FALSE, SWITCH_TABLE, Void RETURN
        val genReturnFn = DynamoIrBuilder(
            id = "genReturn",
            name = "genReturn",
            returnType = DynamoType.I32,
            isGenerator = true
        ).apply {
            createBlock("e")
            val rV = allocReg(DynamoType.I32)
            val rY = allocReg(DynamoType.I32)
            constI32(rV, 5)
            yieldValue(rY, rV)
            ret(rV)
        }.build()

        val irrSwitchVoidFn = DynamoIrBuilder(
            id = "irrSwitchVoid",
            name = "irrSwitchVoid",
            params = listOf(DynamoParamDecl("b", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            val b0 = createBlock("b0"); val b1 = createBlock("b1"); val b2 = createBlock("b2"); val b3 = createBlock("b3"); val b4 = createBlock("b4")
            val rB = allocReg(DynamoType.Bool); val rK = allocReg(DynamoType.I64); val rD = allocReg(DynamoType.I32)
            switchToBlock(b0); loadParam(rB, 0); loadParam(rK, 1); constI32(rD, 0); branchIfFalse(rB, b1, b2)
            switchToBlock(b1); branchIfTrue(rB, b2, b3)
            switchToBlock(b2); switchTable(rK, longArrayOf(1L, 2L), intArrayOf(b1, b3), b4)
            switchToBlock(b3); ret(rD)
            switchToBlock(b4); retVoid()
        }.build()

        val mod = DynamoModule(
            name = "KtGapMod",
            packageName = "com.example.ktgap",
            interfaces = listOf(apiIface),
            enums = listOf(modeEnum),
            classes = listOf(midEx, leafEx, deadBase, deadEx, boxCls),
            namespaces = listOf(ns),
            functions = listOf(
                virtualCallFn,
                staticLoadThisAndOpcodesFn,
                structurerEdgesFn,
                suspendCatchNonCancelFn,
                tryCatchTypesFn,
                deadExTryFn,
                leafExTryFn,
                typeChecksFn,
                genReturnFn,
                irrSwitchVoidFn
            ) + hookCheckFns
        )

        val files = emitter.emitModule(mod)
        val modKt = files.getValue("com/example/ktgap/KtGapModModule.kt")
        val boxKt = files.getValue("com/example/ktgap/KtBox.kt")
        val ifaceKt = files.getValue("com/example/ktgap/KtGapIface.kt")
        val enumKt = files.getValue("com/example/ktgap/KtGapEnum.kt")

        expect(ifaceKt).toContain("fun <M> genericPing(): Unit")
        expect(enumKt).toContain("private enum class KtGapEnum")
        expect(boxKt).toContain("var nullableRef: com.example.ktgap.KtGapIface? = null")
        expect(boxKt).toContain("final override fun <T, U> voidOp(@Deprecated p: Int, vararg restDyn: String): Unit")
        expect(boxKt).toContain("protected open class ProtNested")
        expect(boxKt).toContain("private open class PrivNested")
        expect(modKt).toContain("__hooks.allocCell(")
        expect(modKt).toContain("__hooks.loadCell(")
        expect(modKt).toContain("__hooks.storeCell(")
        expect(modKt).toContain("__hooks.newObject(null)")
        expect(modKt).toContain("__hooks.newArray(")
        expect(modKt).toContain("return@sequence")
        expect(modKt).toContain("when (")
        expect(modKt).toContain("is com.example.ktgap.KtGapIface")
        expect(modKt).toContain("is com.example.ktgap.KtGapEnum")
        expect(modKt).toContain("catch (__thrown: com.example.ktgap.LeafEx)")
        expect(modKt).toContain("'\\''")
        expect(modKt).toContain("'\\\\'")
        expect(modKt).toContain("'\\n'")
        expect(modKt).toContain("'\\r'")
        expect(modKt).toContain("'\\t'")
    }
}
