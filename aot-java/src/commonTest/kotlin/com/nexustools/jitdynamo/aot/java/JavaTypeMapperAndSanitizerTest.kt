package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JavaTypeMapperAndSanitizerTest {
    @Test
    fun sanitizerHandlesAllEdgeCases() {
        assertEquals("_unnamed", JavaIdentifierSanitizer.sanitizeIdentifier(""))
        assertEquals("class_", JavaIdentifierSanitizer.sanitizeIdentifier("class"))
        assertEquals("yield_", JavaIdentifierSanitizer.sanitizeIdentifier("yield"))
        assertEquals("__", JavaIdentifierSanitizer.sanitizeIdentifier("_"))
        assertEquals("_0abc", JavaIdentifierSanitizer.sanitizeIdentifier("0abc"))
        assertEquals("_9", JavaIdentifierSanitizer.sanitizeIdentifier("9"))
        assertEquals("a_b_c", JavaIdentifierSanitizer.sanitizeIdentifier("a-b.c"))
        assertEquals("\$dollar", JavaIdentifierSanitizer.sanitizeIdentifier("\$dollar"))

        assertEquals("", JavaIdentifierSanitizer.sanitizePackageName(""))
        assertEquals("", JavaIdentifierSanitizer.sanitizePackageName("   "))
        assertEquals("com.class_._1demo", JavaIdentifierSanitizer.sanitizePackageName("com.class.1demo"))

        assertEquals("_Unnamed", JavaIdentifierSanitizer.sanitizeQualifiedTypeName(""))
        assertEquals("Simple_", JavaIdentifierSanitizer.sanitizeQualifiedTypeName("Simple*"))
        assertEquals("com.example.MyType", JavaIdentifierSanitizer.sanitizeQualifiedTypeName("com.example.MyType"))

        val escaped = JavaIdentifierSanitizer.escapeStringLiteral("a\\b\"c\nd\re\tf\bg\u000Ch\u0001\u007Fz")
        assertEquals("a\\\\b\\\"c\\nd\\re\\tf\\bg\\fh\\u0001\\u007fz", escaped)
    }

    @Test
    fun typeMapperMapsAllPrimitivesBoxesNullablesArraysByRefAndFunctions() {
        assertEquals("void", JavaTypeMapper.mapType(DynamoType.Void, boxed = false))
        assertEquals("Void", JavaTypeMapper.mapType(DynamoType.Void, boxed = true))
        assertEquals("Object", JavaTypeMapper.mapVariableType(DynamoType.Void))

        assertEquals("boolean", JavaTypeMapper.mapType(DynamoType.Bool, boxed = false))
        assertEquals("Boolean", JavaTypeMapper.mapType(DynamoType.Bool, boxed = true))
        assertEquals("int", JavaTypeMapper.mapType(DynamoType.I32, boxed = false))
        assertEquals("Integer", JavaTypeMapper.mapType(DynamoType.I32, boxed = true))
        assertEquals("long", JavaTypeMapper.mapType(DynamoType.I64, boxed = false))
        assertEquals("Long", JavaTypeMapper.mapType(DynamoType.I64, boxed = true))
        assertEquals("double", JavaTypeMapper.mapType(DynamoType.F64, boxed = false))
        assertEquals("Double", JavaTypeMapper.mapType(DynamoType.F64, boxed = true))
        assertEquals("String", JavaTypeMapper.mapType(DynamoType.Str))
        assertEquals("Object", JavaTypeMapper.mapType(DynamoType.Dynamic))

        assertEquals("Object", JavaTypeMapper.mapRefType("java.lang.Object"))
        assertEquals("Object", JavaTypeMapper.mapRefType("kotlin.Any"))
        assertEquals("String", JavaTypeMapper.mapRefType("kotlin.String"))
        assertEquals("int", JavaTypeMapper.mapRefType("kotlin.Int"))
        assertEquals("long", JavaTypeMapper.mapRefType("kotlin.Long"))
        assertEquals("double", JavaTypeMapper.mapRefType("kotlin.Double"))
        assertEquals("boolean", JavaTypeMapper.mapRefType("kotlin.Boolean"))
        assertEquals("Void", JavaTypeMapper.mapRefType("kotlin.Unit"))
        assertEquals("pkg.Foo", JavaTypeMapper.mapRefType("pkg.Foo"))

        assertEquals("long[]", JavaTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I64)))
        assertEquals("Object[]", JavaTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Void)))
        assertEquals("Void", JavaTypeMapper.mapType(DynamoType.Nullable(DynamoType.Void)))
        assertEquals("Integer", JavaTypeMapper.mapType(DynamoType.Nullable(DynamoType.I32)))
        assertEquals(
            "java.util.concurrent.atomic.AtomicReference<Double>",
            JavaTypeMapper.mapType(DynamoType.ByRef(DynamoType.F64))
        )
        assertEquals(
            "java.util.concurrent.atomic.AtomicReference<Object>",
            JavaTypeMapper.mapType(DynamoType.ByRef(DynamoType.Void))
        )
        assertEquals(
            "java.util.function.Function<Object[], Object>",
            JavaTypeMapper.mapType(DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str, isAsync = true))
        )
    }

    @Test
    fun defaultLiteralsDynamoTypeExprAndCoercionsWorkAcrossAllPairs() {
        assertEquals("false", JavaTypeMapper.defaultLiteral(DynamoType.Bool))
        assertEquals("0", JavaTypeMapper.defaultLiteral(DynamoType.I32))
        assertEquals("0L", JavaTypeMapper.defaultLiteral(DynamoType.I64))
        assertEquals("0.0", JavaTypeMapper.defaultLiteral(DynamoType.F64))
        assertEquals("null", JavaTypeMapper.defaultLiteral(DynamoType.Str))
        assertEquals("null", JavaTypeMapper.defaultLiteral(DynamoType.Void))

        val fnType = DynamoType.FunctionType(
            paramTypes = listOf(DynamoType.Void, DynamoType.Bool, DynamoType.I32, DynamoType.I64, DynamoType.F64, DynamoType.Str),
            returnType = DynamoType.Nullable(DynamoType.ByRef(DynamoType.ArrayOf(DynamoType.Ref("pkg.Item")))),
            isAsync = true
        )
        val typeExpr = JavaTypeMapper.dynamoTypeExpr(fnType)
        assertTrue(typeExpr.contains("DynamoType.Void.INSTANCE"))
        assertTrue(typeExpr.contains("DynamoType.Bool.INSTANCE"))
        assertTrue(typeExpr.contains("DynamoType.I32.INSTANCE"))
        assertTrue(typeExpr.contains("DynamoType.I64.INSTANCE"))
        assertTrue(typeExpr.contains("DynamoType.F64.INSTANCE"))
        assertTrue(typeExpr.contains("DynamoType.Str.INSTANCE"))
        assertTrue(typeExpr.contains("DynamoType.FunctionType"))
        assertTrue(typeExpr.contains("DynamoType.Nullable"))
        assertTrue(typeExpr.contains("DynamoType.ByRef"))
        assertTrue(typeExpr.contains("DynamoType.ArrayOf"))
        assertTrue(typeExpr.contains("DynamoType.Ref(\"pkg.Item\")"))
        assertEquals("com.nexustools.jitdynamo.ir.DynamoType.Dynamic.INSTANCE", JavaTypeMapper.dynamoTypeExpr(DynamoType.Dynamic))

        // Coercions
        assertEquals("x", JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.I32))
        assertEquals("x", JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Void))
        assertEquals("null", JavaTypeMapper.coerceExpr("x", DynamoType.Void, DynamoType.Dynamic))
        assertEquals("Boolean.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.Dynamic))
        assertEquals("Integer.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Dynamic))
        assertEquals("Long.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Dynamic))
        assertEquals("Double.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Dynamic))
        assertEquals("x", JavaTypeMapper.coerceExpr("x", DynamoType.Str, DynamoType.Dynamic))

        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Bool).contains("!= 0"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Bool).contains("Double.isNaN"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Bool).contains("toBoolean"))

        assertEquals("((x) ? 1 : 0)", JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I32))
        assertEquals("((int) (x))", JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.I32))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I32).contains("toInt"))

        assertEquals("((x) ? 1L : 0L)", JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I64))
        assertEquals("((long) (x))", JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.I64))
        assertEquals("((long) (x))", JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.I64))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I64).contains("toLong"))

        assertEquals("((x) ? 1.0 : 0.0)", JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.F64))
        assertEquals("((double) (x))", JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.F64))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F64).contains("toDouble"))

        assertEquals("String.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Str))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Str).contains("toStringValue"))

        assertEquals("Boolean.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.Nullable(DynamoType.Bool)))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Bool)).contains("Boolean.valueOf"))
        assertEquals("Integer.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Nullable(DynamoType.I32)))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Nullable(DynamoType.I32)).contains("Integer.valueOf"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I32)).contains("Integer.valueOf"))
        assertEquals("Long.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Nullable(DynamoType.I64)))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Nullable(DynamoType.I64)).contains("Long.valueOf"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I64)).contains("Long.valueOf"))
        assertEquals("Double.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Nullable(DynamoType.F64)))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Nullable(DynamoType.F64)).contains("Double.valueOf"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.F64)).contains("Double.valueOf"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Str)).contains("String.valueOf"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Ref("pkg.Foo"))).contains("pkg.Foo"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Ref("pkg.Bar")).contains("pkg.Bar"))
    }

    @Test
    fun typeMapperSupportsAllWave2PrimitivesGenericsUnionsMapsTuplesAndTypeVars() {
        assertEquals("byte", JavaTypeMapper.mapType(DynamoType.I8, boxed = false))
        assertEquals("Byte", JavaTypeMapper.mapType(DynamoType.I8, boxed = true))
        assertEquals("int", JavaTypeMapper.mapType(DynamoType.U8, boxed = false))
        assertEquals("Integer", JavaTypeMapper.mapType(DynamoType.U8, boxed = true))
        assertEquals("short", JavaTypeMapper.mapType(DynamoType.I16, boxed = false))
        assertEquals("Short", JavaTypeMapper.mapType(DynamoType.I16, boxed = true))
        assertEquals("float", JavaTypeMapper.mapType(DynamoType.F32, boxed = false))
        assertEquals("Float", JavaTypeMapper.mapType(DynamoType.F32, boxed = true))

        assertEquals(
            "java.util.List<String>",
            JavaTypeMapper.mapType(DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)))
        )
        assertEquals(
            "java.util.Map<String, Integer>",
            JavaTypeMapper.mapType(DynamoType.MapOf(DynamoType.Str, DynamoType.I32))
        )
        assertEquals(
            "java.util.List<Object>",
            JavaTypeMapper.mapType(DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))
        )
        assertEquals(
            "String",
            JavaTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.Void)))
        )
        assertEquals(
            "Object",
            JavaTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)))
        )
        assertEquals("TItem", JavaTypeMapper.mapType(DynamoType.TypeVar("TItem")))

        assertEquals("((byte) 0)", JavaTypeMapper.defaultLiteral(DynamoType.I8))
        assertEquals("0", JavaTypeMapper.defaultLiteral(DynamoType.U8))
        assertEquals("((short) 0)", JavaTypeMapper.defaultLiteral(DynamoType.I16))
        assertEquals("0.0f", JavaTypeMapper.defaultLiteral(DynamoType.F32))

        val genExpr = JavaTypeMapper.dynamoTypeExpr(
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
        assertTrue(genExpr.contains("DynamoType.I8.INSTANCE"))
        assertTrue(genExpr.contains("DynamoType.U8.INSTANCE"))
        assertTrue(genExpr.contains("DynamoType.I16.INSTANCE"))
        assertTrue(genExpr.contains("DynamoType.F32.INSTANCE"))
        assertTrue(genExpr.contains("DynamoType.GenericRef"))
        assertTrue(genExpr.contains("DynamoType.MapOf"))
        assertTrue(genExpr.contains("DynamoType.Tuple"))
        assertTrue(genExpr.contains("DynamoType.Union"))
        assertTrue(genExpr.contains("DynamoType.TypeVar"))

        assertEquals("Byte.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I8, DynamoType.Dynamic))
        assertEquals("Integer.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.U8, DynamoType.Dynamic))
        assertEquals("Short.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.I16, DynamoType.Dynamic))
        assertEquals("Float.valueOf(x)", JavaTypeMapper.coerceExpr("x", DynamoType.F32, DynamoType.Dynamic))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F32).contains("toDouble"))
        assertTrue(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I16).contains("toInt"))
    }
}
