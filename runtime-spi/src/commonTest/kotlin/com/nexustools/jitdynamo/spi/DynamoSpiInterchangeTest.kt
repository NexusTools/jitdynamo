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
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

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

class DynamoSpiInterchangeTest {
    @Test
    fun unboxesForeignValuesInCodecAndValueAdapter() {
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

        assertTrue(DynamoValueCodec.toBool(fBool))
        assertEquals(true, DynamoValueCodec.asBooleanOrNull(fBool))
        assertNull(DynamoValueCodec.asBooleanOrNull(fStr))
        assertEquals(42L, DynamoValueCodec.toLong(fLong))
        assertEquals(42, DynamoValueCodec.toInt(fLong))
        assertEquals(3.5, DynamoValueCodec.toDouble(fDouble))
        assertEquals("hello", DynamoValueCodec.asStringOrNull(fStr))
        assertNull(DynamoValueCodec.asStringOrNull(123))
        assertEquals("hello", DynamoValueCodec.toStringValue(fStr))

        assertEquals(true, DynamoValueAdapter.toHostValue(fBool))
        assertEquals(42L, DynamoValueAdapter.toHostValue(fLong))
        assertEquals(3.5, DynamoValueAdapter.toHostValue(fDouble))
        assertEquals("hello", DynamoValueAdapter.toHostValue(fStr))
        assertContentEquals(byteArrayOf(1, 2, 3), DynamoValueAdapter.toHostValue(fBytes) as ByteArray)
        assertEquals(listOf(10, 20), DynamoValueAdapter.toListOrNull(fList))
        assertEquals(mapOf("k" to "v"), DynamoValueAdapter.toMapOrNull(fMap))
        assertSame(shape, DynamoValueAdapter.toHostValue(fShape))
        assertSame(callable, DynamoValueAdapter.toCallableOrNull(fCall))
        assertEquals("ctx:2", DynamoValueAdapter.toCallableOrNull(fCall)!!.call("ctx", "a", "b"))

        val lambda0 = DynamoValueAdapter.toCallableOrNull({ "ok0" })
        assertEquals("ok0", lambda0!!.call(null))
        val lambda1 = DynamoValueAdapter.toCallableOrNull { args: Array<Any?> -> args.size }
        assertEquals(3, lambda1!!.call(null, 1, 2, 3))
    }

    @Test
    fun handlesNewDynamoTypesInValueCodec() {
        assertEquals((-5).toByte(), DynamoValueCodec.coerceToType(-5L, DynamoType.I8))
        assertEquals(250, DynamoValueCodec.coerceToType(250L, DynamoType.U8))
        assertEquals((-1234).toShort(), DynamoValueCodec.coerceToType(-1234L, DynamoType.I16))
        assertEquals(2.5f, DynamoValueCodec.coerceToType(2.5, DynamoType.F32))

        assertEquals((-5).toByte(), DynamoValueCodec.boxTyped(-5L, 0.0, null, DynamoType.I8))
        assertEquals(200, DynamoValueCodec.boxTyped(200L, 0.0, null, DynamoType.U8))
        assertEquals(300.toShort(), DynamoValueCodec.boxTyped(300L, 0.0, null, DynamoType.I16))
        assertEquals(1.25f, DynamoValueCodec.boxTyped(0L, 1.25, null, DynamoType.F32))

        val marker = listOf(1, "a")
        assertSame(marker, DynamoValueCodec.coerceToType(marker, DynamoType.GenericRef("List", listOf(DynamoType.Dynamic))))
        assertSame(marker, DynamoValueCodec.coerceToType(marker, DynamoType.Union(listOf(DynamoType.Str, DynamoType.I64))))
        assertSame(marker, DynamoValueCodec.coerceToType(marker, DynamoType.MapOf(DynamoType.Str, DynamoType.I64)))
        assertSame(marker, DynamoValueCodec.coerceToType(marker, DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Str))))
        assertSame(marker, DynamoValueCodec.coerceToType(marker, DynamoType.TypeVar("T")))
    }

    @Test
    fun exercisesDefaultRuntimeHooksAcrossOpsPropertiesCellsClosuresAndGuards() {
        val hooks = DynamoDefaultRuntimeHooks()

        assertEquals(9L, hooks.dynamicBinary(DynamoOpcode.DYN_ADD, 4L, TestForeignValue("js", longVal = 5L)))
        assertEquals(8.0, hooks.dynamicBinary(DynamoOpcode.DYN_POW, 2L, 3L))
        assertEquals(true, hooks.dynamicCompare(DynamoOpcode.DYN_LT, 2L, 5L))
        assertEquals(0, hooks.dynamicCompare(DynamoOpcode.DYN_SPACESHIP, 3L, 3.0))
        assertEquals(-7L, hooks.dynamicUnary(DynamoOpcode.DYN_NEG, 7L))
        assertEquals(false, hooks.dynamicUnary(DynamoOpcode.DYN_NOT, "non-empty"))
        assertEquals("a1b", hooks.concatStrings(arrayOf("a", 1L, null, TestForeignValue("php", strVal = "b"))))
        assertEquals("number", hooks.typeOf(42L))
        assertEquals("string", hooks.typeOf(TestForeignValue("js", strVal = "hi")))

        val obj = Any()
        hooks.setProperty(obj, "prop", 123)
        assertEquals(123, hooks.getProperty(obj, "prop"))
        assertTrue(hooks.deleteProperty(obj, "prop"))
        assertNull(hooks.getProperty(obj, "prop"))

        hooks.setIndex(obj, "idx", "val")
        assertEquals("val", hooks.getIndex(obj, "idx"))
        assertTrue(hooks.deleteIndex(obj, "idx"))
        assertNull(hooks.getIndex(obj, "idx"))

        hooks.setStatic("Cls.S", 99)
        assertEquals(99, hooks.getStatic("Cls.S"))
        hooks.defineEnv("g", "hello")
        assertEquals("hello", hooks.loadEnv("g"))
        hooks.storeEnv("g", "world")
        assertEquals("world", hooks.loadEnv("g"))

        val cell = hooks.allocCell(10)
        assertEquals(10, hooks.loadCell(cell))
        hooks.storeCell(cell, 20)
        assertEquals(20, hooks.loadCell(cell))

        val fnDecl = DynamoFunctionDecl(
            id = "closure_test",
            name = "closure_test",
            blocks = emptyList(),
            registerCount = 0,
            registerTypes = emptyList()
        )
        val closure = hooks.createClosure(fnDecl, emptyArray()) { args -> args.size * 10 }
        assertEquals("function", hooks.typeOf(closure))
        assertEquals(20, hooks.callDynamic(closure, null, arrayOf("a", "b")))

        val regexDesc = DynamoRegexDescriptor("[a-z]+", "i", DynamoRegexDialect.ECMASCRIPT)
        assertSame(regexDesc, hooks.resolvePrecompiledRegex(regexDesc))
        val fmtDesc = DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%d", listOf("%s", ":", "%d"))
        assertSame(fmtDesc, hooks.resolveFormatTemplate(fmtDesc))

        val mapArtifact = DynamoPrecompiledArtifactDescriptor(
            kindTag = "php.lookup",
            key = "routes",
            payload = mapOf("/home" to "HomeController")
        )
        val resolvedMap1 = hooks.resolvePrecompiledArtifact(mapArtifact)
        val resolvedMap2 = hooks.resolvePrecompiledArtifact(mapArtifact)
        assertSame(resolvedMap1, resolvedMap2)
        assertEquals(mapOf<String, Any?>("/home" to "HomeController"), resolvedMap1)

        val binArtifact = DynamoPrecompiledArtifactDescriptor(
            kindTag = "wasm.blob",
            key = "tbl",
            binaryPayload = byteArrayOf(7, 8, 9)
        )
        val resolvedBin = hooks.resolvePrecompiledArtifact(binArtifact) as ByteArray
        assertContentEquals(byteArrayOf(7, 8, 9), resolvedBin)
        assertSame(resolvedBin, hooks.resolvePrecompiledArtifact(binArtifact))

        val bareArtifact = DynamoPrecompiledArtifactDescriptor(kindTag = "opaque", key = "k")
        assertSame(bareArtifact, hooks.resolvePrecompiledArtifact(bareArtifact))

        assertTrue(hooks.matchesGuardType(42L, DynamoType.I64))
        assertFalse(hooks.matchesGuardType("42", DynamoType.I64))
        assertTrue(hooks.matchesGuardType("42", DynamoType.Union(listOf(DynamoType.I64, DynamoType.Str))))
        assertTrue(hooks.matchesGuardType(null, DynamoType.Nullable(DynamoType.Str)))
        assertFalse(hooks.matchesGuardType(null, DynamoType.Str))
        assertTrue(hooks.matchesGuardType(listOf(1L, "x"), DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Str))))
        assertFalse(hooks.matchesGuardType(listOf(1L, 2L), DynamoType.Tuple(listOf(DynamoType.I64, DynamoType.Str))))
        assertTrue(hooks.matchesGuardType(mapOf("a" to 1), DynamoType.MapOf(DynamoType.Str, DynamoType.I64)))
        assertTrue(hooks.matchesGuardType(closure, DynamoType.FunctionType(emptyList(), DynamoType.I64)))
    }

    @Test
    fun tracksZeroAllocStackFramesAndLazilyMaterializesLines() {
        val support = DynamoStackTraceSupport(initialCapacity = 8)
        assertEquals(0, support.depth())
        assertTrue(support.snapshot().isEmpty())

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
        assertEquals(2, support.depth())

        val lines = support.snapshot()
        assertEquals(2, lines.size)
        assertEquals("helper", lines[0].functionName)
        assertEquals(31, lines[0].line)
        assertEquals("login", lines[1].functionName)
        assertEquals("User", lines[1].className)
        assertEquals("App", lines[1].namespace)
        assertEquals("User.php", lines[1].sourceFile)
        assertTrue(lines[1].isStatic)
        assertEquals("App.User::login (User.php:14)", lines[1].format())

        val ex = DynamoException("err").withStackTrace(lines)
        assertEquals(2, ex.stackTraceLines.size)
        assertNotNull(ex.message)

        support.truncate(1)
        assertEquals(1, support.depth())
        support.popFrame()
        assertEquals(0, support.depth())
    }
}
