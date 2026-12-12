package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val javaTypeMapperAndSanitizerTestSuite = jestSuite("JavaTypeMapperAndSanitizerTest") {
    it("sanitizerHandlesAllEdgeCases") {
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("")).toBe("_unnamed")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("class")).toBe("class_")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("yield")).toBe("yield_")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("_")).toBe("__")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("0abc")).toBe("_0abc")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("9")).toBe("_9")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("a-b.c")).toBe("a_b_c")
        expect(JavaIdentifierSanitizer.sanitizeIdentifier("\$dollar")).toBe("\$dollar")

        expect(JavaIdentifierSanitizer.sanitizePackageName("")).toBe("")
        expect(JavaIdentifierSanitizer.sanitizePackageName("   ")).toBe("")
        expect(JavaIdentifierSanitizer.sanitizePackageName("com.class.1demo")).toBe("com.class_._1demo")

        expect(JavaIdentifierSanitizer.sanitizeQualifiedTypeName("")).toBe("_Unnamed")
        expect(JavaIdentifierSanitizer.sanitizeQualifiedTypeName("Simple*")).toBe("Simple_")
        expect(JavaIdentifierSanitizer.sanitizeQualifiedTypeName("com.example.MyType")).toBe("com.example.MyType")

        val escaped = JavaIdentifierSanitizer.escapeStringLiteral("a\\b\"c\nd\re\tf\bg\u000Ch\u0001\u007Fz")
        expect(escaped).toBe("a\\\\b\\\"c\\nd\\re\\tf\\bg\\fh\\u0001\\u007fz")
    }

    it("typeMapperMapsAllPrimitivesBoxesNullablesArraysByRefAndFunctions") {
        expect(JavaTypeMapper.mapType(DynamoType.Void, boxed = false)).toBe("void")
        expect(JavaTypeMapper.mapType(DynamoType.Void, boxed = true)).toBe("Void")
        expect(JavaTypeMapper.mapVariableType(DynamoType.Void)).toBe("Object")

        expect(JavaTypeMapper.mapType(DynamoType.Bool, boxed = false)).toBe("boolean")
        expect(JavaTypeMapper.mapType(DynamoType.Bool, boxed = true)).toBe("Boolean")
        expect(JavaTypeMapper.mapType(DynamoType.I32, boxed = false)).toBe("int")
        expect(JavaTypeMapper.mapType(DynamoType.I32, boxed = true)).toBe("Integer")
        expect(JavaTypeMapper.mapType(DynamoType.I64, boxed = false)).toBe("long")
        expect(JavaTypeMapper.mapType(DynamoType.I64, boxed = true)).toBe("Long")
        expect(JavaTypeMapper.mapType(DynamoType.F64, boxed = false)).toBe("double")
        expect(JavaTypeMapper.mapType(DynamoType.F64, boxed = true)).toBe("Double")
        expect(JavaTypeMapper.mapType(DynamoType.Str)).toBe("String")
        expect(JavaTypeMapper.mapType(DynamoType.Dynamic)).toBe("Object")

        expect(JavaTypeMapper.mapRefType("java.lang.Object")).toBe("Object")
        expect(JavaTypeMapper.mapRefType("kotlin.Any")).toBe("Object")
        expect(JavaTypeMapper.mapRefType("kotlin.String")).toBe("String")
        expect(JavaTypeMapper.mapRefType("kotlin.Int")).toBe("int")
        expect(JavaTypeMapper.mapRefType("kotlin.Long")).toBe("long")
        expect(JavaTypeMapper.mapRefType("kotlin.Double")).toBe("double")
        expect(JavaTypeMapper.mapRefType("kotlin.Boolean")).toBe("boolean")
        expect(JavaTypeMapper.mapRefType("kotlin.Unit")).toBe("Void")
        expect(JavaTypeMapper.mapRefType("pkg.Foo")).toBe("pkg.Foo")

        expect(JavaTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I64))).toBe("long[]")
        expect(JavaTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Void))).toBe("Object[]")
        expect(JavaTypeMapper.mapType(DynamoType.Nullable(DynamoType.Void))).toBe("Void")
        expect(JavaTypeMapper.mapType(DynamoType.Nullable(DynamoType.I32))).toBe("Integer")
        expect(
            JavaTypeMapper.mapType(DynamoType.ByRef(DynamoType.F64))
        ).toBe("java.util.concurrent.atomic.AtomicReference<Double>")
        expect(
            JavaTypeMapper.mapType(DynamoType.ByRef(DynamoType.Void))
        ).toBe("java.util.concurrent.atomic.AtomicReference<Object>")
        expect(
            JavaTypeMapper.mapType(DynamoType.FunctionType(listOf(DynamoType.I32), DynamoType.Str, isAsync = true))
        ).toBe("java.util.function.Function<Object[], Object>")
    }

    it("defaultLiteralsDynamoTypeExprAndCoercionsWorkAcrossAllPairs") {
        expect(JavaTypeMapper.defaultLiteral(DynamoType.Bool)).toBe("false")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.I32)).toBe("0")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.I64)).toBe("0L")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.F64)).toBe("0.0")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.Str)).toBe("null")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.Void)).toBe("null")

        val fnType = DynamoType.FunctionType(
            paramTypes = listOf(DynamoType.Void, DynamoType.Bool, DynamoType.I32, DynamoType.I64, DynamoType.F64, DynamoType.Str),
            returnType = DynamoType.Nullable(DynamoType.ByRef(DynamoType.ArrayOf(DynamoType.Ref("pkg.Item")))),
            isAsync = true
        )
        val typeExpr = JavaTypeMapper.dynamoTypeExpr(fnType)
        expect(typeExpr).toContain("DynamoType.Void.INSTANCE")
        expect(typeExpr).toContain("DynamoType.Bool.INSTANCE")
        expect(typeExpr).toContain("DynamoType.I32.INSTANCE")
        expect(typeExpr).toContain("DynamoType.I64.INSTANCE")
        expect(typeExpr).toContain("DynamoType.F64.INSTANCE")
        expect(typeExpr).toContain("DynamoType.Str.INSTANCE")
        expect(typeExpr).toContain("DynamoType.FunctionType")
        expect(typeExpr).toContain("DynamoType.Nullable")
        expect(typeExpr).toContain("DynamoType.ByRef")
        expect(typeExpr).toContain("DynamoType.ArrayOf")
        expect(typeExpr).toContain("DynamoType.Ref(\"pkg.Item\")")
        expect(JavaTypeMapper.dynamoTypeExpr(DynamoType.Dynamic)).toBe("com.nexustools.jitdynamo.ir.DynamoType.Dynamic.INSTANCE")

        // Coercions
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.I32)).toBe("x")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Void)).toBe("x")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Void, DynamoType.Dynamic)).toBe("null")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.Dynamic)).toBe("Boolean.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Dynamic)).toBe("Integer.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Dynamic)).toBe("Long.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Dynamic)).toBe("Double.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Str, DynamoType.Dynamic)).toBe("x")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Bool)).toContain("!= 0")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Bool)).toContain("Double.isNaN")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Bool)).toContain("toBoolean")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I32)).toBe("((x) ? 1 : 0)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.I32)).toBe("((int) (x))")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I32)).toContain("toInt")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I64)).toBe("((x) ? 1L : 0L)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.I64)).toBe("((long) (x))")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.I64)).toBe("((long) (x))")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I64)).toContain("toLong")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.F64)).toBe("((x) ? 1.0 : 0.0)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.F64)).toBe("((double) (x))")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F64)).toContain("toDouble")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Str)).toBe("String.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Str)).toContain("toStringValue")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.Nullable(DynamoType.Bool))).toBe("Boolean.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Bool))).toContain("Boolean.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Nullable(DynamoType.I32))).toBe("Integer.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Nullable(DynamoType.I32))).toContain("Integer.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I32))).toContain("Integer.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Nullable(DynamoType.I64))).toBe("Long.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Nullable(DynamoType.I64))).toContain("Long.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I64))).toContain("Long.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Nullable(DynamoType.F64))).toBe("Double.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Nullable(DynamoType.F64))).toContain("Double.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.F64))).toContain("Double.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Str))).toContain("String.valueOf")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Ref("pkg.Foo")))).toContain("pkg.Foo")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Ref("pkg.Bar"))).toContain("pkg.Bar")
    }

    it("typeMapperSupportsAllWave2PrimitivesGenericsUnionsMapsTuplesAndTypeVars") {
        expect(JavaTypeMapper.mapType(DynamoType.I8, boxed = false)).toBe("byte")
        expect(JavaTypeMapper.mapType(DynamoType.I8, boxed = true)).toBe("Byte")
        expect(JavaTypeMapper.mapType(DynamoType.U8, boxed = false)).toBe("int")
        expect(JavaTypeMapper.mapType(DynamoType.U8, boxed = true)).toBe("Integer")
        expect(JavaTypeMapper.mapType(DynamoType.I16, boxed = false)).toBe("short")
        expect(JavaTypeMapper.mapType(DynamoType.I16, boxed = true)).toBe("Short")
        expect(JavaTypeMapper.mapType(DynamoType.F32, boxed = false)).toBe("float")
        expect(JavaTypeMapper.mapType(DynamoType.F32, boxed = true)).toBe("Float")

        expect(
            JavaTypeMapper.mapType(DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str)))
        ).toBe("java.util.List<String>")
        expect(
            JavaTypeMapper.mapType(DynamoType.MapOf(DynamoType.Str, DynamoType.I32))
        ).toBe("java.util.Map<String, Integer>")
        expect(
            JavaTypeMapper.mapType(DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))
        ).toBe("java.util.List<Object>")
        expect(
            JavaTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.Void)))
        ).toBe("String")
        expect(
            JavaTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)))
        ).toBe("Object")
        expect(JavaTypeMapper.mapType(DynamoType.TypeVar("TItem"))).toBe("TItem")

        expect(JavaTypeMapper.defaultLiteral(DynamoType.I8)).toBe("((byte) 0)")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.U8)).toBe("0")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.I16)).toBe("((short) 0)")
        expect(JavaTypeMapper.defaultLiteral(DynamoType.F32)).toBe("0.0f")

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
        expect(genExpr).toContain("DynamoType.I8.INSTANCE")
        expect(genExpr).toContain("DynamoType.U8.INSTANCE")
        expect(genExpr).toContain("DynamoType.I16.INSTANCE")
        expect(genExpr).toContain("DynamoType.F32.INSTANCE")
        expect(genExpr).toContain("DynamoType.GenericRef")
        expect(genExpr).toContain("DynamoType.MapOf")
        expect(genExpr).toContain("DynamoType.Tuple")
        expect(genExpr).toContain("DynamoType.Union")
        expect(genExpr).toContain("DynamoType.TypeVar")

        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I8, DynamoType.Dynamic)).toBe("Byte.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.U8, DynamoType.Dynamic)).toBe("Integer.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.I16, DynamoType.Dynamic)).toBe("Short.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.F32, DynamoType.Dynamic)).toBe("Float.valueOf(x)")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F32)).toContain("toDouble")
        expect(JavaTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I16)).toContain("toInt")
    }
}
