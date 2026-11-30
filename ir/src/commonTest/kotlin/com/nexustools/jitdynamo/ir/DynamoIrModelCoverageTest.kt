package com.nexustools.jitdynamo.ir

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DynamoIrModelCoverageTest {
    private fun simpleVoidFn(id: String, nested: List<DynamoFunctionDecl> = emptyList()): DynamoFunctionDecl =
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

    @Test
    fun moduleCollectsAllFunctionsAcrossTopLevelClassesEnumsAndNested() {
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
        assertEquals("com.example.Widget", cls.qualifiedName)
        assertEquals("GlobalThing", unpkgCls.qualifiedName)
        assertEquals("BaseWidget", cls.superClass)
        assertEquals(1, cls.fields.size)
        assertEquals(1, cls.staticFields.size)
        assertEquals(2, cls.constants["VERSION"])

        val iface = DynamoInterfaceDecl(
            name = "Drawable",
            packageName = "com.example",
            superInterfaces = listOf("Any"),
            methods = listOf(DynamoMethodDecl("draw", function = simpleVoidFn("draw_sig"))),
            constants = mapOf("DPI" to 96)
        )
        val unpkgIface = DynamoInterfaceDecl(name = "Tag")
        assertEquals("com.example.Drawable", iface.qualifiedName)
        assertEquals("Tag", unpkgIface.qualifiedName)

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
        assertEquals("com.example.Color", en.qualifiedName)
        assertEquals("Kind", unpkgEnum.qualifiedName)
        assertEquals(2, en.entries.size)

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
        assertEquals(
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
            ),
            allIds
        )
    }

    @Test
    fun coversInstructionFunctionDeclBlockAndTypeHelpers() {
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
        assertEquals(listOf(0, 1, 2, 3, 4), i1.readRegisters())
        assertEquals(emptyList(), i1.writtenRegisters())
        assertEquals(emptyList(), i1.successorBlocks())

        val i2 = i1.copy(dst = 5)
        assertEquals(listOf(5), i2.writtenRegisters())
        assertNotEquals(i1, i2)
        assertFalse(i1.equals("not an instruction"))
        assertTrue(i1 == i1)
        assertEquals(i1.copy(), i1)
        assertEquals(i1.copy().hashCode(), i1.hashCode())
        assertNotEquals(i1.copy(immDouble = 1.0), i1.copy(immDouble = 2.0))
        assertNotEquals(i1.copy(switchKeys = longArrayOf(1L)), i1)
        assertNotEquals(i1.copy(switchTargets = intArrayOf(0)), i1)
        assertNotEquals(i1.copy(argRegs = intArrayOf(9)), i1)

        val jumpNeg = DynamoInstruction(DynamoOpcode.JUMP, targetBlock = -1)
        assertEquals(emptyList(), jumpNeg.successorBlocks())
        val switchInstr = DynamoInstruction(
            DynamoOpcode.SWITCH_TABLE,
            srcA = 0,
            switchKeys = longArrayOf(1L, 2L),
            switchTargets = intArrayOf(1, -1),
            targetBlock = 3
        )
        assertEquals(listOf(1, 3), switchInstr.successorBlocks())
        val block = DynamoBasicBlock(0, "b0", listOf(switchInstr))
        assertEquals(switchInstr, block.terminatorOrNull())
        assertEquals(listOf(1, 3), block.successorIds())
        val emptyBlock = DynamoBasicBlock(1, "empty", emptyList())
        assertNull(emptyBlock.terminatorOrNull())
        assertEquals(emptyList(), emptyBlock.successorIds())

        val fnA = simpleVoidFn("f1").copy(
            isAsync = true,
            isGenerator = true,
            captureNames = listOf("c"),
            captureIsByRef = booleanArrayOf(true),
            icSlotNames = listOf("prop")
        )
        val fnB = fnA.copy()
        assertTrue(fnA == fnA)
        assertFalse(fnA.equals("other"))
        assertEquals(fnA, fnB)
        assertEquals(fnA.hashCode(), fnB.hashCode())
        assertNotEquals(fnA, fnA.copy(id = "f2"))
        assertNotEquals(fnA, fnA.copy(captureIsByRef = booleanArrayOf(false)))

        assertTrue(DynamoType.Bool.isPrimitiveNumeric())
        assertTrue(DynamoType.I32.isPrimitiveNumeric())
        assertTrue(DynamoType.I64.isPrimitiveNumeric())
        assertTrue(DynamoType.F64.isPrimitiveNumeric())
        assertFalse(DynamoType.Str.isPrimitiveNumeric())
        assertTrue(DynamoType.Bool.isIntegerLike())
        assertTrue(DynamoType.I32.isIntegerLike())
        assertTrue(DynamoType.I64.isIntegerLike())
        assertFalse(DynamoType.F64.isIntegerLike())
        assertTrue(DynamoType.F64.isFloatingPoint())
        assertFalse(DynamoType.I64.isFloatingPoint())
        val fnType = DynamoType.FunctionType(listOf(DynamoType.ArrayOf(DynamoType.ByRef(DynamoType.Dynamic))), DynamoType.Void, isAsync = true)
        assertTrue(fnType.isAsync)
        assertEquals(DynamoType.Void, fnType.returnType)
    }
}
