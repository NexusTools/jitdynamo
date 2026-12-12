package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val javaSourceEmitterComprehensiveTestSuite = jestSuite("JavaSourceEmitterComprehensiveTest") {
    it("emitsAllOpcodesDeclarationsEnumsTryCatchClosuresAndScriptClass") {
        val baseIface = DynamoInterfaceDecl(
            name = "BaseIface",
            packageName = "",
            superInterfaces = listOf("java.io.Serializable"),
            constants = mapOf("FLAG" to true, "PI_F" to 3.14f, "NAME" to "hi", "NONE" to null),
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
            name = "UnitColor",
            packageName = "",
            interfaces = listOf("BaseIface"),
            entries = listOf(DynamoEnumEntryDecl("RED"), DynamoEnumEntryDecl("BLUE")),
            constants = mapOf("COUNT" to 2L),
            methods = listOf(
                DynamoMethodDecl(
                    "ping",
                    function = DynamoIrBuilder("UnitColor_ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "helper",
                    function = DynamoIrBuilder("UnitColor_helper", "helper", returnType = DynamoType.Dynamic).apply {
                        createBlock("entry")
                        val r0 = allocReg(DynamoType.Dynamic)
                        newObject(r0, "Box")
                        ret(r0)
                    }.build()
                )
            )
        )

        val strEnum = DynamoEnumDecl(
            name = "StrKind",
            packageName = "",
            backingType = DynamoType.Str,
            entries = listOf(DynamoEnumEntryDecl("ALPHA", "alpha"))
        )

        val fpEnum = DynamoEnumDecl(
            name = "FpKind",
            packageName = "",
            backingType = DynamoType.F64,
            entries = listOf(DynamoEnumEntryDecl("HALF", 0.5))
        )

        val emptyEnum = DynamoEnumDecl(
            name = "EmptyEnum",
            packageName = ""
        )

        val nestedClosure = DynamoIrBuilder(
            id = "nested_add",
            name = "nested_add",
            params = listOf(DynamoParamDecl("x", DynamoType.I64)),
            returnType = DynamoType.I64,
            captureNames = listOf("capVal", "capRef"),
            captureIsByRef = booleanArrayOf(false, true)
        ).apply {
            createBlock("entry")
            val rX = allocReg(DynamoType.I64)
            val rCap0 = allocReg(DynamoType.I64)
            val rCap1 = allocReg(DynamoType.Dynamic)
            val rSum = allocReg(DynamoType.I64)
            loadParam(rX, 0)
            loadEnv(rCap0, "capVal")
            loadEnv(rCap1, "capRef")
            storeEnv("capVal", rX)
            storeEnv("capRef", rX)
            addI64(rSum, rX, rCap0)
            ret(rSum)
        }.build()

        val allTypedAndControlFn = DynamoIrBuilder(
            id = "Widget_allTyped",
            name = "allTyped",
            params = listOf(DynamoParamDecl("n", DynamoType.I64), DynamoParamDecl("d", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val b0 = createBlock("entry")
            val b1 = createBlock("case1")
            val b2 = createBlock("caseDefault")
            val rN = allocReg(DynamoType.I64)
            val rD = allocReg(DynamoType.F64)
            val rI32 = allocReg(DynamoType.I32)
            val rI64 = allocReg(DynamoType.I64)
            val rF64 = allocReg(DynamoType.F64)
            val rBool = allocReg(DynamoType.Bool)
            val rStr = allocReg(DynamoType.Str)
            val rNull = allocReg(DynamoType.Dynamic)
            val rArr = allocReg(DynamoType.ArrayOf(DynamoType.I64))
            val rThis = allocReg(DynamoType.Ref("Widget"))

            switchToBlock(b0)
            nop()
            loadThis(rThis)
            loadParam(rN, 0)
            loadParam(rD, 1)
            constI32(rI32, 7)
            constI64(rI64, 9L)
            constF64(rF64, Double.NaN)
            constF64(rF64, Double.POSITIVE_INFINITY)
            constF64(rF64, Double.NEGATIVE_INFINITY)
            constF64(rF64, 2.5)
            constBool(rBool, true)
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
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.LT)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.LE)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.GT)
            cmpI64(rBool, rI64, rN, DynamoCmpPredicate.GE)
            addF64(rF64, rF64, rD)
            subF64(rF64, rF64, rD)
            mulF64(rF64, rF64, rD)
            divF64(rF64, rF64, rD)
            remF64(rF64, rF64, rD)
            negF64(rF64, rF64)
            cmpF64(rBool, rF64, rD, DynamoCmpPredicate.LT)
            convI64ToF64(rF64, rI64)
            convF64ToI64(rI64, rF64)
            convI32ToI64(rI64, rI32)
            convI64ToI32(rI32, rI64)
            newArray(rArr, intArrayOf(rI64, rN))
            setIndex(rArr, rI64, rN)
            getIndex(rI64, rArr, rI64)
            setField(rThis, "value", rI64)
            getField(rI64, rThis, "value")
            getStatic(rI64, "Widget.SVAL")
            setStatic("Widget.SVAL", rI64)
            switchTable(rN, longArrayOf(1L, 2L), intArrayOf(b1, b2), b2)

            switchToBlock(b1)
            branchIfFalse(rBool, b2, b2)

            switchToBlock(b2)
            ret(rF64)
        }.build()

        val allDynamicAndTryFn = DynamoIrBuilder(
            id = "Widget_allDyn",
            name = "allDyn",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            addNestedFunction(nestedClosure)
            val bTry = createBlock("tryBlock")
            val bCatch = createBlock("catchBlock")
            val bAfter = createBlock("afterBlock")
            addTryRegion(bTry, bTry, bCatch, catchReg = 4, catchTypeFqn = "java.lang.RuntimeException")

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
            dynBinary(DynamoOpcode.DYN_LT, rOut, rA, rB)
            dynUnary(DynamoOpcode.DYN_NEG, rOut, rA)
            emit(DynamoInstruction(DynamoOpcode.DYN_TO_BOOL, dst = rFlag, srcA = rA))
            emit(DynamoInstruction(DynamoOpcode.DYN_TYPEOF, dst = rType, srcA = rA))
            dynInstanceOf(rFlag, rA, rB, "Widget")
            dynCast(rOut, rA, DynamoType.Str)
            newObject(rOut, null)
            newArray(rOut, intArrayOf(rA, rB))
            newInstance(rOut, "Widget", intArrayOf(rA))
            newInstance(rOut, "UnknownClass", intArrayOf(rA))
            construct(rOut, rA, intArrayOf(rB))
            getField(rOut, rA, "dynProp")
            setField(rA, "dynProp", rB)
            getPropIc(rOut, rA, "icProp")
            setPropIc(rA, "icProp", rB)
            getIndex(rOut, rA, rB)
            setIndex(rA, rB, rOut)
            deleteProp(rFlag, rA, "dynProp")
            deleteIndex(rFlag, rA, rB)
            getStatic(rOut, "DynOwner.X")
            setStatic("DynOwner.X", rB)
            callDirect(rOut, "topHelper", intArrayOf(rA))
            callDirect(rOut, "unknownDirect", intArrayOf(rA))
            callVirtual(rOut, rA, "ping", intArrayOf())
            callMethodIc(rOut, rA, "icCall", intArrayOf(rB))
            callDynamic(rOut, rA, intArrayOf(rB), receiverReg = rB)
            makeClosure(rClos, "nested_add", intArrayOf(rA, rB))
            makeClosure(rClos, "externalClosure", intArrayOf())
            allocCell(rCell, rA)
            loadCell(rOut, rCell)
            storeCell(rCell, rB)
            loadEnv(rOut, "envVar")
            storeEnv("envVar", rB)
            defineEnv("envVar", rA)
            yieldValue(rOut, rA)
            awaitValue(rOut, rA)
            throwEx(rA)

            switchToBlock(bCatch)
            catchException(rEx)
            branchIfTrue(rA, bAfter, bAfter)

            switchToBlock(bAfter)
            retVoid()
        }.build()

        val abstractCls = DynamoClassDecl(
            name = "AbstractWidget",
            packageName = "",
            modifiers = setOf(DynamoModifier.ABSTRACT),
            typeParameters = listOf("T"),
            methods = listOf(
                DynamoMethodDecl(
                    "abstractOp",
                    visibility = DynamoVisibility.PROTECTED,
                    modifiers = setOf(DynamoModifier.ABSTRACT),
                    function = DynamoIrBuilder("abs", "abstractOp", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val widgetCls = DynamoClassDecl(
            name = "Widget",
            packageName = "",
            superClass = "AbstractWidget",
            interfaces = listOf("BaseIface"),
            modifiers = setOf(DynamoModifier.FINAL),
            fields = listOf(
                DynamoFieldDecl("value", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 1L, hasExplicitInitializer = true),
                DynamoFieldDecl("ro", DynamoType.I32, DynamoVisibility.PRIVATE, setOf(DynamoModifier.READONLY))
            ),
            staticFields = listOf(
                DynamoFieldDecl("SVAL", DynamoType.I64, DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), initialValue = 5L, hasExplicitInitializer = true)
            ),
            constants = mapOf("C_STR" to "hello"),
            constructors = listOf(
                DynamoConstructorDecl(
                    visibility = DynamoVisibility.PUBLIC,
                    function = DynamoIrBuilder("Widget_ctor", "<init>", params = listOf(DynamoParamDecl("v", DynamoType.I64)), returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        val rThis = allocReg(DynamoType.Ref("Widget"))
                        val rV = allocReg(DynamoType.I64)
                        loadThis(rThis)
                        loadParam(rV, 0)
                        setField(rThis, "value", rV)
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl("allTyped", function = allTypedAndControlFn),
                DynamoMethodDecl("allDyn", function = allDynamicAndTryFn),
                DynamoMethodDecl(
                    "ping",
                    modifiers = setOf(DynamoModifier.OVERRIDE, DynamoModifier.FINAL),
                    function = DynamoIrBuilder("Widget_ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            ),
            staticMethods = listOf(
                DynamoMethodDecl(
                    "make",
                    visibility = DynamoVisibility.INTERNAL,
                    function = DynamoIrBuilder("Widget_make", "make", returnType = DynamoType.Void).apply {
                        createBlock("entry")
                        retVoid()
                    }.build()
                )
            )
        )

        val topHelperFn = DynamoIrBuilder(
            id = "topHelper",
            name = "topHelper",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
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
            callDirect(r0, "topHelper", intArrayOf(r0))
            retVoid()
        }.build()

        val module = DynamoModule(
            name = "Widget",
            packageName = "",
            interfaces = listOf(baseIface),
            enums = listOf(unitEnum, strEnum, fpEnum, emptyEnum),
            classes = listOf(abstractCls, widgetCls),
            functions = listOf(topHelperFn),
            topLevelInit = initFn,
            constants = mapOf("MOD_VER" to 10)
        )

        val emitted = JavaSourceEmitter().emitModule(module)
        expect("BaseIface.java" in emitted).toBe(true)
        expect("UnitColor.java" in emitted).toBe(true)
        expect("StrKind.java" in emitted).toBe(true)
        expect("FpKind.java" in emitted).toBe(true)
        expect("EmptyEnum.java" in emitted).toBe(true)
        expect("AbstractWidget.java" in emitted).toBe(true)
        expect("Widget.java" in emitted).toBe(true)
        expect("WidgetModule.java" in emitted).toBe(true)

        val widgetJava = emitted.getValue("Widget.java")
        expect(widgetJava).toContain("public final class Widget extends AbstractWidget implements BaseIface")
        expect(widgetJava).toContain("try {")
        expect(widgetJava).toContain("} catch (Throwable __thrown) {")
        expect(widgetJava).toContain("__icSlots[")
        expect(widgetJava).toContain("__dynamoNested_nested_add")
        expect(widgetJava).toContain("public final void ping()")

        val unitColorJava = emitted.getValue("UnitColor.java")
        expect(unitColorJava).toContain("public static UnitColor from(String name)")
        expect(unitColorJava).toContain("public static Object helper()")

        val fpEnumJava = emitted.getValue("FpKind.java")
        expect(fpEnumJava).toContain("Double.compare(item.value, value) == 0")

        val strEnumJava = emitted.getValue("StrKind.java")
        expect(strEnumJava).toContain("java.util.Objects.equals(item.value, value)")

        val scriptJava = emitted.getValue("WidgetModule.java")
        expect(scriptJava).toContain("public static void topLevelInit()")
        expect(scriptJava).toContain("public static Object topHelper(Object x)")
    }
}
