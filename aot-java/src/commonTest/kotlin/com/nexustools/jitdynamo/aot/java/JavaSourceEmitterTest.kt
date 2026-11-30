package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoExportDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateDescriptor
import com.nexustools.jitdynamo.ir.DynamoFormatTemplateKind
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDescriptor
import com.nexustools.jitdynamo.ir.DynamoRegexDialect
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaSourceEmitterTest {
    @Test
    fun sanitizeAndTypeMappingCoverKeywordsAndTypes() {
        assertEquals("class_", JavaIdentifierSanitizer.sanitizeIdentifier("class"))
        assertEquals("_123abc", JavaIdentifierSanitizer.sanitizeIdentifier("123abc"))
        assertEquals("a_b", JavaIdentifierSanitizer.sanitizeIdentifier("a-b"))
        assertEquals("int", JavaTypeMapper.mapType(DynamoType.I32))
        assertEquals("long", JavaTypeMapper.mapType(DynamoType.I64))
        assertEquals("double", JavaTypeMapper.mapType(DynamoType.F64))
        assertEquals("boolean", JavaTypeMapper.mapType(DynamoType.Bool))
        assertEquals("Long", JavaTypeMapper.mapType(DynamoType.Nullable(DynamoType.I64)))
        assertEquals("int[]", JavaTypeMapper.mapType(DynamoType.ArrayOf(DynamoType.I32)))
    }

    @Test
    fun emitsCompilableClassInterfaceEnumAndControlFlow() {
        val ifaceMethodFn = DynamoIrBuilder(
            id = "Greeter_greet",
            name = "greet",
            params = listOf(DynamoParamDecl("who", DynamoType.Str)),
            returnType = DynamoType.Str
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.Str)
            loadParam(r0, 0)
            ret(r0)
        }.build()

        val greeterIface = DynamoInterfaceDecl(
            name = "Greeter",
            packageName = "com.example.demo",
            constants = mapOf("VERSION" to 1),
            methods = listOf(DynamoMethodDecl("greet", function = ifaceMethodFn))
        )

        val statusEnum = DynamoEnumDecl(
            name = "StatusCode",
            packageName = "com.example.demo",
            backingType = DynamoType.I32,
            entries = listOf(
                DynamoEnumEntryDecl("OK", 200),
                DynamoEnumEntryDecl("NOT_FOUND", 404)
            )
        )

        val ctorFn = DynamoIrBuilder(
            id = "Counter_init",
            name = "<init>",
            params = listOf(DynamoParamDecl("initial", DynamoType.I64)),
            returnType = DynamoType.Void
        ).apply {
            createBlock("entry")
            val rThis = allocReg(DynamoType.Ref("com.example.demo.Counter"))
            val rInit = allocReg(DynamoType.I64)
            loadThis(rThis)
            loadParam(rInit, 0)
            setField(rThis, "count", rInit)
            retVoid()
        }.build()

        val sumToFn = DynamoIrBuilder(
            id = "Counter_sumTo",
            name = "sumTo",
            params = listOf(DynamoParamDecl("limit", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val entry = createBlock("entry")
            val loopCond = createBlock("loopCond")
            val loopBody = createBlock("loopBody")
            val loopExit = createBlock("loopExit")

            val rLimit = allocReg(DynamoType.I64)
            val rAcc = allocReg(DynamoType.I64)
            val rIdx = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rThis = allocReg(DynamoType.Ref("com.example.demo.Counter"))
            val rBase = allocReg(DynamoType.I64)
            val rTotal = allocReg(DynamoType.I64)

            switchToBlock(entry)
            loadParam(rLimit, 0)
            loadThis(rThis)
            getField(rBase, rThis, "count")
            move(rAcc, rBase)
            constI64(rIdx, 1L)
            constI64(rOne, 1L)
            jump(loopCond)

            switchToBlock(loopCond)
            cmpI64(rCond, rIdx, rLimit, DynamoCmpPredicate.LE)
            branchIfTrue(rCond, loopBody, loopExit)

            switchToBlock(loopBody)
            addI64(rAcc, rAcc, rIdx)
            addI64(rIdx, rIdx, rOne)
            jump(loopCond)

            switchToBlock(loopExit)
            setField(rThis, "count", rAcc)
            move(rTotal, rAcc)
            ret(rTotal)
        }.build()

        val dynFn = DynamoIrBuilder(
            id = "Counter_dynMix",
            name = "dynMix",
            params = listOf(DynamoParamDecl("a", DynamoType.Dynamic), DynamoParamDecl("b", DynamoType.Dynamic)),
            returnType = DynamoType.Dynamic
        ).apply {
            createBlock("entry")
            val rA = allocReg(DynamoType.Dynamic)
            val rB = allocReg(DynamoType.Dynamic)
            val rOut = allocReg(DynamoType.Dynamic)
            loadParam(rA, 0)
            loadParam(rB, 1)
            dynBinary(DynamoOpcode.DYN_ADD, rOut, rA, rB)
            ret(rOut)
        }.build()

        val counterCls = DynamoClassDecl(
            name = "Counter",
            packageName = "com.example.demo",
            fields = listOf(
                DynamoFieldDecl("count", DynamoType.I64, DynamoVisibility.PUBLIC, initialValue = 0L, hasExplicitInitializer = true)
            ),
            constructors = listOf(DynamoConstructorDecl(function = ctorFn)),
            methods = listOf(
                DynamoMethodDecl("sumTo", function = sumToFn),
                DynamoMethodDecl("dynMix", function = dynFn)
            )
        )

        val module = DynamoModule(
            name = "Demo",
            packageName = "com.example.demo",
            interfaces = listOf(greeterIface),
            enums = listOf(statusEnum),
            classes = listOf(counterCls)
        )

        val emitted = JavaSourceEmitter().emitModule(module)
        assertTrue("com/example/demo/Greeter.java" in emitted)
        assertTrue("com/example/demo/StatusCode.java" in emitted)
        assertTrue("com/example/demo/Counter.java" in emitted)

        val ifaceSrc = emitted.getValue("com/example/demo/Greeter.java")
        assertTrue(ifaceSrc.contains("public interface Greeter"))
        assertTrue(ifaceSrc.contains("String greet(String who);"))

        val enumSrc = emitted.getValue("com/example/demo/StatusCode.java")
        assertTrue(enumSrc.contains("public enum StatusCode"))
        assertTrue(enumSrc.contains("OK(200)"))
        assertTrue(enumSrc.contains("public static StatusCode from(int value)"))
        assertTrue(enumSrc.contains("public static StatusCode tryFrom(int value)"))

        val clsSrc = emitted.getValue("com/example/demo/Counter.java")
        assertTrue(clsSrc.contains("public class Counter"))
        assertTrue(clsSrc.contains("public long count = 0L;"))
        assertTrue(clsSrc.contains("public Counter(long initial)"))
        assertTrue(clsSrc.contains("public long sumTo(long limit)"))
        assertTrue(clsSrc.contains("while ("))
        assertFalse(clsSrc.contains("switch (__bb)"))
        assertTrue(clsSrc.contains("DynamoDefaultRuntimeHooks"))
        assertTrue(clsSrc.contains("__hooks.dynamicBinary"))
        assertFalse(clsSrc.contains("TODO"))
    }

    @Test
    fun emitsWave2StructuredCfgGeneratorsNamespacesExternsAnnotationsAndOpcodes() {
        val tryFinallyFn = DynamoIrBuilder(
            id = "structuredTryFinally",
            name = "structuredTryFinally",
            params = listOf(DynamoParamDecl("x", DynamoType.I32)),
            returnType = DynamoType.I32
        ).apply {
            val bTry = createBlock("tryBlk")
            val bThrow = createBlock("throwBlk")
            val bOk = createBlock("okBlk")
            val bCatch = createBlock("catchBlk")
            val bFin = createBlock("finallyBlk")
            val rX = allocReg(DynamoType.I32)
            val rZero = allocReg(DynamoType.I32)
            val rCond = allocReg(DynamoType.Bool)
            val rEx = allocReg(DynamoType.Dynamic)
            addTryRegion(bTry, bOk, bCatch, finallyBlock = bFin, catchReg = rEx, catchTypeFqn = "java.lang.IllegalStateException")

            switchToBlock(bTry)
            loadParam(rX, 0)
            constI32(rZero, 0)
            cmpI64(rCond, rX, rZero, DynamoCmpPredicate.LT)
            branchIfTrue(rCond, bThrow, bOk)

            switchToBlock(bThrow)
            val rMsg = allocReg(DynamoType.Str)
            constStr(rMsg, "negative")
            throwEx(rMsg)

            switchToBlock(bOk)
            ret(rX)

            switchToBlock(bCatch)
            catchException(rEx)
            constI32(rZero, -1)
            ret(rZero)

            switchToBlock(bFin)
            setStatic("demo.Cleanups.DONE", rX)
            retVoid()
        }.build()

        val irreducibleFn = DynamoIrBuilder(
            id = "irreducibleLoop",
            name = "irreducibleLoop",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool)),
            returnType = DynamoType.I32
        ).apply {
            val bEntry = createBlock("entry")
            val bLeft = createBlock("left")
            val bRight = createBlock("right")
            val bDone = createBlock("done")
            val rFlag = allocReg(DynamoType.Bool)
            val rZero = allocReg(DynamoType.I32)
            switchToBlock(bEntry)
            loadParam(rFlag, 0)
            constI32(rZero, 1)
            branchIfTrue(rFlag, bLeft, bRight)
            switchToBlock(bLeft)
            branchIfTrue(rFlag, bRight, bDone)
            switchToBlock(bRight)
            branchIfTrue(rFlag, bLeft, bDone)
            switchToBlock(bDone)
            ret(rZero)
        }.build()

        val genFn = DynamoIrBuilder(
            id = "genNumbers",
            name = "genNumbers",
            returnType = DynamoType.I32,
            isGenerator = true
        ).apply {
            createBlock("entry")
            val r0 = allocReg(DynamoType.I32)
            val r1 = allocReg(DynamoType.I32)
            constI32(r0, 10)
            yieldValue(r1, r0)
            constI32(r0, 20)
            yieldValue(r1, r0)
            retVoid()
        }.build()

        val wave2OpcodesFn = DynamoIrBuilder(
            id = "wave2Ops",
            name = "wave2Ops",
            params = listOf(
                DynamoParamDecl("obj", DynamoType.Dynamic, defaultValue = "hi", hasDefaultValue = true)
            ),
            returnType = DynamoType.Str,
            docComment = "Exercises all Wave 2 opcodes",
            annotations = listOf(DynamoAnnotation("java.lang.Deprecated"))
        ).apply {
            createBlock("entry")
            val rObj = allocReg(DynamoType.Dynamic)
            val rBytes = allocReg(DynamoType.Dynamic)
            val rRegex = allocReg(DynamoType.Dynamic)
            val rFmt = allocReg(DynamoType.Dynamic)
            val rPre = allocReg(DynamoType.Dynamic)
            val rS1 = allocReg(DynamoType.Str)
            val rS2 = allocReg(DynamoType.Str)
            val rOut = allocReg(DynamoType.Str)
            val rIs = allocReg(DynamoType.Bool)
            loadParam(rObj, 0)
            constBytes(rBytes, byteArrayOf(1, 2, 3))
            loadPrecompiledRegex(rRegex, DynamoRegexDescriptor("[0-9]+", "g", DynamoRegexDialect.ECMASCRIPT))
            loadFormatTemplate(rFmt, DynamoFormatTemplateDescriptor(DynamoFormatTemplateKind.SPRINTF, "%s:%s"))
            loadPrecompiledObject(rPre, DynamoPrecompiledArtifactDescriptor("table", "k1", mapOf("a" to 1)))
            constStr(rS1, "hello ")
            constStr(rS2, "world")
            dynInstanceOf(rIs, rObj, rObj, "com.example.w2.KnownWidget")
            strConcatN(rOut, intArrayOf(rObj, rS1, rS2, rBytes, rRegex, rFmt, rPre, rIs))
            val bPass = createBlock("pass")
            val bFail = createBlock("fail")
            guardType(rObj, DynamoType.Ref("com.example.w2.KnownWidget"), bPass, bFail)
            switchToBlock(bPass)
            ret(rOut)
            switchToBlock(bFail)
            ret(rS1)
        }.build()

        val externFn = DynamoIrBuilder(
            id = "nativeTick",
            name = "nativeTick",
            returnType = DynamoType.I64
        ).apply {
            createBlock("entry")
            val r = allocReg(DynamoType.I64)
            constI64(r, 1L)
            ret(r)
        }.build()

        val knownWidget = DynamoClassDecl(
            name = "KnownWidget",
            packageName = "com.example.w2",
            visibility = DynamoVisibility.PUBLIC,
            methods = listOf(
                DynamoMethodDecl("nativeTick", modifiers = setOf(DynamoModifier.EXTERN), function = externFn),
                DynamoMethodDecl("privHelper", visibility = DynamoVisibility.PRIVATE, function = genFn)
            ),
            nestedClasses = listOf(DynamoClassDecl("Inner", visibility = DynamoVisibility.INTERNAL))
        )

        val hiddenFn = DynamoIrBuilder("hiddenHelper", "hiddenHelper", returnType = DynamoType.Void, isExported = false).apply {
            createBlock("entry")
            retVoid()
        }.build()

        val varargFn = DynamoIrBuilder(
            id = "joinTags",
            name = "joinTags",
            params = listOf(DynamoParamDecl("rest", DynamoType.ArrayOf(DynamoType.Str), isVariadic = true)),
            returnType = DynamoType.Str
        ).apply {
            createBlock("entry")
            val rS = allocReg(DynamoType.Str)
            constStr(rS, "tags")
            ret(rS)
        }.build()

        val ns = DynamoNamespaceDecl(
            name = "Api",
            docComment = "Nested API namespace",
            classes = listOf(DynamoClassDecl("Service")),
            functions = listOf(genFn, wave2OpcodesFn, varargFn),
            namespaces = listOf(DynamoNamespaceDecl("V2", constants = mapOf("REV" to 2)))
        )

        val module = DynamoModule(
            name = "Wave2",
            packageName = "com.example.w2",
            classes = listOf(knownWidget),
            namespaces = listOf(ns),
            functions = listOf(tryFinallyFn, irreducibleFn, hiddenFn),
            exportDecls = listOf(DynamoExportDecl("hiddenAlias", "hiddenHelper")),
            defaultHooksFactoryFqn = "com.example.w2.CustomHooks.create"
        )

        val o3Emitted = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O3).emitModule(module)
        val modSrc = o3Emitted.getValue("com/example/w2/Wave2Module.java")
        assertTrue(modSrc.contains("catch (IllegalStateException __thrown)"))
        assertTrue(modSrc.contains("finally {"))
        assertTrue(modSrc.contains("switch (__bb)")) // irreducible fallback kept
        assertTrue(modSrc.contains("com.example.w2.CustomHooks.create()"))

        val nsSrc = o3Emitted.getValue("com/example/w2/Api.java")
        assertTrue(nsSrc.contains("public static final class V2"))
        assertTrue(nsSrc.contains("public static class Service"))
        assertTrue(nsSrc.contains("java.util.Iterator<Integer> genNumbers()"))
        assertTrue(nsSrc.contains("@java.lang.Deprecated"))
        assertTrue(nsSrc.contains("String... rest"))
        assertTrue(nsSrc.contains("public static String wave2Ops()")) // default overload
        assertTrue(nsSrc.contains("instanceof com.example.w2.KnownWidget"))
        assertTrue(nsSrc.contains("new byte[] {"))
        assertTrue(nsSrc.contains("resolvePrecompiledRegex"))
        assertTrue(nsSrc.contains("resolveFormatTemplate"))
        assertTrue(nsSrc.contains("resolvePrecompiledArtifact"))
        assertTrue(nsSrc.contains("concatStrings"))

        val widgetSrc = o3Emitted.getValue("com/example/w2/KnownWidget.java")
        assertTrue(widgetSrc.contains("public native long nativeTick();"))
        assertTrue(widgetSrc.contains("static class Inner")) // INTERNAL -> package-private
    }
}
