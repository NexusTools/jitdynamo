package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KotlinTypeMapperAndSanitizerTest {
    @Test
    fun sanitizerHandlesKeywordsDigitsStringsAndQualifiedNames() {
        assertEquals("_unnamed", KotlinIdentifierSanitizer.sanitizeIdentifier(""))
        assertEquals("`when`", KotlinIdentifierSanitizer.sanitizeIdentifier("when"))
        assertEquals("when_", KotlinIdentifierSanitizer.sanitizeRawIdentifier("when"))
        assertEquals("_0item", KotlinIdentifierSanitizer.sanitizeIdentifier("0item"))
        assertEquals("a_b", KotlinIdentifierSanitizer.sanitizeIdentifier("a-b"))
        assertEquals("MyType", KotlinIdentifierSanitizer.sanitizeTypeName("MyType"))

        assertEquals("", KotlinIdentifierSanitizer.sanitizePackageName(""))
        assertEquals("", KotlinIdentifierSanitizer.sanitizePackageName("   "))
        assertEquals("com.`object`._1pkg", KotlinIdentifierSanitizer.sanitizePackageName("com.object.1pkg"))

        assertEquals("_Unnamed", KotlinIdentifierSanitizer.sanitizeQualifiedTypeName(""))
        assertEquals("Solo_", KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("Solo*"))
        assertEquals("com.`in`.Item", KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("com.in.Item"))

        val escaped = KotlinIdentifierSanitizer.escapeStringLiteral("a\\b\"c\$d\ne\rf\tg\bh\u0001\u007Fz")
        assertEquals("a\\\\b\\\"c\\\$d\\ne\\rf\\tg\\bh\\u0001\\u007fz", escaped)
    }

    @Test
    fun typeMapperHandlesAllTypesInitializersAndCoercions() {
        assertEquals("Unit", KotlinTypeMapper.mapType(DynamoType.Void))
        assertEquals("Any?", KotlinTypeMapper.mapVariableType(DynamoType.Void))
        assertEquals("Boolean", KotlinTypeMapper.mapType(DynamoType.Bool))
        assertEquals("Int", KotlinTypeMapper.mapType(DynamoType.I32))
        assertEquals("Long", KotlinTypeMapper.mapType(DynamoType.I64))
        assertEquals("Double", KotlinTypeMapper.mapType(DynamoType.F64))
        assertEquals("String", KotlinTypeMapper.mapType(DynamoType.Str))
        assertEquals("Any?", KotlinTypeMapper.mapType(DynamoType.Dynamic))

        assertEquals("Any", KotlinTypeMapper.mapRefType("java.lang.Object"))
        assertEquals("String", KotlinTypeMapper.mapRefType("java.lang.String"))
        assertEquals("Int", KotlinTypeMapper.mapRefType("kotlin.Int"))
        assertEquals("Long", KotlinTypeMapper.mapRefType("kotlin.Long"))
        assertEquals("Double", KotlinTypeMapper.mapRefType("kotlin.Double"))
        assertEquals("Boolean", KotlinTypeMapper.mapRefType("kotlin.Boolean"))
        assertEquals("Unit", KotlinTypeMapper.mapRefType("kotlin.Unit"))
        assertEquals("pkg.Box", KotlinTypeMapper.mapRefType("pkg.Box"))

        assertEquals("Array<Int>", KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I32)))
        assertEquals("Array<Any?>", KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Void)))
        assertEquals("Any?", KotlinTypeMapper.mapType(DynamoType.Nullable(DynamoType.Dynamic)))
        assertEquals("Int?", KotlinTypeMapper.mapType(DynamoType.Nullable(DynamoType.I32)))
        assertEquals("Array<Long>", KotlinTypeMapper.mapType(DynamoType.ByRef(DynamoType.I64)))
        assertEquals("Array<Any?>", KotlinTypeMapper.mapType(DynamoType.ByRef(DynamoType.Void)))
        assertEquals(
            "suspend (Int, String) -> Boolean",
            KotlinTypeMapper.mapType(DynamoType.FunctionType(listOf(DynamoType.I32, DynamoType.Str), DynamoType.Bool, isAsync = true))
        )
        assertEquals(
            "() -> Unit",
            KotlinTypeMapper.mapType(DynamoType.FunctionType(emptyList(), DynamoType.Void, isAsync = false))
        )

        assertEquals("Unit", KotlinTypeMapper.defaultLiteral(DynamoType.Void))
        assertEquals("false", KotlinTypeMapper.defaultLiteral(DynamoType.Bool))
        assertEquals("0", KotlinTypeMapper.defaultLiteral(DynamoType.I32))
        assertEquals("0L", KotlinTypeMapper.defaultLiteral(DynamoType.I64))
        assertEquals("0.0", KotlinTypeMapper.defaultLiteral(DynamoType.F64))
        assertEquals("\"\"", KotlinTypeMapper.defaultLiteral(DynamoType.Str))
        assertEquals("null", KotlinTypeMapper.defaultLiteral(DynamoType.Dynamic))

        assertEquals("Unit", KotlinTypeMapper.initialPropertyLiteral(DynamoType.Void))
        assertEquals("false", KotlinTypeMapper.initialPropertyLiteral(DynamoType.Bool))
        assertEquals("0", KotlinTypeMapper.initialPropertyLiteral(DynamoType.I32))
        assertEquals("0L", KotlinTypeMapper.initialPropertyLiteral(DynamoType.I64))
        assertEquals("0.0", KotlinTypeMapper.initialPropertyLiteral(DynamoType.F64))
        assertEquals("\"\"", KotlinTypeMapper.initialPropertyLiteral(DynamoType.Str))
        assertEquals("null", KotlinTypeMapper.initialPropertyLiteral(DynamoType.Dynamic))
        assertEquals("emptyArray()", KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.I32)))
        assertEquals("null", KotlinTypeMapper.initialPropertyLiteral(DynamoType.Ref("pkg.Foo")))

        val complex = DynamoType.FunctionType(
            paramTypes = listOf(DynamoType.Void, DynamoType.Bool, DynamoType.I32, DynamoType.I64, DynamoType.F64, DynamoType.Str, DynamoType.Dynamic),
            returnType = DynamoType.Nullable(DynamoType.ByRef(DynamoType.ArrayOf(DynamoType.Ref("pkg.Item")))),
            isAsync = true
        )
        val expr = KotlinTypeMapper.dynamoTypeExpr(complex)
        assertTrue(expr.contains("DynamoType.Void"))
        assertTrue(expr.contains("DynamoType.Bool"))
        assertTrue(expr.contains("DynamoType.I32"))
        assertTrue(expr.contains("DynamoType.I64"))
        assertTrue(expr.contains("DynamoType.F64"))
        assertTrue(expr.contains("DynamoType.Str"))
        assertTrue(expr.contains("DynamoType.Dynamic"))
        assertTrue(expr.contains("DynamoType.Ref(\"pkg.Item\")"))
        assertTrue(expr.contains("DynamoType.ArrayOf"))
        assertTrue(expr.contains("DynamoType.Nullable"))
        assertTrue(expr.contains("DynamoType.ByRef"))
        assertTrue(expr.contains("DynamoType.FunctionType"))

        // Coercions
        assertEquals("x", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I64))
        assertEquals("x", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Void))
        assertEquals("x", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Dynamic))
        assertEquals("((x) != 0)", KotlinTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Bool))
        assertEquals("((x) != 0L)", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Bool))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Bool).contains("isNaN"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Bool).contains("toBoolean"))
        assertEquals("(if (x) 1 else 0)", KotlinTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I32))
        assertEquals("(x).toInt()", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I32))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I32).contains("toInt"))
        assertEquals("(if (x) 1L else 0L)", KotlinTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I64))
        assertEquals("(x).toLong()", KotlinTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.I64))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I64).contains("toLong"))
        assertEquals("(if (x) 1.0 else 0.0)", KotlinTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.F64))
        assertEquals("(x).toDouble()", KotlinTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.F64))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F64).contains("toDouble"))
        assertEquals("(x).toString()", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Str))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Str).contains("toStringValue"))

        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Bool)).contains("toBoolean"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I32)).contains("toInt"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I64)).contains("toLong"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.F64)).contains("toDouble"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Str)).contains("toString()"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Ref("pkg.X"))).contains("as pkg.X?"))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Ref("pkg.Y")).contains("as pkg.Y"))
    }

    @Test
    fun typeMapperSupportsAllWave2PrimitivesGenericsUnionsMapsTuplesAndTypeVars() {
        assertEquals("Byte", KotlinTypeMapper.mapType(DynamoType.I8))
        assertEquals("UByte", KotlinTypeMapper.mapType(DynamoType.U8))
        assertEquals("Short", KotlinTypeMapper.mapType(DynamoType.I16))
        assertEquals("Float", KotlinTypeMapper.mapType(DynamoType.F32))

        assertEquals(
            "List<String>",
            KotlinTypeMapper.mapType(DynamoType.GenericRef("kotlin.collections.List", listOf(DynamoType.Str)))
        )
        assertEquals(
            "Map<String, Int>",
            KotlinTypeMapper.mapType(DynamoType.MapOf(DynamoType.Str, DynamoType.I32))
        )
        assertEquals(
            "List<Any?>",
            KotlinTypeMapper.mapType(DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))
        )
        assertEquals(
            "String?",
            KotlinTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.Void)))
        )
        assertEquals(
            "Any?",
            KotlinTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)))
        )
        assertEquals("TItem", KotlinTypeMapper.mapType(DynamoType.TypeVar("TItem")))

        assertEquals("0.toByte()", KotlinTypeMapper.defaultLiteral(DynamoType.I8))
        assertEquals("0u.toUByte()", KotlinTypeMapper.defaultLiteral(DynamoType.U8))
        assertEquals("0.toShort()", KotlinTypeMapper.defaultLiteral(DynamoType.I16))
        assertEquals("0.0f", KotlinTypeMapper.defaultLiteral(DynamoType.F32))

        assertEquals("emptyMap()", KotlinTypeMapper.initialPropertyLiteral(DynamoType.MapOf(DynamoType.Str, DynamoType.I32)))
        assertEquals("emptyList()", KotlinTypeMapper.initialPropertyLiteral(DynamoType.Tuple(listOf(DynamoType.I32))))

        val genExpr = KotlinTypeMapper.dynamoTypeExpr(
            DynamoType.GenericRef(
                "pkg.Box",
                listOf(
                    DynamoType.I8,
                    DynamoType.U8,
                    DynamoType.I16,
                    DynamoType.F32,
                    DynamoType.MapOf(DynamoType.Str, DynamoType.I32),
                    DynamoType.Tuple(listOf(DynamoType.Bool)),
                    DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)),
                    DynamoType.TypeVar("T")
                )
            )
        )
        assertTrue(genExpr.contains("DynamoType.I8"))
        assertTrue(genExpr.contains("DynamoType.U8"))
        assertTrue(genExpr.contains("DynamoType.I16"))
        assertTrue(genExpr.contains("DynamoType.F32"))
        assertTrue(genExpr.contains("DynamoType.GenericRef"))
        assertTrue(genExpr.contains("DynamoType.MapOf"))
        assertTrue(genExpr.contains("DynamoType.Tuple"))
        assertTrue(genExpr.contains("DynamoType.Union"))
        assertTrue(genExpr.contains("DynamoType.TypeVar"))

        assertEquals("(x).toByte()", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I8))
        assertEquals("(x).toUByte()", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.U8))
        assertEquals("(x).toShort()", KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I16))
        assertEquals("(x).toFloat()", KotlinTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.F32))
        assertTrue(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F32).contains("toFloat()"))
    }
}
