package com.nexustools.jitdynamo.jvm

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoSourceSpan
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.spi.DynamoException
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.jitdynamo.spi.DynamoPolymorphicIC
import com.nexustools.jitdynamo.spi.DynamoRuntimeHooks
import com.nexustools.jitdynamo.spi.DynamoShapeObject
import com.nexustools.jitdynamo.spi.DynamoTieringPolicy
import com.nexustools.jitdynamo.spi.DynamoValueCodec
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class TestShapeObject(
    override val dynamoShapeId: Int,
    private val slotMap: Map<String, Int>,
    private val slots: Array<Any?>
) : DynamoShapeObject {
    var resolveCalls: Int = 0
    var readCalls: Int = 0
    var writeCalls: Int = 0

    override fun readDynamoSlot(slot: Int): Any? {
        readCalls++
        return slots[slot]
    }

    override fun writeDynamoSlot(slot: Int, value: Any?) {
        writeCalls++
        slots[slot] = value
    }

    override fun resolveDynamoSlot(name: String): Int {
        resolveCalls++
        return slotMap[name] ?: -1
    }
}

private class TestCell(var value: Any?)

private class TestClosure(
    val fn: DynamoFunctionDecl,
    val captures: Array<Any?>,
    val executor: (Array<Any?>) -> Any?
)

private class TestGuestError(val typeName: String, val messageText: String)

private class TestJvmRuntimeHooks : DynamoRuntimeHooks {
    val env = HashMap<String, Any?>()
    val statics = HashMap<String, Any?>()
    var hookGetPropertyCalls = 0
    var hookSetPropertyCalls = 0
    var hookCallMethodCalls = 0

    override fun dynamicBinary(opcode: DynamoOpcode, left: Any?, right: Any?): Any? {
        return if (left is Double || right is Double || opcode == DynamoOpcode.DYN_POW) {
            val a = DynamoValueCodec.toDouble(left)
            val b = DynamoValueCodec.toDouble(right)
            when (opcode) {
                DynamoOpcode.DYN_ADD -> a + b
                DynamoOpcode.DYN_SUB -> a - b
                DynamoOpcode.DYN_MUL -> a * b
                DynamoOpcode.DYN_DIV -> a / b
                DynamoOpcode.DYN_MOD -> a % b
                DynamoOpcode.DYN_POW -> a.pow(b)
                else -> throw IllegalArgumentException("Unsupported fp binary opcode: $opcode")
            }
        } else {
            val a = DynamoValueCodec.toLong(left)
            val b = DynamoValueCodec.toLong(right)
            when (opcode) {
                DynamoOpcode.DYN_ADD -> a + b
                DynamoOpcode.DYN_SUB -> a - b
                DynamoOpcode.DYN_MUL -> a * b
                DynamoOpcode.DYN_DIV -> a / b
                DynamoOpcode.DYN_MOD -> a % b
                DynamoOpcode.DYN_BIT_AND -> a and b
                DynamoOpcode.DYN_BIT_OR -> a or b
                DynamoOpcode.DYN_BIT_XOR -> a xor b
                DynamoOpcode.DYN_SHL -> a shl b.toInt()
                DynamoOpcode.DYN_SHR -> a shr b.toInt()
                DynamoOpcode.DYN_USHR -> a ushr b.toInt()
                else -> throw IllegalArgumentException("Unsupported int binary opcode: $opcode")
            }
        }
    }

    override fun dynamicCompare(opcode: DynamoOpcode, left: Any?, right: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_EQ, DynamoOpcode.DYN_STRICT_EQ -> left == right
        DynamoOpcode.DYN_NE, DynamoOpcode.DYN_STRICT_NE -> left != right
        DynamoOpcode.DYN_LT -> DynamoValueCodec.toDouble(left) < DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_LE -> DynamoValueCodec.toDouble(left) <= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GT -> DynamoValueCodec.toDouble(left) > DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_GE -> DynamoValueCodec.toDouble(left) >= DynamoValueCodec.toDouble(right)
        DynamoOpcode.DYN_SPACESHIP -> DynamoValueCodec.toDouble(left).compareTo(DynamoValueCodec.toDouble(right))
        else -> throw IllegalArgumentException("Unsupported compare opcode: $opcode")
    }

    override fun dynamicUnary(opcode: DynamoOpcode, value: Any?): Any? = when (opcode) {
        DynamoOpcode.DYN_NEG -> if (value is Double) -value else -DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_POS -> if (value is Double) value else DynamoValueCodec.toLong(value)
        DynamoOpcode.DYN_BIT_NOT -> DynamoValueCodec.toLong(value).inv()
        DynamoOpcode.DYN_NOT -> !isTruthy(value)
        else -> throw IllegalArgumentException("Unsupported unary opcode: $opcode")
    }

    override fun dynamicConcat(left: Any?, right: Any?): Any? =
        "${DynamoValueCodec.toStringValue(left)}${DynamoValueCodec.toStringValue(right)}"

    override fun isTruthy(value: Any?): Boolean = DynamoValueCodec.toBoolean(value)

    override fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> "boolean"
        is Int, is Long, is Double -> "number"
        is String -> "string"
        is TestClosure -> "function"
        else -> "object"
    }

    override fun instanceOf(value: Any?, target: Any?, typeName: String?): Boolean =
        value is TestGuestError && value.typeName == typeName

    override fun cast(value: Any?, targetType: DynamoType): Any? =
        DynamoValueCodec.coerceToType(value, targetType)

    override fun getProperty(target: Any?, name: String): Any? {
        hookGetPropertyCalls++
        return when (target) {
            is DynamoShapeObject -> {
                val slot = target.resolveDynamoSlot(name)
                if (slot >= 0) target.readDynamoSlot(slot) else null
            }
            is Map<*, *> -> target[name]
            else -> null
        }
    }

    override fun setProperty(target: Any?, name: String, value: Any?) {
        hookSetPropertyCalls++
        when (target) {
            is DynamoShapeObject -> {
                val slot = target.resolveDynamoSlot(name)
                if (slot >= 0) target.writeDynamoSlot(slot, value)
            }
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (target as MutableMap<String, Any?>)[name] = value
            }
        }
    }

    override fun deleteProperty(target: Any?, name: String): Boolean {
        if (target is MutableMap<*, *>) return target.remove(name) != null
        return false
    }

    override fun getIndex(target: Any?, index: Any?): Any? {
        @Suppress("UNCHECKED_CAST")
        return (target as MutableList<Any?>)[DynamoValueCodec.toInt(index)]
    }

    override fun setIndex(target: Any?, index: Any?, value: Any?) {
        @Suppress("UNCHECKED_CAST")
        (target as MutableList<Any?>)[DynamoValueCodec.toInt(index)] = value
    }

    override fun deleteIndex(target: Any?, index: Any?): Boolean {
        @Suppress("UNCHECKED_CAST")
        val list = target as MutableList<Any?>
        val idx = DynamoValueCodec.toInt(index)
        if (idx in list.indices) {
            list[idx] = null
            return true
        }
        return false
    }

    override fun getStatic(ownerAndMember: String): Any? = statics[ownerAndMember]

    override fun setStatic(ownerAndMember: String, value: Any?) {
        statics[ownerAndMember] = value
    }

    override fun callDirect(functionName: String, args: Array<Any?>): Any? =
        throw UnsupportedOperationException("No host function '$functionName'")

    override fun callMethod(receiver: Any?, methodName: String, args: Array<Any?>): Any? {
        hookCallMethodCalls++
        val member = when (receiver) {
            is DynamoShapeObject -> {
                val slot = receiver.resolveDynamoSlot(methodName)
                if (slot >= 0) receiver.readDynamoSlot(slot) else null
            }
            is Map<*, *> -> receiver[methodName]
            else -> null
        }
        return if (member != null) callDynamic(member, receiver, args) else null
    }

    override fun callDynamic(callee: Any?, receiver: Any?, args: Array<Any?>): Any? = when (callee) {
        is TestClosure -> callee.executor(args)
        is Function1<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            (callee as (Array<Any?>) -> Any?)(args)
        }
        is Function2<*, *, *> -> {
            @Suppress("UNCHECKED_CAST")
            (callee as (Any?, Array<Any?>) -> Any?)(receiver, args)
        }
        else -> throw IllegalStateException("Not callable: $callee")
    }

    override fun construct(callee: Any?, args: Array<Any?>): Any? = callDynamic(callee, null, args)

    override fun newObject(className: String?): Any = LinkedHashMap<String, Any?>()

    override fun newArray(elements: Array<Any?>): Any = elements.toMutableList()

    override fun newInstance(className: String, args: Array<Any?>): Any =
        TestGuestError(className, args.firstOrNull()?.toString() ?: className)

    override fun createClosure(
        function: DynamoFunctionDecl,
        captures: Array<Any?>,
        executor: (Array<Any?>) -> Any?
    ): Any = TestClosure(function, captures, executor)

    override fun allocCell(initialValue: Any?): Any = TestCell(initialValue)

    override fun loadCell(cell: Any?): Any? = (cell as TestCell).value

    override fun storeCell(cell: Any?, value: Any?) {
        (cell as TestCell).value = value
    }

    override fun loadEnv(name: String): Any? = env[name]

    override fun storeEnv(name: String, value: Any?) {
        env[name] = value
    }

    override fun defineEnv(name: String, value: Any?) {
        env[name] = value
    }

    override fun wrapException(throwable: Throwable): Any? =
        if (throwable is DynamoException) throwable.payload else TestGuestError("HostError", throwable.message ?: "error")

    override fun toThrowable(value: Any?): Throwable =
        value as? Throwable ?: DynamoException(value)

    override fun matchesExceptionType(exceptionValue: Any?, catchTypeFqn: String?): Boolean {
        if (catchTypeFqn == null) return true
        return exceptionValue is TestGuestError && exceptionValue.typeName == catchTypeFqn
    }

    override fun awaitValue(value: Any?): Any? = value
}

class JvmBytecodeVerificationTest {
    private fun strictEngine(): JvmDynamoEngine =
        JvmDynamoEngine(
            DynamoTieringPolicy(
                allowInterpreterFallback = false,
                forceTier = DynamoExecutionTier.JVM_BYTECODE
            )
        )

    @Test
    fun testUnboxedArithmeticLoopsBranchesSwitchAndRecursiveCallDirectWithoutJavac() {
        val hooks = TestJvmRuntimeHooks()
        val engine = strictEngine()

        // 1. I64 loop sum(n) = 1 + 2 + ... + n
        val sumFn = DynamoIrBuilder(
            id = "sumLoop",
            name = "sumLoop",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val cond = createBlock("cond")
            val body = createBlock("body")
            val exit = createBlock("exit")

            val n = allocReg(DynamoType.I64)
            val i = allocReg(DynamoType.I64)
            val acc = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val cmp = allocReg(DynamoType.Bool)

            switchToBlock(entry)
            loadParam(n, 0)
            constI64(i, 1L)
            constI64(acc, 0L)
            constI64(one, 1L)
            jump(cond)

            switchToBlock(cond)
            cmpI64(cmp, i, n, DynamoCmpPredicate.LE)
            branchIfTrue(cmp, body, exit)

            switchToBlock(body)
            addI64(acc, acc, i)
            addI64(i, i, one)
            jump(cond)

            switchToBlock(exit)
            ret(acc)
        }.build()

        // 2. F64 math + if/else: evalF64(a: F64, b: F64) -> if (a > b) (a * b) - 1.5 else (a + b) / 2.0
        val fpFn = DynamoIrBuilder(
            id = "evalF64",
            name = "evalF64",
            params = listOf(
                DynamoParamDecl("a", DynamoType.F64),
                DynamoParamDecl("b", DynamoType.F64)
            ),
            returnType = DynamoType.F64
        ).apply {
            val entry = createBlock("entry")
            val thenB = createBlock("then")
            val elseB = createBlock("else")
            val merge = createBlock("merge")

            val a = allocReg(DynamoType.F64)
            val b = allocReg(DynamoType.F64)
            val c = allocReg(DynamoType.Bool)
            val res = allocReg(DynamoType.F64)
            val k1 = allocReg(DynamoType.F64)
            val k2 = allocReg(DynamoType.F64)

            switchToBlock(entry)
            loadParam(a, 0)
            loadParam(b, 1)
            cmpF64(c, a, b, DynamoCmpPredicate.GT)
            branchIfTrue(c, thenB, elseB)

            switchToBlock(thenB)
            mulF64(res, a, b)
            constF64(k1, 1.5)
            subF64(res, res, k1)
            jump(merge)

            switchToBlock(elseB)
            addF64(res, a, b)
            constF64(k2, 2.0)
            divF64(res, res, k2)
            jump(merge)

            switchToBlock(merge)
            ret(res)
        }.build()

        // 3. SWITCH_TABLE (both dense tableswitch and sparse lookupswitch)
        val denseSwitchFn = DynamoIrBuilder(
            id = "denseSwitch",
            name = "denseSwitch",
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val b0 = createBlock("c0")
            val b1 = createBlock("c1")
            val b2 = createBlock("c2")
            val bDef = createBlock("cDef")

            val k = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(k, 0)
            switchTable(k, longArrayOf(0L, 1L, 2L), intArrayOf(b0, b1, b2), bDef)

            switchToBlock(b0); constI64(out, 100L); ret(out)
            switchToBlock(b1); constI64(out, 200L); ret(out)
            switchToBlock(b2); constI64(out, 300L); ret(out)
            switchToBlock(bDef); constI64(out, -1L); ret(out)
        }.build()

        val sparseSwitchFn = DynamoIrBuilder(
            id = "sparseSwitch",
            name = "sparseSwitch",
            params = listOf(DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val b1 = createBlock("c1")
            val b2 = createBlock("c2")
            val bDef = createBlock("cDef")

            val k = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(k, 0)
            switchTable(k, longArrayOf(10L, 5000L), intArrayOf(b1, b2), bDef)

            switchToBlock(b1); constI64(out, 111L); ret(out)
            switchToBlock(b2); constI64(out, 222L); ret(out)
            switchToBlock(bDef); constI64(out, 999L); ret(out)
        }.build()

        // 4. Recursive CALL_DIRECT: fib(n: I64): I64
        val fibFn = DynamoIrBuilder(
            id = "fib",
            name = "fib",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val base = createBlock("base")
            val rec = createBlock("rec")

            val n = allocReg(DynamoType.I64)
            val two = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val cmp = allocReg(DynamoType.Bool)
            val n1 = allocReg(DynamoType.I64)
            val n2 = allocReg(DynamoType.I64)
            val r1 = allocReg(DynamoType.I64)
            val r2 = allocReg(DynamoType.I64)
            val sum = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(n, 0)
            constI64(two, 2L)
            cmpI64(cmp, n, two, DynamoCmpPredicate.LT)
            branchIfTrue(cmp, base, rec)

            switchToBlock(base)
            ret(n)

            switchToBlock(rec)
            constI64(one, 1L)
            subI64(n1, n, one)
            subI64(n2, n, two)
            callDirect(r1, "fib", intArrayOf(n1))
            callDirect(r2, "fib", intArrayOf(n2))
            addI64(sum, r1, r2)
            ret(sum)
        }.build()

        val module = DynamoModule(
            name = "ArithmeticModule",
            packageName = "com.example.math",
            sourceFile = "Arithmetic.dyn",
            functions = listOf(sumFn, fpFn, denseSwitchFn, sparseSwitchFn, fibFn)
        )

        val compiled = engine.compileModule(module, hooks)
        assertFalse(engine.isJavaCompilerInitialized, "compileModule must NOT initialize ToolProvider/javac")
        assertEquals(DynamoExecutionTier.JVM_BYTECODE, compiled.tier)
        assertFalse(compiled.cacheHit)

        // Verify JVMS v55 header (0xCAFEBABE, major_version=55)
        for ((_, bytes) in compiled.classBytes) {
            assertTrue(bytes.size > 10)
            val magic = ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
            val major = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
            assertEquals(0xCAFEBABE.toInt(), magic)
            assertEquals(55, major)
        }

        assertEquals(5050L, compiled.invokeFunction("sumLoop", arrayOf(100L)))
        assertEquals(10.5, compiled.invokeFunction("evalF64", arrayOf(4.0, 3.0)))
        assertEquals(3.5, compiled.invokeFunction("evalF64", arrayOf(3.0, 4.0)))
        assertEquals(100L, compiled.invokeFunction("denseSwitch", arrayOf(0L)))
        assertEquals(300L, compiled.invokeFunction("denseSwitch", arrayOf(2L)))
        assertEquals(-1L, compiled.invokeFunction("denseSwitch", arrayOf(5_000_000_000L)))
        assertEquals(111L, compiled.invokeFunction("sparseSwitch", arrayOf(10L)))
        assertEquals(222L, compiled.invokeFunction("sparseSwitch", arrayOf(5000L)))
        assertEquals(999L, compiled.invokeFunction("sparseSwitch", arrayOf(42L)))
        assertEquals(55L, compiled.invokeFunction("fib", arrayOf(10L)))
        assertFalse(engine.isJavaCompilerInitialized)
    }

    @Test
    fun testRealClassInterfaceEnumInstantiationVirtualDispatchAndStatics() {
        val hooks = TestJvmRuntimeHooks()
        val engine = strictEngine()

        // Interface Greeter { fun greet(delta: I64): I64 }
        val greeterIface = DynamoInterfaceDecl(
            name = "CounterApi",
            packageName = "com.example.oop",
            constants = mapOf("VERSION" to 7),
            methods = listOf(
                DynamoMethodDecl(
                    name = "addAndGet",
                    modifiers = setOf(DynamoModifier.ABSTRACT),
                    function = DynamoFunctionDecl(
                        id = "CounterApi.addAndGet",
                        name = "addAndGet",
                        params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
                        returnType = DynamoType.I64,
                        blocks = emptyList(),
                        registerCount = 0,
                        registerTypes = emptyList()
                    )
                )
            )
        )

        // Enum Color(Int code) { RED(10), GREEN(20), BLUE(30); fun doubled(): I32 }
        val colorDoubledFn = DynamoIrBuilder(
            id = "Color.doubled",
            name = "doubled",
            returnType = DynamoType.I32
        ).apply {
            createBlock("entry")
            val self = allocReg(DynamoType.Ref("com.example.oop.Color"))
            val code = allocReg(DynamoType.I32)
            val code64 = allocReg(DynamoType.I64)
            val two = allocReg(DynamoType.I64)
            val doubled64 = allocReg(DynamoType.I64)
            val out = allocReg(DynamoType.I32)
            loadThis(self)
            getField(code, self, "value")
            // wait: value field on Color is generated, test getField fallback or direct
            convI32ToI64(code64, code)
            constI64(two, 2L)
            mulI64(doubled64, code64, two)
            convI64ToI32(out, doubled64)
            ret(out)
        }.build()

        val colorEnum = DynamoEnumDecl(
            name = "Color",
            packageName = "com.example.oop",
            backingType = DynamoType.I32,
            entries = listOf(
                DynamoEnumEntryDecl("RED", 10),
                DynamoEnumEntryDecl("GREEN", 20),
                DynamoEnumEntryDecl("BLUE", 30)
            ),
            methods = listOf(DynamoMethodDecl(name = "doubled", function = colorDoubledFn))
        )

        // Class Counter(initVal: I64) : CounterApi { var total: I64; static var instances: I64 = 0; ... }
        val ctorFn = DynamoIrBuilder(
            id = "Counter.<init>",
            name = "<init>",
            params = listOf(DynamoParamDecl("initVal", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            val self = allocReg(DynamoType.Ref("com.example.oop.Counter"))
            val v = allocReg(DynamoType.I64)
            val curStatic = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val nextStatic = allocReg(DynamoType.I64)
            loadThis(self)
            loadParam(v, 0)
            setField(self, "total", v)
            getStatic(curStatic, "com.example.oop.Counter.instances")
            constI64(one, 1L)
            addI64(nextStatic, curStatic, one)
            setStatic("com.example.oop.Counter.instances", nextStatic)
            retVoid()
        }.build()

        val addAndGetFn = DynamoIrBuilder(
            id = "Counter.addAndGet",
            name = "addAndGet",
            params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val self = allocReg(DynamoType.Ref("com.example.oop.Counter"))
            val cur = allocReg(DynamoType.I64)
            val d = allocReg(DynamoType.I64)
            val next = allocReg(DynamoType.I64)
            loadThis(self)
            getField(cur, self, "total")
            loadParam(d, 0)
            addI64(next, cur, d)
            setField(self, "total", next)
            ret(next)
        }.build()

        val staticGetInstancesFn = DynamoIrBuilder(
            id = "Counter.getInstances",
            name = "getInstances",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            getStatic(r, "com.example.oop.Counter.instances")
            ret(r)
        }.build()

        val counterClass = DynamoClassDecl(
            name = "Counter",
            packageName = "com.example.oop",
            interfaces = listOf("com.example.oop.CounterApi"),
            fields = listOf(
                DynamoFieldDecl("total", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 0L, hasExplicitInitializer = true)
            ),
            staticFields = listOf(
                DynamoFieldDecl("instances", DynamoType.I64, DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), initialValue = 0L, hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(DynamoVisibility.PUBLIC, ctorFn)),
            methods = listOf(DynamoMethodDecl("addAndGet", DynamoVisibility.PUBLIC, function = addAndGetFn)),
            staticMethods = listOf(DynamoMethodDecl("getInstances", DynamoVisibility.PUBLIC, setOf(DynamoModifier.STATIC), function = staticGetInstancesFn))
        )

        // Top-level driver function using NEW_INSTANCE + CALL_VIRTUAL + GET_STATIC + GET_FIELD
        val driverFn = DynamoIrBuilder(
            id = "runOop",
            name = "runOop",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val initArg = allocReg(DynamoType.I64)
            val c1 = allocReg(DynamoType.Ref("com.example.oop.Counter"))
            val api = allocReg(DynamoType.Ref("com.example.oop.CounterApi"))
            val delta = allocReg(DynamoType.I64)
            val res = allocReg(DynamoType.I64)
            val c2 = allocReg(DynamoType.Ref("com.example.oop.Counter"))
            val instCount = allocReg(DynamoType.I64)
            val total = allocReg(DynamoType.I64)

            constI64(initArg, 100L)
            newInstance(c1, "com.example.oop.Counter", intArrayOf(initArg))
            move(api, c1)
            constI64(delta, 25L)
            callVirtual(res, api, "addAndGet", intArrayOf(delta))
            newInstance(c2, "com.example.oop.Counter", intArrayOf(res))
            getStatic(instCount, "com.example.oop.Counter.instances")
            addI64(total, res, instCount)
            ret(total)
        }.build()

        val module = DynamoModule(
            name = "OopModule",
            packageName = "com.example.oop",
            sourceFile = "Oop.dyn",
            interfaces = listOf(greeterIface),
            classes = listOf(counterClass),
            enums = listOf(colorEnum),
            functions = listOf(driverFn)
        )

        val compiled = engine.compileModule(module, hooks)
        assertFalse(engine.isJavaCompilerInitialized)

        val ifaceCls = compiled.loadedClasses.getValue("com.example.oop.CounterApi")
        val counterCls = compiled.loadedClasses.getValue("com.example.oop.Counter")
        val enumCls = compiled.loadedClasses.getValue("com.example.oop.Color")

        assertTrue(ifaceCls.isInterface)
        assertEquals(7, ifaceCls.getField("VERSION").get(null))
        assertTrue(ifaceCls.isAssignableFrom(counterCls))

        assertTrue(enumCls.isEnum)
        val constants = enumCls.enumConstants
        assertEquals(3, constants.size)
        val green = enumCls.getMethod("valueOf", String::class.java).invoke(null, "GREEN")
        assertEquals(20, enumCls.getMethod("getValue").invoke(green))
        assertEquals(40, enumCls.getMethod("doubled").invoke(green))

        // Driver creates 2 Counter instances: 100 + 25 = 125, instances = 2 -> 127
        assertEquals(127L, compiled.invokeFunction("runOop"))
        assertEquals(2L, counterCls.getMethod("getInstances").invoke(null))

        // Direct reflection instantiation + virtual dispatch
        val instance = counterCls.getConstructor(Long::class.javaPrimitiveType).newInstance(50L)
        val updated = ifaceCls.getMethod("addAndGet", Long::class.javaPrimitiveType).invoke(instance, 15L)
        assertEquals(65L, updated)
        assertEquals(3L, counterCls.getMethod("getInstances").invoke(null))
    }

    @Test
    fun testInvokedynamicFourWayPicAndMegamorphicTransition() {
        val hooks = TestJvmRuntimeHooks()
        val engine = strictEngine()

        val fn = DynamoIrBuilder(
            id = "picTest",
            name = "picTest",
            params = listOf(
                DynamoParamDecl("obj", DynamoType.Dynamic),
                DynamoParamDecl("newVal", DynamoType.Dynamic),
                DynamoParamDecl("arg", DynamoType.Dynamic)
            ),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val obj = allocReg(DynamoType.Dynamic)
            val newVal = allocReg(DynamoType.Dynamic)
            val arg = allocReg(DynamoType.Dynamic)
            val oldProp = allocReg(DynamoType.Dynamic)
            val methodRes = allocReg(DynamoType.Dynamic)
            val combined = allocReg(DynamoType.Dynamic)

            loadParam(obj, 0)
            loadParam(newVal, 1)
            loadParam(arg, 2)
            getPropIc(oldProp, obj, "value")
            setPropIc(obj, "value", newVal)
            callMethodIc(methodRes, obj, "compute", intArrayOf(arg))
            dynBinary(DynamoOpcode.DYN_ADD, combined, oldProp, methodRes)
            ret(combined)
        }.build()

        val module = DynamoModule(
            name = "PicModule",
            packageName = "com.example.pic",
            functions = listOf(fn)
        )
        val compiled = engine.compileModule(module, hooks)
        val compiledFn = compiled.getFunction("picTest")!!
        assertEquals(3, compiledFn.icSlots.size)

        val methodImpl: (Any?, Array<Any?>) -> Any? = { _, args ->
            DynamoValueCodec.toLong(args[0]) + 100L
        }

        // 4 distinct shapes (1, 2, 3, 4) — each shape should call resolveDynamoSlot ONCE per IC site (3 sites)
        val shapes = (1..4).map { shapeId ->
            TestShapeObject(
                dynamoShapeId = shapeId,
                slotMap = mapOf("value" to (shapeId - 1) % 2, "compute" to 2),
                slots = arrayOf(10L * shapeId, 10L * shapeId, methodImpl)
            )
        }

        // First call per shape populates PIC (1 miss per site)
        for (shape in shapes) {
            val res = compiledFn.invoke(arrayOf(shape, 99L, 5L))
            assertEquals(10L * shape.dynamoShapeId + 105L, res)
            assertEquals(3, shape.resolveCalls, "Expected exactly 1 resolveDynamoSlot per IC site on cold miss")
        }

        // 20 hot calls across all 4 shapes: resolveCalls MUST NOT increase!
        repeat(20) { iter ->
            val shape = shapes[iter % 4]
            val prevResolves = shape.resolveCalls
            val res = compiledFn.invoke(arrayOf(shape, 50L + iter, 7L))
            assertTrue(res is Long)
            assertEquals(prevResolves, shape.resolveCalls, "resolveDynamoSlot must NOT be called on 4-way PIC hits!")
        }

        assertEquals(0, hooks.hookGetPropertyCalls)
        assertEquals(0, hooks.hookSetPropertyCalls)
        assertEquals(0, hooks.hookCallMethodCalls)
        for (ic in compiledFn.icSlots) {
            assertEquals(DynamoPolymorphicIC.State.POLYMORPHIC, ic.state)
            assertEquals(4, ic.entryCount)
            assertEquals(4L, ic.missCount)
            assertEquals(20L, ic.hitCount)
        }

        // 5th distinct shape triggers transition to MEGAMORPHIC and delegates to hooks
        val shape5 = TestShapeObject(
            dynamoShapeId = 5,
            slotMap = mapOf("value" to 0, "compute" to 1),
            slots = arrayOf(500L, methodImpl)
        )
        val megaRes = compiledFn.invoke(arrayOf(shape5, 555L, 10L))
        assertEquals(610L, megaRes)
        for (ic in compiledFn.icSlots) {
            assertEquals(DynamoPolymorphicIC.State.MEGAMORPHIC, ic.state)
        }
        assertTrue(hooks.hookGetPropertyCalls > 0)
        assertTrue(hooks.hookSetPropertyCalls > 0)
        assertTrue(hooks.hookCallMethodCalls > 0)
    }

    @Test
    fun testTryRegionsExceptionHandlingAndLineNumberTableAccuracy() {
        val hooks = TestJvmRuntimeHooks()
        val engine = strictEngine()

        // Function with inner/outer tryRegions + catchReg + CATCH_EXCEPTION
        val catchFn = DynamoIrBuilder(
            id = "tryCatchTest",
            name = "tryCatchTest",
            params = listOf(DynamoParamDecl("mode", DynamoType.I64)),
            returnType = DynamoType.Str,
            sourceSpan = DynamoSourceSpan("TryCatch.dyn", 1)
        ).apply {
            val entry = createBlock("entry")
            val tryBlock = createBlock("tryBlock")
            val throwInner = createBlock("throwInner")
            val throwOuter = createBlock("throwOuter")
            val innerCatch = createBlock("innerCatch")
            val outerCatch = createBlock("outerCatch")

            val mode = allocReg(DynamoType.I64)
            val one = allocReg(DynamoType.I64)
            val isOne = allocReg(DynamoType.Bool)
            val errType = allocReg(DynamoType.Dynamic)
            val errMsg = allocReg(DynamoType.Str)
            val exObj = allocReg(DynamoType.Dynamic)
            val caught1 = allocReg(DynamoType.Dynamic)
            val caught2 = allocReg(DynamoType.Dynamic)
            val out = allocReg(DynamoType.Str)

            switchToBlock(entry)
            loadParam(mode, 0, line = 10)
            jump(tryBlock, line = 11)

            switchToBlock(tryBlock)
            constI64(one, 1L, line = 12)
            cmpI64(isOne, mode, one, DynamoCmpPredicate.EQ, line = 13)
            branchIfTrue(isOne, throwInner, throwOuter, line = 14)

            switchToBlock(throwInner)
            constStr(errMsg, "inner-msg", line = 20)
            newInstance(exObj, "InnerError", intArrayOf(errMsg), line = 21)
            throwEx(exObj, line = 22)

            switchToBlock(throwOuter)
            constStr(errMsg, "outer-msg", line = 30)
            newInstance(exObj, "OuterError", intArrayOf(errMsg), line = 31)
            throwEx(exObj, line = 32)

            switchToBlock(innerCatch)
            catchException(caught1, line = 40)
            constStr(out, "caught-inner", line = 41)
            ret(out, line = 42)

            switchToBlock(outerCatch)
            catchException(caught2, line = 50)
            constStr(out, "caught-outer", line = 51)
            ret(out, line = 52)

            addTryRegion(tryStartBlock = tryBlock, tryEndBlock = throwOuter, catchBlock = innerCatch, catchReg = errType, catchTypeFqn = "InnerError")
            addTryRegion(tryStartBlock = entry, tryEndBlock = throwOuter, catchBlock = outerCatch, catchReg = errType, catchTypeFqn = null)
        }.build()

        // Uncaught exception function to inspect LineNumberTable + SourceFile on Throwable.stackTrace
        val uncaughtThrowFn = DynamoIrBuilder(
            id = "throwAtLine77",
            name = "throwAtLine77",
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            val msg = allocReg(DynamoType.Str)
            val ex = allocReg(DynamoType.Dynamic)
            constStr(msg, "boom", line = 75)
            newInstance(ex, "FatalError", intArrayOf(msg), line = 76)
            throwEx(ex, line = 77)
        }.build()

        // Host ArithmeticException caught via tryRegion
        val divZeroCatchFn = DynamoIrBuilder(
            id = "divZeroCatch",
            name = "divZeroCatch",
            returnType = DynamoType.I64
        ).apply {
            val tryB = createBlock("tryB")
            val catchB = createBlock("catchB")
            val a = allocReg(DynamoType.I64)
            val b = allocReg(DynamoType.I64)
            val res = allocReg(DynamoType.I64)
            val caught = allocReg(DynamoType.Dynamic)

            switchToBlock(tryB)
            constI64(a, 10L, line = 80)
            constI64(b, 0L, line = 81)
            divI64(res, a, b, line = 82)
            ret(res, line = 83)

            switchToBlock(catchB)
            catchException(caught, line = 85)
            constI64(res, -99L, line = 86)
            ret(res, line = 87)

            addTryRegion(tryStartBlock = tryB, tryEndBlock = tryB, catchBlock = catchB, catchTypeFqn = "HostError")
        }.build()

        val module = DynamoModule(
            name = "ExceptionModule",
            packageName = "com.example.ex",
            sourceFile = "TryCatch.dyn",
            functions = listOf(catchFn, uncaughtThrowFn, divZeroCatchFn)
        )

        val compiled = engine.compileModule(module, hooks)
        assertEquals("caught-inner", compiled.invokeFunction("tryCatchTest", arrayOf(1L)))
        assertEquals("caught-outer", compiled.invokeFunction("tryCatchTest", arrayOf(2L)))
        assertEquals(-99L, compiled.invokeFunction("divZeroCatch"))

        val thrown = assertFailsWith<DynamoException> {
            compiled.invokeFunction("throwAtLine77")
        }
        val frame = thrown.stackTrace.firstOrNull { it.methodName == "throwAtLine77" }
        assertNotNull(frame, "Expected compiled throwAtLine77 stack frame")
        assertEquals("TryCatch.dyn", frame.fileName)
        assertEquals(77, frame.lineNumber)
    }

    @Test
    fun testSha256BytecodeCacheAndJavacSourceCompiler() {
        val hooks1 = TestJvmRuntimeHooks().apply { env["greeting"] = "hello-v1" }
        val hooks2 = TestJvmRuntimeHooks().apply { env["greeting"] = "hello-v2" }
        val engine = strictEngine()

        val fn = DynamoIrBuilder(
            id = "readEnv",
            name = "readEnv",
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val out = allocReg(DynamoType.Dynamic)
            loadEnv(out, "greeting")
            ret(out)
        }.build()

        val module = DynamoModule(
            name = "CacheModule",
            packageName = "com.example.cache",
            sourceFile = "Cache.dyn",
            functions = listOf(fn)
        )

        val first = engine.compileModule(module, hooks1)
        assertFalse(first.cacheHit)
        assertEquals(0L, engine.bytecodeCache.hitCount)
        assertEquals(1L, engine.bytecodeCache.missCount)
        assertEquals("hello-v1", first.invokeFunction("readEnv"))

        val second = engine.compileModule(module, hooks2)
        assertTrue(second.cacheHit)
        assertEquals(1L, engine.bytecodeCache.hitCount)
        assertEquals(1L, engine.bytecodeCache.missCount)
        assertEquals("hello-v2", second.invokeFunction("readEnv"))
        assertFalse(engine.isJavaCompilerInitialized, "Bytecode cache must not touch javac")

        engine.clearCache()
        val third = engine.compileModule(module, hooks1)
        assertFalse(third.cacheHit)

        // JvmJavaSourceCompiler real compilation + caching + classloading
        val javaSource = """
            package com.example.javac;
            import com.nexustools.jitdynamo.spi.DynamoShapeObject;
            public class JavaAdder {
                private final int base;
                public JavaAdder(int base) { this.base = base; }
                public int add(int x) { return base + x; }
                public static int readShapeId(DynamoShapeObject obj) { return obj.getDynamoShapeId(); }
            }
        """.trimIndent()

        val sources = mapOf("com.example.javac.JavaAdder" to javaSource)
        val compiledJava = engine.compileJavaSources(sources)
        assertTrue(engine.isJavaCompilerInitialized)
        assertTrue("com.example.javac.JavaAdder" in compiledJava)

        val compiledJavaCached = engine.compileJavaSources(sources)
        assertEquals(compiledJava.keys, compiledJavaCached.keys)

        val loader = DynamoClassLoader()
        val loaded = loader.defineAll(compiledJava)
        val adderClass = loaded.getValue("com.example.javac.JavaAdder")
        val adder = adderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(40)
        assertEquals(42, adderClass.getMethod("add", Int::class.javaPrimitiveType).invoke(adder, 2))
        val testShape = TestShapeObject(77, emptyMap(), emptyArray())
        assertEquals(77, adderClass.getMethod("readShapeId", DynamoShapeObject::class.java).invoke(null, testShape))

        // Invalid Java source fails fast with javac diagnostic message
        assertFailsWith<IllegalStateException> {
            engine.compileJavaSources(mapOf("com.example.javac.Broken" to "package com.example.javac; public class Broken { int x = ; }"))
        }
    }

    @Test
    fun testClosuresCellsGeneratorsAndDynamicOpcodes() {
        val hooks = TestJvmRuntimeHooks()
        val engine = strictEngine()

        // Closure capturing a mutable by-ref cell
        val innerClosure = DynamoIrBuilder(
            id = "incClosure",
            name = "incClosure",
            params = listOf(DynamoParamDecl("delta", DynamoType.I64)),
            returnType = DynamoType.I64,
            captureNames = listOf("count"),
            captureIsByRef = booleanArrayOf(true)
        ).apply {
            createBlock("entry")
            val cur = allocReg(DynamoType.Dynamic)
            val delta = allocReg(DynamoType.I64)
            val next = allocReg(DynamoType.Dynamic)
            loadEnv(cur, "count")
            loadParam(delta, 0)
            dynBinary(DynamoOpcode.DYN_ADD, next, cur, delta)
            storeEnv("count", next)
            ret(next)
        }.build()

        val makeCounterFn = DynamoIrBuilder(
            id = "makeCounter",
            name = "makeCounter",
            params = listOf(DynamoParamDecl("start", DynamoType.I64)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val start = allocReg(DynamoType.I64)
            val cell = allocReg(DynamoType.Dynamic)
            val closure = allocReg(DynamoType.Dynamic)
            loadParam(start, 0)
            allocCell(cell, start)
            makeClosure(closure, "incClosure", intArrayOf(cell))
            ret(closure)
            addNestedFunction(innerClosure)
        }.build()

        // Generator yielding 10, 20, then returning 30
        val genFn = DynamoIrBuilder(
            id = "genNumbers",
            name = "genNumbers",
            returnType = DynamoType.Dynamic,
            isGenerator = true
        ).apply {
            createBlock("entry")
            val v1 = allocReg(DynamoType.I64)
            val v2 = allocReg(DynamoType.I64)
            val v3 = allocReg(DynamoType.I64)
            val rcv = allocReg(DynamoType.Dynamic)
            constI64(v1, 10L)
            yieldValue(rcv, v1)
            constI64(v2, 20L)
            yieldValue(rcv, v2)
            constI64(v3, 30L)
            ret(v3)
        }.build()

        val module = DynamoModule(
            name = "ClosureAndGenModule",
            packageName = "com.example.dyn",
            functions = listOf(makeCounterFn, genFn)
        )
        val compiled = engine.compileModule(module, hooks)

        val closureObj = compiled.invokeFunction("makeCounter", arrayOf(5L))
        assertEquals(8L, hooks.callDynamic(closureObj, null, arrayOf(3L)))
        assertEquals(12L, hooks.callDynamic(closureObj, null, arrayOf(4L)))

        val gen = compiled.invokeFunction("genNumbers") as JvmGenerator
        val s1 = gen.step()
        assertFalse(s1.done)
        assertEquals(10L, s1.value)
        val s2 = gen.step()
        assertFalse(s2.done)
        assertEquals(20L, s2.value)
        val s3 = gen.step()
        assertTrue(s3.done)
        assertEquals(30L, s3.value)
    }
}
