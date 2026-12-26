package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

@JestSuite
val kotlinTypeMapperAndSanitizerTestSuite = jestSuite("KotlinTypeMapperAndSanitizerTest") {
    it("sanitizerHandlesKeywordsDigitsStringsAndQualifiedNames") {
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("")).toBe("_unnamed")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("when")).toBe("`when`")
        expect(KotlinIdentifierSanitizer.sanitizeRawIdentifier("when")).toBe("when_")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("0item")).toBe("_0item")
        expect(KotlinIdentifierSanitizer.sanitizeIdentifier("a-b")).toBe("a_b")
        expect(KotlinIdentifierSanitizer.sanitizeTypeName("MyType")).toBe("MyType")

        expect(KotlinIdentifierSanitizer.sanitizePackageName("")).toBe("")
        expect(KotlinIdentifierSanitizer.sanitizePackageName("   ")).toBe("")
        expect(KotlinIdentifierSanitizer.sanitizePackageName("com.object.1pkg")).toBe("com.`object`._1pkg")

        expect(KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("")).toBe("_Unnamed")
        expect(KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("Solo*")).toBe("Solo_")
        expect(KotlinIdentifierSanitizer.sanitizeQualifiedTypeName("com.in.Item")).toBe("com.`in`.Item")

        val escaped = KotlinIdentifierSanitizer.escapeStringLiteral("a\\b\"c\$d\ne\rf\tg\bh\u0001\u007Fz")
        expect(escaped).toBe("a\\\\b\\\"c\\\$d\\ne\\rf\\tg\\bh\\u0001\\u007fz")
    }

    it("typeMapperHandlesAllTypesInitializersAndCoercions") {
        expect(KotlinTypeMapper.mapType(DynamoType.Void)).toBe("Unit")
        expect(KotlinTypeMapper.mapVariableType(DynamoType.Void)).toBe("Any?")
        expect(KotlinTypeMapper.mapType(DynamoType.Bool)).toBe("Boolean")
        expect(KotlinTypeMapper.mapType(DynamoType.I32)).toBe("Int")
        expect(KotlinTypeMapper.mapType(DynamoType.I64)).toBe("Long")
        expect(KotlinTypeMapper.mapType(DynamoType.F64)).toBe("Double")
        expect(KotlinTypeMapper.mapType(DynamoType.Str)).toBe("String")
        expect(KotlinTypeMapper.mapType(DynamoType.Dynamic)).toBe("Any?")

        expect(KotlinTypeMapper.mapRefType("java.lang.Object")).toBe("Any")
        expect(KotlinTypeMapper.mapRefType("java.lang.String")).toBe("String")
        expect(KotlinTypeMapper.mapRefType("kotlin.Int")).toBe("Int")
        expect(KotlinTypeMapper.mapRefType("kotlin.Long")).toBe("Long")
        expect(KotlinTypeMapper.mapRefType("kotlin.Double")).toBe("Double")
        expect(KotlinTypeMapper.mapRefType("kotlin.Boolean")).toBe("Boolean")
        expect(KotlinTypeMapper.mapRefType("kotlin.Unit")).toBe("Unit")
        expect(KotlinTypeMapper.mapRefType("pkg.Box")).toBe("pkg.Box")

        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I32))).toBe("IntArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.F64))).toBe("DoubleArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I64))).toBe("LongArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.F32))).toBe("FloatArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I8))).toBe("ByteArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.U8))).toBe("ByteArray")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Str))).toBe("Array<String>")
        expect(KotlinTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.Void))).toBe("Array<Any?>")
        expect(KotlinTypeMapper.mapType(DynamoType.Nullable(DynamoType.Dynamic))).toBe("Any?")
        expect(KotlinTypeMapper.mapType(DynamoType.Nullable(DynamoType.I32))).toBe("Int?")
        expect(KotlinTypeMapper.mapType(DynamoType.ByRef(DynamoType.I64))).toBe("Array<Long>")
        expect(KotlinTypeMapper.mapType(DynamoType.ByRef(DynamoType.Void))).toBe("Array<Any?>")
        expect(
            KotlinTypeMapper.mapType(DynamoType.FunctionType(listOf(DynamoType.I32, DynamoType.Str), DynamoType.Bool, isAsync = true))
        ).toBe("suspend (Int, String) -> Boolean")
        expect(
            KotlinTypeMapper.mapType(DynamoType.FunctionType(emptyList(), DynamoType.Void, isAsync = false))
        ).toBe("() -> Unit")

        expect(KotlinTypeMapper.defaultLiteral(DynamoType.Void)).toBe("Unit")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.Bool)).toBe("false")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.I32)).toBe("0")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.I64)).toBe("0L")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.F64)).toBe("0.0")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.Str)).toBe("\"\"")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.Dynamic)).toBe("null")

        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.Void)).toBe("Unit")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.Bool)).toBe("false")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.I32)).toBe("0")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.I64)).toBe("0L")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.F64)).toBe("0.0")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.Str)).toBe("\"\"")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.Dynamic)).toBe("null")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.I32))).toBe("IntArray(0)")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.F64))).toBe("DoubleArray(0)")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.I64))).toBe("LongArray(0)")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.F32))).toBe("FloatArray(0)")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.I8))).toBe("ByteArray(0)")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.U8))).toBe("ByteArray(0)")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.ArrayOf(DynamoType.Str))).toBe("emptyArray()")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.Ref("pkg.Foo"))).toBe("null")

        val complex = DynamoType.FunctionType(
            paramTypes = listOf(DynamoType.Void, DynamoType.Bool, DynamoType.I32, DynamoType.I64, DynamoType.F64, DynamoType.Str, DynamoType.Dynamic),
            returnType = DynamoType.Nullable(DynamoType.ByRef(DynamoType.ArrayOf(DynamoType.Ref("pkg.Item")))),
            isAsync = true
        )
        val expr = KotlinTypeMapper.dynamoTypeExpr(complex)
        expect(expr).toContain("DynamoType.Void")
        expect(expr).toContain("DynamoType.Bool")
        expect(expr).toContain("DynamoType.I32")
        expect(expr).toContain("DynamoType.I64")
        expect(expr).toContain("DynamoType.F64")
        expect(expr).toContain("DynamoType.Str")
        expect(expr).toContain("DynamoType.Dynamic")
        expect(expr).toContain("DynamoType.Ref(\"pkg.Item\")")
        expect(expr).toContain("DynamoType.ArrayOf")
        expect(expr).toContain("DynamoType.Nullable")
        expect(expr).toContain("DynamoType.ByRef")
        expect(expr).toContain("DynamoType.FunctionType")

        // Coercions
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I64)).toBe("x")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Void)).toBe("x")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Dynamic)).toBe("x")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.Bool)).toBe("((x) != 0)")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Bool)).toBe("((x) != 0L)")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.Bool)).toContain("isNaN")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Bool)).toContain("toBoolean")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I32)).toBe("(if (x) 1 else 0)")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I32)).toBe("(x).toInt()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I32)).toContain("toInt")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.I64)).toBe("(if (x) 1L else 0L)")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.I64)).toBe("(x).toLong()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.I64)).toContain("toLong")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Bool, DynamoType.F64)).toBe("(if (x) 1.0 else 0.0)")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I32, DynamoType.F64)).toBe("(x).toDouble()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F64)).toContain("toDouble")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.Str)).toBe("(x).toString()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Str)).toContain("toStringValue")

        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Bool))).toContain("toBoolean")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I32))).toContain("toInt")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.I64))).toContain("toLong")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.F64))).toContain("toDouble")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Str))).toContain("toString()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Nullable(DynamoType.Ref("pkg.X")))).toContain("as pkg.X?")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.Ref("pkg.Y"))).toContain("as pkg.Y")
    }

    it("typeMapperSupportsAllWave2PrimitivesGenericsUnionsMapsTuplesAndTypeVars") {
        expect(KotlinTypeMapper.mapType(DynamoType.I8)).toBe("Byte")
        expect(KotlinTypeMapper.mapType(DynamoType.U8)).toBe("UByte")
        expect(KotlinTypeMapper.mapType(DynamoType.I16)).toBe("Short")
        expect(KotlinTypeMapper.mapType(DynamoType.F32)).toBe("Float")

        expect(
            KotlinTypeMapper.mapType(DynamoType.GenericRef("kotlin.collections.List", listOf(DynamoType.Str)))
        ).toBe("List<String>")
        expect(
            KotlinTypeMapper.mapType(DynamoType.MapOf(DynamoType.Str, DynamoType.I32))
        ).toBe("Map<String, Int>")
        expect(
            KotlinTypeMapper.mapType(DynamoType.Tuple(listOf(DynamoType.I32, DynamoType.Str)))
        ).toBe("List<Any?>")
        expect(
            KotlinTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.Void)))
        ).toBe("String?")
        expect(
            KotlinTypeMapper.mapType(DynamoType.Union(listOf(DynamoType.Str, DynamoType.I32)))
        ).toBe("Any?")
        expect(KotlinTypeMapper.mapType(DynamoType.TypeVar("TItem"))).toBe("TItem")

        expect(KotlinTypeMapper.defaultLiteral(DynamoType.I8)).toBe("0.toByte()")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.U8)).toBe("0u.toUByte()")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.I16)).toBe("0.toShort()")
        expect(KotlinTypeMapper.defaultLiteral(DynamoType.F32)).toBe("0.0f")

        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.MapOf(DynamoType.Str, DynamoType.I32))).toBe("emptyMap()")
        expect(KotlinTypeMapper.initialPropertyLiteral(DynamoType.Tuple(listOf(DynamoType.I32)))).toBe("emptyList()")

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
        expect(genExpr).toContain("DynamoType.I8")
        expect(genExpr).toContain("DynamoType.U8")
        expect(genExpr).toContain("DynamoType.I16")
        expect(genExpr).toContain("DynamoType.F32")
        expect(genExpr).toContain("DynamoType.GenericRef")
        expect(genExpr).toContain("DynamoType.MapOf")
        expect(genExpr).toContain("DynamoType.Tuple")
        expect(genExpr).toContain("DynamoType.Union")
        expect(genExpr).toContain("DynamoType.TypeVar")

        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I8)).toBe("(x).toByte()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.U8)).toBe("(x).toUByte()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.I64, DynamoType.I16)).toBe("(x).toShort()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.F64, DynamoType.F32)).toBe("(x).toFloat()")
        expect(KotlinTypeMapper.coerceExpr("x", DynamoType.Dynamic, DynamoType.F32)).toContain("toFloat()")
    }
}
