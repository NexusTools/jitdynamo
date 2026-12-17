package com.nexustools.jitdynamo.aot.java

import com.nexustools.jitdynamo.ir.DynamoAnnotation
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoCmpPredicate
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoEnumEntryDecl
import com.nexustools.jitdynamo.ir.DynamoFieldDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoInterfaceDecl
import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModifier
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.DynamoVisibility
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.spi.DynamoDefaultRuntimeHooks
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.it
import com.nexustools.knode.jest.dsl.jestSuite
import java.io.File
import java.io.StringWriter
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import javax.tools.ToolProvider

@JestSuite
val javaSourceCompilerGapVerificationTestSuite = jestSuite("JavaSourceCompilerGapVerificationTest") {
    it("compilesAndExecutesIrreducibleGeneratorsCellsGuardsAndCoercions") {
        val pingIface = DynamoInterfaceDecl(
            name = "Pingable",
            packageName = "com.example.jgapexec",
            methods = listOf(
                DynamoMethodDecl(
                    name = "ping",
                    function = DynamoIrBuilder("ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("e"); retVoid()
                    }.build()
                )
            )
        )

        val modeEnum = DynamoEnumDecl(
            name = "Mode",
            packageName = "com.example.jgapexec",
            entries = listOf(DynamoEnumEntryDecl("FAST"), DynamoEnumEntryDecl("SAFE"))
        )

        val boxCls = DynamoClassDecl(
            name = "Box",
            packageName = "com.example.jgapexec",
            interfaces = listOf("com.example.jgapexec.Pingable"),
            fields = listOf(
                DynamoFieldDecl("value", DynamoType.I32, DynamoVisibility.PUBLIC, initialValue = 0, hasExplicitInitializer = true),
                DynamoFieldDecl("pings", DynamoType.I32, DynamoVisibility.PUBLIC, initialValue = 0, hasExplicitInitializer = true)
            ),
            constructors = listOf(
                DynamoConstructorDecl(
                    function = DynamoIrBuilder("Box_init", "Box", listOf(DynamoParamDecl("v", DynamoType.I32)), DynamoType.Void).apply {
                        createBlock("e")
                        val rThis = allocReg(DynamoType.Ref("com.example.jgapexec.Box"))
                        val rV = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        loadParam(rV, 0)
                        setField(rThis, "value", rV)
                        retVoid()
                    }.build()
                )
            ),
            methods = listOf(
                DynamoMethodDecl(
                    name = "ping",
                    modifiers = setOf(DynamoModifier.OVERRIDE),
                    function = DynamoIrBuilder("Box_ping", "ping", returnType = DynamoType.Void).apply {
                        createBlock("e")
                        val rThis = allocReg(DynamoType.Ref("com.example.jgapexec.Box"))
                        val rAlias = allocReg(DynamoType.Dynamic)
                        val rCur = allocReg(DynamoType.I32)
                        val rOne = allocReg(DynamoType.I32)
                        val rNext = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        move(rAlias, rThis)
                        getField(rCur, rAlias, "pings")
                        constI32(rOne, 1)
                        addI64(rNext, rCur, rOne)
                        setField(rAlias, "pings", rNext)
                        retVoid()
                    }.build()
                ),
                DynamoMethodDecl(
                    name = "callPingViaAlias",
                    function = DynamoIrBuilder(
                        id = "Box_callPingViaAlias",
                        name = "callPingViaAlias",
                        params = listOf(DynamoParamDecl("times", DynamoType.I32, annotations = listOf(DynamoAnnotation("Deprecated")))),
                        returnType = DynamoType.I32,
                        typeParameters = listOf("T")
                    ).apply {
                        createBlock("e")
                        val rThis = allocReg(DynamoType.Ref("com.example.jgapexec.Box"))
                        val rAlias = allocReg(DynamoType.Dynamic)
                        val rTmp = allocReg(DynamoType.Dynamic)
                        val rOut = allocReg(DynamoType.I32)
                        loadThis(rThis)
                        move(rAlias, rThis)
                        callVirtual(rTmp, rAlias, "ping")
                        getField(rOut, rAlias, "pings")
                        ret(rOut)
                    }.build()
                )
            ),
            nestedClasses = listOf(
                DynamoClassDecl(name = "ProtInner", visibility = DynamoVisibility.PROTECTED),
                DynamoClassDecl(name = "PrivInner", visibility = DynamoVisibility.PRIVATE)
            )
        )

        // Irreducible CFG with BRANCH_IF_FALSE + SWITCH_TABLE (2 arms + default) + RETURN + RETURN_VOID
        val irrSwitchFn = DynamoIrBuilder(
            id = "irrSwitch",
            name = "irrSwitch",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I64
        ).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val b4 = createBlock("b4")
            val rFlag = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rOne = allocReg(DynamoType.I64)
            val rZero = allocReg(DynamoType.I64)
            val rCond = allocReg(DynamoType.Bool)
            val rRes = allocReg(DynamoType.I64)

            switchToBlock(b0)
            loadParam(rFlag, 0)
            loadParam(rK, 1)
            constI64(rOne, 1L)
            constI64(rZero, 0L)
            branchIfFalse(rFlag, b1, b2)

            switchToBlock(b1)
            cmpI64(rCond, rK, rZero, DynamoCmpPredicate.GT)
            branchIfTrue(rCond, b2, b3)

            switchToBlock(b2)
            subI64(rK, rK, rOne)
            switchTable(rK, longArrayOf(1L, 2L), intArrayOf(b1, b3), b4)

            switchToBlock(b3)
            constI64(rRes, 100L)
            ret(rRes)

            switchToBlock(b4)
            constI64(rRes, 200L)
            ret(rRes)
        }.build()

        // Generator with IC slots, BRANCH_IF_FALSE, SWITCH_TABLE, RETURN, RETURN_VOID, and non-yield trailing block
        val genExecFn = DynamoIrBuilder(
            id = "genExec",
            name = "genExec",
            params = listOf(DynamoParamDecl("flag", DynamoType.Bool), DynamoParamDecl("k", DynamoType.I64)),
            returnType = DynamoType.I32,
            isGenerator = true
        ).apply {
            allocIcSlot("ic0")
            allocIcSlot("ic1")
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val b3 = createBlock("b3")
            val bDef = createBlock("bDef")
            val rFlag = allocReg(DynamoType.Bool)
            val rK = allocReg(DynamoType.I64)
            val rOut = allocReg(DynamoType.I32)
            val rY = allocReg(DynamoType.I32)

            switchToBlock(b0)
            loadParam(rFlag, 0)
            loadParam(rK, 1)
            branchIfFalse(rFlag, b1, b2)

            switchToBlock(b1)
            constI32(rOut, 10)
            yieldValue(rY, rOut)
            ret(rOut)

            switchToBlock(b2)
            switchTable(rK, longArrayOf(1L, 2L), intArrayOf(b1, b3), bDef)

            switchToBlock(b3)
            constI32(rOut, 30)
            yieldValue(rY, rOut)
            constI32(rOut, 31) // non-yield non-terminator trailing instruction

            switchToBlock(bDef)
            constI32(rOut, 99)
            yieldValue(rY, rOut)
            retVoid()
        }.build()

        // Async Void using RETURN (emits return null;) + Async Str using RETURN
        val asyncVoidFn = DynamoIrBuilder(
            id = "asyncVoidRet",
            name = "asyncVoidRet",
            returnType = DynamoType.Void,
            isAsync = true
        ).apply {
            createBlock("e")
            val rDummy = allocReg(DynamoType.Dynamic)
            constNull(rDummy)
            ret(rDummy)
        }.build()

        val asyncStrFn = DynamoIrBuilder(
            id = "asyncStrRet",
            name = "asyncStrRet",
            params = listOf(DynamoParamDecl("s", DynamoType.Str)),
            returnType = DynamoType.Str,
            isAsync = true
        ).apply {
            createBlock("e")
            val rS = allocReg(DynamoType.Str)
            loadParam(rS, 0)
            ret(rS)
        }.build()

        // Float math, cells, guardType, direct NEW_INSTANCE, and interface/enum instanceof
        val mathCellsAndGuardsFn = DynamoIrBuilder(
            id = "mathCellsAndGuards",
            name = "mathCellsAndGuards",
            params = listOf(DynamoParamDecl("a", DynamoType.F64), DynamoParamDecl("b", DynamoType.F64), DynamoParamDecl("x", DynamoType.Dynamic)),
            returnType = DynamoType.F64
        ).apply {
            val b0 = createBlock("b0")
            val b1 = createBlock("b1")
            val b2 = createBlock("b2")
            val rA = allocReg(DynamoType.F64)
            val rB = allocReg(DynamoType.F64)
            val rX = allocReg(DynamoType.Dynamic)
            val rSum = allocReg(DynamoType.F64)
            val rDiff = allocReg(DynamoType.F64)
            val rNe = allocReg(DynamoType.Bool)
            val rGt = allocReg(DynamoType.Bool)
            val rCell = allocReg(DynamoType.Dynamic)
            val rCellVal = allocReg(DynamoType.Dynamic)
            val rBox = allocReg(DynamoType.Ref("com.example.jgapexec.Box"))
            val rInit = allocReg(DynamoType.I32)
            val rIsIface = allocReg(DynamoType.Bool)
            val rIsEnum = allocReg(DynamoType.Bool)
            val rGuardCopy = allocReg(DynamoType.Dynamic)

            switchToBlock(b0)
            loadParam(rA, 0)
            loadParam(rB, 1)
            loadParam(rX, 2)
            addF64(rSum, rA, rB)
            subF64(rDiff, rSum, rB)
            cmpF64(rNe, rA, rB, DynamoCmpPredicate.NE)
            cmpF64(rGt, rA, rB, DynamoCmpPredicate.GT)
            constI32(rInit, 42)
            newInstance(rBox, "com.example.jgapexec.Box", intArrayOf(rInit))
            dynInstanceOf(rIsIface, rBox, -1, "com.example.jgapexec.Pingable")
            dynInstanceOf(rIsEnum, rBox, -1, "com.example.jgapexec.Mode")
            allocCell(rCell, rBox)
            storeCell(rCell, rX)
            loadCell(rCellVal, rCell)
            emit(
                DynamoInstruction(
                    DynamoOpcode.GUARD_TYPE,
                    dst = rGuardCopy,
                    srcA = rX,
                    targetBlock = b1,
                    falseBlock = b2,
                    typeArg = DynamoType.GenericRef("java.util.List", listOf(DynamoType.Str))
                )
            )

            switchToBlock(b1)
            ret(rSum)

            switchToBlock(b2)
            ret(rDiff)
        }.build()

        // While with CMP_F64 + BRANCH_IF_FALSE + Switch with 0 arms + Try-finally with RETURN_VOID
        val floatWhileFn = DynamoIrBuilder(
            id = "floatWhile",
            name = "floatWhile",
            params = listOf(DynamoParamDecl("limit", DynamoType.F64)),
            returnType = DynamoType.F64
        ).apply {
            val b0 = createBlock("b0")
            val bHdr = createBlock("hdr")
            val bBody = createBlock("body")
            val bSw = createBlock("sw")
            val bDef = createBlock("def")
            val rLimit = allocReg(DynamoType.F64)
            val rCur = allocReg(DynamoType.F64)
            val rStep = allocReg(DynamoType.F64)
            val rCmp = allocReg(DynamoType.Bool)
            val rKey = allocReg(DynamoType.I64)

            switchToBlock(b0)
            loadParam(rLimit, 0)
            constF64(rCur, 0.0)
            constF64(rStep, 1.5)
            constI64(rKey, 1L)
            jump(bHdr)

            switchToBlock(bHdr)
            cmpF64(rCmp, rCur, rLimit, DynamoCmpPredicate.GE)
            branchIfFalse(rCmp, bBody, bSw)

            switchToBlock(bBody)
            addF64(rCur, rCur, rStep)
            jump(bHdr)

            switchToBlock(bSw)
            switchTable(rKey, LongArray(0), IntArray(0), bDef)

            switchToBlock(bDef)
            ret(rCur)
        }.build()

        val module = DynamoModule(
            name = "GapExec",
            packageName = "com.example.jgapexec",
            interfaces = listOf(pingIface),
            enums = listOf(modeEnum),
            classes = listOf(boxCls),
            functions = listOf(irrSwitchFn, genExecFn, asyncVoidFn, asyncStrFn, mathCellsAndGuardsFn, floatWhileFn)
        )

        val emitted = JavaSourceEmitter(optimizationLevel = DynamoOptimizationLevel.O0).emitModule(module)
        val compiler = ToolProvider.getSystemJavaCompiler()
        expect(compiler).toBeNotNull()
        val tmpDir = Files.createTempDirectory("jitdynamo-jgap-exec").toFile()
        try {
            val srcDir = File(tmpDir, "src").apply { mkdirs() }
            val outDir = File(tmpDir, "out").apply { mkdirs() }
            val files = emitted.map { (rel, content) ->
                File(srcDir, rel).apply {
                    parentFile?.mkdirs()
                    writeText(content, Charsets.UTF_8)
                }
            }
            val diag = StringWriter()
            compiler.getStandardFileManager(null, null, Charsets.UTF_8).use { fm ->
                val units = fm.getJavaFileObjectsFromFiles(files)
                val opts = listOf("--release", "11", "-classpath", System.getProperty("java.class.path"), "-d", outDir.absolutePath)
                val compiledOk = compiler.getTask(diag, fm, null, opts, null, units).call() == true
                if (!compiledOk) throw AssertionError("javac failed:\n$diag")
                expect(compiledOk).toBe(true)
            }

            URLClassLoader(arrayOf(outDir.toURI().toURL()), DynamoModule::class.java.classLoader).use { loader ->
                val modCls = loader.loadClass("com.example.jgapexec.GapExecModule")
                val boxClsRt = loader.loadClass("com.example.jgapexec.Box")
                modCls.getMethod("setDynamoHooks", com.nexustools.jitdynamo.spi.DynamoRuntimeHooks::class.java)
                    .invoke(null, DynamoDefaultRuntimeHooks())

                val box = boxClsRt.getConstructor(Int::class.javaPrimitiveType).newInstance(42)
                expect(boxClsRt.getField("value").getInt(box)).toBe(42)
                expect(boxClsRt.getMethod("callPingViaAlias", Int::class.javaPrimitiveType).invoke(box, 1)).toBe(1)

                expect(modCls.getMethod("irrSwitch", Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, true, 3L)).toBe(100L)
                expect(modCls.getMethod("irrSwitch", Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, false, 2L)).toBe(200L)

                @Suppress("UNCHECKED_CAST")
                val g1 = modCls.getMethod("genExec", Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, false, 0L) as Iterator<Int>
                expect(g1.asSequence().toList()).toEqual(listOf(10))

                @Suppress("UNCHECKED_CAST")
                val g2 = modCls.getMethod("genExec", Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, true, 2L) as Iterator<Int>
                expect(g2.asSequence().toList()).toEqual(listOf(30))

                @Suppress("UNCHECKED_CAST")
                val g3 = modCls.getMethod("genExec", Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(null, true, 9L) as Iterator<Int>
                expect(g3.asSequence().toList()).toEqual(listOf(99))

                val cfVoid = modCls.getMethod("asyncVoidRet").invoke(null) as CompletableFuture<*>
                expect(cfVoid.get()).toBe(null)
                val cfStr = modCls.getMethod("asyncStrRet", String::class.java).invoke(null, "hello") as CompletableFuture<*>
                expect(cfStr.get()).toBe("hello")

                val listMatch = modCls.getMethod("mathCellsAndGuards", Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, Any::class.java)
                    .invoke(null, 2.5, 1.5, listOf("a")) as Double
                expect(listMatch).toBe(4.0)
                val nonList = modCls.getMethod("mathCellsAndGuards", Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, Any::class.java)
                    .invoke(null, 2.5, 1.5, "not-a-list") as Double
                expect(nonList).toBe(2.5)

                val wRes = modCls.getMethod("floatWhile", Double::class.javaPrimitiveType).invoke(null, 4.0) as Double
                expect(wRes).toBe(4.5)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
