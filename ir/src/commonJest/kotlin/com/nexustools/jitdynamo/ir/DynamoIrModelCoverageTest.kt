package com.nexustools.jitdynamo.ir

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val dynamoIrModelCoverageSuite = jestSuite("DynamoIrModelCoverageTest") {
    fun simpleVoidFn(id: String, nested: List<DynamoFunctionDecl> = emptyList()): DynamoFunctionDecl =
        DynamoFunctionDecl(
            id = id,
            name = id,
            params = listOf(
                DynamoParamDecl(
                    name = "p",
                    type = DynamoType.I64,
                    defaultValueFunctionId = null,
                    isVariadic = false,
                    isByRef = false,
                    annotations = listOf(DynamoAnnotation("test.Ann", mapOf("k" to 1)))
                )
            ),
            returnType = DynamoType.Void,
            blocks = listOf(DynamoBasicBlock(0, "bb0", listOf(DynamoInstruction(DynamoOpcode.RETURN_VOID)))),
            registerCount = 1,
            registerTypes = listOf(DynamoType.I64),
            nestedFunctions = nested,
            sourceSpan = DynamoSourceSpan("test.kt", 1, 1, 5, 2)
        )

    it("moduleCollectsAllFunctionsAcrossTopLevelClassesEnumsAndNested") {
        val initNested = simpleVoidFn("init_nested")
        val topInit = simpleVoidFn("init", listOf(initNested))
        val topFnNested = simpleVoidFn("fn_nested")
        val topFn = simpleVoidFn("fn", listOf(topFnNested))
        val ctorFn = simpleVoidFn("ctor")
        val methodFn = simpleVoidFn("method")
        val staticMethodFn = simpleVoidFn("static_method")
        val enumMethodFn = simpleVoidFn("enum_method")
        val enumStaticFn = simpleVoidFn("enum_static")

        val cls = DynamoClassDecl(
            name = "Widget",
            packageName = "com.example",
            superClass = "BaseWidget",
            interfaces = listOf("Serializable"),
            modifiers = setOf(DynamoModifier.OPEN),
            typeParameters = listOf("T"),
            fields = listOf(
                DynamoFieldDecl(
                    name = "count",
                    type = DynamoType.I32,
                    visibility = DynamoVisibility.PRIVATE,
                    modifiers = setOf(DynamoModifier.READONLY),
                    initialValue = 0,
                    hasExplicitInitializer = true,
                    getterFunctionId = "get_count",
                    setterFunctionId = "set_count",
                    annotations = listOf(DynamoAnnotation("Field"))
                )
            ),
            staticFields = listOf(DynamoFieldDecl("INSTANCE", DynamoType.Ref("com.example.Widget"))),
            constructors = listOf(DynamoConstructorDecl(DynamoVisibility.PUBLIC, ctorFn, superArgCount = 1)),
            methods = listOf(DynamoMethodDecl("render", DynamoVisibility.PROTECTED, setOf(DynamoModifier.OVERRIDE), methodFn)),
            staticMethods = listOf(DynamoMethodDecl("create", DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), staticMethodFn)),
            constants = mapOf("VERSION" to 2),
            annotations = listOf(DynamoAnnotation("Model")),
            sourceSpan = DynamoSourceSpan("Widget.kt", 10)
        )
        val unpkgCls = DynamoClassDecl(name = "GlobalThing")
        expect(cls.qualifiedName).toBe("com.example.Widget")
        expect(unpkgCls.qualifiedName).toBe("GlobalThing")
        expect(cls.superClass).toBe("BaseWidget")
        expect(cls.fields.size).toBe(1)
        expect(cls.staticFields.size).toBe(1)
        expect(cls.constants["VERSION"]).toBe(2)

        val iface = DynamoInterfaceDecl(
            name = "Drawable",
            packageName = "com.example",
            superInterfaces = listOf("Any"),
            methods = listOf(DynamoMethodDecl("draw", function = simpleVoidFn("draw_sig"))),
            constants = mapOf("DPI" to 96)
        )
        val unpkgIface = DynamoInterfaceDecl(name = "Tag")
        expect(iface.qualifiedName).toBe("com.example.Drawable")
        expect(unpkgIface.qualifiedName).toBe("Tag")

        val en = DynamoEnumDecl(
            name = "Color",
            packageName = "com.example",
            backingType = DynamoType.I32,
            interfaces = listOf("Comparable"),
            entries = listOf(DynamoEnumEntryDecl("RED", 1), DynamoEnumEntryDecl("BLUE", 2)),
            methods = listOf(DynamoMethodDecl("hex", function = enumMethodFn)),
            staticMethods = listOf(DynamoMethodDecl("fromCode", function = enumStaticFn)),
            constants = mapOf("DEFAULT" to 1)
        )
        val unpkgEnum = DynamoEnumDecl(name = "Kind")
        expect(en.qualifiedName).toBe("com.example.Color")
        expect(unpkgEnum.qualifiedName).toBe("Kind")
        expect(en.entries.size).toBe(2)

        val module = DynamoModule(
            name = "demo",
            packageName = "com.example",
            sourceFile = "demo.src",
            classes = listOf(cls),
            interfaces = listOf(iface),
            enums = listOf(en),
            functions = listOf(topFn),
            topLevelInit = topInit,
            constants = mapOf("PI" to 3.14),
            exports = listOf("Widget"),
            metadata = mapOf("lang" to "dyn")
        )

        val allIds = module.allFunctions().map { it.id }
        expect(allIds).toEqual(
            listOf(
                "init",
                "init_nested",
                "fn",
                "fn_nested",
                "ctor",
                "method",
                "static_method",
                "enum_method",
                "enum_static"
            )
        )
    }

    it("coversInstructionFunctionDeclBlockAndTypeHelpers") {
        val i1 = DynamoInstruction(
            opcode = DynamoOpcode.SET_INDEX,
            dst = -1,
            srcA = 0,
            srcB = 1,
            srcC = 2,
            argRegs = intArrayOf(3, 4),
            typeArg = DynamoType.I64,
            line = 12
        )
        expect(i1.readRegisters()).toEqual(listOf(0, 1, 2, 3, 4))
        expect(i1.writtenRegisters()).toEqual(emptyList<Int>())
        expect(i1.successorBlocks()).toEqual(emptyList<Int>())

        val i2 = i1.copy(dst = 5)
        expect(i2.writtenRegisters()).toEqual(listOf(5))
        expect(i1).not.toEqual(i2)
        expect(i1.equals("not an instruction")).toBe(false)
        expect(i1 == i1).toBe(true)
        expect(i1.copy()).toEqual(i1)
        expect(i1.copy().hashCode()).toBe(i1.hashCode())
        expect(i1.copy(immDouble = 1.0)).not.toEqual(i1.copy(immDouble = 2.0))
        expect(i1.copy(switchKeys = longArrayOf(1L))).not.toEqual(i1)
        expect(i1.copy(switchTargets = intArrayOf(0))).not.toEqual(i1)
        expect(i1.copy(argRegs = intArrayOf(9))).not.toEqual(i1)

        val jumpNeg = DynamoInstruction(DynamoOpcode.JUMP, targetBlock = -1)
        expect(jumpNeg.successorBlocks()).toEqual(emptyList<Int>())
        val switchInstr = DynamoInstruction(
            DynamoOpcode.SWITCH_TABLE,
            srcA = 0,
            switchKeys = longArrayOf(1L, 2L),
            switchTargets = intArrayOf(1, -1),
            targetBlock = 3
        )
        expect(switchInstr.successorBlocks()).toEqual(listOf(1, 3))
        val block = DynamoBasicBlock(0, "b0", listOf(switchInstr))
        expect(block.terminatorOrNull()).toEqual(switchInstr)
        expect(block.successorIds()).toEqual(listOf(1, 3))
        val emptyBlock = DynamoBasicBlock(1, "empty", emptyList())
        expect(emptyBlock.terminatorOrNull()).toBeNull()
        expect(emptyBlock.successorIds()).toEqual(emptyList<Int>())

        val fnA = simpleVoidFn("f1").copy(
            isAsync = true,
            isGenerator = true,
            captureNames = listOf("c"),
            captureIsByRef = booleanArrayOf(true),
            icSlotNames = listOf("prop")
        )
        val fnB = fnA.copy()
        expect(fnA == fnA).toBe(true)
        expect(fnA.equals("other")).toBe(false)
        expect(fnA).toEqual(fnB)
        expect(fnA.hashCode()).toBe(fnB.hashCode())
        expect(fnA).not.toEqual(fnA.copy(id = "f2"))
        expect(fnA).not.toEqual(fnA.copy(captureIsByRef = booleanArrayOf(false)))

        expect(DynamoType.Bool.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.I32.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.I64.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.F64.isPrimitiveNumeric()).toBe(true)
        expect(DynamoType.Str.isPrimitiveNumeric()).toBe(false)
        expect(DynamoType.Bool.isIntegerLike()).toBe(true)
        expect(DynamoType.I32.isIntegerLike()).toBe(true)
        expect(DynamoType.I64.isIntegerLike()).toBe(true)
        expect(DynamoType.F64.isIntegerLike()).toBe(false)
        expect(DynamoType.F64.isFloatingPoint()).toBe(true)
        expect(DynamoType.I64.isFloatingPoint()).toBe(false)
        val fnType = DynamoType.FunctionType(listOf(DynamoType.ArrayOf(DynamoType.ByRef(DynamoType.Dynamic))), DynamoType.Void, isAsync = true)
        expect(fnType.isAsync).toBe(true)
        expect(fnType.returnType).toEqual(DynamoType.Void)
    }
}
