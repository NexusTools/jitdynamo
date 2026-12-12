package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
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
val kotlinSourceEmitterComprehensiveTestSuite = jestSuite("KotlinSourceEmitterComprehensiveTest") {
    it("emitsAllOpcodesDeclarationsModifiersTryCatchClosuresAndScriptObject") {
        val baseIface = DynamoInterfaceDecl(
            name = "BaseKtIface",
            packageName = "",
            superInterfaces = listOf("Any"),
            constants = mapOf("ENABLED" to true, "RATE" to 1.5, "LABEL" to "v1", "NONE" to null),
            methods = listOf(
                DynamoMethodDecl(
                    "ping",
                    function = DynamoIrBuilder("ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val unitEnum = DynamoEnumDecl(
            name = "UnitState",
            packageName = "",
            interfaces = listOf("BaseKtIface"),
            entries = listOf(DynamoEnumEntryDecl("IDLE"), DynamoEnumEntryDecl("BUSY")),
            constants = mapOf("MAX" to 2),
            methods = listOf(
                DynamoMethodDecl(
                    "ping",
                    function = DynamoIrBuilder("UnitState_ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "spawn",
                    function = DynamoIrBuilder("UnitState_spawn", "spawn", returnType = DynamoType.Dynamic).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.Dynamic)
                        newObject(r0, "StateBag")
                        ret(r0)
                    }.build()
                )
            )
        )

        val emptyEnum = DynamoEnumDecl(name = "EmptyKtEnum", packageName = "")

        val nestedFn = DynamoIrBuilder(
            id = "kt_nested",
            name = "kt_nested",
            params = listOf(DynamoParamDecl("v", DynamoType.I64)),
            returnType = DynamoType.I64,
            captureNames = listOf("capA", "capRef"),
            captureIsByRef = booleanArrayOf(false, true)
        ).apply {
            createBlock("entry")
            val rV = allocReg(DynamoType.I64)
            val rC0 = allocReg(DynamoType.I64)
            val rC1 = allocReg(DynamoType.Dynamic)
            val rSum = allocReg(DynamoType.I64)
            loadParam(rV, 0)
            loadEnv(rC0, "capA")
            loadEnv(rC1, "capRef")
            storeEnv("capA", rV)
            storeEnv("capRef", rV)
            addI64(rSum, rV, rC0)
            ret(rSum)
        }.build()

        val allTypedFn = DynamoIrBuilder(
            id = "Node_allTyped",
            name = "allTyped",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("d", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val b0 = createBlock("entry")
            val b1 = createBlock("c1")
            val b2 = createBlock("cDef")
            val rN = allocReg(DynamoType.I64)
            val rD = allocReg(DynamoType.F64)
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rF64 = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rNull = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.ArrayOf(DynamoType.I64))
            val rThis = allocReg(DynamoType.Ref("Node"))

            switchToBlock(b0)
            nop()
            loadThis(rThis)
            loadParam(rN, 0)
            loadParam(rD, 1)
            constI32(rI32, 3)
            constI64(rI64, 5L)
            constF64(rF64, Double.NaN)
            constF64(rF64, Double.POSITIVE_INFINITY)
            constF64(rF64, Double.NEGATIVE_INFINITY)
            constF64(rF64, 1.25)
            constBool(rBool, false)
            constStr(rStr, "ok")
            constNull(rNull)
            subI64(rI64, rN, rI64)
            mulI64(rI64, rI64, rN)
            divI64(rI64, rI64, rN)
            remI64(rI64, rI64, rN)
            negI64(rI64, rI64)
            andI64(rI64, rI64, rN)
            orI64(rI64, rI64, rN)
            xorI64(rI64, rI64, rN)
            shlI64(rI64, rI64, rN)
            shrI64(rI64, rI64, rN)
            ushrI64(rI64, rI64, rN)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.EQ)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.NE)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.LE)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.GT)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.GE)
            addF64(rF64, rF64, rD)
            subF64(rF64, rF64, rD)
            mulF64(rF64, rF64, rD)
            divF64(rF64, rF64, rD)
            remF64(rF64, rF64, rD)
            negF64(rF64, rF64)
            cmpF64(rBool, rF64, rD, DynamoCmpPredicate.GT)
            convI64ToF64(rF64, rI64)
            convF64ToI64(rI64, rF64)
            convI32ToI64(rI64, rI32)
            convI64ToI32(rI32, rI64)
            newArray(rArr, intArrayOf(rI64, rN))
            setIndex(rArr, rI64, rN)
            getIndex(rI64, rArr, rI64)
            setField(rThis, "count", rI64)
            getField(rI64, rThis, "count")
            getStatic(rI64, "Node.SCOUNT")
            setStatic("Node.SCOUNT", rI64)
            switchTable(rN, longArrayOf(1L, 2L), intArrayOf(b1, b2), b2)

            switchToBlock(b1)
            branchIfFalse(rBool, b2, b2)

            switchToBlock(b2)
            ret(rF64)
        }.build()

        val allDynFn = DynamoIrBuilder(
            id = "Node_allDyn",
            name = "allDyn",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            addNestedFunction(nestedFn)
            val bTry = createBlock("tryBlk")
            val bCatch = createBlock("catchBlk")
            val bEnd = createBlock("endBlk")
            addTryRegion(bTry, bTry, bCatch, catchReg = 4, catchTypeFqn = "IllegalStateException")

            val rA = allocReg(DynamoType.Dynamic)
            val rB = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            val rFlag = allocReg(DynamoType.Bool)
            val rEx = allocReg(DynamoType.Dynamic)
            val rCell = allocReg(DynamoType.Dynamic)
            val rClos = allocReg(DynamoType.Dynamic)
            val rType = allocReg(DynamoType.Str)

            switchToBlock(bTry)
            loadParam(rA, 0)
            loadParam(rB, 1)
            box(rOut, rA, DynamoType.Dynamic)
            unbox(rFlag, rA, DynamoType.Bool)
            dynBinary(DynamoOpcode.DYN_POW, rOut, rA, rB)
            dynBinary(DynamoOpcode.DYN_CONCAT, rOut, rA, rB)
            dynBinary(DynamoOpcode.DYN_EQ, rOut, rA, rB)
            dynUnary(DynamoOpcode.DYN_NOT, rOut, rA)
            emit(DynamoInstruction(DynamoOpcode.DYN_TO_BOOL, dst = rFlag, srcA = rA))
            emit(DynamoInstruction(DynamoOpcode.DYN_TYPEOF, dst = rType, srcA = rA))
            dynInstanceOf(rFlag, rA, rB, "Node")
            dynCast(rOut, rA, DynamoType.Str)
            newObject(rOut, null)
            newArray(rOut, intArrayOf(rA, rB))
            newInstance(rOut, "Node", intArrayOf(rA))
            newInstance(rOut, "MissingType", intArrayOf(rA))
            construct(rOut, rA, intArrayOf(rB))
            getField(rOut, rA, "dynField")
            setField(rA, "dynField", rB)
            getPropIc(rOut, rA, "icField")
            setPropIc(rA, "icField", rB)
            getIndex(rOut, rA, rB)
            setIndex(rA, rB, rOut)
            deleteProp(rFlag, rA, "dynField")
            deleteIndex(rFlag, rA, rB)
            getStatic(rOut, "Unknown.S")
            setStatic("Unknown.S", rB)
            callDirect(rOut, "topFn", intArrayOf(rA))
            callDirect(rOut, "missingFn", intArrayOf(rA))
            callVirtual(rOut, rA, "ping", intArrayOf())
            callMethodIc(rOut, rA, "icMethod", intArrayOf(rB))
            callDynamic(rOut, rA, intArrayOf(rB), receiverReg = rB)
            makeClosure(rClos, "kt_nested", intArrayOf(rA, rB))
            makeClosure(rClos, "extClosure", intArrayOf())
            allocCell(rCell, rA)
            loadCell(rOut, rCell)
            storeCell(rCell, rB)
            loadEnv(rOut, "envKey")
            storeEnv("envKey", rB)
            defineEnv("envKey", rA)
            yieldValue(rOut, rA)
            awaitValue(rOut, rA)
            throwEx(rA)

            switchToBlock(bCatch)
            catchException(rEx)
            branchIfTrue(rA, bEnd, bEnd)

            switchToBlock(bEnd)
            retVoid()
        }.build()

        val sealedBase = DynamoClassDecl(
            name = "SealedBase",
            packageName = "",
            modifiers = setOf(DynamoModifier.SEALED),
            typeParameters = listOf("T")
        )

        val abstractBase = DynamoClassDecl(
            name = "AbstractBase",
            packageName = "",
            modifiers = setOf(DynamoModifier.ABSTRACT),
            methods = listOf(
                DynamoMethodDecl(
                    "op",
                    visibility = DynamoVisibility.PROTECTED,
                    modifiers = setOf(DynamoModifier.ABSTRACT),
                    function = DynamoIrBuilder("AbstractBase_op", "op", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val nodeCls = DynamoClassDecl(
            name = "Node",
            packageName = "",
            superClass = "AbstractBase",
            interfaces = listOf("BaseKtIface"),
            modifiers = setOf(DynamoModifier.FINAL),
            fields = listOf(
                DynamoFieldDecl("count", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 2L, hasExplicitInitializer = true),
                DynamoFieldDecl("ro", DynamoType.I32, DynamoVisibility.INTERNAL, setOf(DynamoModifier.READONLY)),
                DynamoFieldDecl("priv", DynamoType.Dynamic, DynamoVisibility.PRIVATE)
            ),
            staticFields = listOf(
                DynamoFieldDecl("SCOUNT", DynamoType.I64, DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), initialValue = 3L, hasExplicitInitializer = true)
            ),
            constants = mapOf("TAG" to "node"),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("Node_init", "<init>", listOf(DynamoParamDecl("v", DynamoType.I64)), DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("Node"))
                        val rV = allocReg(DynamoType.I64)
                        loadThis(rThis)
                        loadParam(rV, 0)
                        setField(rThis, "count", rV)
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl("allTyped", function = allTypedFn),
                DynamoMethodDecl("allDyn", function = allDynFn),
                DynamoMethodDecl(
                    "ping",
                    modifiers = setOf(DynamoModifier.OVERRIDE, DynamoModifier.FINAL),
                    function = DynamoIrBuilder("Node_ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val topFn = DynamoIrBuilder(
            id = "topFn",
            name = "topFn",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic, isVariadic = false)),
            returnType = DynamoType.Dynamic,
            isAsync = true
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.Dynamic)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val initFn = DynamoIrBuilder(
            id = "__init",
            name = "__init",
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.Dynamic)
            callDirect(r0, "topFn", intArrayOf(r0))
            retVoid()
        }.build()

        val module = DynamoModule(
            name = "Node",
            packageName = "",
            interfaces = listOf(baseIface),
            enums = listOf(unitEnum, emptyEnum),
            classes = listOf(sealedBase, abstractBase, nodeCls),
            functions = listOf(topFn),
            topLevelInit = initFn,
            constants = mapOf("MOD_FLAG" to false)
        )

        val emitted = KotlinSourceEmitter().emitModule(module)
        expect("BaseKtIface.kt" in emitted).toBe(true)
        expect("UnitState.kt" in emitted).toBe(true)
        expect("EmptyKtEnum.kt" in emitted).toBe(true)
        expect("SealedBase.kt" in emitted).toBe(true)
        expect("AbstractBase.kt" in emitted).toBe(true)
        expect("Node.kt" in emitted).toBe(true)
        expect("NodeModule.kt" in emitted).toBe(true)

        val nodeKt = emitted.getValue("Node.kt")
        expect(nodeKt).toContain("class Node : AbstractBase, BaseKtIface")
        expect(nodeKt).toContain("try {")
        expect(nodeKt).toContain("} catch (__thrown: Throwable) {")
        expect(nodeKt).toContain("__icSlots[")
        expect(nodeKt).toContain("__dynamoNested_kt_nested")
        expect(nodeKt).toContain("final override fun ping(): Unit")

        val modKt = emitted.getValue("NodeModule.kt")
        expect(modKt).toContain("object NodeModule")
        expect(modKt).toContain("fun topLevelInit(): Unit")
        expect(modKt).toContain("suspend fun topFn(x: Any?): Any?")
    }

    it("emitsWave2PowFixStructuredCfgNativeIsNamespacesSequencesAndAllNewOpcodes") {
        val powAndTryFn = DynamoIrBuilder(
            id = "powAndTry",
            name = "powAndTry",
            params = listOf(DynamoParamDecl("x", DynamoType.F64), DynamoParamDecl("exp", DynamoType.F64, defaultValue = 2.0, hasDefaultValue = true)),
            returnType = DynamoType.F64
        ).apply {
            val bTry = createBlock("tryBlk")
            val bThrow = createBlock("throwBlk")
            val bOk = createBlock("okBlk")
            val bCatch = createBlock("catchBlk")
            val bFin = createBlock("finBlk")

            val rX = allocReg(DynamoType.F64)
            val rE = allocReg(DynamoType.F64)
            val rZero = allocReg(DynamoType.F64)
            val rOut = allocReg(DynamoType.F64)
            val rCond = allocReg(DynamoType.Bool)
            val rEx = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bOk, bCatch, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = "IllegalStateException")

            switchToBlock(bTry)
            loadParam(rX, 0)
            loadParam(rE, 1)
            constF64(rZero, 0.0)
            cmpF64(rCond, rX, rZero, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bThrow, bOk)

            switchToBlock(bThrow)
            val rMsg = allocReg(DynamoType.Str)
            constStr(rMsg, "neg")
            throwEx(rMsg)

            switchToBlock(bOk)
            dynBinary(DynamoOpcode.DYN_POW, rOut, rX, rE)
            ret(rOut)

            switchToBlock(bCatch)
            catchException(rEx)
            ret(rZero)

            switchToBlock(bFin)
            setStatic("kt.w2.State.RAN", rX)
            retVoid()
        }.build()

        val seqFn = DynamoIrBuilder(
            id = "seqGen",
            name = "seqGen",
            returnType = DynamoType.I32,
            isGenerator = true
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I32)
            val rOut = allocReg(DynamoType.Dynamic)
            constI32(r0, 7)
            yieldValue(rOut, r0)
            retVoid()
        }.build()

        val opsFn = DynamoIrBuilder(
            id = "w2Ops",
            name = "w2Ops",
            params = listOf(DynamoParamDecl("v", DynamoType.Dynamic), DynamoParamDecl("items", DynamoType.ArrayOf(DynamoType.Str), isVariadic = true)),
            returnType = DynamoType.Str,
            docComment = "Wave 2 opcodes",
            annotations = listOf(DynamoAnnotation("kotlin.Deprecated", mapOf("message" to "use v2")))
        ).apply {
            createBlock("entry")
            val rV = allocReg(DynamoType.Dynamic)
            val rBytes = allocReg(DynamoType.Dynamic)
            val rRegex = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rArt = allocReg(DynamoType.Dynamic)
            val rA = allocReg(DynamoType.Str)
            val rB = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            val rIs = allocReg(DynamoType.Bool)
            loadParam(rV, 0)
            constBytes(rBytes, byteArrayOf(4, 5))
            loadPrecompiledRegex(rRegex, DynamoRegexDescriptor("abc", "i", DynamoRegexDialect.ECMASCRIPT))
            loadFormatTemplate(rFmt, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s"))
            loadPrecompiledObject(rArt, DynamoPrecompiledArtifactDescriptor("tbl", "k", emptyMap()))
            constStr(rA, "a")
            constStr(rB, "b")
            dynInstanceOf(rIs, rV, rV, "com.example.ktw2.TargetItem")
            strConcatN(rOut, intArrayOf(rV, rA, rB, rBytes, rRegex, rFmt, rArt, rIs))
            val bPass = createBlock("pass")
            val bFail = createBlock("fail")
            guardType(rV, DynamoType.Ref("com.example.ktw2.TargetItem"), bPass, bFail)
            switchToBlock(bPass)
            ret(rOut)
            switchToBlock(bFail)
            ret(rA)
        }.build()

        val targetCls = DynamoClassDecl(
            name = "TargetItem",
            packageName = "com.example.ktw2",
            methods = listOf(
                DynamoMethodDecl(
                    "extCall",
                    modifiers = setOf(DynamoModifier.EXTERN),
                    function = DynamoIrBuilder("extCall", "extCall", returnType = DynamoType.I32).apply {
                        createBlock("entry")
                        val r = allocReg(DynamoType.I32)
                        constI32(r, 0)
                        ret(r)
                    }.build()
                )
            ),
            nestedClasses = listOf(DynamoClassDecl("Nested", visibility = DynamoVisibility.INTERNAL))
        )

        val ns = DynamoNamespaceDecl(
            name = "Tools",
            namespaces = listOf(DynamoNamespaceDecl("Sub", constants = mapOf("NUM" to 1))),
            functions = listOf(seqFn, opsFn)
        )

        val irreducibleFn = DynamoIrBuilder("irrKt", "irrKt", listOf(DynamoParamDecl("b", DynamoType.Bool)), DynamoType.I32).apply {
            val e = createBlock("e")
            val l = createBlock("l")
            val r = createBlock("r")
            val d = createBlock("d")
            val rB = allocReg(DynamoType.Bool)
            val r1 = allocReg(DynamoType.I32)
            switchToBlock(e)
            loadParam(rB, 0)
            constI32(r1, 1)
            branchIfTrue(rB, l, r)
            switchToBlock(l)
            branchIfTrue(rB, r, d)
            switchToBlock(r)
            branchIfTrue(rB, l, d)
            switchToBlock(d)
            ret(r1)
        }.build()

        val deadInternal = DynamoIrBuilder("deadFn", "deadFn", returnType = DynamoType.Void, isExported = false).apply {
            createBlock("entry")
            retVoid()
        }.build().copy(visibility = DynamoVisibility.INTERNAL)

        val module = DynamoModule(
            name = "KtWave2",
            packageName = "com.example.ktw2",
            classes = listOf(targetCls),
            namespaces = listOf(ns),
            functions = listOf(powAndTryFn, irreducibleFn, deadInternal),
            exportDecls = listOf(DynamoExportDecl("powAlias", "powAndTry")),
            defaultHooksFactoryFqn = "com.example.ktw2.MyHooks.create"
        )

        val emitted = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O3).emitModule(module)
        val modKt = emitted.getValue("com/example/ktw2/KtWave2Module.kt")
        expect(modKt).toContain("DYN_POW")
        expect(modKt.contains("kotlin.math.pow(")).toBe(false)
        expect(modKt).toContain("catch (__thrown: IllegalStateException)")
        expect(modKt).toContain("finally {")
        expect(modKt).toContain("@kotlin.jvm.JvmOverloads")
        expect(modKt).toContain("when (__bb)")
        expect(modKt).toContain("com.example.ktw2.MyHooks.create()")
        expect(modKt.contains("fun deadFn(")).toBe(false) // DCE removes unexported unused fn at O3

        val defaultHooksEmitted = KotlinSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O3)
            .emitModule(module.copy(defaultHooksFactoryFqn = null))
            .getValue("com/example/ktw2/KtWave2Module.kt")
        expect(defaultHooksEmitted).toContain("DynamoDefaultRuntimeHooks()")
        expect(defaultHooksEmitted.contains("kotlin.math.pow(")).toBe(false)

        val nsKt = emitted.getValue("com/example/ktw2/Tools.kt")
        expect(nsKt).toContain("object Sub")
        expect(nsKt).toContain("Sequence<Int>")
        expect(nsKt).toContain("return sequence<Int> {")
        expect(nsKt).toContain("vararg items: String")
        expect(nsKt).toContain("is com.example.ktw2.TargetItem")
        expect(nsKt).toContain("byteArrayOf(")
        expect(nsKt).toContain("resolvePrecompiledRegex")
        expect(nsKt).toContain("resolveFormatTemplate")
        expect(nsKt).toContain("resolvePrecompiledArtifact")
        expect(nsKt).toContain("concatStrings")

        val clsKt = emitted.getValue("com/example/ktw2/TargetItem.kt")
        expect(clsKt).toContain("external fun extCall(): Int")
        expect(clsKt).toContain("internal open class Nested")
    }
}
