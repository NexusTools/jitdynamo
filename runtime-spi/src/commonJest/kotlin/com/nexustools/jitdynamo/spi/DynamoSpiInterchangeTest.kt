package com.nexustools.jitdynamo.spi

import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoStackFrameDescriptor
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite

private class TestForeignValue(
    override val foreignLanguageTag: String,
    private val prim: Any? = null,
    private val boolVal: Boolean? = null,
    private val longVal: Long? = null,
    private val doubleVal: Double? = null,
    private val strVal: String? = null,
    private val bytesVal: ByteArray? = null,
    private val listVal: List<Any?>? = null,
    private val mapVal: Map<String, Any?>? = null,
    private val shapeVal: DynamoShapeObject? = null,
    private val callableVal: DynamoCallable? = null
) : DynamoForeignValue {
    override fun unwrapPrimitiveOrNull(): Any? = prim
    override fun asForeignBool(): Boolean? = boolVal
    override fun asForeignLong(): Long? = longVal
    override fun asForeignDouble(): Double? = doubleVal
    override fun asForeignString(): String? = strVal
    override fun asForeignBytes(): ByteArray? = bytesVal
    override fun asForeignList(): List<Any?>? = listVal
    override fun asForeignMap(): Map<String, Any?>? = mapVal
    override fun asForeignShapeObject(): DynamoShapeObject? = shapeVal
    override fun asForeignCallable(): DynamoCallable? = callableVal
}

private class InterchangeShape(
    override val dynamoShapeId: Int,
    private val slotsByName: Map<String, Int>,
    private val values: Array<Any?>
) : DynamoShapeObject {
    override fun readDynamoSlot(slot: Int): Any? = values[slot]
    override fun writeDynamoSlot(slot: Int, value: Any?) {
        values[slot] = value
    }
    override fun resolveDynamoSlot(name: String): Int = slotsByName[name] ?: -1
}

@JestSuite
val dynamoSpiInterchangeTestSuite = jestSuite("DynamoSpiInterchangeTest") {
    it("unboxesForeignValuesInCodecAndValueAdapter") {
        val fBool = TestForeignValue("js", boolVal = true)
        val fLong = TestForeignValue("php", longVal = 42L)
        val fDouble = TestForeignValue("js", doubleVal = 3.5)
        val fStr = TestForeignValue("js", strVal = "hello")
        val fBytes = TestForeignValue("php", bytesVal = byteArrayOf(1, 2, 3))
        val fList = TestForeignValue("js", listVal = listOf(10, 20))
        val fMap = TestForeignValue("php", mapVal = mapOf("k" to "v"))
        val shape = InterchangeShape(7, mapOf("x" to 0), arrayOf(99L))
        val fShape = TestForeignValue("js", shapeVal = shape)
        val callable = object : DynamoCallable {
            override fun call(receiver: Any?, vararg args: Any?): Any =
                "${receiver ?: "none"}:${args.size}"
        }
        val fCall = TestForeignValue("js", callableVal = callable)

        expect(DynamoValueCodec.toBoolean(fBool)).toBe(true)
        expect(DynamoValueCodec.asBooleanOrNull(fBool)).toBe(true)
        expect(DynamoValueCodec.asBooleanOrNull(fStr)).toBeNull()
        expect(DynamoValueCodec.toLong(fLong)).toBe(42L)
        expect(DynamoValueCodec.toInt(fLong)).toBe(42)
        expect(DynamoValueCodec.toDouble(fDouble)).toBe(3.5)
        expect(DynamoValueCodec.asStringOrNull(fStr)).toBe("hello")
        expect(DynamoValueCodec.asStringOrNull(123)).toBeNull()
        expect(DynamoValueCodec.toStringValue(fStr)).toBe("hello")

        expect(DynamoValueAdapter.toHostValue(fBool)).toBe(true)
        expect(DynamoValueAdapter.toHostValue(fLong)).toBe(42L)
        expect(DynamoValueAdapter.toHostValue(fDouble)).toBe(3.5)
        expect(DynamoValueAdapter.toHostValue(fStr)).toBe("hello")
        expect(DynamoValueAdapter.toHostValue(fBytes) as ByteArray).toEqual(byteArrayOf(1, 2, 3))
        expect(DynamoValueAdapter.toListOrNull(fList)).toEqual(listOf(10, 20))
        expect(DynamoValueAdapter.toMapOrNull(fMap)).toEqual(mapOf("k" to "v"))
        expect(DynamoValueAdapter.toHostValue(fShape)).toBe(shape)
        expect(DynamoValueAdapter.toCallableOrNull(fCall)).toBe(callable)
        expect(DynamoValueAdapter.toCallableOrNull(fCall)!!.call("ctx", "a", "b")).toBe("ctx:2")

        val lambda0 = DynamoValueAdapter.toCallableOrNull({ "ok0" })
        expect(lambda0!!.call(null)).toBe("ok0")
        val lambda1 = DynamoValueAdapter.toCallableOrNull { args: Array<Any?> -> args.size }
        expect(lambda1!!.call(null, 1, 2, 3)).toBe(3)
    }

    it("handlesNewDynamoTypesInValueCodec") {
        expect(DynamoValueCodec.coerceToType(-5L, DynamoType.I8)).toBe((-5).toByte())
        expect(DynamoValueCodec.coerceToType(250L, DynamoType.U8)).toBe(250)
        expect(DynamoValueCodec.coerceToType(-1234L, DynamoType.I16)).toBe((-1234).toShort())
        expect(DynamoValueCodec.coerceToType(2.5, DynamoType.F32)).toBe(2.5f)

        expect(DynamoValueCodec.boxTyped(-5L, 0.0, null, DynamoType.I8)).toBe((-5).toByte())
        expect(DynamoValueCodec.boxTyped(200L, 0.0, null, DynamoType.U8)).toBe(200)
        expect(DynamoValueCodec.boxTyped(300L, 0.0, null, DynamoType.I16)).toBe(300.toShort())
        expect(DynamoValueCodec.boxTyped(0L, 1.25, null, DynamoType.F32)).toBe(1.25f)

        val marker = listOf(1, "a")
        expect(DynamoValueCodec.coerceToType(marker, DynamoType.GenericRef("List", listOf(DynamoType.Dynamic)))).toBe(marker)
        expect(DynamoValueCodec.coerceToType(marker, DynamoType.Union(listOf(DynamoType.Str, DynamoType.I64)))).toBe(marker)
        expect(DynamoValueCodec.coerceToType(marker, DynamoType.MapOf(DynamoType.Str, DynamoType.I64))).toBe(marker)
        expect(DynamoValueCodec.coerceToType(marker, DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Str)))).toBe(marker)
        expect(DynamoValueCodec.coerceToType(marker, DynamoType.TypeVar("T"))).toBe(marker)
    }

    it("exercisesDefaultRuntimeHooksAcrossOpsPropertiesCellsClosuresAndGuards") {
        val hooks = DynamoDefaultRuntimeHooks()

        expect(hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 4L, TestForeignValue("js", longVal = 5L))).toBe(9L)
        expect(hooks.dynamicBinary(DynamoOpcode.DYN_POW, 2L, 3L)).toBe(8.0)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_LT, 2L, 5L)).toBe(true)
        expect(hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 3L, 3.0)).toBe(0)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 7L)).toBe(-7L)
        expect(hooks.dynamicUnary(DynamoOpcode.DYN_NOT, "non-empty")).toBe(false)
        expect(hooks.concatStrings(arrayOf("a", 1L, null, TestForeignValue("php", strVal = "b")))).toBe("a1b")
        expect(hooks.typeOf(42L)).toBe("number")
        expect(hooks.typeOf(TestForeignValue("js", strVal = "hi"))).toBe("string")

        val obj = Any()
        hooks.setProperty(obj, "prop", 123)
        expect(hooks.getProperty(obj, "prop")).toBe(123)
        expect(hooks.deleteProperty(obj, "prop")).toBe(true)
        expect(hooks.getProperty(obj, "prop")).toBeNull()

        hooks.setIndex(obj, "idx", "val")
        expect(hooks.getIndex(obj, "idx")).toBe("val")
        expect(hooks.deleteIndex(obj, "idx")).toBe(true)
        expect(hooks.getIndex(obj, "idx")).toBeNull()

        hooks.setStatic("Cls.S", 99)
        expect(hooks.getStatic("Cls.S")).toBe(99)
        hooks.defineEnv("g", "hello")
        expect(hooks.loadEnv("g")).toBe("hello")
        hooks.storeEnv("g", "world")
        expect(hooks.loadEnv("g")).toBe("world")

        val cell = hooks.allocCell(10)
        expect(hooks.loadCell(cell)).toBe(10)
        hooks.storeCell(cell, 20)
        expect(hooks.loadCell(cell)).toBe(20)

        val fnDecl = DynamoFunctionDecl(
            id = "closure_test",
            name = "closure_test",
            blocks = emptyList(),
            registerCount = 0,
            registerTypes = emptyList()
        )
        val closure = hooks.createClosure(fnDecl, emptyArray()) { args -> args.size * 10 }
        expect(hooks.typeOf(closure)).toBe("function")
        expect(hooks.callDynamic(closure, null, arrayOf("a", "b"))).toBe(20)

        val regexDesc = DynamoRegexDescriptor("[a-z]+", "i", DynamoRegexDialect.ECMASCRIPT)
        expect(hooks.resolvePrecompiledRegex(regexDesc)).toBe(regexDesc)
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d", listOf("%s", ":", "%d"))
        expect(hooks.resolveFormatTemplate(fmtDesc)).toBe(fmtDesc)

        val mapArtifact = DynamoPrecompiledArtifactDescriptor(
            kindTag = "php.lookup",
            key = "routes",
            payload = mapOf("/home" to "HomeController")
        )
        val resolvedMap1 = hooks.resolvePrecompiledArtifact(mapArtifact)
        val resolvedMap2 = hooks.resolvePrecompiledArtifact(mapArtifact)
        expect(resolvedMap2).toBe(resolvedMap1)
        expect(resolvedMap1).toEqual(mapOf<String, Any?>("/home" to "HomeController"))

        val binArtifact = DynamoPrecompiledArtifactDescriptor(
            kindTag = "wasm.blob",
            key = "tbl",
            binaryPayload = byteArrayOf(7, 8, 9)
        )
        val resolvedBin = hooks.resolvePrecompiledArtifact(binArtifact) as ByteArray
        expect(resolvedBin).toEqual(byteArrayOf(7, 8, 9))
        expect(hooks.resolvePrecompiledArtifact(binArtifact)).toBe(resolvedBin)

        val bareArtifact = DynamoPrecompiledArtifactDescriptor(kindTag = "opaque", key = "k")
        expect(hooks.resolvePrecompiledArtifact(bareArtifact)).toBe(bareArtifact)

        expect(hooks.matchesGuardType(42L, DynamoType.I64)).toBe(true)
        expect(hooks.matchesGuardType("42", DynamoType.I64)).toBe(false)
        expect(hooks.matchesGuardType("42", DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str)))).toBe(true)
        expect(hooks.matchesGuardType(null, DynamoType.Nullable(DynamoType.Str))).toBe(true)
        expect(hooks.matchesGuardType(null, DynamoType.Str)).toBe(false)
        expect(hooks.matchesGuardType(listOf(1L, "x"), DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Str)))).toBe(true)
        expect(hooks.matchesGuardType(listOf(1L, 2L), DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Str)))).toBe(false)
        expect(hooks.matchesGuardType(mapOf("a" to 1), DynamoType.MapOf(DynamoType.Str, DynamoType.I64))).toBe(true)
        expect(hooks.matchesGuardType(closure, DynamoType.FunctionType(emptyList(), DynamoType.I64))).toBe(true)
    }

    it("tracksZeroAllocStackFramesAndLazilyMaterializesLines") {
        val support = DynamoStackTraceSupport(initialCapacity = 8)
        expect(support.depth()).toBe(0)
        expect(support.snapshot().isEmpty()).toBe(true)

        val desc1 = DynamoStackFrameDescriptor(
            canonicalId = "App\\User::login",
            originalClassName = "User",
            originalFunctionName = "login",
            originalNamespace = "App",
            sourceFile = "User.php",
            isStatic = true,
            callKind = "method"
        )
        support.pushFrame(desc1, "fallback_login", 14)
        support.pushFrame(null, "helper", 27)
        support.updateTopLine(31)
        expect(support.depth()).toBe(2)

        val lines = support.snapshot()
        expect(lines.size).toBe(2)
        expect(lines[0].functionName).toBe("helper")
        expect(lines[0].line).toBe(31)
        expect(lines[1].functionName).toBe("login")
        expect(lines[1].className).toBe("User")
        expect(lines[1].namespace).toBe("App")
        expect(lines[1].sourceFile).toBe("User.php")
        expect(lines[1].isStatic).toBe(true)
        expect(lines[1].format()).toBe("App.User::login (User.php:14)")

        val ex = DynamoException("err").withStackTrace(lines)
        expect(ex.stackTraceLines.size).toBe(2)
        expect(ex.message).toBeNotNull()

        support.truncate(1)
        expect(support.depth()).toBe(1)
        support.popFrame()
        expect(support.depth()).toBe(0)
    }
}
