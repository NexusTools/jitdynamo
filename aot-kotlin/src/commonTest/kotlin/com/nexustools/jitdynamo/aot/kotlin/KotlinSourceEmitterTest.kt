package com.nexustools.jitdynamo.aot.kotlin

import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KotlinSourceEmitterTest {
    @Test
    fun sanitizeAndTypeMappingWorkAcrossTypes() {
        assertEquals("`class`", KotlinIdentifierSanitizer.sanitizeIdentifier("class"))
        assertEquals("Int", KotlinTypeMapper.mapType(DynamoType.I32))
        assertEquals("Long", KotlinTypeMapper.mapType(DynamoType.I64))
        assertEquals("Double", KotlinTypeMapper.mapType(DynamoType.F64))
        assertEquals("Boolean", KotlinTypeMapper.mapType(DynamoType.Bool))
        assertEquals("Long?", KotlinTypeMapper.mapType(DynamoType.Nullable(DynamoType.I64)))
        assertEquals("Unit", KotlinTypeMapper.mapType(DynamoType.Void))
    }

    @Test
    fun emitsOpenClassInterfaceEnumCompanionAndSuspendMethods() {
        val ifaceFn = DynamoIrBuilder(
            id = "Service_fetch",
            name = "fetch",
            params = listOf(DynamoParamDecl("key", DynamoType.Str)),
            returnType = DynamoType.Str,
            isAsync = true
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.Str)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val iface = DynamoInterfaceDecl(
            name = "DataService",
            packageName = "com.example.demo",
            constants = mapOf("TAG" to "demo"),
            methods = listOf(DynamoMethodDecl("fetch", function = ifaceFn))
        )

        val modeEnum = DynamoEnumDecl(
            name = "RunMode",
            packageName = "com.example.demo",
            backingType = DynamoType.Str,
            entries = listOf(
                DynamoEnumEntryDecl("FAST", "fast"),
                DynamoEnumEntryDecl("SAFE", "safe")
            )
        )

        val ctorFn = DynamoIrBuilder(
            id = "Accumulator_init",
            name = "<init>",
            params = listOf(DynamoParamDecl("seed", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Ref("com.example.demo.Accumulator"))
            val rSeed = allocReg(DynamoType.I64)
            loadThis(rThis)
            loadParam(rSeed, 0)
            setField(rThis, "total", rSeed)
            retVoid()
        }.build()

        val addUpToFn = DynamoIrBuilder(
            id = "Accumulator_addUpTo",
            name = "addUpTo",
            params = listOf(DynamoParamDecl("n", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val cond = createBlock("cond")
            val body = createBlock("body")
            val exit = createBlock("exit")

            val rN = allocReg(DynamoType.I64)
            val rI = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rSum = allocReg(DynamoType.I64)
            val rCmp = allocReg(DynamoType.Bool)
            val rThis = allocReg(DynamoType.Ref("com.example.demo.Accumulator"))

            switchToBlock(entry)
            loadParam(rN, 0)
            loadThis(rThis)
            getField(rSum, rThis, "total")
            constI64(rI, 0L)
            constI64(rOne, 1L)
            jump(cond)

            switchToBlock(cond)
            cmpI64(rCmp, rI, rN, DynamoCmpPredicate.LT)
            branchIfTrue(rCmp, body, exit)

            switchToBlock(body)
            addI64(rSum, rSum, rI)
            addI64(rI, rI, rOne)
            jump(cond)

            switchToBlock(exit)
            setField(rThis, "total", rSum)
            ret(rSum)
        }.build()

        val staticCreateFn = DynamoIrBuilder(
            id = "Accumulator_createDefault",
            name = "createDefault",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I64)
            constI64(r0, 42L)
            ret(r0)
        }.build()

        val asyncDynFn = DynamoIrBuilder(
            id = "Accumulator_evalAsync",
            name = "evalAsync",
            params = listOf(DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic,
            isAsync = true
        ).apply {
            createBlock("entry")
            val rX = allocReg(DynamoType.Dynamic)
            val rRes = allocReg(DynamoType.Dynamic)
            loadParam(rX, 0)
            emit(com.nexustools.jitdynamo.ir.DynamoInstruction(DynamoOpcode.AWAIT, dst = rRes, srcA = rX))
            ret(rRes)
        }.build()

        val cls = DynamoClassDecl(
            name = "Accumulator",
            packageName = "com.example.demo",
            fields = listOf(
                DynamoFieldDecl("total", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 0L, hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(function = ctorFn)),
            methods = listOf(
                DynamoMethodDecl("addUpTo", function = addUpToFn),
                DynamoMethodDecl("evalAsync", function = asyncDynFn)
            ),
            staticMethods = listOf(DynamoMethodDecl("createDefault", function = staticCreateFn))
        )

        val module = DynamoModule(
            name = "Demo",
            packageName = "com.example.demo",
            interfaces = listOf(iface),
            enums = listOf(modeEnum),
            classes = listOf(cls)
        )

        val emitted = KotlinSourceEmitter().emitModule(module)
        assertTrue("com/example/demo/DataService.kt" in emitted)
        assertTrue("com/example/demo/RunMode.kt" in emitted)
        assertTrue("com/example/demo/Accumulator.kt" in emitted)

        val ifaceSrc = emitted.getValue("com/example/demo/DataService.kt")
        assertTrue(ifaceSrc.contains("interface DataService"))
        assertTrue(ifaceSrc.contains("suspend fun fetch(key: String): String"))
        assertTrue(ifaceSrc.contains("companion object"))

        val enumSrc = emitted.getValue("com/example/demo/RunMode.kt")
        assertTrue(enumSrc.contains("enum class RunMode(val value: String)"))
        assertTrue(enumSrc.contains("FAST(\"fast\")"))
        assertTrue(enumSrc.contains("fun from(value: String): RunMode"))
        assertTrue(enumSrc.contains("fun tryFrom(value: String): RunMode?"))

        val clsSrc = emitted.getValue("com/example/demo/Accumulator.kt")
        assertTrue(clsSrc.contains("open class Accumulator"))
        assertTrue(clsSrc.contains("open var total: Long = 0L"))
        assertTrue(clsSrc.contains("open fun addUpTo(n: Long): Long"))
        assertTrue(clsSrc.contains("open suspend fun evalAsync(x: Any?): Any?"))
        assertTrue(clsSrc.contains("companion object"))
        assertTrue(clsSrc.contains("fun createDefault(): Long"))
        assertTrue(clsSrc.contains("while ("))
        assertFalse(clsSrc.contains("when (__bb)"))
        assertTrue(clsSrc.contains("DynamoDefaultRuntimeHooks"))
        assertFalse(clsSrc.contains("kotlin.math.pow("))
        assertFalse(clsSrc.contains("TODO"))
    }
}
